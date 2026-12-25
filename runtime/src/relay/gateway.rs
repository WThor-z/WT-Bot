//! The phone holds its original socket while the desktop redeems a single-use
//! ticket on a new outbound WSS. Nothing is stored once the two streams close.
use super::*;
use std::{
    collections::{HashMap, HashSet},
    net::IpAddr,
    sync::{
        Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::Instant,
};
use tokio::net::TcpStream;
use tokio::{
    sync::{Semaphore, mpsc, oneshot, watch},
    task::JoinSet,
};

const PENDING: usize = 16;
const MAX_SOCKETS: usize = 512;
const RELOAD: Duration = Duration::from_secs(1);
const PER_IP: usize = 48;

// Hold the accepting task's IP and socket slot for the full lifetime of a
// joined socket, even though the phone task now drives both WebSockets.
type Reply = std::result::Result<(Socket, oneshot::Sender<()>), &'static str>;
struct Live {
    desktop: Option<mpsc::Sender<Frame>>,
    pending: HashMap<String, oneshot::Sender<Reply>>,
}
/// Deltas since the previous sample. No payloads or phone identities.
pub struct Usage {
    pub route: String,
    pub online: bool,
    pub channels: u64,
    pub bytes: u64,
}

/// All blocking operations run off the async transport loop.
pub trait Registry: Send + Sync + 'static {
    fn refresh(&self, usage: &[Usage]) -> Result<HashSet<String>>;
    fn enroll(&self, _invite: &str, _route: &str) -> Result<bool> {
        Ok(false)
    }
}

struct Gateway {
    channels: AtomicU64,
    bytes: AtomicU64,
    state: Mutex<Live>,
    phones: Semaphore,
    registrations: Semaphore,
}

// Dropping the sole sender stops every operation, including already joined
// streams. Re-adding a name creates a new credential and independent state.
type Entry = (Arc<Gateway>, watch::Sender<()>);
#[derive(Default)]
struct Directory(Mutex<HashMap<String, Entry>>);

impl Directory {
    fn update(&self, routes: HashSet<String>) {
        let mut entries = self.0.lock().unwrap();
        entries.retain(|route, _| routes.contains(route));
        for route in routes {
            entries.entry(route).or_insert_with(|| {
                (
                    Arc::new(Gateway {
                        channels: AtomicU64::new(0),
                        bytes: AtomicU64::new(0),
                        state: Mutex::new(Live {
                            desktop: None,
                            pending: HashMap::new(),
                        }),
                        phones: Semaphore::new(PENDING),
                        registrations: Semaphore::new(2),
                    }),
                    watch::channel(()).0,
                )
            });
        }
    }

    async fn dispatch(&self, mut ws: Socket, hello: Frame) -> Result<()> {
        let route = match &hello {
            Frame::Register { key } | Frame::Join { key, .. } => proof(key),
            Frame::Connect { route, .. } => route.clone(),
            _ => String::new(),
        };
        let entry = self
            .0
            .lock()
            .unwrap()
            .get(&route)
            .map(|(hub, tx)| (hub.clone(), tx.subscribe()));
        let Some((hub, mut revoked)) = entry else {
            return control(
                &mut ws,
                Frame::Error {
                    code: "denied".into(),
                },
            )
            .await;
        };
        tokio::select! {
            biased;
            _ = revoked.changed() => Ok(()),
            result = hub.dispatch(ws, hello) => result,
        }
    }

    fn usage(&self) -> Vec<Usage> {
        self.0
            .lock()
            .unwrap()
            .iter()
            .map(|(route, (gw, _))| Usage {
                route: route.clone(),
                online: gw.state.lock().unwrap().desktop.is_some(),
                channels: gw.channels.swap(0, Ordering::Relaxed),
                bytes: gw.bytes.swap(0, Ordering::Relaxed),
            })
            .collect()
    }

    async fn reload(&self, registry: Arc<dyn Registry>) -> Result<()> {
        let mut failed = false;
        loop {
            tokio::time::sleep(RELOAD).await;
            let registry = registry.clone();
            let usage = self.usage();
            let keys = tokio::task::spawn_blocking(move || registry.refresh(&usage)).await?;
            if keys.is_err() && !failed {
                eprintln!(
                    "Failed to reload desktop registrations. Disabling routes until recovery."
                );
            }
            failed = keys.is_err();
            self.update(keys.unwrap_or_default());
        }
    }
}

// Fixed-capacity admission table. Idle entries expire and active counts fall
// on every exit path, including failed upgrades, cancellation and TLS timeouts.
#[derive(Default)]
struct Admission(HashMap<IpAddr, Source>);
struct Source {
    active: usize,
    start: Instant,
    attempts: usize,
}

