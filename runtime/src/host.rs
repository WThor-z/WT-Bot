//! Single foreground scheduler. Only IPC acknowledgements run on this path.
//! A separate task services reverse calls while Pi waits on the model.
use anyhow::{Context, Result, ensure};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    fs::File,
    path::PathBuf,
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    task::JoinHandle,
    time::{self, Instant},
};

use crate::{
    client::{Shared, Status},
    store::Work,
    worker::{self, Scope, Worker},
};

mod callbacks;
mod dispatch;
use callbacks::Routes;

const SESSION_LIMIT: usize = 4;
const PING_INTERVAL: Duration = Duration::from_secs(15);
const BUSY_DELAY: Duration = Duration::from_millis(200);

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

struct Slot {
    scope: Scope,
    active: Option<String>,
    watching: bool,
    stopping: bool,
    idle_since: Instant,
}

pub struct Host<'a> {
    shared: Shared,
    node: PathBuf,
    script: PathBuf,
    dir: PathBuf,
    lock: &'a File,
    idle: Duration,
    slots: HashMap<String, Slot>,
    routes: Routes,
    worker: Option<Arc<Worker>>,
    pump: Option<JoinHandle<()>>,
    ping_at: Instant,
    retry_busy: bool,
}

impl<'a> Host<'a> {
    pub fn new(
        shared: Shared,
        node: PathBuf,
        script: PathBuf,
        dir: PathBuf,
        lock: &'a File,
        idle: Duration,
    ) -> Self {
        Self {
            shared,
            node,
            script,
            dir,
            lock,
            idle,
            slots: HashMap::new(),
            routes: Routes::default(),
            worker: None,
            pump: None,
            ping_at: Instant::now(),
            retry_busy: false,
        }
    }
    fn report(&self) {
        *self.shared.status.lock().unwrap() = Status {
            worker_pid: self.worker.as_ref().map(|w| w.pid()),
            open_sessions: self.slots.len(),
            active_work: self.slots.values().filter(|s| s.active.is_some()).count(),
        };
    }
    fn worker(&self) -> Result<Arc<Worker>> {
        self.worker.clone().context("no worker")
    }
    async fn start(&mut self) -> Result<()> {
        if self.worker.is_some() {
            return Ok(());
        }
        let (w, rx) = Worker::spawn(&self.node, &self.script, &self.dir, "chat", self.lock).await?;
        let w = Arc::new(w);
        self.pump = Some(tokio::spawn(callbacks::pump(
            w.clone(),
            rx,
            self.shared.clone(),
            self.routes.clone(),
        )));
        self.worker = Some(w);
        self.ping_at = Instant::now() + PING_INTERVAL;
        Ok(())
    }

    async fn retire(&mut self, graceful: bool) -> Result<()> {
        if let Some(w) = &self.worker {
            if graceful && let Err(e) = w.shutdown().await {
                eprintln!("worker shutdown: {e}");
            }
            // Do not assign a new epoch until both the PID and callback pump are gone.
            w.terminate().await?;
            if let Some(pump) = self.pump.take() {
                pump.await?
            }
        }
        self.worker = None;
        self.routes = Routes::default();
        Ok(())
    }

    pub async fn stop(&mut self) -> Result<()> {
        // For interrupted dispatches the committed needs_check flag survives shutdown.
        if self.worker.as_ref().is_some_and(|w| w.is_alive()) {
            for id in self.idle_ids() {
                if self.close(&id).await.is_err() {
                    break;
                }
            }
        }
        self.retire(self.slots.is_empty()).await
    }

    async fn recover(&mut self) -> Result<()> {
        self.retire(false).await?;
        for (_, slot) in self.slots.drain() {
            let Scope {
                session_id: id,
                epoch,
            } = slot.scope;
            self.shared
                .db
                .run(move |db| {
                    let s = db.session(&id)?;
                    if s.epoch == epoch && s.needs_check && s.blocked_reason.is_none() {
                        let delay = (1000_i64 << s.failures.clamp(0, 6)).min(60_000);
                        db.defer_session(&id, epoch, now_ms() + delay)?;
                    }
                    Ok(())
                })
                .await?;
        }
        self.shared.refresh_watches();
        self.report();
        Ok(())
    }

