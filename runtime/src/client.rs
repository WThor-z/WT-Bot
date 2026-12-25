//! Local control socket. Only whitelisted operations are shared with paired devices.
#[cfg(unix)]
use std::path::Path;
#[cfg(unix)]
use tokio::net::{UnixListener, UnixStream};
mod bots;
mod network;
use anyhow::{Context, Result, bail, ensure};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    sync::{Notify, Semaphore, watch},
    task::JoinSet,
    time::timeout,
};

use crate::{
    db::Db,
    store::{BotProfile, Work},
};
use wtbot_runtime::mobile::Mobile;

const MAX_COMMAND: usize = 512 * 1024;
const MAX_REPLY: usize = 8 * 1024 * 1024;
#[cfg(unix)]
const MAX_CLIENTS: usize = 24;
const MAX_WATCHES: usize = 12;
const MAX_READ_BYTES: usize = 2 * 1024 * 1024;
const MAX_WRITE_BYTES: usize = 8 * 1024 * 1024;
const SMALL_RESPONSE: usize = 4096;

struct Limits {
    read: Semaphore,
    write: Semaphore,
    history: Semaphore,
    watch: Semaphore,
}

#[derive(Serialize)]
struct Envelope<T> {
    data: T,
}

fn encoded(data: impl Serialize) -> Result<Vec<u8>> {
    Ok(serde_json::to_vec(&Envelope { data })?)
}
const IO_TIMEOUT: Duration = Duration::from_secs(10);
#[cfg(unix)]
pub const SOCKET: &str = "runtime.sock";

#[derive(Debug, Serialize, Deserialize, clap::Subcommand)]
#[serde(
    tag = "command",
    rename_all = "camelCase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
pub enum Command {
    /// Inspect the live foreground process and its session count.
    Status,
    /// List up to 128 configured bots after the given ID.
    List {
        #[arg(long)]
        after: Option<String>,
    },
    /// List the models and thinking levels enabled by the daemon.
    Models,
    /// List up to 128 public bot profiles and the available model choices.
    BotCatalog {
        #[arg(long)]
        after: Option<String>,
    },
    /// Read a bot's current settings and version.
    GetBot { bot: String },
    /// Print a single-use pairing invitation. HOST must be reachable from the phone.
    Pair {
        #[arg(long, required_unless_present = "relay")]
        host: Option<String>,
        /// Include the configured relay. Supply --host to prefer direct access when reachable.
        #[arg(long)]
        #[serde(default)]
        relay: bool,
        /// Permit this device to read instructions and edit bot settings.
        #[arg(long)]
        #[serde(default)]
        manage_bots: bool,
        /// Render the invitation as a QR code in the local terminal.
        #[arg(long)]
        #[serde(default)]
        qr: bool,
    },
    /// List devices paired with this desktop.
    Devices,
    /// Revoke a paired device and disconnect its live subscriptions.
    Revoke { device_id: String },
    /// Create a bot and its private chat.
    Create {
        bot: String,
        #[arg(long, default_value = "deepseek-flash")]
        model: String,
        #[arg(long, default_value = "")]
        instructions: String,
        #[arg(long, default_value = "deepseek")]
        provider: String,
        #[arg(long)]
        display_name: Option<String>,
        #[arg(long)]
        avatar: Option<String>,
        #[arg(long)]
        thinking: Option<String>,
    },
    /// Change selected fields using the version returned by get-bot.
    Edit {
        bot: String,
        #[arg(long)]
        version: i64,
        #[arg(long)]
        display_name: Option<String>,
        #[arg(long)]
        avatar: Option<String>,
        #[arg(long)]
        provider: Option<String>,
        #[arg(long)]
        model: Option<String>,
        #[arg(long)]
        instructions: Option<String>,
        #[arg(long)]
        thinking: Option<String>,
    },
    /// Queue a text message. Reuse the same request ID when retrying.
    Send {
        bot: String,
        text: String,
        #[arg(long, default_value = "desktop")]
        device: String,
        #[arg(long, default_value_t=uuid::Uuid::new_v4().to_string())]
        request_id: String,
        #[arg(long)]
        seq: Option<i64>,
    },
    /// Read one work by ID.
    Get { id: String },
    /// Withdraw a queued message or stop one specific running work.
    Stop { id: String },
    /// Retry a blocked session after restoring its original data.
    Retry { bot: String },
    /// Read a page, newest first. Use the smallest position as the next cursor.
    History {
        bot: String,
        #[arg(long)]
        before: Option<i64>,
        #[arg(long, default_value_t = 20)]
        limit: usize,
    },
    /// Follow a work until it settles, emitting JSON lines.
    Watch { id: String },
}

