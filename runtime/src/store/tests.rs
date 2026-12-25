use super::*;
use serde_json::json;

fn config() -> Value {
    json!({"provider":"example","modelId":"m1","credentialRef":"key","workspaceId":"default",
           "instructions":"","tools":[],"extensions":[]})
}

fn chat() -> Result<Store> {
    let mut db = Store::open(Path::new(":memory:"))?;
    db.create_bot("bot", &config())?;
    Ok(db)
}

fn message(db: &mut Store, n: i64) -> Result<Work> {
    db.send(
        "bot",
        "phone",
        &format!("msg-{n}"),
        n,
        &json!({"text":"hello"}),
    )
}

fn open_bound(db: &mut Store, w: &Work) -> Result<i64> {
    let session = db.open_session(&w.session_id)?;
    db.bind_session(&w.session_id, session.epoch, 42)?;
    Ok(session.epoch)
}

fn done(submission_id: i64) -> Terminal {
    Terminal::Done {
        submission_id,
        answer_id: 8,
        output: json!({"kind":"inline","text":"ok"}),
        stop_reason: "stop".into(),
    }
}

#[test]
fn file_reopen_keeps_configuration_session_and_unconfirmed_submission() -> Result<()> {
    let root = tempfile::tempdir()?;
    let path = root.path().join("host.sqlite");
    let mut db = Store::open(&path)?;
    db.create_bot("bot", &config())?;
    db.create_bot("bot", &config())?;
    let first = message(&mut db, 1)?;
    assert_eq!(first.config["botId"], "bot");
    assert_eq!(first.config["version"], 1);
    assert!(serde_json::to_value(&first)?.get("config").is_none());
    let mut next = config();
    next["modelId"] = json!("m2");
    assert!(db.create_bot("bot", &next).is_err());
    next["version"] = json!(2);
    assert_eq!(db.update_bot("bot", &next)?, 2);
    assert_eq!(db.update_bot("bot", &next)?, 2);
    let second = message(&mut db, 2)?;
    assert_eq!(first.session_id, second.session_id);
    assert_eq!(first.discussion_id, second.discussion_id);
    assert_eq!(second.config_version, 2);
    assert_eq!(second.config["modelId"], "m2");
    let old = open_bound(&mut db, &first)?;
    let dispatching = db.claim(&first.work_id, old)?;
    drop(db);

    let mut db = Store::open(&path)?;
    assert_eq!(
        db.conn
            .pragma_query_value(None, "journal_mode", |r| r.get::<_, String>(0))?,
        "wal"
    );
    assert_eq!(
        db.conn
            .pragma_query_value(None, "foreign_keys", |r| r.get::<_, i32>(0))?,
        1
    );
    assert_eq!(
        db.conn
            .pragma_query_value(None, "synchronous", |r| r.get::<_, i32>(0))?,
        2
    );
    assert_eq!(db.ready(8)?, std::slice::from_ref(&dispatching));
    assert_eq!(db.recoverable(8)?.len(), 1);
    assert_eq!(db.work(&first.work_id)?.config["modelId"], "m1");
    assert_eq!(db.latest(&first.session_id)?, Some(second.clone()));
    assert_eq!(message(&mut db, 1)?, dispatching);
    let session = db.open_session(&first.session_id)?;
    assert_eq!(session.conversation_id, Some(42));
    assert_eq!(session.epoch, old + 1);
    assert!(
        db.bind_session(&session.session_id, session.epoch, 43)
            .is_err()
    );
    db.bind_session(&session.session_id, session.epoch, 42)?;
    assert!(db.admit(&first.work_id, old, 1).is_err());
    assert!(db.settle(&first.work_id, old, done(1)).is_err());
    assert!(db.close_session(&session.session_id, old, None).is_err());
    let result = db.settle(&first.work_id, session.epoch, done(1))?;
    assert_eq!(result.state, "done");
    assert_eq!(db.admit(&first.work_id, session.epoch, 1)?, result);
    assert_eq!(db.ready(10)?, [second]);
    Ok(())
}

