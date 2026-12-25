//! Shared relay with independent registration, tickets and bounded streams
//! per desktop. The relay has no dependency on the host's databases.
use anyhow::{Context, Result, bail, ensure};
use aws_lc_rs::digest::{SHA256, digest};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use std::{
    fs::{self, OpenOptions},
    io::Write,
    path::Path,
    sync::Arc,
    time::Duration,
};
#[cfg(unix)]
use std::{
    net::SocketAddr,
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::PathBuf,
};
#[cfg(unix)]
use tokio::net::TcpListener;
use tokio::{
    io::{AsyncRead, AsyncWrite},
    time::timeout,
};
use tokio_rustls::{
    TlsAcceptor,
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

#[cfg(unix)]
pub mod gateway;
#[cfg(unix)]
mod keys;
#[cfg(unix)]
pub use keys::FileRoutes;

pub const HANDSHAKE: Duration = Duration::from_secs(10);
pub const WRITE: Duration = Duration::from_secs(10);
pub const HEARTBEAT: Duration = Duration::from_secs(15);
pub const IDLE: Duration = Duration::from_secs(45);
pub const CHUNK: usize = 16 * 1024;
const CONTROL: usize = 2048;

pub trait Transport: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> Transport for T {}
pub type Socket = WebSocketStream<Box<dyn Transport>>;

pub fn config() -> WebSocketConfig {
    WebSocketConfig::default()
        .read_buffer_size(8192)
        .write_buffer_size(0)
        .max_write_buffer_size(CHUNK * 2)
        .max_frame_size(Some(CHUNK))
        .max_message_size(Some(CHUNK))
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "op", rename_all = "camelCase", deny_unknown_fields)]
pub enum Frame {
    Enroll { invite: String, route: String },
    Register { key: String },
    Connect { route: String, access: String },
    Incoming { ticket: String, proof: String },
    Reject { ticket: String, code: String },
    Join { ticket: String, key: String },
    Ready,
    Error { code: String },
}

pub fn parse(msg: Message) -> Result<Frame> {
    let Message::Text(json) = msg else {
        bail!("expected control frame")
    };
    ensure!(json.len() <= CONTROL, "oversize control frame");
    serde_json::from_str(&json).map_err(|_| anyhow::anyhow!("invalid control frame"))
}

pub async fn send(ws: &mut Socket, msg: Message) -> Result<()> {
    timeout(WRITE, ws.send(msg)).await??;
    Ok(())
}

pub async fn control(ws: &mut Socket, frame: Frame) -> Result<()> {
    send(ws, Message::Text(serde_json::to_string(&frame)?.into())).await
}

pub async fn read(ws: &mut Socket) -> Result<Frame> {
    parse(ws.next().await.context("closed")??)
}

pub fn secret() -> String {
    let mut buf = [0u8; 32];
    use aws_lc_rs::rand::{SecureRandom, SystemRandom};
    SystemRandom::new().fill(&mut buf).expect("OS randomness");
    URL_SAFE_NO_PAD.encode(buf)
}