#[derive(Debug, Default, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Status {
    pub worker_pid: Option<u32>,
    pub open_sessions: usize,
    pub active_work: usize,
}

#[derive(Clone)]
pub(crate) struct Shared {
    pub db: Db,
    mobile: Option<Mobile>,
    listen_addr: Option<std::net::SocketAddr>,
    relay: Option<Arc<crate::desktop::Desktop>>,
    revisions: watch::Sender<()>,
    // Only the foreground scheduler can be waiting to write a submit.
    dispatch: watch::Sender<Option<String>>,
    pub changed: Arc<Notify>,
    pub status: Arc<Mutex<Status>>,
    limits: Arc<Limits>,
    watches: Arc<Mutex<HashMap<String, watch::Sender<Update>>>>,
}

#[derive(Clone, Default)]
enum Update {
    #[default]
    Refresh,
    Progress(Arc<Value>),
}

struct Subscription {
    work_id: String,
    rx: watch::Receiver<Update>,
    shared: Shared,
}
impl Drop for Subscription {
    fn drop(&mut self) {
        let mut watches = self.shared.watches.lock().unwrap();
        if watches
            .get(&self.work_id)
            .is_some_and(|tx| tx.receiver_count() == 1)
        {
            watches.remove(&self.work_id);
            self.shared.changed.notify_one();
        }
    }
}

impl Shared {
    pub fn new(
        db: Db,
        mobile: Option<Mobile>,
        listen_addr: Option<std::net::SocketAddr>,
        relay: Option<Arc<crate::desktop::Desktop>>,
    ) -> Self {
        Self {
            db,
            mobile,
            listen_addr,
            relay,
            revisions: watch::channel(()).0,
            dispatch: watch::channel(None).0,
            changed: Arc::default(),
            status: Arc::default(),
            limits: Arc::new(Limits {
                read: Semaphore::new(MAX_READ_BYTES),
                write: Semaphore::new(MAX_WRITE_BYTES),
                history: Semaphore::new(1),
                watch: Semaphore::new(MAX_WATCHES),
            }),
            watches: Arc::default(),
        }
    }
    fn subscribe(&self, id: &str) -> Subscription {
        let mut watches = self.watches.lock().unwrap();
        let tx = watches
            .entry(id.to_string())
            .or_insert_with(|| watch::Sender::new(Update::Refresh));
        let rx = tx.subscribe();
        self.changed.notify_one();
        Subscription {
            work_id: id.to_string(),
            rx,
            shared: self.clone(),
        }
    }
    pub fn watching(&self, id: &str) -> bool {
        self.watches.lock().unwrap().contains_key(id)
    }
    pub fn begin_submit(&self, id: &str) -> watch::Receiver<Option<String>> {
        self.dispatch.send_replace(Some(id.to_owned()));
        self.dispatch.subscribe()
    }

    // Invalidate before attempting a stop. If the transaction fails, the
    // scheduler re-inspects the durable state instead of inferring a stop.
    fn interrupt_submit(&self, id: &str) {
        self.dispatch.send_if_modified(|current| {
            if current.as_deref() != Some(id) {
                return false;
            }
            *current = None;
            true
        });
    }

    // The DB thread outlives a cancelled relay request. Keep the notification
    // with the committed mutation, even when the response receiver is gone.
    async fn change_work(
        &self,
        change: impl FnOnce(&mut crate::store::Store, &Self) -> Result<Work> + Send + 'static,
    ) -> Result<Work> {
        let shared = self.clone();
        self.db
            .run(move |db| {
                let work = change(db, &shared)?;
                shared.changed_work(&work.work_id);
                Ok(work)
            })
            .await
    }

    pub fn changed_work(&self, id: &str) {
        self.revisions.send_replace(());
        if let Some(tx) = self.watches.lock().unwrap().get(id) {
            tx.send_replace(Update::Refresh);
        }
        self.changed.notify_one();
    }
    pub fn refresh_watches(&self) {
        for tx in self.watches.lock().unwrap().values() {
            tx.send_replace(Update::Refresh);
        }
    }
    pub fn refresh_all(&self) {
        self.refresh_watches();
        self.changed.notify_one();
    }
    pub fn progress(&self, id: &str, epoch: i64, seq: i64, text: &str) {
        if let Some(tx) = self.watches.lock().unwrap().get(id) {
            tx.send_replace(Update::Progress(Arc::new(json!({
                "event":"progress","workId":id,"epoch":epoch,"seq":seq,"text":text
            }))));
        }
    }
    pub async fn work(&self, id: &str) -> Result<Work> {
        let id = id.to_owned();
        self.db.run(move |db| db.work(&id)).await
    }

