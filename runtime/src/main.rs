//! Linux desktop entry point. The control socket lives inside the locked data directory.
use std::{
    env, fs,
    os::unix::fs::{DirBuilderExt, FileTypeExt, MetadataExt, OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::{Context, Result, ensure};
use clap::{Parser, Subcommand};
use tokio::{
    net::{TcpListener, UnixListener},
    signal::unix::{SignalKind, signal},
};
use wtbot_runtime::{store, worker};

mod client;
mod db;
mod host;
mod relay;

use client::{Command, SOCKET, Shared};
use host::Host;

#[derive(Parser)]
#[command(version, about = "WT-Bot desktop runtime")]
struct Cli {
    /// Private directory shared by the daemon and its local clients.
    #[arg(long, global = true)]
    data_dir: Option<PathBuf>,
    #[command(subcommand)]
    action: Action,
}

#[derive(Subcommand)]
enum Action {
    /// Provision a private relay identity and desktop credential. Never overwrites files.
    RelayInit {
        #[arg(long)]
        dir: PathBuf,
        /// Public DNS name or IP, used as the relay certificate SAN.
        #[arg(long)]
        host: String,
    },
    /// Issue a unique registration key for a new desktop without printing the secret.
    RelayAdd {
        #[arg(long)]
        dir: PathBuf,
        name: String,
    },
    /// List provisioned desktop names, never their keys or routes.
    RelayList {
        #[arg(long)]
        dir: PathBuf,
    },
    /// Delete one registration key and disconnect its relay channels on reload.
    RelayRevoke {
        #[arg(long)]
        dir: PathBuf,
        name: String,
    },
    /// Run the shared WebSocket relay without opening any chat storage.
    Relay {
        #[arg(long)]
        dir: PathBuf,
        #[arg(long)]
        bind: std::net::SocketAddr,
        /// Loopback only. A local reverse proxy must terminate outer WSS.
        #[arg(long)]
        behind_proxy: bool,
    },
    /// Start the local daemon. The Node process starts on demand.
    Serve {
        /// Opt in to TLS for paired phones. Example: --listen 192.168.1.20:8765.
        #[arg(long)]
        listen: Option<std::net::SocketAddr>,
        /// Outbound relay endpoint (wss://host:port/path). Works without --listen.
        #[arg(long, requires = "relay_key_file")]
        relay: Option<String>,
        /// Private desktop key from relay-init or relay-add.
        #[arg(long, requires = "relay")]
        relay_key_file: Option<PathBuf>,
        /// Pin the self-hosted relay.der. Omit for a publicly trusted WSS endpoint.
        #[arg(long, requires = "relay")]
        relay_cert: Option<PathBuf>,
        #[arg(long, default_value = "node")]
        node: PathBuf,
        #[arg(long, default_value=concat!(env!("CARGO_MANIFEST_DIR"), "/worker/dist/index.js"))]
        worker: PathBuf,
        /// Close idle Pi sessions after this many seconds.
        #[arg(long,default_value_t=300,value_parser=clap::value_parser!(u64).range(1..=86400))]
        idle_seconds: u64,
    },
    /// Send one message and print its final reply.
    Ask { bot: String, text: String },
    #[command(flatten)]
    Control(Command),
}

fn private_dir(path: &Path) -> Result<()> {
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

async fn serve(
    dir: &Path,
    node: PathBuf,
    worker: PathBuf,
    idle: Duration,
    listen: Option<std::net::SocketAddr>,
    relay: Option<std::sync::Arc<relay::Desktop>>,
) -> Result<()> {
    private_dir(dir)?;
    let dir = dir.canonicalize()?;
    let lock = fs::OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .custom_flags(libc::O_NOFOLLOW)
        .mode(0o600)
        .open(dir.join("host.lock"))?;
    lock.try_lock()
        .context("another host or worker owns the data directory")?;
    let script = worker
        .canonicalize()
        .context("build runtime/worker with npm run build or specify --worker")?;
    ensure!(script.is_file(), "worker entry point must be a file");
    let db = db::Db::open(dir.join("host.sqlite")).await?;
    let tcp = if let Some(addr) = listen {
        Some(
            TcpListener::bind(addr)
                .await
                .context("bind mobile listener")?,
        )
    } else {
        None
    };
    let addr = tcp.as_ref().map(TcpListener::local_addr).transpose()?;
    let mobile = if addr.is_some() || relay.is_some() {
        Some(wtbot_runtime::mobile::Mobile::open_for_routes(
            &dir,
            addr.map(|a| a.port()),
        )?)
    } else {
        None
    };
    let shared = Shared::new(db.clone(), mobile, addr, relay);
    let path = dir.join(SOCKET);
    if let Ok(meta) = fs::symlink_metadata(&path) {
        ensure!(
            meta.file_type().is_socket(),
            "refusing to replace a non-socket"
        );
        fs::remove_file(&path)?;
    }
    let mut term = signal(SignalKind::terminate())?;
    let mut interrupt = signal(SignalKind::interrupt())?;
    let socket = UnixListener::bind(&path)?;
    fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
    let mut host = Host::new(shared.clone(), node, script, dir, &lock, idle);
    let result = tokio::select! {
        r=shared.clone().listen_mobile(tcp)=>r,
        r=shared.listen(socket)=>r,
        r=host.run()=>r,
        _=term.recv()=>Ok(()),
        _=interrupt.recv()=>Ok(()),
    };
    let _ = fs::remove_file(path);
    let stopped = host.stop().await;
    db.shutdown().await?;
    stopped?;
    result
}

async fn ask(dir: &Path, bot: String, text: String) -> Result<()> {
    let send = Command::Send {
        bot,
        text,
        device: "desktop".into(),
        request_id: uuid::Uuid::new_v4().to_string(),
        seq: None,
    };
    let mut work = None;
    client::request(dir, &send, |w| {
        work = Some(w["workId"].as_str().context("missing work ID")?.to_owned());
        Ok(())
    })
    .await?;
    let id = work.context("no receipt")?;
    client::request(dir, &Command::Watch { id: id.clone() }, |event| {
        let w = &event["work"];
        if event["event"] == "state" && w["finishedAtMs"].is_number() {
            ensure!(
                w["state"] == "done",
                "{} ({})",
                w["state"].as_str().unwrap_or("failed"),
                w["reason"].as_str().unwrap_or("unknown")
            );
            println!(
                "{}",
                w["reply"]["text"].as_str().context("missing reply text")?
            );
        }
        Ok(())
    })
    .await
    .with_context(|| format!("work {id}"))
}

// Keep pre-XDG desktop installations on their existing database. Never
// copy or merge accounts automatically. Qt resolves the same socket path.
fn default_dir(home: Option<PathBuf>, xdg: Option<PathBuf>) -> Option<PathBuf> {
    let legacy = home.map(|h| h.join(".local/share/wtbot"));
    let Some(base) = xdg.filter(|d| d.is_absolute()) else {
        return legacy;
    };
    let configured = base.join("wtbot");
    if !configured.join("host.sqlite").exists()
        && legacy
            .as_ref()
            .is_some_and(|dir| dir.join("host.sqlite").exists())
    {
        return legacy;
    }
    Some(configured)
}

#[cfg(test)]
#[test]
fn xdg_selection_keeps_existing_desktop_data() -> Result<()> {
    let root = tempfile::tempdir()?;
    let home = root.path();
    let old = home.join(".local/share/wtbot");
    let new = home.join("xdg/wtbot");
    let resolve = || default_dir(Some(home.to_owned()), Some(home.join("xdg"))).unwrap();
    assert_eq!(resolve(), new);
    fs::create_dir_all(&old)?;
    fs::write(old.join("host.sqlite"), [])?;
    assert_eq!(resolve(), old);
    fs::create_dir_all(&new)?;
    fs::write(new.join("host.sqlite"), [])?;
    assert_eq!(resolve(), new);
    Ok(())
}

#[tokio::main(flavor = "current_thread")]
async fn main() -> Result<()> {
    let cli = Cli::parse();
    let dir = cli
        .data_dir
        .or_else(|| {
            default_dir(
                env::var_os("HOME").map(PathBuf::from),
                env::var_os("XDG_DATA_HOME").map(PathBuf::from),
            )
        })
        .unwrap_or_default();
    ensure!(
        !dir.as_os_str().is_empty()
            || matches!(
                &cli.action,
                Action::Relay { .. }
                    | Action::RelayInit { .. }
                    | Action::RelayAdd { .. }
                    | Action::RelayList { .. }
                    | Action::RelayRevoke { .. }
            ),
        "provide --data-dir"
    );
    match cli.action {
        Action::RelayAdd { dir, name } => relay::keys::add(&dir, &name),
        Action::RelayList { dir } => relay::keys::list(&dir),
        Action::RelayRevoke { dir, name } => relay::keys::revoke(&dir, &name),
        Action::RelayInit { dir, host } => relay::initialize(&dir, host),
        Action::Relay {
            dir,
            bind,
            behind_proxy,
        } => relay::serve(dir, bind, behind_proxy).await,
        Action::Serve {
            node,
            worker,
            idle_seconds,
            relay,
            relay_key_file,
            relay_cert,
            listen,
        } => {
            serve(
                &dir,
                node,
                worker,
                Duration::from_secs(idle_seconds),
                listen,
                match (relay, relay_key_file) {
                    (Some(url), Some(key)) => Some(relay::Desktop::new(&url, &key, relay_cert)?),
                    (None, None) => None,
                    _ => anyhow::bail!("--relay requires --relay-key-file"),
                },
            )
            .await
        }
        Action::Control(cmd) => {
            client::request(&dir, &cmd, |v| {
                if let Command::Pair { qr, .. } = &cmd {
                    let code = v.as_str().context("invalid invitation")?;
                    if *qr {
                        let image = qrcode::QrCode::new(code)?
                            .render::<qrcode::render::unicode::Dense1x2>()
                            .build();
                        for line in image.lines() {
                            println!("\x1b[30;107m{line}\x1b[0m");
                        }
                    } else {
                        println!("{code}");
                    }
                } else {
                    println!("{v}");
                }
                Ok(())
            })
            .await
        }
        Action::Ask { bot, text } => ask(&dir, bot, text).await,
    }
}
