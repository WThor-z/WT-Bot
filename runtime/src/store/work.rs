use super::*;

const SELECT_WORK: &str = "SELECT w.*, c.config_json
    FROM works w JOIN bot_versions c ON c.bot_id=w.bot_id AND c.version=w.config_version";

impl Store {
    pub fn work(&self, id: &str) -> Result<Work> {
        find_work(&self.conn, id)
    }

    pub fn by_request(&self, device_id: &str, request_id: &str) -> Result<Option<Work>> {
        by_request(&self.conn, device_id, request_id)
    }

    pub fn next_seq(&self, bot_id: &str, device_id: &str) -> Result<i64> {
        next_seq(&self.conn, &discussion(&self.conn, bot_id)?, device_id)
    }

    /// Recovery uses this lookup even when the session is outside the ready page.
    pub fn head(&self, session_id: &str) -> Result<Option<Work>> {
        let mut stmt = self.conn.prepare_cached(&format!(
            "{SELECT_WORK} WHERE w.work_id=COALESCE(
                (SELECT work_id FROM works WHERE session_id=?1 AND state IN ('dispatching','admitted')),
                (SELECT work_id FROM works WHERE session_id=?1 AND state='queued' ORDER BY position LIMIT 1)
             ) AND w.role='chat'"
        ))?;
        Ok(stmt.query_row([session_id], read_work).optional()?)
    }

    pub fn latest(&self, session_id: &str) -> Result<Option<Work>> {
        Ok(self.conn.prepare_cached(&format!(
            "{SELECT_WORK} WHERE w.discussion_id=(SELECT discussion_id FROM sessions WHERE session_id=?1)
             AND w.session_id=?1 AND w.role='chat' ORDER BY w.position DESC LIMIT 1"
        ))?.query_row([session_id], read_work).optional()?)
    }

    /// Exclusive position cursor. Continue from the smallest returned position.
    pub fn history(&self, bot_id: &str, before: Option<i64>, limit: usize) -> Result<Vec<Work>> {
        let discussion_id = discussion(&self.conn, bot_id)?;
        self.page(
            "WHERE w.discussion_id=?1 AND w.role='chat' AND w.position<?2
                   ORDER BY w.position DESC LIMIT ?3",
            params![
                discussion_id,
                before.unwrap_or(i64::MAX),
                limit.min(MAX_PAGE) as i64
            ],
        )
    }

    /// Latest durable snapshots in revision order; a work can recur across pages.
    pub fn changes(&self, bot_id: &str, after: i64, limit: usize) -> Result<Vec<Work>> {
        let discussion_id = discussion(&self.conn, bot_id)?;
        self.page(
            "WHERE w.discussion_id=?1 AND w.role='chat' AND w.revision>?2
                   ORDER BY w.revision LIMIT ?3",
            params![discussion_id, after, limit.min(MAX_PAGE) as i64],
        )
    }

    /// Return only the head of each private chat, including uncertain submissions.
    pub fn ready(&self, limit: usize) -> Result<Vec<Work>> {
        self.page(
            "JOIN sessions s ON s.session_id=w.session_id
             WHERE w.role='chat' AND w.state IN ('queued','dispatching','admitted')
               AND s.blocked_reason IS NULL AND (s.retry_at_ms IS NULL OR s.retry_at_ms<=?1)
               AND (w.state<>'queued' OR (
                 NOT EXISTS (SELECT 1 FROM works i WHERE i.session_id=w.session_id
                             AND i.state IN ('dispatching','admitted'))
                 AND NOT EXISTS (SELECT 1 FROM works q WHERE q.session_id=w.session_id
                                 AND q.state='queued' AND q.position<w.position)))
             ORDER BY w.received_at_ms, w.work_id LIMIT ?2",
            params![now_ms()?, limit.min(MAX_PAGE) as i64],
        )
    }

    fn page(&self, query: &str, params: impl rusqlite::Params) -> Result<Vec<Work>> {
        let mut stmt = self
            .conn
            .prepare_cached(&format!("{SELECT_WORK} {query}"))?;
        let mut rows = stmt.query(params)?;
        let mut page = Vec::new();
        let mut bytes = 0;
        while let Some(row) = rows.next()? {
            for name in ["config_json", "input_json", "reply_json"] {
                bytes += row
                    .get_ref(name)?
                    .as_bytes_or_null()?
                    .map_or(0, <[u8]>::len);
            }
            if bytes > MAX_PAGE_BYTES {
                ensure!(!page.is_empty(), "oversized work in database");
                break;
            }
            page.push(read_work(row)?);
        }
        Ok(page)
    }
}

fn discussion(conn: &Connection, bot_id: &str) -> Result<String> {
    conn.query_row(
        "SELECT discussion_id FROM discussions WHERE bot_id=?1",
        [bot_id],
        |r| r.get(0),
    )
    .context("unknown bot")
}

