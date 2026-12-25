//! A private, full-duplex pipe to one Node process. Session ownership, retries
//! and persistence belong to the host. Losing the pipe always retires its PID.

use std::{
    fs::File,
    path::Path,
    process::Stdio,
    sync::{Arc, Mutex},
    time::Duration,
};

use anyhow::{Context, Result, bail, ensure};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tokio::{
    io::{AsyncRead, AsyncWrite, AsyncWriteExt},
    process::{Child, Command},
    sync::{Notify, mpsc, oneshot, watch},
    time::timeout,
};
use uuid::Uuid;

mod protocol;
mod queue;
#[cfg(test)]
mod tests;

use queue::{Inbox, Outbox, Pending};

const RPC_TIMEOUT: Duration = Duration::from_secs(15);
const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(2);
const REAP_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Scope {
    pub session_id: String,
    pub epoch: i64,
}

#[derive(Debug, thiserror::Error)]
#[error("worker RPC failed ({0})")]
struct Code(String);

/// Only protocol-defined error codes are exposed. In particular, a broken
/// connection is not a busy response and says nothing about commit status.
pub fn error_code(error: &anyhow::Error) -> Option<&str> {
    error.downcast_ref::<Code>().map(|code| code.0.as_str())
}

pub struct Worker {
    pid: u32,
    link: Arc<Link>,
    reaped: watch::Receiver<Option<bool>>,
}

pub struct Incoming {
    ready: mpsc::Receiver<()>,
    inbox: Arc<Mutex<Inbox>>,
}
impl Incoming {
    pub async fn recv(&mut self) -> Option<Value> {
        self.ready.recv().await?;
        self.inbox.lock().unwrap().pop()
    }
}

struct Link {
    inbox: Arc<Mutex<Inbox>>,
    out: Mutex<Outbox>,
    writable: Notify,
    stop: watch::Sender<bool>,
}

impl Worker {
    pub async fn spawn(
        node: &Path,
        script: &Path,
        data_dir: &Path,
        role: &str,
        lock: &File,
    ) -> Result<(Self, Incoming)> {
        ensure!(matches!(role, "chat" | "job"), "invalid worker role");
        let mut child = launch(node, script, data_dir, lock)?;
        let pid = child.id().context("worker exited before startup")?;
        let (stop, mut stopped) = watch::channel(false);
        let (done, reaped) = watch::channel(None);
        let (tx, rx) = mpsc::channel(queue::CAPACITY);
        let rx = Incoming {
            ready: rx,
            inbox: Arc::default(),
        };
        let link = Arc::new(Link {
            inbox: rx.inbox.clone(),
            out: Mutex::default(),
            writable: Notify::new(),
            stop,
        });
        let stdin = child.stdin.take().context("missing worker stdin")?;
        let stdout = child.stdout.take().context("missing worker stdout")?;
        let supervisor = link.clone();
        tokio::spawn(async move {
            let mut reader = std::pin::pin!(supervisor.read(stdout, &tx));
            let exited = tokio::select! {
                biased;
                _ = stopped.changed() => None,
                _ = tx.closed() => None,
                result = &mut reader => {
                    // Only a valid shutdown ACK ends the reader successfully.
                    // Give Node a chance to finish exiting before using SIGKILL.
                    if result.is_ok() {
                        tokio::select! {
                            _ = stopped.changed() => None,
                            exit = timeout(SHUTDOWN_TIMEOUT, child.wait()) => exit.ok(),
                        }
                    } else {
                        None
                    }
                },
                _ = supervisor.write(stdin) => None,
                status = child.wait() => {
                    // waitpid and stdout readiness can arrive in either order.
                    // Don't discard a final reply, or wait forever on a
                    // descriptor held by another process.
                    let _ = timeout(Duration::from_millis(100), reader).await;
                    Some(status)
                },
            };
            supervisor.disconnect();
            let status = match exited {
                Some(Ok(status)) => Ok(status),
                _ => {
                    let _ = child.start_kill();
                    child.wait().await
                }
            };
            // A failed wait closes the channel without publishing a result.
            // Reaping a signalled worker is still a valid forced termination.
            if let Ok(status) = status {
                done.send_replace(Some(status.success()));
            }
        });

        let worker = Self { pid, link, reaped };
        let worker_id = Uuid::new_v4().to_string();
        let hello = json!({"role":role,"workerId":worker_id});
        let handshake = worker.call("hello", None, hello).await.and_then(|reply| {
            ensure!(
                reply["workerId"] == worker_id && reply["piVersion"] == "1.10.0",
                "incompatible worker handshake (expected Pi 1.10.0)"
            );
            Ok(())
        });
        if let Err(error) = handshake {
            worker.terminate().await?;
            return Err(error.context("worker handshake failed"));
        }
        Ok((worker, rx))
    }