impl Admission {
    fn admit(&mut self, ip: IpAddr, proxy: bool) -> bool {
        if !self.0.contains_key(&ip) && self.0.len() >= 1024 {
            self.0
                .retain(|_, v| v.active > 0 || v.start.elapsed() < HANDSHAKE);
            if self.0.len() >= 1024 {
                return false;
            }
        }
        let src = self.0.entry(ip).or_insert_with(|| Source {
            active: 0,
            start: Instant::now(),
            attempts: 0,
        });
        if src.start.elapsed() >= HANDSHAKE {
            src.attempts = 0;
            src.start = Instant::now();
        }
        // In loopback proxy mode the proxy owns per-source admission.
        let (sockets, attempts) = if proxy {
            (MAX_SOCKETS, 4096)
        } else {
            (PER_IP, 256)
        };
        if src.active >= sockets || src.attempts >= attempts {
            return false;
        }
        src.active += 1;
        src.attempts += 1;
        true
    }
}

async fn enroll(
    directory: &Directory,
    ws: &mut Socket,
    registry: Arc<dyn Registry>,
    slots: Arc<Semaphore>,
    invite: String,
    route: String,
) -> Result<()> {
    let Ok(slot) = slots.try_acquire_owned() else {
        return control(
            ws,
            Frame::Error {
                code: "busy".into(),
            },
        )
        .await;
    };
    let target = route.clone();
    let accepted = valid_token(&invite)
        && valid_token(&route)
        && tokio::task::spawn_blocking(move || {
            let _slot = slot;
            registry.enroll(&invite, &route).unwrap_or(false)
        })
        .await?;
    // Do not tell the desktop to restart until the regular refresh has
    // installed the route. Never race a concurrent revocation by inserting it here.
    if accepted {
        timeout(Duration::from_secs(4), async {
            while !directory.0.lock().unwrap().contains_key(&target) {
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        })
        .await?;
    }
    control(
        ws,
        if accepted {
            Frame::Ready
        } else {
            Frame::Error {
                code: "denied".into(),
            }
        },
    )
    .await
}

pub async fn run(
    listener: TcpListener,
    tls: Option<TlsAcceptor>,
    registry: Arc<dyn Registry>,
) -> Result<()> {
    let hub = Arc::new(Directory::default());
    hub.update(registry.refresh(&[])?);
    let slots = Arc::new(Semaphore::new(4));
    let reload = hub.reload(registry.clone());
    tokio::pin!(reload);
    let mut tasks = JoinSet::<IpAddr>::new();
    let mut admission = Admission::default();
    loop {
        tokio::select! {
            biased;
            result=&mut reload=>return result,
            Some(done)=tasks.join_next(),if !tasks.is_empty()=>{
                let ip=done?;
                if let Some(src)=admission.0.get_mut(&ip){src.active-=1;}
            }
            incoming=listener.accept()=>{
                let Ok((tcp,addr))=incoming else {tokio::time::sleep(Duration::from_millis(200)).await;continue};
                let ip=addr.ip();
                if tasks.len()>=MAX_SOCKETS || !admission.admit(ip,tls.is_none()){continue}
                let (hub,tls)=(hub.clone(),tls.clone());
                let (registry,slots)=(registry.clone(),slots.clone());
                tasks.spawn(async move{
                    let _=tcp.set_nodelay(true);
                    // Never include a first frame, headers, key or ticket in logs.
                    if let Ok(Ok((mut ws,hello)))=timeout(HANDSHAKE,handshake(tcp,tls)).await {
                        if let Frame::Enroll { invite, route } = hello {
                            let _=enroll(&hub,&mut ws,registry,slots,invite,route).await;
                        } else {
                            let _=hub.dispatch(ws,hello).await;
                        }
                    }
                    ip
                });
            }
        }
    }
}

async fn handshake(tcp: TcpStream, tls: Option<TlsAcceptor>) -> Result<(Socket, Frame)> {
    let stream: Box<dyn Transport> = match tls {
        Some(acceptor) => Box::new(acceptor.accept(tcp).await?),
        None => Box::new(tcp),
    };
    let mut socket = tokio_tungstenite::accept_async_with_config(stream, Some(config())).await?;
    let hello = read(&mut socket).await?;
    Ok((socket, hello))
}

impl Gateway {
    async fn dispatch(&self, mut ws: Socket, hello: Frame) -> Result<()> {
        match hello {
            Frame::Register { .. } => {
                let _slot = self.registrations.try_acquire()?;
                self.register(ws).await
            }
            Frame::Join { ticket, .. } => {
                let tx = self
                    .state
                    .lock()
                    .unwrap()
                    .pending
                    .remove(&ticket)
                    .context("expired ticket")?;
                control(&mut ws, Frame::Ready).await?;
                let (lease, released) = oneshot::channel();
                if tx.send(Ok((ws, lease))).is_ok() {
                    let _ = released.await;
                }
                Ok(())
            }
            Frame::Connect { access, .. } if access.len() == 43 => {
                let Ok(_slot) = self.phones.try_acquire() else {
                    return control(
                        &mut ws,
                        Frame::Error {
                            code: "busy".into(),
                        },
                    )
                    .await;
                };
                let (mut host, _lease) = match self.connect(&mut ws, proof(&access)).await {
                    Ok(host) => host,
                    Err(code) => return control(&mut ws, Frame::Error { code: code.into() }).await,
                };
                control(&mut ws, Frame::Ready).await?;
                self.channels.fetch_add(1, Ordering::Relaxed);
                forward(&mut ws, &mut host, &self.bytes).await
            }
            _ => {
                control(
                    &mut ws,
                    Frame::Error {
                        code: "denied".into(),
                    },
                )
                .await
            }
        }
    }

    async fn register(&self, mut ws: Socket) -> Result<()> {
        let (tx, mut rx) = mpsc::channel(PENDING);
        let identity = tx.downgrade();
        {
            let mut state = self.state.lock().unwrap();
            state.pending.clear();
            state.desktop = Some(tx);
        }
        let result = self.serve_control(&mut ws, &mut rx).await;
        let mut state = self.state.lock().unwrap();
        if identity.upgrade().is_some() {
            state.desktop = None;
            state.pending.clear();
        }
        result
    }

    async fn serve_control(&self, ws: &mut Socket, rx: &mut mpsc::Receiver<Frame>) -> Result<()> {
        control(ws, Frame::Ready).await?;
        let mut ping = tokio::time::interval(HEARTBEAT);
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        let mut last = Instant::now();
        loop {
            tokio::select! {
                incoming=rx.recv()=>control(ws,incoming.context("replaced")?).await?,
                _=ping.tick()=>{
                    ensure!(last.elapsed()<IDLE,"heartbeat timeout");
                    send(ws,Message::Ping(Default::default())).await?;
                }
                result=ws.next()=>{
                    let msg=result.context("closed")??;
                    last=Instant::now();
                    match msg{
                        Message::Ping(_)=>timeout(WRITE,ws.flush()).await??,
                        Message::Pong(_)=>{},
                        _=>{
                            let Frame::Reject{ticket,code}=parse(msg)? else {bail!("bad control")};
                            if let Some(tx)=self.state.lock().unwrap().pending.remove(&ticket){
                                let _=tx.send(Err(if code=="denied"{"denied"}else{"busy"}));
                            }
                        }
                    }
                }
            }
        }
    }

    async fn connect(&self, phone: &mut Socket, proof: String) -> Reply {
        let (tx, rx) = oneshot::channel();
        let ticket = secret();
        {
            let mut state = self.state.lock().unwrap();
            let host = state.desktop.as_ref().ok_or("host_offline")?;
            if state.pending.len() >= PENDING {
                return Err("busy");
            }
            host.try_send(Frame::Incoming {
                ticket: ticket.clone(),
                proof,
            })
            .map_err(|_| "busy")?;
            state.pending.insert(ticket.clone(), tx);
        }
        let result = tokio::select! {
            result=rx=>result.unwrap_or(Err("host_offline")),
            _=tokio::time::sleep(HANDSHAKE)=>Err("host_offline"),
            _=phone.next()=>Err("denied"),
        };
        self.state.lock().unwrap().pending.remove(&ticket);
        result
    }
}

// Each read is followed by a bounded write to the other peer. No store-and-forward queue.
async fn forward(a: &mut Socket, b: &mut Socket, bytes: &AtomicU64) -> Result<()> {
    loop {
        let (msg, dest) = tokio::select! {
            msg=a.next()=>(msg,b as &mut Socket),
            msg=b.next()=>(msg,a as &mut Socket),
            _=tokio::time::sleep(IDLE)=>return Ok(()),
        };
        match msg.context("closed")?? {
            Message::Binary(payload) if !payload.is_empty() => {
                let size = payload.len();
                send(dest, Message::Binary(payload)).await?;
                bytes.fetch_add(size as u64, Ordering::Relaxed);
            }
            Message::Ping(_) | Message::Pong(_) => {}
            _ => return Ok(()),
        }
    }
}