fn next_seq(conn: &Connection, discussion_id: &str, device_id: &str) -> Result<i64> {
    let seq = conn.query_row(
        "SELECT IFNULL(MAX(sender_seq),0)+1 FROM works
        WHERE discussion_id=?1 AND device_id=?2",
        params![discussion_id, device_id],
        |r| r.get(0),
    )?;
    checked_id(seq)?;
    Ok(seq)
}

fn by_request(conn: &Connection, device_id: &str, request_id: &str) -> Result<Option<Work>> {
    Ok(conn
        .prepare_cached(&format!(
            "{SELECT_WORK} WHERE w.device_id=?1 AND w.request_id=?2"
        ))?
        .query_row(params![device_id, request_id], read_work)
        .optional()?)
}

fn find_work(conn: &Connection, id: &str) -> Result<Work> {
    conn.prepare_cached(&format!(
        "{SELECT_WORK} WHERE w.work_id=?1 AND w.role='chat'"
    ))?
    .query_row([id], read_work)
    .context("unknown chat work")
}

fn read_work(row: &Row<'_>) -> rusqlite::Result<Work> {
    fn parse(json: &str) -> rusqlite::Result<Value> {
        serde_json::from_str(json).map_err(|e| {
            rusqlite::Error::FromSqlConversionFailure(0, rusqlite::types::Type::Text, Box::new(e))
        })
    }
    Ok(Work {
        work_id: row.get("work_id")?,
        discussion_id: row.get("discussion_id")?,
        session_id: row.get("session_id")?,
        bot_id: row.get("bot_id")?,
        device_id: row.get("device_id")?,
        request_id: row.get("request_id")?,
        position: row.get("position")?,
        revision: row.get("revision")?,
        sender_seq: row.get("sender_seq")?,
        config_version: row.get("config_version")?,
        received_at_ms: row.get("received_at_ms")?,
        state: row.get("state")?,
        stop_requested: row.get("stop_requested")?,
        submission_id: row.get("submission_id")?,
        answer_id: row.get("answer_id")?,
        finished_at_ms: row.get("finished_at_ms")?,
        config: parse(row.get_ref("config_json")?.as_str()?)?,
        input: parse(row.get_ref("input_json")?.as_str()?)?,
        reply: row
            .get_ref("reply_json")?
            .as_str_or_null()?
            .map(parse)
            .transpose()?,
        reason: row.get("reason")?,
        stop_reason: row.get("stop_reason")?,
    })
}

impl Store {
    pub fn send(
        &mut self,
        bot_id: &str,
        device_id: &str,
        request_id: &str,
        sender_seq: i64,
        input: &Value,
    ) -> Result<Work> {
        self.receive(bot_id, device_id, request_id, sender_seq, input, false)
    }

    /// A withdrawal can race the original send. Reserve its sequence even if it arrives first.
    pub fn withdraw(
        &mut self,
        bot_id: &str,
        device_id: &str,
        request_id: &str,
        sender_seq: i64,
        input: &Value,
    ) -> Result<Work> {
        self.receive(bot_id, device_id, request_id, sender_seq, input, true)
    }