#[test]
fn identity_sequence_scope_and_rollback() -> Result<()> {
    let mut db = chat()?;
    db.create_bot("other", &config())?;
    assert_eq!(db.list_bots(None)?, ["bot", "other"]);
    assert_eq!(db.next_seq("bot", "phone")?, 1);
    assert!(
        message(&mut db, 2)
            .unwrap_err()
            .to_string()
            .contains("expected senderSeq 1")
    );
    let a = message(&mut db, 1)?;
    assert_eq!(message(&mut db, 1)?, a);
    assert_eq!(db.by_request("phone", "msg-1")?, Some(a.clone()));
    assert!(db.send("other", "phone", "msg-1", 1, &a.input).is_err());
    assert!(db.send("bot", "phone", "msg-1", 2, &a.input).is_err());
    assert!(
        db.send("bot", "phone", "msg-1", 1, &json!({"text":" hello"}))
            .is_err()
    );
    assert!(db.send("bot", "phone", "msg-2", 1, &a.input).is_err());
    let b = db.send("bot", "tablet", "msg-1", 1, &a.input)?;
    assert_eq!(b.position, 2);
    let other = db.send("other", "phone", "other-1", 1, &a.input)?;
    assert_eq!(other.position, 1);
    assert_ne!(a.session_id, other.session_id);
    db.conn.execute_batch("CREATE TRIGGER test_fail BEFORE INSERT ON works BEGIN SELECT RAISE(ABORT,'full disk'); END;")?;
    assert!(message(&mut db, 2).is_err());
    assert_eq!(db.next_seq("bot", "phone")?, 2);
    db.conn.execute_batch("DROP TRIGGER test_fail;")?;
    assert_eq!(message(&mut db, 2)?.position, 3);
    Ok(())
}

#[test]
fn a_stop_is_intent_until_pi_reports_the_result() -> Result<()> {
    let mut db = chat()?;
    let a = message(&mut db, 1)?;
    let b = message(&mut db, 2)?;
    let c = message(&mut db, 3)?;
    let s = db.open_session(&a.session_id)?;
    assert!(db.claim(&a.work_id, s.epoch).is_err());
    db.bind_session(&a.session_id, s.epoch, 3)?;
    assert!(db.claim(&b.work_id, s.epoch).is_err());
    assert!(db.settle(&a.work_id, s.epoch, done(10)).is_err());
    let queued_stop = db.request_stop(&b.work_id)?;
    assert_eq!(queued_stop.reason.as_deref(), Some("withdrawn"));
    assert_eq!(queued_stop.state, "stopped");
    db.claim(&a.work_id, s.epoch)?;
    assert!(db.claim(&c.work_id, s.epoch).is_err());
    let stopping = db.request_stop(&a.work_id)?;
    assert_eq!(stopping.state, "dispatching");
    assert!(stopping.stop_requested);
    assert_eq!(db.request_stop(&a.work_id)?, stopping);
    let admitted = db.admit(&a.work_id, s.epoch, 10)?;
    assert_eq!(db.admit(&a.work_id, s.epoch, 10)?, admitted);
    assert!(db.settle(&a.work_id, s.epoch, done(11)).is_err());
    assert!(
        db.settle(
            &a.work_id,
            s.epoch,
            Terminal::Failed {
                submission_id: None,
                reason: "oops".into()
            }
        )
        .is_err()
    );
    let completed = db.settle(&a.work_id, s.epoch, done(10))?;
    assert!(completed.stop_requested);
    assert_eq!(completed.state, "done");
    assert_eq!(db.settle(&a.work_id, s.epoch, done(10))?, completed);
    assert_eq!(db.request_stop(&a.work_id)?, completed);
    assert!(
        db.settle(
            &a.work_id,
            s.epoch,
            Terminal::Stopped {
                submission_id: Some(10),
                reason: "aborted".into(),
                partial: None
            }
        )
        .is_err()
    );
    assert_eq!(message(&mut db, 1)?, completed);
    assert_eq!(db.ready(8)?, std::slice::from_ref(&c));
    db.claim(&c.work_id, s.epoch)?;
    assert!(db.admit(&c.work_id, s.epoch, 10).is_err());
    db.request_stop(&c.work_id)?;
    let stopped = db.settle(
        &c.work_id,
        s.epoch,
        Terminal::Stopped {
            submission_id: Some(12),
            reason: "aborted".into(),
            partial: Some(json!({"kind":"inline","text":"par"})),
        },
    )?;
    assert_eq!(stopped.reply.unwrap()["text"], "par");
    assert_eq!(stopped.state, "stopped");
    assert!(db.ready(8)?.is_empty());
    Ok(())
}