pub fn fingerprint(data: &[u8]) -> String {
    digest(&SHA256, data)
        .as_ref()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

pub fn proof(data: &str) -> String {
    URL_SAFE_NO_PAD.encode(digest(&SHA256, data.as_bytes()))
}

pub fn save(dir: &Path, name: &str, bytes: &[u8]) -> Result<()> {
    let mut opts = OpenOptions::new();
    #[cfg(unix)]
    opts.mode(0o600);
    let mut file = opts.create_new(true).write(true).open(dir.join(name))?;
    file.write_all(bytes)?;
    file.sync_all()?;
    Ok(())
}

pub fn generate_identity(dir: &Path, host: String) -> Result<()> {
    ServerName::try_from(host.as_str()).context("expected a DNS name or IP address")?;
    private_dir(dir)?;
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
    Ok(())
}

pub fn initialize(dir: &Path, host: String) -> Result<()> {
    generate_identity(dir, host)?;
    save(dir, "desktop.key", secret().as_bytes())?;
    println!("Created relay.der, desktop.key and private tls.key in the relay directory.");
    Ok(())
}

pub fn read_key(path: &Path) -> Result<Zeroizing<Vec<u8>>> {
    #[cfg(windows)]
    crate::windows::check_file(path)?;
    #[cfg(unix)]
    let meta = fs::symlink_metadata(path)?;
    #[cfg(unix)]
    ensure!(
        meta.is_file() && meta.mode() & 0o077 == 0 && meta.len() <= 16384 && meta.nlink() == 1,
        "expected a private key file (0600)"
    );
    ensure!(fs::metadata(path)?.len() <= 16384, "credential too large");
    Ok(Zeroizing::new(fs::read(path)?))
}

pub fn desktop_key(path: &Path) -> Result<Zeroizing<String>> {
    let bytes = read_key(path)?;
    let text = std::str::from_utf8(&bytes)?.trim();
    ensure!(
        text.len() == 43 && URL_SAFE_NO_PAD.decode(text).is_ok(),
        "invalid desktop key"
    );
    Ok(Zeroizing::new(text.to_owned()))
}

pub fn acceptor(dir: &Path) -> Result<TlsAcceptor> {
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

#[cfg(unix)]
pub async fn serve(dir: PathBuf, bind: SocketAddr, behind_proxy: bool) -> Result<()> {
    private_dir(&dir)?;
    ensure!(
        dir.join("desktop.key").exists() || dir.join("desktops").is_dir(),
        "run relay-init first"
    );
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
    gateway::run(listener, tls, Arc::new(FileRoutes(dir))).await
}

#[cfg(windows)]
pub use crate::windows::private_dir;

#[cfg(unix)]
pub fn private_dir(path: &Path) -> Result<()> {
    use std::{
        fs,
        os::unix::fs::{DirBuilderExt, MetadataExt},
    };
    fs::DirBuilder::new()
        .mode(0o700)
        .recursive(true)
        .create(path)?;
    let meta = fs::symlink_metadata(path)?;
    // SAFETY: geteuid takes no arguments and has no preconditions.
    ensure!(
        meta.is_dir() && meta.uid() == unsafe { libc::geteuid() } && meta.mode() & 0o077 == 0,
        "use a private directory owned by this account (mode 0700)"
    );
    Ok(())
}

pub fn endpoint(url: &str) -> Result<Uri> {
    let uri = url.parse::<Uri>().context("invalid relay URL")?;
    let authority = uri.authority().context("relay authority missing")?;
    ensure!(
        url.starts_with("wss://")
            && url.len() <= 512
            && !url.contains(['#', '?', '\\'])
            && !authority.as_str().contains('@')
            && uri.scheme_str() == Some("wss")
            && uri.query().is_none(),
        "expected wss://HOST[:PORT]/path without credentials or query"
    );
    let host = authority.host().trim_matches(['[', ']']).to_owned();
    ServerName::try_from(host).context("invalid relay host")?;
    ensure!(
        authority.host() == authority.as_str() || authority.port_u16().is_some_and(|p| p > 0),
        "invalid relay port"
    );
    Ok(uri)
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Invitation {
    pub url: String,
    pub cert: Option<String>,
    pub invite: String,
}

impl Invitation {
    pub fn encode(&self) -> Result<String> {
        Ok(format!(
            "wtrelay1.{}",
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(self)?)
        ))
    }

    pub fn decode(input: &str) -> Result<Self> {
        let text = input.trim();
        ensure!(text.len() <= 8192, "invalid invitation");
        let bytes = Zeroizing::new(
            URL_SAFE_NO_PAD.decode(
                text.strip_prefix("wtrelay1.")
                    .context("invalid invitation")?,
            )?,
        );
        let result: Self =
            serde_json::from_slice(&bytes).map_err(|_| anyhow::anyhow!("invalid invitation"))?;
        endpoint(&result.url)?;
        ensure!(valid_token(&result.invite), "invalid invitation");
        Ok(result)
    }
}

pub fn valid_token(value: &str) -> bool {
    value.len() == 43 && URL_SAFE_NO_PAD.decode(value).is_ok()
}
