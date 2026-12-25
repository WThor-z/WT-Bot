//! Real daemon, IPC, SQLite and Pi Durable. Never pass provider credentials to tests.
use serde_json::{Value, json};
use std::{
    fs,
    io::{Read, Write},
    os::unix::net::UnixStream,
    path::PathBuf,
    process::{Child, Command, Stdio},
    thread,
    time::{Duration, Instant},
};
use tempfile::TempDir;
use wtbot_runtime::store::Store;

struct Desktop {
    root: TempDir,
    child: Option<Child>,
}

fn wait_for(mut ready: impl FnMut() -> bool) {
    let until = Instant::now() + Duration::from_secs(15);
    while !ready() {
        assert!(Instant::now() < until, "timed out waiting for host");
        thread::sleep(Duration::from_millis(20));
    }
}

fn signal(pid: u32, sig: i32) {
    // SAFETY: target is the test's own host or its worker returned by status.
    assert!(pid > 1);
    assert_eq!(unsafe { libc::kill(pid as libc::pid_t, sig) }, 0);
}

impl Desktop {
    fn new() -> Self {
        Self {
            root: tempfile::tempdir().unwrap(),
            child: None,
        }
    }
    fn dir(&self) -> PathBuf {
        self.root.path().join("data")
    }
    fn cli(&self) -> Command {
        let mut cmd = Command::new(env!("CARGO_BIN_EXE_wtbot-runtime"));
        cmd.env_clear()
            .env("PATH", std::env::var_os("PATH").unwrap())
            .env("WTBOT_TEST_FAUX", "1")
            .arg("--data-dir")
            .arg(self.dir());
        cmd
    }
    fn start(&mut self) {
        self.start_with(self.cli());
    }
    fn start_with(&mut self, cmd: Command) {
        self.start_service(cmd, &[]);
    }
    fn start_service(&mut self, mut cmd: Command, args: &[&str]) {
        cmd.arg("serve");
        if !args.contains(&"--idle-seconds") {
            cmd.args(["--idle-seconds", "1"]);
        }
        let mut child = cmd.args(args).stdin(Stdio::null()).spawn().unwrap();
        wait_for(|| {
            assert!(child.try_wait().unwrap().is_none(), "daemon died");
            self.dir().join("runtime.sock").exists()
                && self.cli().arg("status").output().unwrap().status.success()
        });
        self.child = Some(child);
    }
    fn stop(&mut self) {
        let mut child = self.child.take().unwrap();
        signal(child.id(), libc::SIGTERM);
        assert!(child.wait().unwrap().success());
    }
    fn ok(&self, args: &[&str]) -> Value {
        let out = self.cli().args(args).output().unwrap();
        assert!(
            out.status.success(),
            "{args:?}: {}",
            String::from_utf8_lossy(&out.stderr)
        );
        serde_json::from_slice(&out.stdout).unwrap()
    }
    fn create(&self, bot: &str) {
        self.ok(&["create", bot, "--provider", "faux", "--model", "faux-1"]);
    }
    fn send(&self, bot: &str, text: &str) -> String {
        self.ok(&["send", bot, text])["workId"]
            .as_str()
            .unwrap()
            .into()
    }
    fn connect(&self, cmd: Value) -> UnixStream {
        let mut c = UnixStream::connect(self.dir().join("runtime.sock")).unwrap();
        c.set_read_timeout(Some(Duration::from_secs(15))).unwrap();
        let body = serde_json::to_vec(&cmd).unwrap();
        c.write_all(&(body.len() as u32).to_be_bytes()).unwrap();
        c.write_all(&body).unwrap();
        c
    }
    fn watch(&self, id: &str) -> UnixStream {
        self.connect(json!({"command":"watch","id":id}))
    }
    fn done(&self, id: &str) -> Value {
        let mut c = self.watch(id);
        loop {
            let v = read(&mut c);
            assert!(v["error"].is_null(), "{v}");
            let w = &v["data"]["work"];
            if w["finishedAtMs"].is_number() {
                return w.clone();
            }
        }
    }
}
impl Drop for Desktop {
    fn drop(&mut self) {
        if let Some(mut child) = self.child.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
    }
}
fn read(c: &mut UnixStream) -> Value {
    let mut size = [0; 4];
    c.read_exact(&mut size).unwrap();
    let mut body = vec![0; u32::from_be_bytes(size) as usize];
    c.read_exact(&mut body).unwrap();
    serde_json::from_slice(&body).unwrap()
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn receipts_history_lock_idle_and_restart() {
    let mut d = Desktop::new();
    d.start();
    let second = d.cli().arg("serve").output().unwrap();
    assert!(!second.status.success());
    assert!(String::from_utf8_lossy(&second.stderr).contains("another host"));
    d.create("bot");
    assert!(d.ok(&["status"])["workerPid"].is_null());
    let cmd = ["send", "bot", "你好", "--request-id", "once", "--seq", "1"];
    let w = d.ok(&cmd);
    let id = w["workId"].as_str().unwrap();
    assert_eq!(d.ok(&cmd)["workId"], id);
    assert!(
        !d.cli()
            .args(["send", "bot", "other", "--request-id", "once"])
            .output()
            .unwrap()
            .status
            .success()
    );
    let first = d.done(id);
    assert_eq!(first["reply"]["text"], "收到：你好");
    wait_for(|| d.ok(&["status"])["workerPid"].is_null());
    assert_eq!(d.ok(&["history", "bot"]), json!([first]));
    assert!(d.ok(&["status"])["workerPid"].is_null());
    d.stop();
    d.start();
    assert_eq!(d.ok(&cmd), first);
    let out = d.cli().args(["ask", "bot", "again"]).output().unwrap();
    assert_eq!(String::from_utf8(out.stdout).unwrap().trim(), "收到：again");
    let page = d.ok(&["history", "bot", "--limit", "1"]);
    assert_eq!(page[0]["sessionId"], first["sessionId"]);
    let pos = page[0]["position"].to_string();
    assert_eq!(d.ok(&["history", "bot", "--before", &pos]), json!([first]));
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn only_the_daemon_can_enable_a_pi_model() {
    let mut d = Desktop::new();
    let create = [
        "create",
        "reader",
        "--provider",
        "pi:集群",
        "--model",
        "test",
    ];
    d.start();
    let out = d
        .cli()
        .env("WTBOT_PI_MODEL", "集群/test")
        .args(create)
        .output()
        .unwrap();
    assert!(!out.status.success());
    d.stop();

    let mut cmd = d.cli();
    // Empty private directory, never the developer's real Pi configuration.
    cmd.env("WTBOT_PI_MODEL", "集群/test")
        .env("PI_CODING_AGENT_DIR", d.root.path());
    d.start_with(cmd);
    let mut other = create;
    other[5] = "other";
    assert!(!d.cli().args(other).output().unwrap().status.success());
    d.ok(&create);
    assert!(d.ok(&["status"])["workerPid"].is_null());
    let w = d.done(&d.send("reader", "test"));
    assert_eq!(w["state"], "failed");
    assert_eq!(w["reason"], "unauthorized");
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn multiple_chats_stream_stop_and_queue() {
    let mut d = Desktop::new();
    d.start();
    d.create("a");
    let id = d.send("a", &"start ".repeat(24));
    let mut stream = d.watch(&id);
    let queued = d.send("a", "withdraw");
    assert_eq!(d.ok(&["stop", &queued])["state"], "stopped");
    let next = d.send("a", "next");
    loop {
        let v = read(&mut stream);
        assert!(v["error"].is_null());
        if v["data"]["event"] == "progress" {
            break;
        }
        assert!(!v["data"]["work"]["finishedAtMs"].is_number());
    }
    drop(stream);
    d.ok(&["stop", &id]);
    assert_eq!(d.done(&id)["state"], "stopped");
    let mut other = vec![];
    for bot in ["b", "c", "d", "e", "f"] {
        d.create(bot);
        other.push((bot, d.send(bot, "hello")));
        assert!(d.ok(&["status"])["openSessions"].as_u64().unwrap() <= 4);
    }
    assert_eq!(d.done(&next)["reply"]["text"], "收到：next");
    for (bot, id) in other {
        let w = d.done(&id);
        assert_eq!(w["botId"], bot);
        assert_eq!(w["reply"]["text"], "收到：hello");
    }
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn inspect_error_isolates_one_store_while_another_reply_continues() {
    let mut d = Desktop::new();
    d.start_service(d.cli(), &["--worker", "tests/fixtures/inspect-error.mjs"]);
    d.create("healthy");
    d.create("broken");
    let text = "keep going ".repeat(4);
    let good = d.send("healthy", &text);
    wait_for(|| d.ok(&["get", &good])["state"] == "admitted");
    let pid = d.ok(&["status"])["workerPid"].as_u64().unwrap();
    let bad = d.send("broken", "test");
    wait_for(|| d.ok(&["get", &bad])["blockedReason"] == "storage_error");
    assert_eq!(d.done(&good)["reply"]["text"], format!("收到：{text}"));
    assert_eq!(d.ok(&["status"])["workerPid"], pid);
    assert_eq!(d.ok(&["status"])["openSessions"], 1);
    d.stop();
    d.start();
    d.ok(&["retry", "broken"]);
    assert_eq!(d.done(&bad)["reply"]["text"], "收到：test");
    assert_eq!(d.ok(&["history", "broken"]).as_array().unwrap().len(), 1);
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn lost_worker_resumes_original_submission_and_releases_backoff() {
    let mut d = Desktop::new();
    d.start();
    d.create("bot");
    let message = "repeat ".repeat(6);
    let id = d.send("bot", &message);
    wait_for(|| d.ok(&["get", &id])["state"] == "admitted");
    let receipt = d.ok(&["get", &id]);
    let pid = d.ok(&["status"])["workerPid"].as_u64().unwrap() as u32;
    signal(pid, libc::SIGKILL);
    let recovered = d.done(&id);
    assert_eq!(
        recovered["reply"]["text"],
        format!("收到：{message}"),
        "{recovered}"
    );
    assert_eq!(recovered["submissionId"], receipt["submissionId"]);
    assert_eq!(d.ok(&["history", "bot"]).as_array().unwrap().len(), 1);
    wait_for(|| d.ok(&["status"])["workerPid"].is_null());
    d.stop();
    let db = Store::open(&d.dir().join("host.sqlite")).unwrap();
    assert!(db.recoverable(10).unwrap().is_empty());
    assert_eq!(db.next_due().unwrap(), None);
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn missing_key_is_final_but_missing_pi_database_requires_repair() {
    let mut d = Desktop::new();
    d.start();
    d.ok(&["create", "no-key"]);
    let failed = d.done(&d.send("no-key", "offline"));
    assert_eq!(failed["state"], "failed");
    assert_eq!(failed["reason"], "unauthorized");
    d.create("bot");
    let first = d.done(&d.send("bot", "first"));
    d.stop();
    let folder = d
        .dir()
        .join("sessions")
        .join(first["sessionId"].as_str().unwrap());
    let saved = folder.with_extension("saved");
    fs::rename(&folder, &saved).unwrap();
    d.start();
    let id = d.send("bot", "second");
    let mut c = d.watch(&id);
    loop {
        let v = read(&mut c);
        if let Some(e) = v["error"].as_str() {
            assert!(e.contains("blocked"));
            break;
        }
    }
    assert!(d.ok(&["get", &id])["blockedReason"].is_string());
    assert!(!folder.exists());
    fs::rename(&saved, &folder).unwrap();
    d.ok(&["retry", "bot"]);
    assert_eq!(d.done(&id)["reply"]["text"], "收到：second");
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn abrupt_host_exit_preserves_receipt_and_old_writer_loses_lock() {
    let mut d = Desktop::new();
    d.start();
    d.create("bot");
    let message = "restart ".repeat(5);
    let id = d.send("bot", &message);
    wait_for(|| d.ok(&["get", &id])["state"] == "admitted");
    let original = d.ok(&["get", &id]);
    let mut old = d.child.take().unwrap();
    old.kill().unwrap();
    old.wait().unwrap();
    // The old worker holds the same lock until it sees pipe EOF and exits.
    wait_for(|| {
        fs::File::open(d.dir().join("host.lock"))
            .unwrap()
            .try_lock()
            .is_ok()
    });
    d.start();
    let w = d.done(&id);
    assert_eq!(w["reply"]["text"], format!("收到：{message}"), "{w}");
    assert_eq!(w["submissionId"], original["submissionId"]);
    assert_eq!(w["sessionId"], original["sessionId"]);
    assert_eq!(d.ok(&["history", "bot"]).as_array().unwrap().len(), 1);
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn slow_history_readers_do_not_multiply_pages_or_block_control() {
    let mut d = Desktop::new();
    d.start();
    d.create("bot");
    d.stop();
    {
        let mut db = Store::open(&d.dir().join("host.sqlite")).unwrap();
        let input = json!({"text":"x".repeat(240*1024)});
        for seq in 1..=16 {
            db.withdraw("bot", "desktop", &seq.to_string(), seq, &input)
                .unwrap();
        }
    }
    d.start();
    let query = json!({"command":"history","bot":"bot","before":null,"limit":16});
    let mut first = d.connect(query.clone());
    let mut header = [0; 4];
    first.read_exact(&mut header).unwrap();
    assert!(u32::from_be_bytes(header) > 3 * 1024 * 1024);
    for _ in 1..24 {
        let busy = read(&mut d.connect(query.clone()));
        assert_eq!(busy["error"], "history busy");
    }
    assert!(d.ok(&["status"])["workerPid"].is_null());
    drop(first);
    wait_for(|| {
        d.cli()
            .args(["history", "bot", "--limit", "1"])
            .output()
            .unwrap()
            .status
            .success()
    });
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn watchers_share_work_and_leave_room_for_stop() {
    let mut d = Desktop::new();
    d.start();
    d.create("bot");
    let id = d.send("bot", &"long message ".repeat(35));
    let watchers: Vec<_> = (0..12)
        .map(|_| {
            let mut c = d.watch(&id);
            assert_eq!(read(&mut c)["data"]["work"]["workId"], id);
            c
        })
        .collect();
    assert_eq!(read(&mut d.watch(&id))["error"], "too many local watches");
    d.ok(&["stop", &id]);
    drop(watchers);
    wait_for(|| d.ok(&["get", &id])["state"] == "stopped");
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn dispatching_recovers_both_sides_of_the_submission_boundary() {
    let mut d = Desktop::new();
    d.start();
    d.create("bot");
    let initial = d.done(&d.send("bot", "first"));
    d.stop();
    let path = d.dir().join("host.sqlite");
    let before = d.dir().join("host-before-receipt.sqlite");
    let session = initial["sessionId"].as_str().unwrap();
    let id = {
        let mut db = Store::open(&path).unwrap();
        let w = db
            .send(
                "bot",
                "phone",
                "unique-request",
                1,
                &json!({"text":"second"}),
            )
            .unwrap();
        let epoch = db.open_session(session).unwrap().epoch;
        db.claim(&w.work_id, epoch).unwrap();
        w.work_id
    };
    // Simulate failure after claim but before Pi receives the request.
    fs::copy(&path, &before).unwrap();
    d.start();
    let original = d.done(&id);
    assert_eq!(original["state"], "done");
    d.stop();

    // Replay the same host checkpoint with the Pi commit already present.
    // Preserve the last owner's epoch, as it was committed before opening Pi.
    fs::copy(&before, &path).unwrap();
    {
        let mut db = Store::open(&path).unwrap();
        db.open_session(session).unwrap();
        assert_eq!(db.work(&id).unwrap().state, "dispatching");
    }
    d.start();
    let replay = d.done(&id);
    for key in [
        "workId",
        "requestId",
        "sessionId",
        "submissionId",
        "answerId",
        "reply",
        "state",
    ] {
        assert_eq!(replay[key], original[key], "{key}");
    }
    assert_eq!(d.ok(&["history", "bot"]).as_array().unwrap().len(), 2);
    d.stop();

    // An admitted work with no matching Pi record must never be sent again.
    let missing = {
        let mut db = Store::open(&path).unwrap();
        let w = db
            .send("bot", "phone", "missing", 2, &json!({"text":"third"}))
            .unwrap();
        let epoch = db.open_session(session).unwrap().epoch;
        db.claim(&w.work_id, epoch).unwrap();
        db.admit(&w.work_id, epoch, 9001).unwrap();
        w.work_id
    };
    d.start();
    wait_for(|| d.ok(&["get", &missing])["blockedReason"] == "missing_submission");
    assert_eq!(d.ok(&["get", &missing])["state"], "admitted");
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn desktop_model_needs_no_pi_profile_and_never_redirects_old_bots() {
    let mut d = Desktop::new();
    let start = |d: &mut Desktop, url: &str| {
        let mut cmd = d.cli();
        cmd.env_remove("WTBOT_TEST_FAUX")
            .env("WTBOT_CHAT_URL", url)
            .env("WTBOT_CHAT_MODEL", "test-model")
            .env("WTBOT_CHAT_KEY", "synthetic-key");
        d.start_service(cmd, &["--worker", "tests/fixtures/desktop-model.mjs"]);
    };
    start(&mut d, "https://inference.example.invalid/api/v1/");
    let models = d.ok(&["bot-catalog"])["models"].clone();
    assert_eq!(models.as_array().unwrap().len(), 1);
    assert_eq!(models[0]["modelId"], "test-model");
    assert!(!models.to_string().contains("synthetic-key"));
    assert!(!models.to_string().contains("example.invalid"));
    let provider = models[0]["provider"].as_str().unwrap();
    d.ok(&[
        "create",
        "reader",
        "--provider",
        provider,
        "--model",
        "test-model",
    ]);
    let reply = d.done(&d.send("reader", "hello"));
    assert_eq!(reply["reply"]["text"], "可见正文");
    d.stop();
    let session = reply["sessionId"].as_str().unwrap();
    for file in [
        d.dir().join("host.sqlite"),
        d.dir().join("sessions").join(session).join("pi.sqlite"),
    ] {
        assert!(
            !fs::read(file)
                .unwrap()
                .windows(b"synthetic-key".len())
                .any(|w| w == b"synthetic-key")
        );
    }
    start(&mut d, "https://other.example.invalid/v1");
    assert_ne!(d.ok(&["models"])[0]["provider"], provider);
    let reply = d.done(&d.send("reader", "hello again"));
    assert_eq!(reply["reason"], "unauthorized");
    d.stop();
}

#[test]
#[ignore = "build worker with npm ci and npm run build first"]
fn multiple_providers_with_the_same_model_and_live_bot_overrides() {
    let mut d = Desktop::new();
    let editor = |dir: PathBuf, action: &str| {
        let status = Command::new("node")
            .env_clear()
            .env("PATH", std::env::var_os("PATH").unwrap())
            .arg("tests/fixtures/library.mjs")
            .arg(env!("CARGO_BIN_EXE_wtbot-runtime"))
            .arg(dir)
            .arg(action)
            .status()
            .unwrap();
        assert!(status.success());
    };
    let mut cmd = d.cli();
    cmd.env_remove("WTBOT_TEST_FAUX");
    d.start_service(
        cmd,
        &[
            "--idle-seconds",
            "30",
            "--worker",
            "tests/fixtures/library-transport.mjs",
        ],
    );
    editor(d.dir(), "setup");
    let list = d.ok(&["bot-catalog"])["models"].clone();
    assert_eq!(list.as_array().unwrap().len(), 4);
    assert!(!list.to_string().contains("synthetic-"));
    assert!(!list.to_string().contains("example.invalid"));
    assert_eq!(list[0]["thinking"], json!(["default", "off", "high"]));
    for (bot, n) in [("first", 0), ("second", 2), ("third", 1)] {
        d.ok(&[
            "create",
            bot,
            "--provider",
            list[n]["provider"].as_str().unwrap(),
            "--model",
            list[n]["modelId"].as_str().unwrap(),
        ]);
    }
    let check = |bot: &str, provider: &str, model: &str, output: u32, temp: f64| {
        let w = d.done(&d.send(bot, "test"));
        assert_eq!(w["state"], "done", "{w}");
        let mut actual: Value = serde_json::from_str(w["reply"]["text"].as_str().unwrap()).unwrap();
        assert_eq!(actual["temp"].take().as_f64(), Some(temp));
        assert_eq!(
            actual,
            json!({"provider":provider,"model":model,"path":"/v1/chat/completions",
            "output":output,"temp":null,"p":0.9,"thinking":"high","keyMatches":true,"headerMatches":true})
        );
    };
    check("first", "one", "chat", 1234, 0.);
    check("second", "two", "chat", 4096, 0.1);
    check("third", "one", "fast", 4096, 0.1);
    let pid = d.ok(&["status"])["workerPid"].clone();
    editor(d.dir(), "change");
    check("first", "one", "chat", 666, 0.);
    assert_eq!(d.ok(&["status"])["workerPid"], pid);
    d.stop();
}