#[test]
fn early_withdrawal_and_separate_position_revision_cursors() -> Result<()> {
    let mut db = chat()?;
    let a = db.withdraw("bot", "phone", "msg-1", 1, &json!({"text":"hello"}))?;
    assert_eq!(message(&mut db, 1)?, a);
    assert_eq!(a.state, "stopped");
    assert!(db.ready(8)?.is_empty());
    let b = message(&mut db, 2)?;
    let c = message(&mut db, 3)?;
    let stopped = db.withdraw("bot", "phone", "msg-2", 2, &b.input)?;
    assert_eq!(stopped.position, b.position);
    assert_eq!(stopped.revision, 4);
    let d = message(&mut db, 4)?;
    assert_eq!(d.position, 5);
    assert_eq!(db.history("bot", None, 2)?, [d.clone(), c.clone()]);
    assert_eq!(
        db.history("bot", Some(c.position), 2)?,
        [stopped.clone(), a]
    );
    assert_eq!(
        db.changes("bot", c.revision, 1)?,
        std::slice::from_ref(&stopped)
    );
    assert_eq!(
        db.changes("bot", stopped.revision, 8)?,
        std::slice::from_ref(&d)
    );
    assert!(db.changes("bot", d.revision, 1)?.is_empty());
    let epoch = open_bound(&mut db, &c)?;
    db.claim(&c.work_id, epoch)?;
    let failed = db.settle(
        &c.work_id,
        epoch,
        Terminal::Failed {
            submission_id: Some(2),
            reason: "missing_model".into(),
        },
    )?;
    assert_eq!(failed.state, "failed");
    assert_eq!(db.ready(10)?, [d]);
    Ok(())
}

#[test]
fn recovery_deadlines_stale_updates_and_isolation() -> Result<()> {
    let mut db = chat()?;
    let a = message(&mut db, 1)?;
    let id = &a.session_id;
    let epoch = open_bound(&mut db, &a)?;
    let future = now_ms()? + 86_400_000;
    db.save_wake(id, epoch, Some(0))?;
    db.defer_session(id, epoch, future)?;
    assert_eq!(db.session(id)?.failures, 1);
    assert_eq!(db.next_due()?, Some(future));
    assert!(db.open_session(id).is_err());
    assert!(db.ready(8)?.is_empty());
    assert!(db.recoverable(8)?.is_empty());
    db.clear_failures(id, epoch)?;
    assert_eq!(db.next_due()?, Some(0));
    db.close_session(id, epoch, None)?;
    assert!(db.recoverable(8)?.is_empty());
    assert!(db.claim(&a.work_id, epoch).is_err());
    assert!(db.save_wake(id, epoch, Some(1)).is_err());
    let active = open_bound(&mut db, &a)?;
    db.close_session(id, active, Some(1))?;
    assert_eq!(db.recoverable(8)?.len(), 1);
    let current = open_bound(&mut db, &a)?;
    db.block_session(id, current, "conversation missing")?;
    assert!(db.open_session(id).is_err());
    assert_eq!(db.next_due()?, None);
    assert!(db.recoverable(8)?.is_empty());
    db.create_bot("other", &config())?;
    let other = db.send("other", "phone", "other", 1, &a.input)?;
    assert_eq!(db.ready(1)?, [other]);
    Ok(())
}

#[test]
fn quotas_do_not_hide_retries_or_starve_another_chat() -> Result<()> {
    let mut db = chat()?;
    let a = message(&mut db, 1)?;
    for n in 2..=MAX_PER_SESSION {
        message(&mut db, n)?;
    }
    assert!(message(&mut db, MAX_PER_SESSION + 1).is_err());
    assert_eq!(message(&mut db, 1)?, a);
    db.create_bot("other", &config())?;
    db.send("other", "phone", "other", 1, &a.input)?;
    assert_eq!(db.ready(2)?.len(), 2);
    assert_eq!(db.history("bot", None, usize::MAX)?.len(), MAX_PAGE);
    db.request_stop(&a.work_id)?;
    message(&mut db, MAX_PER_SESSION + 1)?;
    Ok(())
}