    fn receive(
        &mut self,
        bot_id: &str,
        device_id: &str,
        request_id: &str,
        sender_seq: i64,
        input: &Value,
        withdrawn: bool,
    ) -> Result<Work> {
        check_text(device_id, "device ID", 256)?;
        check_text(request_id, "request ID", 256)?;
        checked_id(sender_seq)?;
        validate_input(input)?;
        let tx = self.write()?;
        if let Some(old) = by_request(&tx, device_id, request_id)? {
            ensure!(
                old.bot_id == bot_id && old.sender_seq == sender_seq && old.input == *input,
                "request conflict"
            );
            let work = if withdrawn { stop(&tx, old)? } else { old };
            tx.commit()?;
            return Ok(work);
        }
        let discussion_id = discussion(&tx, bot_id)?;
        let expected = next_seq(&tx, &discussion_id, device_id)?;
        ensure!(sender_seq == expected, "expected senderSeq {expected}");
        let (session_id, config_version): (String, i64) = tx
            .query_row(
                "SELECT s.session_id, c.version FROM sessions s
             JOIN bots b ON b.bot_id=?1 JOIN bot_versions c ON c.bot_id=b.bot_id
             WHERE s.discussion_id=?2 AND s.role='chat' AND b.enabled=1 AND (?3 OR s.blocked_reason IS NULL)
             ORDER BY c.version DESC LIMIT 1",
                params![bot_id, discussion_id, withdrawn],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .context("bot disabled, session blocked or missing configuration")?;
        if !withdrawn {
            let (total, local, device): (i64, i64, i64) = tx.query_row(
                "SELECT COUNT(*), COUNT(*) FILTER (WHERE session_id=?1), COUNT(*) FILTER (WHERE device_id=?2)
                 FROM works WHERE role='chat' AND state IN ('queued','dispatching','admitted')",
                params![session_id, device_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )?;
            ensure!(
                total < MAX_PENDING && local < MAX_PER_SESSION && device < MAX_PER_DEVICE,
                "pending work limit reached"
            );
        }
        let revision = next_revision(&tx, &discussion_id)?;
        let id = Uuid::new_v4().to_string();
        tx.execute(
            "INSERT INTO works (work_id,discussion_id,bot_id,session_id,config_version,
            role,device_id,request_id,sender_seq,input_json,position,revision,state,received_at_ms,
            stop_requested,reason,finished_at_ms)
            VALUES (?1,?2,?3,?4,?5,'chat',?6,?7,?8,?9,?10,?10,
                IIF(?12,'stopped','queued'),?11,?12,IIF(?12,'withdrawn',NULL),IIF(?12,?11,NULL))",
            params![
                id,
                discussion_id,
                bot_id,
                session_id,
                config_version,
                device_id,
                request_id,
                sender_seq,
                serde_json::to_string(input)?,
                revision,
                now_ms()?,
                withdrawn
            ],
        )?;
        let work = find_work(&tx, &id)?;
        tx.commit()?;
        Ok(work)
    }

    pub fn request_stop(&mut self, work_id: &str) -> Result<Work> {
        let tx = self.write()?;
        let work = stop(&tx, find_work(&tx, work_id)?)?;
        tx.commit()?;
        Ok(work)
    }

    /// An open/configuration error can precede the very first binding.
    /// Call only when the supervisor knows this work has never been submitted.
    pub fn reject_queued(&mut self, work_id: &str, epoch: i64, reason: &str) -> Result<Work> {
        check_text(reason, "rejection reason", 1024)?;
        let tx = self.write()?;
        let mut work = current_work(&tx, work_id, epoch, false)?;
        if work.state == "queued" {
            check_head(&tx, &work)?;
            work.state = "failed".into();
            work.reason = Some(reason.to_owned());
            work.finished_at_ms = Some(now_ms()?);
            persist(&tx, &mut work)?;
        } else {
            ensure!(
                work.submission_id.is_none()
                    && ((work.state == "stopped" && work.reason.as_deref() == Some("withdrawn"))
                        || (work.state == "failed" && work.reason.as_deref() == Some(reason))),
                "work already dispatched or conflicting result"
            );
        }
        tx.commit()?;
        Ok(work)
    }

    pub fn claim(&mut self, work_id: &str, epoch: i64) -> Result<Work> {
        let tx = self.write()?;
        let mut work = current_work(&tx, work_id, epoch, true)?;
        check_head(&tx, &work)?;
        work.state = "dispatching".into();
        persist(&tx, &mut work)?;
        tx.commit()?;
        Ok(work)
    }

    pub fn admit(&mut self, work_id: &str, epoch: i64, submission_id: i64) -> Result<Work> {
        checked_id(submission_id)?;
        let tx = self.write()?;
        let mut work = current_work(&tx, work_id, epoch, true)?;
        if work.state == "dispatching" {
            work.submission_id = Some(submission_id);
            work.state = "admitted".into();
            persist(&tx, &mut work)?;
        } else {
            ensure!(
                work.submission_id == Some(submission_id),
                "unexpected submission ID or work state"
            );
        }
        tx.commit()?;
        Ok(work)
    }

    pub fn settle(&mut self, work_id: &str, epoch: i64, terminal: Terminal) -> Result<Work> {
        let tx = self.write()?;
        let mut work = current_work(&tx, work_id, epoch, true)?;
        let (state, submission_id, answer_id, reply, stop_reason, reason) = match terminal {
            Terminal::Done {
                submission_id,
                answer_id,
                output,
                stop_reason,
            } => {
                checked_id(answer_id)?;
                check_text(&stop_reason, "stop reason", 1024)?;
                (
                    "done",
                    Some(submission_id),
                    Some(answer_id),
                    Some(output),
                    Some(stop_reason),
                    None,
                )
            }
            Terminal::Stopped {
                submission_id,
                reason,
                partial,
            } => {
                check_text(&reason, "stop detail", 1024)?;
                ("stopped", submission_id, None, partial, None, Some(reason))
            }
            Terminal::Failed {
                submission_id,
                reason,
            } => {
                check_text(&reason, "failure detail", 1024)?;
                ("failed", submission_id, None, None, None, Some(reason))
            }
        };
        if let Some(id) = submission_id {
            checked_id(id)?;
        }
        if let Some(ref body) = reply {
            validate_reply(body)?;
        }
        if work.finished_at_ms.is_some() {
            ensure!(
                work.state == state
                    && work.submission_id == submission_id
                    && work.answer_id == answer_id
                    && work.reply == reply
                    && work.stop_reason == stop_reason
                    && work.reason == reason,
                "conflicting terminal result"
            );
        } else {
            ensure!(
                work.state == "dispatching" || work.state == "admitted",
                "work has not been dispatched"
            );
            ensure!(
                work.submission_id.is_none() || work.submission_id == submission_id,
                "submission mismatch"
            );
            work.state = state.into();
            work.submission_id = submission_id;
            work.answer_id = answer_id;
            work.reply = reply;
            work.stop_reason = stop_reason;
            work.reason = reason;
            work.finished_at_ms = Some(now_ms()?);
            persist(&tx, &mut work)?;
        }
        tx.commit()?;
        Ok(work)
    }
}

fn next_revision(tx: &Transaction<'_>, discussion_id: &str) -> Result<i64> {
    let revision = tx.query_row(
        "UPDATE discussions SET revision=revision+1
        WHERE discussion_id=?1 RETURNING revision",
        [discussion_id],
        |r| r.get(0),
    )?;
    checked_id(revision)?;
    Ok(revision)
}

fn check_head(tx: &Transaction<'_>, work: &Work) -> Result<()> {
    ensure!(work.state == "queued", "work is not queued");
    let ready: bool = tx.query_row(
            "SELECT NOT EXISTS (SELECT 1 FROM works WHERE session_id=?1 AND state IN ('dispatching','admitted'))
                AND NOT EXISTS (SELECT 1 FROM works WHERE session_id=?1 AND state='queued' AND position<?2)",
            params![work.session_id,work.position], |row| row.get(0))?;
    ensure!(ready, "another work is ahead of this work");
    Ok(())
}

/// The epoch test and the subsequent update share one IMMEDIATE transaction.
fn current_work(tx: &Transaction<'_>, id: &str, epoch: i64, require_binding: bool) -> Result<Work> {
    let work = find_work(tx, id)?;
    let current: bool = tx.query_row(
        "SELECT EXISTS (SELECT 1 FROM sessions WHERE session_id=?1
        AND epoch=?2 AND needs_check=1 AND (NOT ?4 OR conversation_id IS NOT NULL) AND blocked_reason IS NULL
        AND (retry_at_ms IS NULL OR retry_at_ms<=?3))",
        params![work.session_id, epoch, now_ms()?, require_binding],
        |r| r.get(0),
    )?;
    ensure!(current, "stale, closed or unbound session");
    Ok(work)
}