    async fn snapshot(&self, id: &str) -> Result<Value> {
        let id = id.to_owned();
        self.db
            .run(move |db| {
                let w = db.work(&id)?;
                let mut view = json!(w);
                if w.finished_at_ms.is_none() {
                    let session = db.session(&w.session_id)?;
                    view["blockedReason"] = json!(session.blocked_reason);
                    view["retryAtMs"] = json!(session.retry_at_ms);
                }
                Ok(view)
            })
            .await
    }
    pub(crate) fn mobile(&self) -> Result<&Mobile> {
        self.mobile
            .as_ref()
            .context("mobile access disabled (start serve with --listen IP:PORT or --relay)")
    }
    async fn request(&self, cmd: Command) -> Result<Value> {
        match cmd {
            Command::Status => {
                let mut info = json!(&*self.status.lock().unwrap());
                if let Some(addr) = self.listen_addr {
                    info["listen"] = json!(addr)
                }
                if let Some(relay) = &self.relay {
                    info["relay"] = relay.status();
                }
                Ok(info)
            }
            Command::Pair {
                host,
                relay,
                manage_bots,
                ..
            } => {
                let route = if relay {
                    Some(self.relay.as_ref().context("relay disabled")?.route())
                } else {
                    None
                };
                Ok(json!(self.mobile()?.invite_routes(
                    host.as_deref(),
                    route,
                    manage_bots
                )?))
            }
            Command::Devices => Ok(self.mobile()?.devices()),
            Command::Revoke { device_id } => {
                let mobile = self.mobile()?.clone();
                tokio::task::spawn_blocking(move || mobile.revoke(&device_id)).await??;
                Ok(json!({"ok":true}))
            }
            Command::List { after } => Ok(json!(
                self.db
                    .run(move |db| db.list_bots(after.as_deref()))
                    .await?
            )),
            Command::Models => Ok(json!(bots::models(false))),
            Command::BotCatalog { after } => self.bot_catalog(after, true).await,
            Command::GetBot { bot } => self.get_bot(bot).await,
            Command::Create {
                bot,
                model,
                instructions,
                provider,
                display_name,
                avatar,
                thinking,
            } => {
                let profile = BotProfile {
                    bot_id: bot.clone(),
                    version: 0,
                    display_name: display_name.unwrap_or_else(|| bot.clone()),
                    avatar: avatar.unwrap_or_default(),
                    avatar_id: None,
                    thinking: thinking.unwrap_or_else(|| "default".into()),
                    model_id: model,
                    provider,
                    instructions,
                };
                // Existing scripts can provision official DeepSeek bots before
                // the host receives its key. Never advertise such a model.
                let key = bots::credential(&profile, true)?;
                self.db
                    .run(move |db| {
                        db.create_local_bot(profile, key)?;
                        Ok(json!({"botId":bot}))
                    })
                    .await
            }
            Command::Edit {
                bot,
                version,
                display_name,
                avatar,
                provider,
                model,
                instructions,
                thinking,
            } => {
                self.db
                    .run(move |db| {
                        let mut profile = db.bot_version(&bot, version)?;
                        profile.display_name = display_name.unwrap_or(profile.display_name);
                        if let Some(value) = avatar {
                            profile.avatar = value;
                            profile.avatar_id = Some(String::new());
                        }
                        profile.provider = provider.unwrap_or(profile.provider);
                        profile.model_id = model.unwrap_or(profile.model_id);
                        profile.instructions = instructions.unwrap_or(profile.instructions);
                        profile.thinking = thinking.unwrap_or(profile.thinking);
                        let key = bots::credential(&profile, false)?;
                        Ok(json!(db.save_bot(profile, key)?))
                    })
                    .await
            }
            Command::Send {
                bot,
                device,
                request_id,
                seq,
                text,
            } => {
                ensure!(!text.trim().is_empty(), "message is empty");
                let work = self
                    .change_work(move |db, _| {
                        let seq = match seq {
                            Some(seq) => seq,
                            None => match db.by_request(&device, &request_id)? {
                                Some(old) => old.sender_seq,
                                None => db.next_seq(&bot, &device)?,
                            },
                        };
                        db.send(&bot, &device, &request_id, seq, &json!({"text":text}))
                    })
                    .await?;
                Ok(json!(work))
            }
            Command::Get { id } => self.snapshot(&id).await,
            Command::Retry { bot } => {
                let shared = self.clone();
                self.db
                    .run(move |db| {
                        db.retry_blocked(&bot)?;
                        shared.refresh_all();
                        Ok(())
                    })
                    .await?;
                Ok(json!({"ok":true}))
            }
            Command::Stop { id } => {
                let w = self
                    .change_work(move |db, shared| {
                        shared.interrupt_submit(&id);
                        db.request_stop(&id)
                    })
                    .await?;
                Ok(json!(w))
            }
            Command::History { .. } | Command::Watch { .. } => unreachable!(),
        }
    }