#[test]
fn validate_fields_and_limit_bytes_even_for_small_pages() -> Result<()> {
    let mut db = chat()?;
    let mut invalid = config();
    invalid["apiKey"] = json!("example");
    assert!(db.create_bot("other", &invalid).is_err());
    for input in [
        json!({"text":" "}),
        json!({"text":"hi","files":[{"fileId":"abc"}]}),
        json!({"text":"a".repeat(MAX_INPUT_BYTES)}),
    ] {
        assert!(db.send("bot", "d", "r", 1, &input).is_err());
    }
    let input = json!({"text":"a".repeat(MAX_INPUT_BYTES-20)});
    for n in 1..=17 {
        db.send("bot", "d", &n.to_string(), n, &input)?;
    }
    let page = db.history("bot", None, 100)?;
    assert!(!page.is_empty() && page.len() < 17);
    assert_eq!(
        db.history("bot", Some(page.last().unwrap().position), 100)?
            .len(),
        17 - page.len()
    );
    Ok(())
}

#[test]
fn migration_rejects_unrecognized_databases() -> Result<()> {
    let root = tempfile::tempdir()?;
    let path = root.path().join("unknown.sqlite");
    Connection::open(&path)?.execute_batch("CREATE TABLE unrelated (x INTEGER);")?;
    assert!(Store::open(&path).is_err());
    Connection::open(&path)?.execute_batch("PRAGMA user_version=88;")?;
    assert!(Store::open(&path).is_err());
    Ok(())
}

#[test]
fn reject_before_binding_verifies_queue_head_and_epoch_and_honors_withdrawal() -> Result<()> {
    let mut db = chat()?;
    let a = message(&mut db, 1)?;
    let b = message(&mut db, 2)?;
    let first = db.open_session(&a.session_id)?;
    let current = db.open_session(&a.session_id)?;
    let reason = "missing_credentials";
    assert!(db.reject_queued(&a.work_id, first.epoch, reason).is_err());
    assert!(db.reject_queued(&b.work_id, current.epoch, reason).is_err());
    let withdrawn = db.request_stop(&a.work_id)?;
    assert_eq!(
        db.reject_queued(&a.work_id, current.epoch, reason)?,
        withdrawn
    );
    let rejected = db.reject_queued(&b.work_id, current.epoch, reason)?;
    assert_eq!(rejected.state, "failed");
    assert_eq!(rejected.reason.as_deref(), Some(reason));
    assert!(rejected.finished_at_ms.is_some());
    assert_eq!(
        db.reject_queued(&b.work_id, current.epoch, reason)?,
        rejected
    );
    let c = message(&mut db, 3)?;
    db.bind_session(&c.session_id, current.epoch, 1)?;
    db.close_session(&c.session_id, current.epoch, None)?;
    let reopened = db.open_session(&c.session_id)?;
    assert_eq!(reopened.conversation_id, Some(1));
    assert_eq!(
        db.reject_queued(&c.work_id, reopened.epoch, reason)?.state,
        "failed"
    );
    let d = message(&mut db, 4)?;
    db.claim(&d.work_id, reopened.epoch)?;
    assert!(
        db.reject_queued(&d.work_id, reopened.epoch, reason)
            .is_err()
    );
    Ok(())
}

#[test]
fn head_reads_queued_and_inflight_work_even_during_backoff() -> Result<()> {
    let mut db = chat()?;
    let a = message(&mut db, 1)?;
    let b = message(&mut db, 2)?;
    let id = &a.session_id;
    let epoch = open_bound(&mut db, &a)?;
    assert_eq!(db.head(id)?.unwrap().work_id, a.work_id);
    let claimed = db.claim(&a.work_id, epoch)?;
    db.defer_session(id, epoch, now_ms()? + 60000)?;
    assert!(db.ready(1)?.is_empty());
    assert_eq!(db.head(id)?, Some(claimed));
    db.clear_failures(id, epoch)?;
    let admitted = db.admit(&a.work_id, epoch, 9)?;
    assert_eq!(db.head(id)?, Some(admitted));
    db.settle(&a.work_id, epoch, done(9))?;
    assert_eq!(db.head(id)?.unwrap().work_id, b.work_id);
    db.request_stop(&b.work_id)?;
    assert!(db.head(id)?.is_none());
    Ok(())
}

