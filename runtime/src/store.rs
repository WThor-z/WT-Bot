//! Durable, single-writer chat state. The caller owns the directory lock and runs
//! these synchronous operations on its database thread, never across an IPC wait.

use std::path::Path;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use anyhow::{Context, Result, bail, ensure};
use rusqlite::{Connection, OptionalExtension, Row, Transaction, TransactionBehavior, params};
use serde::Serialize;
use serde_json::Value;
use uuid::Uuid;

const MAX_PAGE: usize = 128;
const MAX_PAGE_BYTES: usize = 4 * 1024 * 1024;
const MAX_CONFIG_BYTES: usize = 256 * 1024;
const MAX_INPUT_BYTES: usize = 256 * 1024;
const MAX_REPLY_BYTES: usize = 1024 * 1024;
const MAX_PENDING: i64 = 4096;
const MAX_PER_DEVICE: i64 = 1024;
const MAX_PER_SESSION: i64 = 256;
const MAX_SAFE_INTEGER: i64 = (1 << 53) - 1;

#[derive(Debug, thiserror::Error)]
#[error("conflicting terminal result")]
pub struct TerminalConflict;

pub struct Store {
    conn: Connection,
}

#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Work {
    pub work_id: String,
    pub discussion_id: String,
    pub session_id: String,
    pub bot_id: String,
    pub device_id: String,
    pub request_id: String,
    pub position: i64,
    pub revision: i64,
    pub sender_seq: i64,
    pub config_version: i64,
    pub received_at_ms: i64,
    pub state: String,
    pub stop_requested: bool,
    pub submission_id: Option<i64>,
    pub answer_id: Option<i64>,
    pub finished_at_ms: Option<i64>,
    #[serde(skip)]
    pub config: Value,
    pub input: Value,
    pub reply: Option<Value>,
    pub reason: Option<String>,
    pub stop_reason: Option<String>,
}

#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Session {
    pub session_id: String,
    pub discussion_id: String,
    pub epoch: i64,
    pub failures: i64,
    pub conversation_id: Option<i64>,
    pub wake_at_ms: Option<i64>,
    pub retry_at_ms: Option<i64>,
    pub needs_check: bool,
    pub blocked_reason: Option<String>,
}

#[derive(Clone, Debug)]
pub enum Terminal {
    Done {
        submission_id: i64,
        answer_id: i64,
        output: Value,
        stop_reason: String,
    },
    Stopped {
        submission_id: Option<i64>,
        reason: String,
        partial: Option<Value>,
    },
    Failed {
        submission_id: Option<i64>,
        reason: String,
    },
}

mod avatars;
mod bots;
mod session;
mod work;

pub use avatars::AvatarImage;
pub use bots::{BotProfile, BotSummary};

#[cfg(test)]
mod tests;

impl Store {
    pub fn open(path: &Path) -> Result<Self> {
        let mut conn = Connection::open(path).context("open host database")?;
        conn.busy_timeout(Duration::from_secs(5))?;
        conn.pragma_update(None, "foreign_keys", true)?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "synchronous", "FULL")?;
        conn.pragma_update(None, "cache_size", -2048)?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let version: i64 = tx.pragma_query_value(None, "user_version", |row| row.get(0))?;
        match version {
            0 => {
                let empty: bool = tx.query_row(
                    "SELECT NOT EXISTS (SELECT 1 FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%')",
                    [], |row| row.get(0),
                )?;
                ensure!(empty, "refusing to initialize an unknown database");
                tx.execute_batch(include_str!("../migrations/001_host.sql"))?;
            }
            1 | 2 => (),
            other => bail!("unsupported host database version {other}"),
        }
        if version < 2 {
            tx.execute_batch(include_str!("../migrations/002_bot_avatars.sql"))?;
            tx.pragma_update(None, "user_version", 2)?;
        }
        tx.commit()?;
        Ok(Self { conn })
    }

    fn write(&mut self) -> Result<Transaction<'_>> {
        Ok(self
            .conn
            .transaction_with_behavior(TransactionBehavior::Immediate)?)
    }
}

fn now_ms() -> Result<i64> {
    Ok(SystemTime::now()
        .duration_since(UNIX_EPOCH)?
        .as_millis()
        .try_into()?)
}

fn checked_id(id: i64) -> Result<()> {
    ensure!(
        (1..=MAX_SAFE_INTEGER).contains(&id),
        "expected a positive safe integer"
    );
    Ok(())
}

fn check_text(value: &str, field: &str, limit: usize) -> Result<()> {
    ensure!(
        !value.trim().is_empty() && value.len() <= limit && !value.contains('\0'),
        "invalid {field}"
    );
    Ok(())
}