    async fn watch(
        &self,
        id: &str,
        conn: &mut (impl AsyncRead + AsyncWrite + Unpin),
        remote: bool,
    ) -> Result<()> {
        // Register before the initial read: settlement may race the first snapshot.
        let mut sub = self.subscribe(id);
        let mut last_revision = None;
        let mut byte = [0; 1];
        loop {
            let mut w = self.snapshot(id).await?;
            if remote {
                network::public_fields(&mut w);
            }
            if let Some(reason) = w["blockedReason"].as_str() {
                bail!("session blocked ({reason})")
            }
            let version = (w["revision"].as_i64(), w["retryAtMs"].as_i64());
            let finished = w["finishedAtMs"].is_number();
            if last_revision != Some(version) {
                #[derive(Serialize)]
                struct State {
                    event: &'static str,
                    work: Value,
                }
                self.send(
                    conn,
                    encoded(State {
                        event: "state",
                        work: w,
                    })?,
                )
                .await?;
                last_revision = Some(version);
            }
            if finished {
                return Ok(());
            }
            loop {
                tokio::select! {
                    _ = conn.read(&mut byte) => return Ok(()),
                    _ = tokio::time::sleep(Duration::from_secs(10)), if remote=>{
                        self.send(conn,encoded(json!({"event":"ping"}))?).await?;
                    },
                    change = sub.rx.changed() => {
                        change?;
                        let next=sub.rx.borrow_and_update().clone();
                        match next {
                            Update::Refresh=>break,
                            Update::Progress(v)=>self.send(conn,encoded(v.as_ref())?).await?,
                        }
                    }
                }
            }
        }
    }

    async fn send(&self, conn: &mut (impl AsyncWrite + Unpin), bytes: Vec<u8>) -> Result<()> {
        // Small control replies still fit when a history reader stops consuming.
        let _budget = if bytes.len() > SMALL_RESPONSE {
            Some(
                self.limits
                    .write
                    .try_acquire_many(bytes.len().try_into()?)
                    .context("local response budget busy")?,
            )
        } else {
            None
        };
        write_bytes(conn, &bytes, MAX_REPLY).await
    }

    // Windows has exactly one local controller. EOF means its window process
    // exited. There is no listening TCP port or globally addressable pipe.
    #[cfg(windows)]
    pub async fn listen_parent(self) -> Result<()> {
        let mut pipe = tokio::io::join(tokio::io::stdin(), tokio::io::stdout());
        loop {
            let size = match pipe.read_u32().await {
                Ok(n) => n as usize,
                Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(()),
                Err(e) => return Err(e.into()),
            };
            ensure!(
                (1..=MAX_COMMAND).contains(&size),
                "invalid local frame length"
            );
            if let Err(e) = self.handle(&mut pipe, size).await {
                let data = json!({"error": e.to_string()}).to_string();
                write_bytes(&mut pipe, data.as_bytes(), SMALL_RESPONSE).await?;
            }
        }
    }

    async fn handle(
        &self,
        conn: &mut (impl AsyncRead + AsyncWrite + Unpin),
        size: usize,
    ) -> Result<()> {
        ensure!(
            (1..=MAX_COMMAND).contains(&size),
            "invalid local frame length"
        );
        let _budget = self
            .limits
            .read
            .try_acquire_many(size as u32)
            .context("local input budget busy")?;
        let cmd: Command = {
            let mut buf = vec![0; size];
            timeout(IO_TIMEOUT, conn.read_exact(&mut buf)).await??;
            serde_json::from_slice(&buf).context("invalid command")?
        };
        match cmd {
            Command::Watch { id } => {
                ensure!(id.len() <= 64, "invalid work ID");
                drop(_budget);
                let _watch = self
                    .limits
                    .watch
                    .try_acquire()
                    .context("too many local watches")?;
                self.watch(&id, conn, false).await
            }
            Command::History { bot, before, limit } => {
                // Reserve before reading the page. Keep a single encoded buffer during I/O.
                let _page = self.limits.history.try_acquire().context("history busy")?;
                let page = self
                    .db
                    .run(move |db| db.history(&bot, before, limit))
                    .await?;
                self.send(conn, encoded(page)?).await
            }
            other => self.send(conn, encoded(self.request(other).await?)?).await,
        }
    }

