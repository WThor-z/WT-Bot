//! The phone holds its original socket while the desktop redeems a single-use
//! ticket on a new outbound WSS. Nothing is stored once the two streams close.
use super::*;
use std::{collections::HashMap, net::IpAddr, sync::Mutex, time::Instant};
use subtle::ConstantTimeEq;
use tokio::{
    sync::{mpsc, oneshot},
    task::JoinSet,
};

const PENDING: usize = 16;
const MAX_SOCKETS: usize = 64;
const PER_IP: usize = 48;

// Hold the accepting task's IP and socket slot for the full lifetime of a
// joined socket, even though the phone task now drives both WebSockets.
type Reply = std::result::Result<(Socket, oneshot::Sender<()>), &'static str>;
struct Registry {
    desktop: Option<mpsc::Sender<Frame>>,
    pending: HashMap<String, oneshot::Sender<Reply>>,
}
struct Gateway {
    key: Zeroizing<String>,
    route: String,
    state: Mutex<Registry>,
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
    fn admit(&mut self, ip: IpAddr) -> bool {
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
        if src.active >= PER_IP || src.attempts >= 256 {
            return false;
        }
        src.active += 1;
        src.attempts += 1;
        true
    }
}

pub(super) async fn run(
    listener: TcpListener,
    tls: Option<TlsAcceptor>,
    key: Zeroizing<String>,
) -> Result<()> {
    let hub = Arc::new(Gateway {
        route: proof(&key),
        key,
        state: Mutex::new(Registry {
            desktop: None,
            pending: HashMap::new(),
        }),
    });
    let mut tasks = JoinSet::<IpAddr>::new();
    let mut admission = Admission::default();
    loop {
        tokio::select! {
            biased;
            Some(done)=tasks.join_next(),if !tasks.is_empty()=>{
                let ip=done?;
                if let Some(src)=admission.0.get_mut(&ip){src.active-=1;}
            }
            incoming=listener.accept()=>{
                let Ok((tcp,addr))=incoming else {tokio::time::sleep(Duration::from_millis(200)).await;continue};
                let ip=addr.ip();
                if tasks.len()>=MAX_SOCKETS || !admission.admit(ip){continue}
                let (hub,tls)=(hub.clone(),tls.clone());
                tasks.spawn(async move{
                    let _=tcp.set_nodelay(true);
                    // Never include a first frame, headers, key or ticket in logs.
                    if let Ok(Ok((ws,hello)))=timeout(HANDSHAKE,handshake(tcp,tls)).await {
                        let _=hub.dispatch(ws,hello).await;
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
    fn valid(&self, key: &str) -> bool {
        bool::from(self.key.as_bytes().ct_eq(key.as_bytes()))
    }

    async fn dispatch(&self, mut ws: Socket, hello: Frame) -> Result<()> {
        match hello {
            Frame::Register { key } if self.valid(&key) => self.register(ws).await,
            Frame::Join { key, ticket } if self.valid(&key) => {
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
            Frame::Connect { route, access } if route == self.route && access.len() == 43 => {
                let (mut host, _lease) = match self.connect(&mut ws, proof(&access)).await {
                    Ok(host) => host,
                    Err(code) => return control(&mut ws, Frame::Error { code: code.into() }).await,
                };
                control(&mut ws, Frame::Ready).await?;
                forward(&mut ws, &mut host).await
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
async fn forward(a: &mut Socket, b: &mut Socket) -> Result<()> {
    loop {
        let (msg, dest) = tokio::select! {
            msg=a.next()=>(msg,b as &mut Socket),
            msg=b.next()=>(msg,a as &mut Socket),
            _=tokio::time::sleep(IDLE)=>return Ok(()),
        };
        match msg.context("closed")?? {
            Message::Binary(payload) if !payload.is_empty() => {
                send(dest, Message::Binary(payload)).await?
            }
            Message::Ping(_) | Message::Pong(_) => {}
            _ => return Ok(()),
        }
    }
}
