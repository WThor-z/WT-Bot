use std::collections::{HashMap, VecDeque};

use anyhow::{Result, ensure};
use serde_json::Value;
use tokio::sync::{oneshot, watch};

use super::{Code, Scope};

const NORMAL: usize = 32;
const CONTROL: usize = 8;
pub(super) const CAPACITY: usize = NORMAL + CONTROL;

fn slots(control: bool) -> usize {
    if control { CONTROL } else { NORMAL }
}

#[derive(Clone, Copy)]
struct Cost {
    control: bool,
    bytes: usize,
}

impl Cost {
    fn fits(self, queued: impl Iterator<Item = Self>) -> bool {
        let mut count = 0;
        let mut size = self.bytes;
        for other in queued.filter(|x| x.control == self.control) {
            size += other.bytes;
            count += 1;
        }
        count < slots(self.control) && size <= if self.control { 2 << 20 } else { 4 << 20 }
    }
}

pub(super) struct Pending {
    pub method: String,
    pub scope: Option<Scope>,
    pub control: bool,
    pub reply: oneshot::Sender<Result<Value>>,
}

pub(super) struct Frame {
    pub bytes: Vec<u8>,
    pub dispatch: Option<(String, watch::Receiver<Option<String>>)>,
    cost: Cost,
    // Only host requests participate in per-session ordering. A response
    // (e.g. a permit) can always bypass work waiting for that same response.
    scope: Option<Scope>,
}

#[derive(Default)]
pub(super) struct Outbox {
    pub pending: HashMap<String, Pending>,
    queue: VecDeque<Frame>,
    closed: bool,
    draining: bool,
}

impl Outbox {
    pub fn request(
        &mut self,
        id: String,
        pending: Pending,
        frame: Vec<u8>,
        dispatch: Option<watch::Receiver<Option<String>>>,
    ) -> Result<()> {
        ensure!(!self.draining, "worker is shutting down");
        let control = pending.control;
        if self
            .pending
            .values()
            .filter(|p| p.control == control)
            .count()
            >= slots(control)
        {
            return Err(Code("busy".into()).into());
        }
        self.push(frame, control, pending.scope.clone())?.dispatch =
            dispatch.map(|rx| (id.clone(), rx));
        self.draining = pending.method == "shutdown";
        self.pending.insert(id, pending);
        Ok(())
    }

    pub fn response(&mut self, frame: Vec<u8>) -> Result<()> {
        self.push(frame, true, None).map(|_| ())
    }

    fn push(&mut self, bytes: Vec<u8>, control: bool, scope: Option<Scope>) -> Result<&mut Frame> {
        ensure!(!self.closed, "worker disconnected");
        let cost = Cost {
            control,
            bytes: bytes.len(),
        };
        if !cost.fits(self.queue.iter().map(|frame| frame.cost)) {
            return Err(Code("busy".into()).into());
        }
        self.queue.push_back(Frame {
            bytes,
            cost,
            scope,
            dispatch: None,
        });
        Ok(self.queue.back_mut().unwrap())
    }

    pub fn next(&mut self) -> Option<Frame> {
        let index = self
            .queue
            .iter()
            .enumerate()
            .position(|(i, frame)| {
                frame.cost.control
                    && (frame.scope.is_none()
                        || !self
                            .queue
                            .iter()
                            .take(i)
                            .any(|older| older.scope == frame.scope))
            })
            .unwrap_or(0);
        self.queue.remove(index)
    }

    pub fn disconnect(&mut self) {
        self.closed = true;
        self.pending.clear();
        self.queue.clear();
    }
}

// The channel carries one notification per slot. Coalesce progress in
// place under the same lock that removes the slot and its byte charge.
#[derive(Default)]
pub(super) struct Inbox(VecDeque<(Cost, Value)>);

impl Inbox {
    pub fn pop(&mut self) -> Option<Value> {
        self.0.pop_front().map(|(_, frame)| frame)
    }

    // true means the consumer needs a new notification.
    pub fn admit(&mut self, frame: &mut Value, bytes: usize) -> bool {
        let progress = frame["event"] == "progress";
        let cost = Cost {
            control: !progress && frame["method"] != "permit",
            bytes,
        };
        if progress
            && let Some(i) = self.0.iter().position(|(_, f)| {
                f["event"] == "progress"
                    && f["scope"] == frame["scope"]
                    && f["body"]["workId"] == frame["body"]["workId"]
            })
        {
            if frame["seq"].as_i64() > self.0[i].1["seq"].as_i64()
                && cost.fits(
                    self.0
                        .iter()
                        .enumerate()
                        .filter(|(j, _)| *j != i)
                        .map(|(_, (c, _))| *c),
                )
            {
                self.0[i] = (cost, frame.take());
            }
            return false;
        }
        if !cost.fits(self.0.iter().map(|(c, _)| *c)) {
            return false;
        }
        self.0.push_back((cost, frame.take()));
        true
    }
}
