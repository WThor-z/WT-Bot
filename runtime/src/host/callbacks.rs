//! Reverse calls must be served even while the scheduler is waiting for an RPC.
use anyhow::{Result, ensure};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
};
use uuid::Uuid;

use crate::{
    client::Shared,
    store::{Terminal, TerminalConflict},
    worker::{Scope, Worker},
};

const MODEL_LIMIT: usize = 3;

#[derive(Default)]
struct Route {
    epoch: i64,
    work: Option<String>,
    last_progress: i64,
    last_wake: i64,
}

#[derive(Clone, Default)]
pub(super) struct Routes(Arc<Mutex<HashMap<String, Route>>>);
impl Routes {
    pub fn open(&self, scope: &Scope) {
        self.0.lock().unwrap().insert(
            scope.session_id.clone(),
            Route {
                epoch: scope.epoch,
                ..Route::default()
            },
        );
    }
    pub fn close(&self, scope: &Scope) {
        self.0.lock().unwrap().remove(&scope.session_id);
    }
    pub fn active(&self, scope: &Scope, work: Option<String>) {
        if let Some(route) = self.0.lock().unwrap().get_mut(&scope.session_id)
            && route.epoch == scope.epoch
        {
            route.work = work;
        }
    }
    fn accepts(&self, scope: &Scope, msg: &Value) -> bool {
        let mut routes = self.0.lock().unwrap();
        let Some(route) = routes.get_mut(&scope.session_id) else {
            return false;
        };
        if route.epoch != scope.epoch {
            return false;
        }
        if (msg["method"] == "permit" || msg["event"] == "progress")
            && (route.work.is_none() || route.work.as_deref() != msg["body"]["workId"].as_str())
        {
            return false;
        }
        if msg["kind"] == "event" {
            let seq = msg["seq"].as_i64().unwrap();
            let last = if msg["event"] == "wake" {
                &mut route.last_wake
            } else {
                &mut route.last_progress
            };
            if seq <= *last {
                return false;
            }
            *last = seq;
        }
        true
    }
}

// The transport has already validated the wire fields for each variant.
pub(super) fn terminal(body: &Value) -> Terminal {
    let id = body["submissionId"].as_i64().unwrap();
    match body["status"].as_str() {
        Some("done") => Terminal::Done {
            submission_id: id,
            answer_id: body["answerId"].as_i64().unwrap(),
            output: body["output"].clone(),
            stop_reason: body["stopReason"].as_str().unwrap().into(),
        },
        _ if body["reason"] == "aborted" => Terminal::Stopped {
            submission_id: Some(id),
            reason: "aborted".into(),
            partial: body.get("partial").cloned(),
        },
        _ => Terminal::Failed {
            submission_id: Some(id),
            reason: body["reason"].as_str().unwrap().into(),
        },
    }
}

pub(super) async fn settle(
    shared: &Shared,
    scope: &Scope,
    work_id: &str,
    result: Terminal,
) -> Result<()> {
    let s = scope.clone();
    let id = work_id.to_string();
    shared
        .db
        .run(move |db| {
            // Epoch alone is not unique across different sessions.
            ensure!(db.work(&id)?.session_id == s.session_id, "foreign work");
            if let Err(error) = db.settle(&id, s.epoch, result) {
                if error.is::<TerminalConflict>() {
                    db.block_session(&s.session_id, s.epoch, "terminal_conflict")?;
                }
                return Err(error);
            }
            db.clear_failures(&s.session_id, s.epoch)
        })
        .await?;
    shared.changed_work(work_id);
    Ok(())
}

struct Permit {
    scope: Scope,
    attempt: String,
    work: String,
    id: String,
}

#[derive(Default)]
struct Permits(Vec<Permit>);
impl Permits {
    fn acquire(&mut self, scope: &Scope, body: &Value) -> Value {
        let attempt = body["attemptId"].as_str().unwrap();
        let work = body["workId"].as_str().unwrap();
        if let Some(p) = self
            .0
            .iter()
            .find(|p| p.scope == *scope && p.attempt == attempt && p.work == work)
        {
            return json!({"granted":true,"permitId":p.id});
        }
        if self.0.len() >= MODEL_LIMIT {
            return json!({"granted":false,"retryAfterMs":200});
        }
        let id = Uuid::new_v4().to_string();
        self.0.push(Permit {
            scope: scope.clone(),
            attempt: attempt.into(),
            work: work.into(),
            id: id.clone(),
        });
        json!({"granted":true,"permitId":id})
    }
    fn release(&mut self, scope: &Scope, id: &str) {
        self.0.retain(|p| p.scope != *scope || p.id != id);
    }
}

