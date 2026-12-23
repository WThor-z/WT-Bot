use super::*;

impl Store {
    pub fn session(&self, session_id: &str) -> Result<Session> {
        Ok(self.conn.query_row(
            "SELECT * FROM sessions WHERE session_id=?1 AND role='chat'",
            [session_id],
            read_session,
        )?)
    }

    /// Used on startup or lost ownership. Live sessions also keep needs_check.
    pub fn recoverable(&self, limit: usize) -> Result<Vec<Session>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT * FROM sessions
             WHERE role='chat' AND blocked_reason IS NULL
               AND (needs_check=1 OR wake_at_ms IS NOT NULL OR retry_at_ms IS NOT NULL)
               AND (needs_check=1 OR wake_at_ms<=?1 OR retry_at_ms<=?1)
               AND (retry_at_ms IS NULL OR retry_at_ms<=?1)
             ORDER BY session_id LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![now_ms()?, limit.min(MAX_PAGE) as i64], read_session)?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// Retry backoff takes precedence over an already expired wake-up.
    pub fn next_due(&self) -> Result<Option<i64>> {
        Ok(self.conn.query_row(
            "SELECT MIN(due) FROM (
                SELECT MIN(retry_at_ms) AS due FROM sessions
                WHERE role='chat' AND blocked_reason IS NULL AND retry_at_ms IS NOT NULL
                UNION ALL
                SELECT MIN(wake_at_ms) FROM sessions
                WHERE role='chat' AND blocked_reason IS NULL AND retry_at_ms IS NULL AND wake_at_ms IS NOT NULL
            )", [], |r| r.get(0))?)
    }

    /// The supervisor must first fence off the previous writer. Epochs only reject late callbacks.
    pub fn open_session(&mut self, session_id: &str) -> Result<Session> {
        self.conn
            .query_row(
                "UPDATE sessions SET epoch=epoch+1, needs_check=1, retry_at_ms=NULL
             WHERE session_id=?1 AND role='chat' AND blocked_reason IS NULL
               AND (retry_at_ms IS NULL OR retry_at_ms<=?2) AND epoch<?3 RETURNING *",
                params![session_id, now_ms()?, MAX_SAFE_INTEGER],
                read_session,
            )
            .context("session unavailable for opening")
    }

    pub fn bind_session(
        &mut self,
        session_id: &str,
        epoch: i64,
        conversation_id: i64,
    ) -> Result<()> {
        checked_id(conversation_id)?;
        self.update_session(
            session_id,
            epoch,
            "conversation_id=?3",
            conversation_id,
            " AND (conversation_id IS NULL OR conversation_id=?3)",
        )
    }

    pub fn save_wake(
        &mut self,
        session_id: &str,
        epoch: i64,
        wake_at_ms: Option<i64>,
    ) -> Result<()> {
        check_time(wake_at_ms)?;
        self.update_session(session_id, epoch, "wake_at_ms=?3", wake_at_ms, "")
    }

    pub fn close_session(
        &mut self,
        session_id: &str,
        epoch: i64,
        wake_at_ms: Option<i64>,
    ) -> Result<()> {
        check_time(wake_at_ms)?;
        self.update_session(
            session_id,
            epoch,
            "wake_at_ms=?3, needs_check=0, failures=0, retry_at_ms=NULL",
            wake_at_ms,
            "",
        )
    }

    pub fn defer_session(&mut self, session_id: &str, epoch: i64, retry_at_ms: i64) -> Result<()> {
        check_time(Some(retry_at_ms))?;
        self.update_session(
            session_id,
            epoch,
            "retry_at_ms=?3, failures=failures+1",
            retry_at_ms,
            "",
        )
    }

    pub fn clear_failures(&mut self, session_id: &str, epoch: i64) -> Result<()> {
        self.update_session(session_id, epoch, "retry_at_ms=NULL, failures=?3", 0, "")
    }

    pub fn block_session(&mut self, session_id: &str, epoch: i64, reason: &str) -> Result<()> {
        check_text(reason, "blocked reason", 1024)?;
        self.update_session(session_id, epoch, "blocked_reason=?3", reason, "")
    }

    /// Manual retry after the operator restores the original Pi database.
    /// Neither identity nor the durable submission is reset.
    pub fn retry_blocked(&mut self, bot_id: &str) -> Result<()> {
        let count = self.conn.execute(
            "UPDATE sessions SET blocked_reason=NULL, retry_at_ms=NULL, needs_check=1
             WHERE role='chat' AND blocked_reason IS NOT NULL AND discussion_id=(
                SELECT discussion_id FROM discussions WHERE bot_id=?1
             )",
            [bot_id],
        )?;
        ensure!(count == 1, "no blocked private chat for this bot");
        Ok(())
    }

    fn update_session(
        &mut self,
        id: &str,
        epoch: i64,
        change: &'static str,
        value: impl rusqlite::ToSql,
        condition: &'static str,
    ) -> Result<()> {
        let sql = format!(
            "UPDATE sessions SET {change}
            WHERE session_id=?1 AND epoch=?2 AND needs_check=1
            AND role='chat' AND blocked_reason IS NULL{condition}"
        );
        let changed = self
            .conn
            .prepare_cached(&sql)?
            .execute(params![id, epoch, value])?;
        ensure!(
            changed == 1,
            "stale session, blocked session or conversation mismatch"
        );
        Ok(())
    }
}

fn check_time(time: Option<i64>) -> Result<()> {
    ensure!(
        time.is_none_or(|t| (0..=MAX_SAFE_INTEGER).contains(&t)),
        "invalid timestamp"
    );
    Ok(())
}

fn read_session(row: &Row<'_>) -> rusqlite::Result<Session> {
    Ok(Session {
        session_id: row.get("session_id")?,
        discussion_id: row.get("discussion_id")?,
        epoch: row.get("epoch")?,
        failures: row.get("failures")?,
        conversation_id: row.get("conversation_id")?,
        wake_at_ms: row.get("wake_at_ms")?,
        retry_at_ms: row.get("retry_at_ms")?,
        needs_check: row.get("needs_check")?,
        blocked_reason: row.get("blocked_reason")?,
    })
}
