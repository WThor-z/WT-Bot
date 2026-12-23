use std::collections::{HashMap, VecDeque};

use anyhow::{Result, ensure};
use serde_json::Value;
use tokio::sync::{mpsc, oneshot};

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

struct Frame {
    bytes: Vec<u8>,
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
    pub fn request(&mut self, id: String, pending: Pending, frame: Vec<u8>) -> Result<()> {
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
        self.push(frame, control, pending.scope.clone())?;
        self.draining = pending.method == "shutdown";
        self.pending.insert(id, pending);
        Ok(())
    }

    pub fn response(&mut self, frame: Vec<u8>) -> Result<()> {
        self.push(frame, true, None)
    }

    fn push(&mut self, bytes: Vec<u8>, control: bool, scope: Option<Scope>) -> Result<()> {
        ensure!(!self.closed, "worker disconnected");
        let cost = Cost {
            control,
            bytes: bytes.len(),
        };
        if !cost.fits(self.queue.iter().map(|frame| frame.cost)) {
            return Err(Code("busy".into()).into());
        }
        self.queue.push_back(Frame { bytes, cost, scope });
        Ok(())
    }

    pub fn next(&mut self) -> Option<Vec<u8>> {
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
        self.queue.remove(index).map(|frame| frame.bytes)
    }

    pub fn disconnect(&mut self) {
        self.closed = true;
        self.pending.clear();
        self.queue.clear();
    }
}

/// There is one sender and no outstanding mpsc reservations. Remove the FIFO
/// prefix already consumed and keep at most one queued snapshot per work ID.
#[derive(Default)]
pub(super) struct Inbox(VecDeque<(Cost, Option<String>)>);

impl Inbox {
    pub fn admit(&mut self, tx: &mpsc::Sender<Value>, frame: &Value, bytes: usize) -> bool {
        let used = tx.max_capacity() - tx.capacity();
        self.0.drain(..self.0.len().saturating_sub(used));
        let progress = frame["event"] == "progress";
        let key = if progress {
            frame["body"]["workId"].as_str()
        } else {
            None
        };
        if key.is_some() && self.0.iter().any(|(_, k)| k.as_deref() == key) {
            return false;
        }
        let control = !progress && frame["method"] != "permit";
        let cost = Cost { control, bytes };
        if !cost.fits(self.0.iter().map(|(cost, _)| *cost)) {
            return false;
        }
        self.0.push_back((cost, key.map(str::to_owned)));
        true
    }
}
