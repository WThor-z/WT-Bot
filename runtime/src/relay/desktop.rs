//! Outbound desktop connection. Reconnecting the control socket does not
//! replace the device registry, restart the worker, or replay mobile requests.
use anyhow::{Context, Result, bail, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use futures_util::{SinkExt, StreamExt};
use std::{
    fs,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};
use tokio::{net::TcpStream, time::timeout};
use tokio_rustls::{
    TlsConnector,
    rustls::{self, pki_types::ServerName},
};
use tokio_tungstenite::tungstenite::{Message, http::Uri};
use wtbot_runtime::relay::*;
use zeroize::Zeroizing;
#[path = "enrollment.rs"]
mod enrollment;
use crate::client::Shared;
pub(crate) use enrollment::{enroll, profile};
#[cfg(test)]
#[path = "tests.rs"]
mod tests;
use serde_json::{Value, json};
use std::sync::atomic::{AtomicU8, Ordering};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, DuplexStream},
    sync::Semaphore,
    task::JoinSet,
    time::Instant,
};

pub(crate) struct Desktop {
    uri: Uri,
    host: String,
    port: u16,
    key: Zeroizing<String>,
    tls: TlsConnector,
    cert: Option<String>,
    state: AtomicU8,
    enrolled: bool,
}

impl Desktop {
    pub(crate) fn new(url: &str, path: &Path, cert: Option<PathBuf>) -> Result<Arc<Self>> {
        Self::connect_to(
            url,
            desktop_key(path)?,
            cert.map(fs::read).transpose()?,
            false,
        )
    }

    fn connect_to(
        url: &str,
        key: Zeroizing<String>,
        cert: Option<Vec<u8>>,
        enrolled: bool,
    ) -> Result<Arc<Self>> {
        let uri = endpoint(url)?;
        let authority = uri.authority().unwrap();
        let host = authority.host().trim_matches(['[', ']']).to_owned();
        ServerName::try_from(host.as_str()).context("invalid relay host")?;
        let port = if authority.host() == authority.as_str() {
            443
        } else {
            authority.port_u16().context("invalid relay port")?
        };
        ensure!(port > 0, "invalid relay port");
        let mut roots = rustls::RootCertStore::empty();
        let cert = if let Some(bytes) = cert {
            let pin = fingerprint(&bytes);
            roots.add(bytes.into()).context("expected relay.der")?;
            Some(pin)
        } else {
            roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
            None
        };
        let settings = rustls::ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()?
        .with_root_certificates(roots)
        .with_no_client_auth();
        Ok(Arc::new(Self {
            uri,
            host,
            port,
            key,
            enrolled,
            tls: TlsConnector::from(Arc::new(settings)),
            cert,
            state: AtomicU8::new(0),
        }))
    }

    pub(crate) fn route(&self) -> Value {
        let mut data = json!({"url":self.uri.to_string(),"route":proof(&self.key)});
        if let Some(cert) = &self.cert {
            data["pin"] = json!(cert);
        }
        data
    }

    pub(crate) fn status(&self) -> Value {
        let state = match self.state.load(Ordering::Relaxed) {
            1 => "online",
            2 => "unavailable",
            3 => "denied",
            _ => "connecting",
        };
        json!({"state":state,"url":self.uri.to_string(),"enrolled":self.enrolled})
    }

    async fn open(&self, hello: Frame) -> Result<Socket> {
        timeout(HANDSHAKE, async {
            let tcp = TcpStream::connect((self.host.as_str(), self.port)).await?;
            tcp.set_nodelay(true)?;
            let socket = self
                .tls
                .connect(ServerName::try_from(self.host.clone())?, tcp)
                .await?;
            if let Some(pin) = &self.cert {
                let cert = socket
                    .get_ref()
                    .1
                    .peer_certificates()
                    .and_then(|s| s.first())
                    .context("missing relay certificate")?;
                ensure!(
                    fingerprint(cert.as_ref()) == *pin,
                    "relay certificate changed"
                );
            }
            let stream: Box<dyn Transport> = Box::new(socket);
            let (mut ws, _) = tokio_tungstenite::client_async_with_config(
                self.uri.to_string(),
                stream,
                Some(config()),
            )
            .await?;
            control(&mut ws, hello).await?;
            match read(&mut ws).await? {
                Frame::Ready => Ok(ws),
                Frame::Error { code } if code == "denied" => bail!("relay denied"),
                _ => bail!("bad relay handshake"),
            }
        })
        .await?
    }