    pub fn pid(&self) -> u32 {
        self.pid
    }

    pub fn is_alive(&self) -> bool {
        !*self.link.stop.borrow() && !self.link.stop.is_closed()
    }

    pub async fn call(&self, method: &str, scope: Option<Scope>, body: Value) -> Result<Value> {
        let limit = if method == "shutdown" {
            SHUTDOWN_TIMEOUT
        } else {
            RPC_TIMEOUT
        };
        self.call_with_timeout(method, scope, body, limit, None)
            .await
    }

    pub async fn submit(
        &self,
        scope: Scope,
        body: Value,
        dispatch: watch::Receiver<Option<String>>,
    ) -> Result<Value> {
        self.call_with_timeout("submit", Some(scope), body, RPC_TIMEOUT, Some(dispatch))
            .await
    }

    async fn call_with_timeout(
        &self,
        method: &str,
        scope: Option<Scope>,
        body: Value,
        limit: Duration,
        dispatch: Option<watch::Receiver<Option<String>>>,
    ) -> Result<Value> {
        ensure!(self.is_alive(), "worker disconnected");
        let control = protocol::priority(method, scope.as_ref())?;
        let id = format!("h-{}", Uuid::new_v4());
        let frame = protocol::request(&id, method, &scope, body)?;
        let (reply, rx) = oneshot::channel();
        let pending = Pending {
            method: method.to_owned(),
            scope,
            control,
            reply,
        };
        self.link
            .out
            .lock()
            .unwrap()
            .request(id.clone(), pending, frame, dispatch)?;
        self.link.writable.notify_one();

        // An abandoned mutation may already have reached Pi. Retire the
        // connection instead of leaking a waiter or inferring non-delivery.
        let _guard = InFlight {
            link: &self.link,
            id,
        };
        match timeout(limit, rx).await {
            Ok(reply) => reply.context("worker disconnected")?,
            Err(_) => {
                self.terminate().await?;
                bail!("worker RPC timed out")
            }
        }
    }

    /// Acknowledge a worker request after applying it to the host's store.
    pub async fn reply(&self, request: &Value, result: Result<Value, &str>) -> Result<()> {
        let response = protocol::response(request, result)?;
        self.link.respond(response)
    }

    /// Ask a drained worker to exit. On any failure force a reap before returning.
    pub async fn shutdown(&self) -> Result<()> {
        if self.is_alive() {
            if let Err(error) = self.call("shutdown", None, Value::Null).await {
                self.terminate().await?;
                return Err(error);
            }
            if let Ok(result) = timeout(SHUTDOWN_TIMEOUT, self.wait()).await {
                ensure!(result?, "worker exited unsuccessfully");
                return Ok(());
            }
            self.terminate().await?;
            bail!("worker did not exit after shutdown")
        }
        self.terminate().await
    }

    /// The host must observe a successful reap before opening these stores
    /// elsewhere. Repeated calls, including after EOF, wait for the same PID.
    pub async fn terminate(&self) -> Result<()> {
        self.link.stop.send_replace(true);
        timeout(REAP_TIMEOUT, self.wait())
            .await
            .context("worker reap timed out")??;
        Ok(())
    }

    async fn wait(&self) -> Result<bool> {
        let mut reaped = self.reaped.clone();
        let result = *reaped
            .wait_for(Option::is_some)
            .await
            .context("worker supervisor stopped")?;
        result.context("worker reap failed")
    }
}

impl Drop for Worker {
    fn drop(&mut self) {
        self.link.stop.send_replace(true);
    }
}