fn stop(tx: &Transaction<'_>, mut work: Work) -> Result<Work> {
    if !work.stop_requested && work.finished_at_ms.is_none() {
        work.stop_requested = true;
        if work.state == "queued" {
            work.state = "stopped".into();
            work.reason = Some("withdrawn".into());
            work.finished_at_ms = Some(now_ms()?);
        }
        persist(tx, &mut work)?;
    }
    Ok(work)
}

fn persist(tx: &Transaction<'_>, work: &mut Work) -> Result<()> {
    work.revision = next_revision(tx, &work.discussion_id)?;
    let changed = tx.execute(
        "UPDATE works SET revision=?2, state=?3, stop_requested=?4, submission_id=?5,
            answer_id=?6, reply_json=?7, stop_reason=?8, reason=?9, finished_at_ms=?10
         WHERE work_id=?1",
        params![
            work.work_id,
            work.revision,
            work.state,
            work.stop_requested,
            work.submission_id,
            work.answer_id,
            work.reply.as_ref().map(serde_json::to_string).transpose()?,
            work.stop_reason,
            work.reason,
            work.finished_at_ms
        ],
    )?;
    ensure!(changed == 1, "missing work");
    Ok(())
}

fn validate_input(input: &Value) -> Result<()> {
    let object = input.as_object().context("expected text input")?;
    ensure!(
        object.keys().all(|k| k == "text" || k == "files")
            && object
                .get("files")
                .is_none_or(|v| v.as_array().is_some_and(Vec::is_empty)),
        "only plain text is supported"
    );
    check_text(
        input["text"].as_str().context("expected input text")?,
        "input text",
        MAX_INPUT_BYTES,
    )?;
    ensure!(
        serde_json::to_vec(input)?.len() <= MAX_INPUT_BYTES,
        "input too large"
    );
    Ok(())
}

fn validate_reply(body: &Value) -> Result<()> {
    ensure!(crate::inline_reply(body), "expected inline text reply");
    ensure!(
        serde_json::to_vec(body)?.len() <= MAX_REPLY_BYTES,
        "reply too large"
    );
    Ok(())
}