    #[cfg(unix)]
    pub async fn listen(self, socket: UnixListener) -> Result<()> {
        let mut tasks = JoinSet::new();
        loop {
            tokio::select! {
                Some(_) = tasks.join_next(),if !tasks.is_empty()=>{},
                stream=socket.accept()=>{
                    let (mut conn,_)=stream?;
                    if tasks.len()>=MAX_CLIENTS {continue}
                    let host=self.clone();
                    tasks.spawn(async move{
                        let Ok(Ok(size))=timeout(IO_TIMEOUT, conn.read_u32()).await else{return};
                        if let Err(err)=host.handle(&mut conn,size as usize).await{
                            let mut error=err.to_string();
                            if error.len()>1024{error="invalid command".into()}
                            let bytes=json!({"error":error}).to_string();
                            let _=write_bytes(&mut conn,bytes.as_bytes(),SMALL_RESPONSE).await;
                        }
                    });
                }
            }
        }
    }
}

#[cfg(unix)]
async fn read_frame(conn: &mut UnixStream, max: usize) -> Result<Value> {
    let size = conn.read_u32().await? as usize;
    ensure!((1..=max).contains(&size), "invalid local frame length");
    let mut buf = vec![0; size];
    conn.read_exact(&mut buf).await?;
    Ok(serde_json::from_slice(&buf)?)
}
async fn write_bytes(conn: &mut (impl AsyncWrite + Unpin), bytes: &[u8], max: usize) -> Result<()> {
    ensure!(
        bytes.len() <= max,
        "frame too large, reduce the message or page size"
    );
    timeout(IO_TIMEOUT, async {
        conn.write_u32(bytes.len() as u32).await?;
        conn.write_all(bytes).await?;
        conn.flush().await
    })
    .await??;
    Ok(())
}

#[cfg(unix)]
pub async fn request(
    dir: &Path,
    cmd: &Command,
    mut receive: impl FnMut(&Value) -> Result<()>,
) -> Result<()> {
    let mut conn = UnixStream::connect(dir.join(SOCKET))
        .await
        .context("connect to local host (start 'serve' first)")?;
    write_bytes(&mut conn, &serde_json::to_vec(cmd)?, MAX_COMMAND).await?;
    loop {
        let msg = read_frame(&mut conn, MAX_REPLY).await?;
        if let Some(err) = msg["error"].as_str() {
            bail!("{err}")
        }
        let data = &msg["data"];
        receive(data)?;
        if !matches!(cmd, Command::Watch { .. })
            || (data["event"] == "state" && data["work"]["finishedAtMs"].is_number())
        {
            return Ok(());
        }
    }
}

#[cfg(test)]
#[tokio::test]
async fn committed_send_wakes_scheduler_after_client_cancellation() -> Result<()> {
    let db = Db::open(":memory:".into()).await?;
    db.run(|store| {
        store.create_bot(
            "bot",
            &json!({
                "provider":"example", "modelId":"m1", "credentialRef":"key",
                "workspaceId":"default", "instructions":"", "tools":[], "extensions":[]
            }),
        )
    })
    .await?;
    let shared = Shared::new(db.clone(), None, None, None);
    let (release, hold) = std::sync::mpsc::channel::<()>();
    let (started, wait) = tokio::sync::oneshot::channel();
    let gate = db.clone();
    let blocker = tokio::spawn(async move {
        gate.run(move |_| {
            started.send(()).unwrap();
            hold.recv_timeout(Duration::from_secs(3))?;
            Ok(())
        })
        .await
    });
    wait.await?;
    {
        let send = shared.request(Command::Send {
            bot: "bot".into(),
            device: "phone".into(),
            request_id: "id".into(),
            seq: None,
            text: "test".into(),
        });
        tokio::pin!(send);
        // Poll exactly once to enqueue the write, then drop the request.
        tokio::select! {
            biased;
            _ = &mut send => panic!("DB should be blocked"),
            _ = std::future::ready(()) => {}
        }
    }
    release.send(())?;
    blocker.await??;
    let work = db
        .run(|s| Ok(s.by_request("phone", "id")?.unwrap()))
        .await?;
    let notified = timeout(Duration::from_millis(100), shared.changed.notified())
        .await
        .is_ok();
    assert_eq!(work.state, "queued");
    assert!(notified);
    db.shutdown().await?;
    Ok(())
}