struct InFlight<'a> {
    link: &'a Link,
    id: String,
}

impl Drop for InFlight<'_> {
    fn drop(&mut self) {
        if self.link.out.lock().unwrap().pending.contains_key(&self.id) {
            self.link.stop.send_replace(true);
        }
    }
}

impl Link {
    fn disconnect(&self) {
        self.stop.send_replace(true);
        self.out.lock().unwrap().disconnect();
    }

    fn respond(&self, frame: Vec<u8>) -> Result<()> {
        let result = self.out.lock().unwrap().response(frame);
        if result.is_ok() {
            self.writable.notify_one();
        } else {
            // No room even in the reserved lane. A lost acknowledgement must
            // be visible at both ends so the host can reconcile by work ID.
            self.stop.send_replace(true);
        }
        result
    }

    async fn write_frame(
        &self,
        pipe: &mut (impl AsyncWrite + Unpin),
        frame: queue::Frame,
    ) -> Result<()> {
        let mut bytes = frame.bytes.as_slice();
        if let Some((id, mut dispatch)) = frame.dispatch {
            // Hold the watch read lock for one nonblocking poll only. A stop
            // can still win while the pipe is full, but never split a frame.
            let state = dispatch.clone();
            let first = std::future::poll_fn(|cx| {
                let current = state.borrow();
                if current.is_none() {
                    return std::task::Poll::Ready(Ok(None));
                }
                std::pin::Pin::new(&mut *pipe)
                    .poll_write(cx, bytes)
                    .map(|r| r.map(Some))
            });
            let count = tokio::select! {
                biased;
                _ = dispatch.changed() => None,
                result = first => result?,
            };
            let Some(n) = count else {
                if let Some(pending) = self.out.lock().unwrap().pending.remove(&id) {
                    // No bytes crossed the boundary. Recheck the durable stop flag.
                    let _ = pending.reply.send(Err(Code("busy".into()).into()));
                }
                return Ok(());
            };
            ensure!(n > 0, "worker pipe closed");
            bytes = &bytes[n..];
        }
        pipe.write_all(bytes).await?;
        Ok(())
    }

    async fn write(&self, mut pipe: impl AsyncWrite + Unpin) -> Result<()> {
        loop {
            let frame = self.out.lock().unwrap().next();
            if let Some(frame) = frame {
                timeout(RPC_TIMEOUT, self.write_frame(&mut pipe, frame)).await??;
            } else {
                self.writable.notified().await;
            }
        }
    }

    async fn read(&self, mut pipe: impl AsyncRead + Unpin, tx: &mpsc::Sender<()>) -> Result<()> {
        let mut ready = false;
        loop {
            let (mut frame, bytes) = protocol::read(&mut pipe).await?;
            match frame["kind"].as_str() {
                Some("result" | "error") => {
                    let id = frame["id"].as_str().context("missing worker response ID")?;
                    let pending = self
                        .out
                        .lock()
                        .unwrap()
                        .pending
                        .remove(id)
                        .context("unexpected worker response")?;
                    let result = protocol::result(&mut frame, &pending)?;
                    ready = true;
                    let shutdown = pending.method == "shutdown" && result.is_ok();
                    let _ = pending.reply.send(result);
                    if shutdown {
                        return Ok(());
                    }
                }
                Some("call" | "event") if ready => {
                    protocol::check_incoming(&frame)?;
                    let progress = frame["event"] == "progress";
                    if !self.inbox.lock().unwrap().admit(&mut frame, bytes) {
                        if frame["kind"] == "call" {
                            self.respond(protocol::response(&frame, Err("busy"))?)?;
                        } else if !progress {
                            bail!("worker control queue full");
                        }
                        continue;
                    }
                    tx.try_send(())
                        .map_err(|_| anyhow::anyhow!("worker receiver closed"))?;
                }
                _ => bail!("unexpected worker frame"),
            }
        }
    }
}

