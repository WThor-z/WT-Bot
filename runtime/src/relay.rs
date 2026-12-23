//! One personal relay, one authenticated desktop and independent, bounded byte
//! streams for its phones. The relay has no dependency on the host's databases.
use anyhow::{Context, Result, bail, ensure};
use aws_lc_rs::digest::{SHA256, digest};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use std::{
    fs::{self, OpenOptions},
    io::Write,
    net::SocketAddr,
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncWrite},
    net::{TcpListener, TcpStream},
    time::timeout,
};
use tokio_rustls::{
    TlsAcceptor, TlsConnector,
    rustls::{
        self,
        pki_types::{PrivatePkcs8KeyDer, ServerName},
    },
};
use tokio_tungstenite::{
    WebSocketStream,
    tungstenite::{Message, http::Uri, protocol::WebSocketConfig},
};
use zeroize::Zeroizing;

mod desktop;
mod gateway;
pub(crate) use desktop::Desktop;

const HANDSHAKE: Duration = Duration::from_secs(10);
const WRITE: Duration = Duration::from_secs(10);
const HEARTBEAT: Duration = Duration::from_secs(15);
const IDLE: Duration = Duration::from_secs(45);
const CHUNK: usize = 16 * 1024;
const CONTROL: usize = 2048;

trait Transport: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> Transport for T {}
type Socket = WebSocketStream<Box<dyn Transport>>;

fn config() -> WebSocketConfig {
    WebSocketConfig::default()
        .read_buffer_size(8192)
        .write_buffer_size(0)
        .max_write_buffer_size(CHUNK * 2)
        .max_frame_size(Some(CHUNK))
        .max_message_size(Some(CHUNK))
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "op", rename_all = "camelCase", deny_unknown_fields)]
enum Frame {
    Register { key: String },
    Connect { route: String, access: String },
    Incoming { ticket: String, proof: String },
    Reject { ticket: String, code: String },
    Join { ticket: String, key: String },
    Ready,
    Error { code: String },
}

fn parse(msg: Message) -> Result<Frame> {
    let Message::Text(json) = msg else {
        bail!("expected control frame")
    };
    ensure!(json.len() <= CONTROL, "oversize control frame");
    serde_json::from_str(&json).map_err(|_| anyhow::anyhow!("invalid control frame"))
}

async fn send(ws: &mut Socket, msg: Message) -> Result<()> {
    timeout(WRITE, ws.send(msg)).await??;
    Ok(())
}

async fn control(ws: &mut Socket, frame: Frame) -> Result<()> {
    send(ws, Message::Text(serde_json::to_string(&frame)?.into())).await
}

async fn read(ws: &mut Socket) -> Result<Frame> {
    parse(ws.next().await.context("closed")??)
}

fn secret() -> String {
    let mut buf = [0u8; 32];
    use aws_lc_rs::rand::{SecureRandom, SystemRandom};
    SystemRandom::new().fill(&mut buf).expect("OS randomness");
    URL_SAFE_NO_PAD.encode(buf)
}

fn fingerprint(data: &[u8]) -> String {
    digest(&SHA256, data)
        .as_ref()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

fn proof(data: &str) -> String {
    URL_SAFE_NO_PAD.encode(digest(&SHA256, data.as_bytes()))
}

fn save(dir: &Path, name: &str, bytes: &[u8]) -> Result<()> {
    let mut file = OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .open(dir.join(name))?;
    file.write_all(bytes)?;
    file.sync_all()?;
    Ok(())
}

pub(crate) fn initialize(dir: &Path, host: String) -> Result<()> {
    ServerName::try_from(host.as_str()).context("expected a DNS name or IP address")?;
    crate::private_dir(dir)?;
    ensure!(
        fs::read_dir(dir)?.next().is_none(),
        "choose a new, empty relay directory"
    );
    let identity = rcgen::generate_simple_self_signed(vec![host])?;
    save(
        dir,
        "tls.key",
        &Zeroizing::new(identity.signing_key.serialize_der()),
    )?;
    save(dir, "relay.der", identity.cert.der().as_ref())?;
    save(dir, "desktop.key", secret().as_bytes())?;
    println!("Created relay.der, desktop.key and private tls.key in the relay directory.");
    Ok(())
}

fn read_key(path: &Path) -> Result<Zeroizing<Vec<u8>>> {
    let meta = fs::symlink_metadata(path)?;
    ensure!(
        meta.is_file() && meta.mode() & 0o077 == 0 && meta.len() <= 16384 && meta.nlink() == 1,
        "expected a private key file (0600)"
    );
    Ok(Zeroizing::new(fs::read(path)?))
}

fn desktop_key(path: &Path) -> Result<Zeroizing<String>> {
    let bytes = read_key(path)?;
    let text = std::str::from_utf8(&bytes)?.trim();
    ensure!(
        text.len() == 43 && URL_SAFE_NO_PAD.decode(text).is_ok(),
        "invalid desktop key"
    );
    Ok(Zeroizing::new(text.to_owned()))
}

fn acceptor(dir: &Path) -> Result<TlsAcceptor> {
    let cert = fs::read(dir.join("relay.der"))?;
    let pk = read_key(&dir.join("tls.key"))?;
    let settings = rustls::ServerConfig::builder_with_provider(Arc::new(
        rustls::crypto::aws_lc_rs::default_provider(),
    ))
    .with_safe_default_protocol_versions()?
    .with_no_client_auth()
    .with_single_cert(
        vec![cert.into()],
        PrivatePkcs8KeyDer::from(pk.to_vec()).into(),
    )?;
    Ok(TlsAcceptor::from(Arc::new(settings)))
}

pub(crate) async fn serve(dir: PathBuf, bind: SocketAddr, behind_proxy: bool) -> Result<()> {
    crate::private_dir(&dir)?;
    let key = desktop_key(&dir.join("desktop.key"))?;
    let tls = if behind_proxy {
        ensure!(
            bind.ip().is_loopback(),
            "proxy mode requires a loopback listener"
        );
        None
    } else {
        Some(acceptor(&dir)?)
    };
    let listener = TcpListener::bind(bind).await?;
    println!("relay listening on {}", listener.local_addr()?);
    gateway::run(listener, tls, key).await
}