    pub(crate) async fn run(
        self: Arc<Self>,
        host: Shared,
        slots: Arc<Semaphore>,
        streams: Arc<Semaphore>,
    ) -> Result<()> {
        let mut delay = 1;
        loop {
            let start = Instant::now();
            let result = self.control_loop(&host, &slots, &streams).await;
            let denied = result.is_err_and(|e| e.to_string() == "relay denied");
            self.state
                .store(if denied { 3 } else { 2 }, Ordering::Relaxed);
            if start.elapsed() > IDLE {
                delay = 1;
            }
            let jitter = uuid::Uuid::new_v4().as_u128() as u64 % 500;
            tokio::time::sleep(Duration::from_millis(delay * 1000 + jitter)).await;
            delay = (delay * 2).min(30);
        }
    }

    async fn control_loop(
        self: &Arc<Self>,
        host: &Shared,
        slots: &Arc<Semaphore>,
        streams: &Arc<Semaphore>,
    ) -> Result<()> {
        let mut ws = self
            .open(Frame::Register {
                key: self.key.to_string(),
            })
            .await?;
        self.state.store(1, Ordering::Relaxed);
        // Losing the lease cancels all its data connections. The phone then
        // reconciles its durable requests using the same IDs.
        let mut tasks = JoinSet::new();
        let mut ping = tokio::time::interval(HEARTBEAT);
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        let mut last = Instant::now();
        loop {
            tokio::select! {
                biased;
                Some(_)=tasks.join_next(),if !tasks.is_empty()=>{},
                _=ping.tick()=>{
                    ensure!(last.elapsed()<IDLE,"relay heartbeat expired");
                    send(&mut ws,Message::Ping(Default::default())).await?;
                }
                incoming=ws.next()=>{
                    let msg=incoming.context("relay disconnected")??;
                    last=Instant::now();
                    match msg{
                        Message::Ping(_)=>{timeout(WRITE,ws.flush()).await??;continue},
                        Message::Pong(_)=>continue,
                        _=>{}
                    }
                    let Frame::Incoming{ticket,proof}=parse(msg)? else{bail!("bad relay control")};
                    ensure!(ticket.len()==43,"bad ticket");
                    let proof:[u8;32]=URL_SAFE_NO_PAD.decode(proof)?.try_into().ok().context("bad proof")?;
                    if !host.mobile()?.admits_relay(proof) {
                        control(&mut ws,Frame::Reject{ticket,code:"denied".into()}).await?;
                        continue;
                    }
                    let Ok(slot)=slots.clone().try_acquire_owned() else{
                        control(&mut ws,Frame::Reject{ticket,code:"busy".into()}).await?;
                        continue;
                    };
                    let (relay,owner,streams)=(self.clone(),host.clone(),streams.clone());
                    tasks.spawn(async move{
                        let _slot=slot;
                        let Ok(socket)=relay.open(Frame::Join{ticket,key:relay.key.to_string()}).await else {return};
                        let (phone,pipe)=tokio::io::duplex(CHUNK*2);
                        let session=owner.serve_phone(phone,streams,Some(proof));
                        // Drain buffered replies after shutdown, never leave a
                        // detached forwarding task behind when either end closes.
                        tokio::join!(session,async {let _=bridge(socket,pipe).await;});
                    });
                }
            }
        }
    }
}

async fn bridge(mut ws: Socket, mut pipe: DuplexStream) -> Result<()> {
    let mut buf = [0; CHUNK];
    loop {
        tokio::select! {
            received=ws.next()=>match received.context("closed")?? {
                Message::Binary(data) if !data.is_empty()=>timeout(WRITE,pipe.write_all(&data)).await??,
                Message::Ping(_)=>timeout(WRITE,ws.flush()).await??,
                Message::Pong(_)=>{},
                _=>break
            },
            n=pipe.read(&mut buf)=>{
                let size=n?;
                if size==0 {let _=timeout(WRITE,ws.close(None)).await;break}
                send(&mut ws,Message::Binary(buf[..size].to_vec().into())).await?;
            }
            _=tokio::time::sleep(IDLE)=>break,
        }
    }
    Ok(())
}