fn launch(node: &Path, script: &Path, data_dir: &Path, lock: &File) -> Result<Child> {
    let mut cmd = Command::new(if node.components().count() > 1 {
        node.canonicalize()?
    } else {
        node.to_owned()
    });
    #[cfg(unix)]
    cmd.arg(script.canonicalize()?);
    #[cfg(windows)]
    cmd.arg(std::path::absolute(script)?);
    cmd.current_dir(data_dir)
        .env_clear()
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        // Worker diagnostics can contain provider payloads. Retain zero bytes.
        .stderr(Stdio::null())
        .kill_on_drop(true);
    #[cfg(windows)]
    cmd.creation_flags(windows_sys::Win32::System::Threading::CREATE_NO_WINDOW);
    for key in [
        #[cfg(windows)]
        "SystemRoot",
        #[cfg(windows)]
        "TEMP",
        #[cfg(windows)]
        "TMP",
        #[cfg(windows)]
        "USERPROFILE",
        #[cfg(windows)]
        "LOCALAPPDATA",
        "PATH",
        "LANG",
        "LC_ALL",
        "TZ",
        "DEEPSEEK_API_KEY",
        "WTBOT_TEST_FAUX",
    ] {
        if let Some(value) = std::env::var_os(key) {
            cmd.env(key, value);
        }
    }
    #[cfg(windows)]
    cmd.env("WTBOT_HOST_EXE", std::env::current_exe()?);
    // Only the server's explicit selection may authorize a Pi model. Never inherit
    // the rest of the user's environment or accept credential paths via IPC.
    if let Some(selected) = crate::desktop_model::selected() {
        cmd.env("WTBOT_PI_MODEL", selected.name);
        if let Some((url, key)) = selected.endpoint {
            cmd.env("WTBOT_CHAT_URL", url)
                .env("WTBOT_CHAT_KEY", key.as_str());
        } else {
            let agent = std::env::var_os("PI_CODING_AGENT_DIR")
                .map(std::path::PathBuf::from)
                .or_else(|| std::env::var_os("HOME").map(|p| Path::new(&p).join(".pi/agent")));
            if let Some(agent) = agent.filter(|p| p.is_absolute()) {
                cmd.env("WTBOT_PI_MODELS_FILE", agent.join("models.json"));
            }
        }
    }
    #[cfg(unix)]
    inherit_lock(&mut cmd, lock)?;
    #[cfg(windows)]
    let _inherited = inherit_lock(lock)?;
    cmd.spawn().context("start Node worker")
}

#[cfg(unix)]
fn inherit_lock(cmd: &mut Command, lock: &File) -> Result<()> {
    use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
    // Keep a separate descriptor to the SAME open file description. The
    // parent's descriptors remain CLOEXEC even during another concurrent spawn.
    // Even when the host started with closed stdio, avoid descriptors 0..2.
    // SAFETY: lock is live and a successful fcntl returns a fresh owned fd.
    let fd = unsafe { libc::fcntl(lock.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 3) };
    if fd == -1 {
        return Err(std::io::Error::last_os_error().into());
    }
    // SAFETY: this is the unique owner of the new descriptor.
    let inherited = unsafe { OwnedFd::from_raw_fd(fd) };
    // SAFETY: after fork use only async-signal-safe fcntl and read errno.
    // The captured File keeps the fd valid until Command::spawn has returned.
    unsafe {
        cmd.pre_exec(move || {
            if libc::fcntl(inherited.as_raw_fd(), libc::F_SETFD, 0) == -1 {
                return Err(std::io::Error::last_os_error());
            }
            Ok(())
        });
    }
    Ok(())
}

#[cfg(windows)]
fn inherit_lock(lock: &File) -> Result<File> {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Foundation::{HANDLE_FLAG_INHERIT, SetHandleInformation};
    // Keep the same share-deny handle in Node until it exits, even if the
    // desktop dies. The duplicate in the host is closed immediately after spawn.
    let inherited = lock.try_clone()?;
    // SAFETY: the duplicate is live for the duration of this call.
    if unsafe {
        SetHandleInformation(
            inherited.as_raw_handle(),
            HANDLE_FLAG_INHERIT,
            HANDLE_FLAG_INHERIT,
        )
    } == 0
    {
        return Err(std::io::Error::last_os_error().into());
    }
    Ok(inherited)
}