    pub async fn run(&mut self) -> Result<()> {
        loop {
            let delay = match self.tick().await {
                Ok(delay) => delay,
                Err(e) => {
                    eprintln!("runtime recovery: {e:#}");
                    self.recover().await?;
                    Some(Duration::from_secs(1))
                }
            };
            self.report();
            match delay {
                None => self.shared.changed.notified().await,
                Some(delay) => tokio::select! {
                    _=time::sleep(delay)=>{},
                    _=self.shared.changed.notified()=>{},
                },
            }
        }
    }

    fn idle_ids(&self) -> Vec<String> {
        let mut ids: Vec<_> = self
            .slots
            .iter()
            .filter(|(_, s)| s.active.is_none())
            .collect();
        ids.sort_by_key(|(_, s)| s.idle_since);
        ids.into_iter().map(|(id, _)| id.clone()).collect()
    }

    async fn close(&mut self, id: &str) -> Result<bool> {
        let worker = self.worker()?;
        let scope = self.slots[id].scope.clone();
        let prepared = worker
            .call("prepareClose", Some(scope.clone()), Value::Null)
            .await?;
        if prepared["ready"] != true {
            return Ok(false);
        }
        let at = prepared["wake"]["atMs"].as_i64();
        let key = id.to_owned();
        let epoch = scope.epoch;
        self.shared
            .db
            .run(move |db| db.save_wake(&key, epoch, at))
            .await?;
        let token = json!({"token":prepared["token"]});
        if let Err(e) = worker.call("close", Some(scope.clone()), token).await {
            if matches!(worker::error_code(&e), Some("busy" | "conflict")) {
                return Ok(false);
            }
            return Err(e);
        }
        self.routes.close(&scope);
        let key = id.to_owned();
        self.shared
            .db
            .run(move |db| db.close_session(&key, epoch, at))
            .await?;
        self.slots.remove(id);
        Ok(true)
    }

    // Keep needs_check and the original epoch until manual repair. Only a
    // failed handoff or transport fault requires retiring the shared worker.
    async fn isolate(&mut self, scope: &Scope, reason: &str) -> Result<()> {
        let key = scope.session_id.clone();
        let epoch = scope.epoch;
        let reason = reason.to_owned();
        self.shared
            .db
            .run(move |db| {
                if db.session(&key)?.blocked_reason.is_none() {
                    db.block_session(&key, epoch, &reason)?;
                }
                Ok(())
            })
            .await?;
        self.shared.refresh_all();
        self.worker()?
            .call("isolate", Some(scope.clone()), Value::Null)
            .await
            .map_err(|_| anyhow::anyhow!("failed to close isolated worker session"))?;
        self.routes.close(scope);
        self.slots.remove(&scope.session_id);
        Ok(())
    }

    async fn session_error(&mut self, scope: &Scope, error: anyhow::Error) -> Result<()> {
        if error.is::<crate::store::TerminalConflict>() {
            return self.isolate(scope, "terminal_conflict").await;
        }
        match worker::error_code(&error) {
            Some("busy") => {
                self.retry_busy = true;
                Ok(())
            }
            Some(code @ ("storage_error" | "blocked" | "conflict" | "unauthorized")) => {
                self.isolate(scope, code).await
            }
            _ => Err(error),
        }
    }

    async fn make_room(&mut self) -> Result<bool> {
        if self.slots.len() < SESSION_LIMIT {
            return Ok(true);
        }
        for id in self.idle_ids() {
            if self.close(&id).await? {
                return Ok(true);
            }
            self.retry_busy = true;
        }
        Ok(false)
    }

