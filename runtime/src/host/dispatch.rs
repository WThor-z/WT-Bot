//! Every path back from a lost IPC acknowledgement inspects the original work first.
use super::{Host, callbacks, now_ms};
use crate::{
    store::{Terminal, Work},
    worker::{self, Scope},
};
use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use tokio::time::Instant;

impl Host<'_> {
    pub(super) async fn resume(&self, scope: &Scope) -> Result<()> {
        let wake = self
            .worker()?
            .call("resume", Some(scope.clone()), Value::Null)
            .await?;
        let scope = scope.clone();
        self.shared
            .db
            .run(move |db| db.save_wake(&scope.session_id, scope.epoch, wake["atMs"].as_i64()))
            .await
    }

    async fn inspect(&self, scope: &Scope, id: &str) -> Result<Value> {
        self.worker()?
            .call("inspect", Some(scope.clone()), json!({"workId":id}))
            .await
    }

    async fn watch(&mut self, scope: &Scope, id: &str) -> Result<()> {
        let enabled = self.shared.watching(id);
        let slot = self.slots.get_mut(&scope.session_id).unwrap();
        if enabled != slot.watching {
            slot.watching = enabled;
            self.worker()?
                .call(
                    "watch",
                    Some(scope.clone()),
                    json!({"workId":id,"enabled":enabled}),
                )
                .await?;
        }
        Ok(())
    }

    async fn request_stop(&mut self, scope: &Scope, id: &str) -> Result<()> {
        let result = self
            .worker()?
            .call("stop", Some(scope.clone()), json!({"workId":id}))
            .await?;
        match result["outcome"].as_str() {
            Some("stopping") => self.slots.get_mut(&scope.session_id).unwrap().stopping = true,
            Some("settled") => {
                let status = self.inspect(scope, id).await?;
                let sub = &status["submission"];
                ensure!(
                    matches!(sub["status"].as_str(), Some("done" | "unanswered")),
                    "expected terminal submission"
                );
                callbacks::settle(&self.shared, scope, id, callbacks::terminal(sub)).await?;
            }
            // No ownership of any other work is implied by a stop request.
            Some("not_current") => self.retry_busy = true,
            _ => bail!("missing submission on stop"),
        }
        Ok(())
    }

    pub(super) async fn service_active(&mut self) -> Result<()> {
        let open: Vec<_> = self
            .slots
            .values()
            .map(|s| (s.scope.clone(), s.active.clone(), s.stopping))
            .collect();
        for (scope, active, stopping) in open {
            if let Err(e) = self.service_session(&scope, active, stopping).await {
                self.session_error(&scope, e).await?;
            }
        }
        Ok(())
    }

    async fn service_session(
        &mut self,
        scope: &Scope,
        active: Option<String>,
        stopping: bool,
    ) -> Result<()> {
        let id = scope.session_id.clone();
        let state = self.shared.db.run(move |db| db.session(&id)).await?;
        if let Some(reason) = state.blocked_reason {
            return self.isolate(scope, &reason).await;
        }
        if let Some(key) = active {
            let w = self.shared.work(&key).await?;
            if w.finished_at_ms.is_some() {
                self.routes.active(scope, None);
                let slot = self.slots.get_mut(&scope.session_id).unwrap();
                slot.active = None;
                slot.stopping = false;
                slot.watching = false;
                slot.idle_since = Instant::now();
            } else {
                if w.stop_requested && !stopping {
                    self.request_stop(scope, &key).await?
                }
                self.watch(scope, &key).await?;
            }
        }
        if state.wake_at_ms.is_some_and(|at| at <= now_ms()) {
            self.resume(scope).await?
        }
        Ok(())
    }

    async fn submit(&mut self, scope: &Scope, work: &Work) -> Result<Option<Value>> {
        let id = work.work_id.clone();
        let epoch = scope.epoch;
        // Register before the serialized claim, so a concurrent stop either
        // appears in the returned row or invalidates the pending first write.
        let dispatch = self.shared.begin_submit(&id);
        let current = self
            .shared
            .db
            .run(move |db| {
                let w = db.work(&id)?;
                if w.state == "queued" {
                    return db.claim(&id, epoch);
                }
                Ok(w)
            })
            .await?;
        if current.finished_at_ms.is_some() {
            return Ok(None);
        }
        ensure!(
            current.state == "dispatching",
            "cannot resubmit an admitted work"
        );
        if work.state == "queued" {
            self.shared.changed_work(&current.work_id);
        }
        if current.stop_requested {
            callbacks::settle(
                &self.shared,
                scope,
                &current.work_id,
                Terminal::Stopped {
                    submission_id: None,
                    reason: "withdrawn".into(),
                    partial: None,
                },
            )
            .await?;
            return Ok(None);
        }
        let body = json!({"workId":current.work_id,"config":current.config,"input":current.input});
        self.routes.active(scope, Some(current.work_id.clone()));
        match self.worker()?.submit(scope.clone(), body, dispatch).await {
            Ok(sub) => Ok(Some(sub)),
            Err(e)
                if matches!(
                    worker::error_code(&e),
                    Some("unauthorized" | "invalid" | "too_large")
                ) =>
            {
                let reason = worker::error_code(&e).unwrap().to_string();
                callbacks::settle(
                    &self.shared,
                    scope,
                    &current.work_id,
                    Terminal::Failed {
                        submission_id: None,
                        reason,
                    },
                )
                .await?;
                Ok(None)
            }
            Err(e) => Err(e),
        }
    }

    pub(super) async fn dispatch(&mut self, scope: &Scope, w: &Work) -> Result<()> {
        let id = &w.work_id;
        let epoch = scope.epoch;
        let inspect = self.inspect(scope, id).await?;
        let absent = inspect["submission"]["status"] == "absent";
        let reason = if w.state == "queued" && !absent {
            Some("unclaimed_submission")
        } else if w.submission_id.is_some()
            && w.submission_id != inspect["submission"]["submissionId"].as_i64()
        {
            Some(if absent {
                "missing_submission"
            } else {
                "submission_mismatch"
            })
        } else {
            None
        };
        if let Some(reason) = reason {
            return self.isolate(scope, reason).await;
        }
        let sub = if absent {
            if inspect["busy"] == true {
                self.resume(scope).await?;
                self.retry_busy = true;
                return Ok(());
            }
            let Some(sub) = self.submit(scope, w).await? else {
                return Ok(());
            };
            sub
        } else {
            inspect["submission"].clone()
        };
        if matches!(sub["status"].as_str(), Some("done" | "unanswered")) {
            callbacks::settle(&self.shared, scope, id, callbacks::terminal(&sub)).await?;
            self.routes.active(scope, None);
            return Ok(());
        }
        let submission = sub["submissionId"]
            .as_i64()
            .context("missing submission ID")?;
        let key = id.clone();
        let current = self
            .shared
            .db
            .run(move |db| db.admit(&key, epoch, submission))
            .await?;
        self.shared.changed_work(id);
        if current.finished_at_ms.is_some() {
            return Ok(());
        }
        self.routes.active(scope, Some(id.clone()));
        self.slots.get_mut(&scope.session_id).unwrap().active = Some(id.clone());
        if current.stop_requested {
            self.request_stop(scope, id).await?
        }
        if !absent {
            self.resume(scope).await?
        }
        self.watch(scope, id).await
    }
}