#[test]
fn documentation_matches_migration() {
    assert_eq!(
        include_str!("../../../docs/runtime/host.sql"),
        concat!(
            include_str!("../../migrations/001_host.sql"),
            include_str!("../../migrations/002_bot_avatars.sql")
        )
    );
}

#[test]
fn blocked_session_requires_repair_and_retry_has_no_expired_timer() -> Result<()> {
    let mut db = chat()?;
    db.create_bot("z", &config())?;
    assert_eq!(db.list_bots(Some("bot"))?, vec!["z"]);
    let w = message(&mut db, 1)?;
    let id = &w.session_id;
    let epoch = open_bound(&mut db, &w)?;
    db.block_session(id, epoch, "blocked")?;
    assert!(message(&mut db, 2).is_err());
    assert_eq!(message(&mut db, 1)?, w);
    assert!(db.ready(8)?.is_empty());
    db.retry_blocked("bot")?;
    let s = db.open_session(id)?;
    db.defer_session(id, s.epoch, now_ms()? - 1)?;
    let retry = db.open_session(id)?;
    assert_eq!(db.next_due()?, None);
    assert_eq!(retry.failures, 1);
    db.request_stop(&w.work_id)?;
    db.close_session(id, retry.epoch, None)?;
    assert!(db.recoverable(8)?.is_empty());
    assert_eq!(db.session(id)?.failures, 0);
    Ok(())
}

fn profile(bot: &str) -> BotProfile {
    BotProfile {
        bot_id: bot.into(),
        display_name: "  图书助手  ".into(),
        avatar: "  📚 ".into(),
        avatar_id: None,
        version: 0,
        provider: "faux".into(),
        model_id: "faux-1".into(),
        instructions: "  preserve whitespace\n".into(),
        thinking: "default".into(),
    }
}

#[test]
fn managed_versions_are_idempotent_and_freeze_queued_configuration() -> Result<()> {
    let root = tempfile::tempdir()?;
    let path = root.path().join("host.sqlite");
    let mut db = Store::open(&path)?;
    let request = profile("reader-1.test");
    let one = db.save_bot(request.clone(), "test")?;
    assert_eq!(one.version, 1);
    assert_eq!(one.display_name, "图书助手");
    assert_eq!(one.avatar, "📚");
    assert_eq!(one.instructions, "  preserve whitespace\n");
    assert_eq!(db.save_bot(request.clone(), "test")?, one);
    assert_eq!(db.save_bot(one.clone(), "test")?, one);
    let first = db.send(&one.bot_id, "phone", "request1", 1, &json!({"text":"old"}))?;

    let mut change = one.clone();
    change.instructions = "updated".into();
    change.model_id = "faux-2".into();
    change.avatar.clear();
    let two = db.save_bot(change.clone(), "test")?;
    assert_eq!(two.version, 2);
    assert_eq!(db.bot_version(&one.bot_id, 1)?, one);
    assert_eq!(db.get_bot(&two.bot_id)?, two);
    assert_eq!(db.save_bot(change, "test")?, two);
    for stale in [request, one.clone()] {
        assert_eq!(
            db.save_bot(stale, "test").unwrap_err().to_string(),
            "version_conflict"
        );
    }
    let second = db.send(&one.bot_id, "phone", "request2", 2, &json!({"text":"new"}))?;
    assert_eq!(second.session_id, first.session_id);
    assert_eq!(second.discussion_id, first.discussion_id);
    assert_eq!(second.config_version, 2);
    assert_eq!(second.config["modelId"], "faux-2");
    assert_eq!(second.config["instructions"], "updated");
    assert_eq!(second.config["credentialRef"], "test");
    assert_eq!(second.config["workspaceId"], "default");
    assert_eq!(second.config["tools"], json!([]));
    drop(db);

    let db = Store::open(&path)?;
    assert_eq!(db.get_bot(&two.bot_id)?, two);
    let queued = db.ready(1)?.pop().unwrap();
    assert_eq!(queued, first);
    assert_eq!(queued.config["instructions"], one.instructions);
    assert_eq!(queued.config["modelId"], "faux-1");
    assert_eq!(db.work(&second.work_id)?, second);
    Ok(())
}

