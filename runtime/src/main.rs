//! Desktop service. Linux uses a private socket, Windows uses inherited pipes.
use std::{
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::{Context, Result, ensure};
use clap::{Parser, Subcommand};
#[cfg(unix)]
use std::{
    env, fs,
    os::unix::fs::{FileTypeExt, OpenOptionsExt, PermissionsExt},
};
use tokio::net::TcpListener;
#[cfg(unix)]
use tokio::{
    net::UnixListener,
    signal::unix::{SignalKind, signal},
};
#[cfg(unix)]
use wtbot_runtime::relay;
use wtbot_runtime::{relay::private_dir, store, worker};

mod client;
mod db;
#[path = "relay/desktop.rs"]
mod desktop;
mod host;

use client::Shared;
#[cfg(unix)]
use client::{Command, SOCKET};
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
    /// Private pipe for the desktop model editor and worker.
    #[command(hide = true)]
    ModelStore {
        #[arg(long)]
        write: bool,
        #[arg(long)]
        bots: bool,
    },
    #[cfg(unix)]
    /// Provision a private relay identity and desktop credential. Never overwrites files.
    RelayInit {
        #[arg(long)]
        dir: PathBuf,
        /// Public DNS name or IP, used as the relay certificate SAN.
        #[arg(long)]
        host: String,
    },
    /// Read a one-time relay invitation from stdin and save this desktop's private profile.
    RelayEnroll {
        /// Explicitly switch from a previously enrolled relay.
        #[arg(long)]
        replace: bool,
    },
    #[cfg(unix)]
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
        /// Private key for an explicitly configured self-hosted relay.
        #[arg(long, requires = "relay")]
        relay_key_file: Option<PathBuf>,
        /// Pin the self-hosted relay.der. Omit for a publicly trusted WSS endpoint.
        #[arg(long, requires = "relay")]
        relay_cert: Option<PathBuf>,
        #[arg(long, default_value = "node")]
        node: PathBuf,
        #[cfg_attr(unix, arg(long, default_value=concat!(env!("CARGO_MANIFEST_DIR"), "/worker/dist/index.js")))]
        #[cfg_attr(windows, arg(long, default_value = "worker/dist/index.js"))]
        worker: PathBuf,
        /// Close idle Pi sessions after this many seconds.
        #[arg(long,default_value_t=300,value_parser=clap::value_parser!(u64).range(1..=86400))]
        idle_seconds: u64,
    },
    #[cfg(unix)]
    /// Send one message and print its final reply.
    Ask { bot: String, text: String },
    #[cfg(unix)]
    #[command(flatten)]
    Control(Command),
}

async fn serve(
    dir: &Path,
    node: PathBuf,
    worker: PathBuf,
    idle: Duration,
    listen: Option<std::net::SocketAddr>,
    relay: Option<std::sync::Arc<desktop::Desktop>>,
) -> Result<()> {
    private_dir(dir)?;
    wtbot_runtime::library::initialize(dir);
    let dir = dir.canonicalize()?;
    #[cfg(unix)]
    let lock = fs::OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .custom_flags(libc::O_NOFOLLOW)
        .mode(0o600)
        .open(dir.join("host.lock"))?;
    #[cfg(windows)]
    let lock = wtbot_runtime::windows::exclusive(&dir.join("host.lock"))?;
    lock.try_lock()
        .context("another host or worker owns the data directory")?;
    // Node's entry point resolver rejects Windows verbatim paths (\\?\C:\...).
    #[cfg(windows)]
    let script = std::path::absolute(&worker)?;
    #[cfg(unix)]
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
    let mut host = Host::new(shared.clone(), node, script, dir.clone(), &lock, idle);
    #[cfg(unix)]
    let result = {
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
        let result = tokio::select! {
            r=shared.clone().listen_mobile(tcp)=>r,
            r=shared.listen(socket)=>r,
            r=host.run()=>r,
            _=term.recv()=>Ok(()),
            _=interrupt.recv()=>Ok(()),
        };
        let _ = fs::remove_file(path);
        result
    };
    #[cfg(windows)]
    let result = tokio::select! {
        r=shared.clone().listen_mobile(tcp)=>r,
        r=shared.listen_parent()=>r,
        r=host.run()=>r,
    };
    let stopped = host.stop().await;
    db.shutdown().await?;
    stopped?;
    result
}

#[cfg(unix)]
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
#[cfg(unix)]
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

#[cfg(all(unix, test))]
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
    #[cfg(windows)]
    let dir = match cli.data_dir {
        Some(dir) => dir,
        None => wtbot_runtime::windows::data_dir()?,
    };
    #[cfg(unix)]
    let dir = {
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
                || matches!(&cli.action, Action::Relay { .. } | Action::RelayInit { .. }),
            "provide --data-dir"
        );
        dir
    };
    match cli.action {
        Action::ModelStore { write, bots } => wtbot_runtime::library::pipe(&dir, write, bots),
        Action::RelayEnroll { replace } => desktop::enroll(&dir, replace).await,
        #[cfg(unix)]
        Action::RelayInit { dir, host } => relay::initialize(&dir, host),
        #[cfg(unix)]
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
                    (Some(url), Some(key)) => Some(desktop::Desktop::new(&url, &key, relay_cert)?),
                    (None, None) => desktop::profile(&dir)?,
                    _ => anyhow::bail!("--relay requires --relay-key-file"),
                },
            )
            .await
        }
        #[cfg(unix)]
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
        #[cfg(unix)]
        Action::Ask { bot, text } => ask(&dir, bot, text).await,
    }
}