async fn handle(
    worker: &Worker,
    shared: &Shared,
    routes: &Routes,
    permits: &mut Permits,
    msg: &Value,
) -> Result<()> {
    let scope: Scope = serde_json::from_value(msg["scope"].clone())?;
    let body = &msg["body"];
    if msg["method"] == "release" {
        // An isolated model may release its permit after its route closed.
        permits.release(&scope, body["permitId"].as_str().unwrap());
        return worker.reply(msg, Ok(json!({"ok":true}))).await;
    }
    if !routes.accepts(&scope, msg) {
        if msg["kind"] == "call" {
            worker.reply(msg, Err("stale_epoch")).await?
        }
        return Ok(());
    }
    if msg["event"] == "progress" {
        shared.progress(
            body["workId"].as_str().unwrap(),
            scope.epoch,
            msg["seq"].as_i64().unwrap(),
            body["text"].as_str().unwrap(),
        );
        return Ok(());
    }
    if msg["event"] == "wake" {
        let at = body["atMs"].as_i64();
        let changed = shared
            .db
            .run(move |db| {
                let s = db.session(&scope.session_id)?;
                if s.epoch == scope.epoch
                    && s.needs_check
                    && s.blocked_reason.is_none()
                    && s.wake_at_ms != at
                {
                    db.save_wake(&scope.session_id, scope.epoch, at)?;
                    return Ok(true);
                }
                Ok(false)
            })
            .await?;
        if changed {
            shared.changed.notify_one()
        }
        return Ok(());
    }
    let reply = match msg["method"].as_str() {
        Some("permit") if body["resource"] == "model" => Ok(permits.acquire(&scope, body)),
        Some("settled") => {
            let id = body["workId"].as_str().unwrap();
            if let Err(e) = settle(shared, &scope, id, terminal(body)).await {
                if e.is::<TerminalConflict>() {
                    shared.refresh_all();
                    return worker.reply(msg, Err("conflict")).await;
                }
                worker.reply(msg, Err("storage_error")).await?;
                return Err(e);
            }
            let mut map = routes.0.lock().unwrap();
            if let Some(route) = map.get_mut(&scope.session_id)
                && route.epoch == scope.epoch
                && route.work.as_deref() == Some(id)
            {
                route.work = None;
            }
            Ok(json!({"ok":true}))
        }
        _ => Err("unauthorized"),
    };
    worker.reply(msg, reply).await
}

pub(super) async fn pump(
    worker: Arc<Worker>,
    mut rx: crate::worker::Incoming,
    shared: Shared,
    routes: Routes,
) {
    let mut permits = Permits::default();
    while let Some(msg) = rx.recv().await {
        if let Err(e) = handle(&worker, &shared, &routes, &mut permits, &msg).await {
            eprintln!("worker callback failed: {e}");
            let _ = worker.terminate().await;
            break;
        }
    }
    shared.changed.notify_one();
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn conflicting_settlement_blocks_only_the_original_session() -> Result<()> {
        let db = crate::db::Db::open(":memory:".into()).await?;
        let (scope, id) = db
            .run(|db| {
                let config = json!({
                    "provider":"example", "modelId":"m1", "credentialRef":"key",
                    "workspaceId":"default", "instructions":"", "tools":[], "extensions":[]
                });
                db.create_bot("a", &config)?;
                db.create_bot("b", &config)?;
                let work = db.send("a", "phone", "1", 1, &json!({"text":"one"}))?;
                db.send("b", "phone", "2", 1, &json!({"text":"two"}))?;
                let session_id = work.session_id;
                let epoch = db.open_session(&session_id)?.epoch;
                db.bind_session(&session_id, epoch, 1)?;
                db.claim(&work.work_id, epoch)?;
                Ok((Scope { session_id, epoch }, work.work_id))
            })
            .await?;
        let shared = Shared::new(db.clone(), None, None, None);
        let done = |text: &str| Terminal::Done {
            submission_id: 1,
            answer_id: 2,
            output: json!({"kind":"inline","text":text}),
            stop_reason: "stop".into(),
        };
        settle(&shared, &scope, &id, done("first")).await?;
        settle(&shared, &scope, &id, done("first")).await?;
        assert!(
            settle(&shared, &scope, &id, done("different"))
                .await
                .unwrap_err()
                .is::<TerminalConflict>()
        );
        db.run(move |db| {
            assert_eq!(
                db.session(&scope.session_id)?.blocked_reason.as_deref(),
                Some("terminal_conflict")
            );
            assert_eq!(db.work(&id)?.reply.unwrap()["text"], "first");
            assert_eq!(db.ready(1)?[0].bot_id, "b");
            Ok(())
        })
        .await?;
        db.shutdown().await
    }

    #[test]
    fn permits_are_bounded_idempotent_and_owned() {
        let mut permits = Permits::default();
        let scope = Scope {
            session_id: "chat".into(),
            epoch: 1,
        };
        let old = Scope {
            epoch: 0,
            ..scope.clone()
        };
        let attempt = |i| json!({"attemptId":format!("a{i}"),"workId":"w"});
        let first = permits.acquire(&scope, &attempt(0));
        assert_eq!(first, permits.acquire(&scope, &attempt(0)));
        for i in 1..MODEL_LIMIT {
            assert_eq!(permits.acquire(&scope, &attempt(i))["granted"], true)
        }
        let id = first["permitId"].as_str().unwrap();
        permits.release(&old, id);
        assert_eq!(permits.acquire(&scope, &attempt(5))["granted"], false);
        permits.release(&scope, id);
        permits.release(&scope, id);
        assert_eq!(permits.acquire(&scope, &attempt(5))["granted"], true);
    }
}