#[test]
fn legacy_bot_ids_and_v1_configuration_remain_editable() -> Result<()> {
    let mut db = chat()?;
    let id = "旧 客户端";
    db.create_bot(id, &config())?;
    let mut old = db.get_bot(id)?;
    assert_eq!(old.display_name, id);
    assert_eq!(old.avatar, "");
    assert_eq!(old.thinking, "default");
    old.display_name = "新版".into();
    old.thinking = "low".into();
    assert_eq!(db.save_bot(old, "key")?.version, 2);
    assert_eq!(db.get_bot(id)?.thinking, "low");
    let frozen = db.send(id, "desktop", "first", 1, &json!({"text":"test"}))?;
    assert_eq!(frozen.config["thinking"], "low");
    assert_eq!(frozen.config["displayName"], "新版");
    let original = db.get_bot("bot")?;
    db.create_local_bot(original.clone(), "key")?;
    assert_eq!(db.get_bot("bot")?, original);
    Ok(())
}

#[test]
fn profile_field_limits_and_rejection_do_not_create_partial_bots() -> Result<()> {
    let mut db = Store::open(Path::new(":memory:"))?;
    let input = profile("reader");
    let mut object = json!(&input);
    object["workspaceId"] = json!("not-allowed");
    assert!(serde_json::from_value::<BotProfile>(object).is_err());
    for (field, invalid) in [
        ("botId", json!("not/allowed")),
        ("botId", json!("数字")),
        ("botId", json!("_bot")),
        ("botId", json!("a".repeat(65))),
        ("displayName", json!(" ")),
        ("displayName", json!("a\tb")),
        ("displayName", json!("\nname")),
        ("displayName", json!("名".repeat(65))),
        ("avatar", json!("😀".repeat(9))),
        ("avatar", json!("a\nb")),
        ("instructions", json!("\0")),
        ("instructions", json!("😀".repeat(8193))),
        ("thinking", json!("other")),
        ("version", json!(-1)),
        ("version", json!(MAX_SAFE_INTEGER + 1)),
    ] {
        let mut raw = json!(&input);
        raw[field] = invalid;
        assert_eq!(
            db.save_bot(serde_json::from_value(raw)?, "test")
                .unwrap_err()
                .to_string(),
            "invalid_request",
            "{field}"
        );
    }
    for (field, value) in [
        ("thinking", json!("unsupported")),
        ("avatar", Value::Null),
        ("displayName", json!(false)),
        ("instructions", json!("\0")),
        ("instructions", json!("a".repeat(32 * 1024 + 1))),
        ("apiKey", json!("forbidden")),
    ] {
        let mut raw = config();
        raw[field] = value;
        assert!(db.create_bot("bad", &raw).is_err());
    }
    assert!(db.bot_catalog(None)?.is_empty());
    let mut max = input;
    max.display_name = "名".repeat(64);
    max.avatar = "😀".repeat(8);
    max.instructions = "😀".repeat(8192);
    assert_eq!(db.save_bot(max, "test")?.version, 1);
    Ok(())
}

#[test]
fn catalog_projects_only_latest_public_fields_with_exclusive_id_pagination() -> Result<()> {
    let mut db = Store::open(Path::new(":memory:"))?;
    for i in 0..=MAX_PAGE {
        db.save_bot(profile(&format!("bot{i:03}")), "private-reference")?;
    }
    let mut changed = db.get_bot("bot000")?;
    changed.display_name = "New name".into();
    db.save_bot(changed, "private-reference")?;
    let page = db.bot_catalog(None)?;
    assert_eq!(page.len(), MAX_PAGE);
    assert_eq!(
        json!(page[0]),
        json!({"botId":"bot000","displayName":"New name","avatar":"📚","version":2})
    );
    let last = db.bot_catalog(Some(&page.last().unwrap().bot_id))?;
    assert_eq!(last.len(), 1);
    assert_eq!(last[0].bot_id, "bot128");
    assert!(db.bot_catalog(Some("bot128"))?.is_empty());
    Ok(())
}