    // A queued work can be rejected only before it crossed the IPC boundary.
    async fn open(&mut self, work: &Work) -> Result<bool> {
        let id = work.session_id.clone();
        let s = self.shared.db.run(move |db| db.open_session(&id)).await?;
        let epoch = s.epoch;
        let scope = Scope {
            session_id: s.session_id.clone(),
            epoch,
        };
        self.slots.insert(
            s.session_id.clone(),
            Slot {
                scope: scope.clone(),
                active: None,
                watching: false,
                stopping: false,
                idle_since: Instant::now(),
            },
        );
        self.start().await?;
        self.routes.open(&scope);
        let reply = self
            .worker()?
            .call(
                "open",
                Some(scope.clone()),
                json!({
                    "conversationId":s.conversation_id,"config":work.config,
                }),
            )
            .await;
        let body = match reply {
            Ok(body) => body,
            Err(e) => {
                let Some(code) = worker::error_code(&e) else {
                    return Err(e);
                };
                let reason = code.to_owned();
                let key = work.work_id.clone();
                let id = s.session_id.clone();
                match code {
                    "invalid" | "unauthorized" if work.state == "queued" => {
                        self.shared
                            .db
                            .run(move |db| {
                                db.reject_queued(&key, epoch, &reason)?;
                                db.clear_failures(&id, epoch)?;
                                db.close_session(&id, epoch, s.wake_at_ms)
                            })
                            .await?;
                    }
                    "blocked" | "stale_epoch" | "storage_error" | "conflict" | "unauthorized" => {
                        self.shared
                            .db
                            .run(move |db| db.block_session(&id, epoch, &reason))
                            .await?;
                    }
                    _ => {
                        self.shared
                            .db
                            .run(move |db| db.defer_session(&id, epoch, now_ms() + 60_000))
                            .await?;
                    }
                }
                self.shared.refresh_all();
                self.routes.close(&scope);
                self.slots.remove(&s.session_id);
                return Ok(false);
            }
        };
        let conversation = body["conversationId"]
            .as_i64()
            .context("missing conversation ID")?;
        let at = body["wake"]["atMs"].as_i64();
        self.shared
            .db
            .run(move |db| {
                db.bind_session(&s.session_id, epoch, conversation)?;
                db.save_wake(&s.session_id, epoch, at)
            })
            .await?;
        self.report();
        Ok(true)
    }

    async fn tick(&mut self) -> Result<Option<Duration>> {
        self.retry_busy = false;
        if let Some(w) = &self.worker {
            ensure!(w.is_alive(), "worker exited");
            if Instant::now() >= self.ping_at {
                w.call("ping", None, Value::Null).await?;
                self.ping_at = Instant::now() + PING_INTERVAL;
            }
        }
        self.service_active().await?;
        let ready = self.shared.db.run(|db| db.ready(SESSION_LIMIT * 2)).await?;
        for work in ready {
            if !self.slots.contains_key(&work.session_id)
                && (!self.make_room().await? || !self.open(&work).await?)
            {
                continue;
            }
            let slot = &self.slots[&work.session_id];
            if slot.active.is_some() {
                continue;
            }
            let scope = slot.scope.clone();
            if let Err(e) = self.dispatch(&scope, &work).await {
                self.session_error(&scope, e).await?;
            }
        }
        self.reopen_idle().await?;
        for id in self.idle_ids() {
            if self.slots[&id].idle_since.elapsed() >= self.idle && !self.close(&id).await? {
                self.retry_busy = true;
            }
        }
        if self.slots.is_empty() && self.worker.is_some() {
            self.retire(true).await?;
        }
        let due = self.shared.db.run(|db| db.next_due()).await?;
        let mut delay = due.map(|at| Duration::from_millis((at - now_ms()).max(100) as u64));
        if self.worker.is_some() {
            let now = Instant::now();
            let next = self
                .slots
                .values()
                .filter(|s| s.active.is_none())
                .map(|s| s.idle_since + self.idle)
                .fold(self.ping_at, Instant::min);
            let wait = next.saturating_duration_since(now).max(BUSY_DELAY);
            delay = Some(delay.map_or(wait, |d| d.min(wait)));
        }
        if self.retry_busy {
            delay = Some(BUSY_DELAY)
        }
        Ok(delay)
    }

    // A crash can leave a session without pending work but still running Pi cleanup.
    // Never open an arbitrary later work when an earlier submission needs inspection.
    async fn reopen_idle(&mut self) -> Result<()> {
        let sessions = self
            .shared
            .db
            .run(|db| db.recoverable(SESSION_LIMIT * 2))
            .await?;
        let more = sessions.len() == SESSION_LIMIT * 2;
        for s in sessions {
            if self.slots.contains_key(&s.session_id) {
                continue;
            }
            let id = s.session_id.clone();
            let last = self
                .shared
                .db
                .run(move |db| {
                    if db.head(&id)?.is_some() {
                        return Ok(None);
                    }
                    db.latest(&id)
                })
                .await?;
            let Some(w) = last else { continue };
            if !self.make_room().await? {
                break;
            }
            if self.open(&w).await? {
                let scope = self.slots[&w.session_id].scope.clone();
                if let Err(e) = self.resume(&scope).await {
                    self.session_error(&scope, e).await?;
                    continue;
                }
                // Recoveries with no pending work should not keep crowding out new work.
                if !self.close(&w.session_id).await? {
                    self.retry_busy = true
                } else if more {
                    self.shared.changed.notify_one();
                }
            }
        }
        Ok(())
    }
}