#[test]
fn upgrade_v1_preserves_bot_and_keeps_images_out_of_worker_config() -> Result<()> {
    use base64::{Engine, engine::general_purpose::STANDARD};
    let root = tempfile::tempdir()?;
    let path = root.path().join("host.sqlite");
    let conn = Connection::open(&path)?;
    conn.execute_batch(include_str!("../../migrations/001_host.sql"))?;
    conn.pragma_update(None, "user_version", 1)?;
    conn.execute(
        "INSERT INTO bots(bot_id,created_at_ms) VALUES('before',1)",
        [],
    )?;
    conn.execute("INSERT INTO bot_versions VALUES('before',1,?1)",[json!({
        "botId":"before", "displayName":"原有助手", "avatar":"旧", "version":1, "provider":"faux",
        "modelId":"faux-1","instructions":"","credentialRef":"test","workspaceId":"default",
        "tools":[],"extensions":[]
    }).to_string()])?;
    drop(conn);
    let mut db = Store::open(&path)?;
    assert_eq!(db.get_bot("before")?.avatar, "旧");
    assert_eq!(db.get_bot("before")?.avatar_id, None);
    let encoded = STANDARD.encode(include_bytes!("../../tests/fixtures/avatar.jpg"));
    let image = AvatarImage::decode(&encoded)?;
    let id = image.id.clone();
    let mut card = profile("after");
    card.avatar.clear();
    card.avatar_id = Some(id.clone());
    assert!(db.save_bot(card.clone(), "test").is_err());
    assert!(db.get_bot("after").is_err());
    let mut card = db.save_bot_with_image(card, "test", Some(image))?;
    drop(db);
    let mut db = Store::open(&path)?;
    assert_eq!(db.bot_avatar("after", &id)?, encoded);
    assert!(db.bot_avatar("before", &id).is_err());
    let work = db.send("after", "d", "r", 1, &json!({"text":"test"}))?;
    assert!(work.config.get("avatarId").is_none());
    assert!(!work.config.to_string().contains(&encoded));
    card.avatar_id = Some(String::new());
    db.save_bot(card, "test")?;
    assert_eq!(
        db.conn
            .query_row("SELECT count(*) FROM bot_avatars", [], |r| r
                .get::<_, i64>(0))?,
        0
    );
    assert!(AvatarImage::decode(&STANDARD.encode(vec![0; 65537])).is_err());
    Ok(())
}

#[test]
fn blocked_chat_reserves_early_withdrawal() -> Result<()> {
    let mut db = chat()?;
    let input = json!({"text":"hello"});
    let first = db.withdraw("bot", "phone", "msg-1", 1, &input)?;
    let epoch = open_bound(&mut db, &first)?;
    db.block_session(&first.session_id, epoch, "blocked")?;
    let held = db.withdraw("bot", "phone", "msg-2", 2, &input)?;
    assert_eq!(held.state, "stopped");
    assert!(message(&mut db, 3).is_err());
    db.retry_blocked("bot")?;
    assert_eq!(message(&mut db, 2)?, held);
    assert!(db.ready(1)?.is_empty());
    Ok(())
}

#[test]
fn device_limit_allows_dedup_withdrawal_and_other_devices() -> Result<()> {
    let mut db = chat()?;
    let input = json!({"text":"hello"});
    for n in 0..MAX_PER_DEVICE {
        let bot = format!("bot-{}", n / MAX_PER_SESSION);
        if n % MAX_PER_SESSION == 0 {
            db.create_bot(&bot, &config())?;
        }
        db.send(
            &bot,
            "phone",
            &format!("id{n}"),
            n % MAX_PER_SESSION + 1,
            &input,
        )?;
    }
    assert!(db.send("bot", "phone", "extra", 1, &input).is_err());
    db.send("bot", "other", "extra", 1, &input)?;
    db.send("bot-0", "phone", "id0", 1, &input)?;
    db.withdraw("bot", "phone", "extra", 1, &input)?;
    db.withdraw("bot-0", "phone", "id0", 1, &input)?;
    db.send("bot", "phone", "next", 2, &input)?;
    Ok(())
}

#[test]
fn local_create_does_not_silently_match_a_photo_bot() -> Result<()> {
    use base64::{Engine, engine::general_purpose::STANDARD};
    let mut db = chat()?;
    let mut profile = db.get_bot("bot")?;
    profile.bot_id = "photo".into();
    profile.version = 0;
    let image =
        AvatarImage::decode(&STANDARD.encode(include_bytes!("../../tests/fixtures/avatar.jpg")))?;
    profile.avatar_id = Some(image.id.clone());
    db.save_bot_with_image(profile.clone(), "key", Some(image))?;
    profile.avatar_id = None;
    assert!(db.create_local_bot(profile, "key").is_err());
    Ok(())
}
