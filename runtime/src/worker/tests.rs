use super::*;
use tempfile::TempDir;
use tokio::io::duplex;

fn scope(session: &str) -> Scope {
    Scope {
        session_id: session.into(),
        epoch: 7,
    }
}

#[tokio::test]
async fn framing_survives_fragmentation_and_rejects_malformed_input() {
    let v = json!({"v":1,"kind":"event","event":"progress","seq":1,"scope":scope("a"),"body":{"workId":"job","text":"你好"}});
    let bytes = protocol::encode(&v).unwrap();
    assert_eq!(
        u32::from_be_bytes(bytes[..4].try_into().unwrap()) as usize,
        bytes.len() - 4
    );
    let (mut input, mut output) = duplex(2);
    let write = async {
        input.write_all(&bytes).await.unwrap();
        input.write_all(&bytes).await.unwrap();
    };
    let read = async {
        for _ in 0..2 {
            assert_eq!(protocol::read(&mut output).await.unwrap().0, v);
        }
    };
    tokio::join!(write, read);
    for bytes in [
        &[0, 0, 0, 0][..],
        &[0, 16, 0, 1],
        &[0, 0, 0, 5, b'{'],
        &[0, 0, 0, 1, 0xff],
        &[0, 0, 0, 1, b'{'],
        &[0, 0, 0, 2, b'[', b']'],
        &[0, 0, 0, 7, b'{', b'"', b'v', b'"', b':', b'2', b'}'],
    ] {
        assert!(protocol::read(&mut &bytes[..]).await.is_err());
    }
    let oversized = Value::String("a".repeat(protocol::MAX_FRAME));
    assert_eq!(
        error_code(&protocol::encode(&oversized).unwrap_err()),
        Some("too_large")
    );
}

fn request(out: &mut Outbox, method: &str, session: &str, frame: Vec<u8>) -> Result<()> {
    let scope = Some(scope(session));
    let pending = Pending {
        method: method.into(),
        control: protocol::priority(method, scope.as_ref())?,
        scope,
        reply: oneshot::channel().0,
    };
    out.request(Uuid::new_v4().to_string(), pending, frame, None)
}

#[test]
fn reserved_control_never_overtakes_submit_on_its_own_session() {
    let mut out = Outbox::default();
    request(&mut out, "submit", "a", vec![1]).unwrap();
    request(&mut out, "submit", "b", vec![2]).unwrap();
    request(&mut out, "stop", "a", vec![3]).unwrap();
    request(&mut out, "stop", "c", vec![4]).unwrap();
    out.response(vec![5]).unwrap();
    for tag in [4, 5, 1, 3, 2] {
        assert_eq!(out.next().map(|f| f.bytes), Some(vec![tag]));
    }
    assert_eq!(out.next().map(|f| f.bytes), None);
}

#[test]
fn queues_bound_frames_bytes_and_unanswered_calls_independently() {
    let mut out = Outbox::default();
    for _ in 0..4 {
        request(&mut out, "submit", "a", vec![0; 1 << 20]).unwrap();
    }
    let full = request(&mut out, "inspect", "b", vec![1]).unwrap_err();
    assert_eq!(error_code(&full), Some("busy"));
    for _ in 0..8 {
        out.response(vec![2]).unwrap();
    }
    assert!(out.response(vec![3]).is_err());
    assert_eq!(out.next().map(|f| f.bytes), Some(vec![2]));
    while out.next().is_some() {}
    for _ in 4..32 {
        request(&mut out, "inspect", "b", vec![0]).unwrap();
        out.next().unwrap();
    }
    assert!(request(&mut out, "inspect", "b", vec![0]).is_err());
    request(&mut out, "stop", "a", vec![4]).unwrap();

    let mut inbox = Inbox::default();
    let progress =
        |i, seq| json!({"event":"progress","seq":seq,"body":{"workId":format!("job{i}")}});
    for i in 0..4 {
        assert!(inbox.admit(&mut progress(i, 1), 1 << 20));
        assert!(!inbox.admit(&mut progress(i, 2), 1 << 20));
        assert!(!inbox.admit(&mut progress(i, 1), 1));
    }
    assert!(!inbox.admit(&mut progress(5, 1), 1));
    assert!(inbox.admit(&mut json!({"method":"settled"}), 16));
    assert_eq!(inbox.pop(), Some(progress(0, 2)));
    assert!(inbox.admit(&mut progress(5, 1), 1 << 20));
}

#[tokio::test]
async fn stop_can_cancel_until_first_byte_but_never_split_a_frame() -> Result<()> {
    use tokio::io::AsyncReadExt;
    for started in [false, true] {
        let link = Link {
            inbox: Arc::default(),
            out: Mutex::default(),
            writable: Notify::new(),
            stop: watch::channel(false).0,
        };
        let (cancel, rx) = watch::channel(Some("work".to_string()));
        let (tx, result) = oneshot::channel();
        let pending = Pending {
            method: "submit".into(),
            scope: Some(scope("chat")),
            control: false,
            reply: tx,
        };
        let (mut pipe, mut peer) = duplex(1);
        if !started {
            pipe.write_all(&[0]).await?;
        }
        let frame = {
            let mut out = link.out.lock().unwrap();
            out.request("test".into(), pending, vec![1, 2], Some(rx))?;
            out.next().unwrap()
        };
        let write = link.write_frame(&mut pipe, frame);
        tokio::pin!(write);
        tokio::select! {
            biased;
            _ = &mut write => panic!("pipe should be full"),
            _ = std::future::ready(()) => {}
        }
        cancel.send_replace(None);
        if started {
            assert_eq!(peer.read_u8().await?, 1);
            write.await?;
            assert_eq!(peer.read_u8().await?, 2);
            assert!(link.out.lock().unwrap().pending.contains_key("test"));
        } else {
            timeout(Duration::from_secs(1), write).await??;
            assert_eq!(error_code(&result.await?.unwrap_err()), Some("busy"));
            assert_eq!(peer.read_u8().await?, 0);
            assert!(link.out.lock().unwrap().pending.is_empty());
        }
    }
    Ok(())
}

#[test]
fn validates_worker_direction_epoch_ids_and_terminal_fields() {
    let mut call = json!({"v":1,"kind":"call","id":"w-1","scope":scope("test"),"method":"settled",
        "body":{"workId":"job","status":"done","submissionId":1,"answerId":2,
                "output":{"kind":"inline","text":"answer"},"stopReason":"stop"}});
    assert!(protocol::check_incoming(&call).is_ok());
    call["body"]["answerId"] = json!(9007199254740992_i64);
    assert!(protocol::check_incoming(&call).is_err());
    call["body"]["answerId"] = 1.into();
    call["scope"]["epoch"] = 0.into();
    assert!(protocol::check_incoming(&call).is_err());
    call["scope"]["epoch"] = 1.into();
    call["method"] = "open".into();
    assert!(protocol::check_incoming(&call).is_err());
    call["method"] = "settled".into();
    call["id"] = "h-2".into();
    assert!(protocol::check_incoming(&call).is_err());
}

// A real child, independent of Pi and provider credentials. It deliberately
// stays alive on a broken protocol so tests also verify forced termination.
#[cfg(unix)]
mod process {
    use super::*;
    use std::fs;

    const PEER: &str = r#"
const fs = require("node:fs");
fs.writeFileSync("pid", String(process.pid));
if (process.argv.length !== 2 || process.env.HOME) process.exit(7);
setInterval(() => {}, 60_000);
let buf = Buffer.alloc(0);
let saved;
function send(v, cb) {
  const body = Buffer.from(JSON.stringify(v));
  const head = Buffer.alloc(4);
  head.writeUInt32BE(body.length);
  process.stdout.write(Buffer.concat([head, body]), cb);
}
function result(m, body) { send({...m, kind:'result', body}); }
process.stdin.on('data', chunk => {
  buf = Buffer.concat([buf, chunk]);
  while (buf.length >= 4 && buf.length >= 4 + buf.readUInt32BE()) {
    const end = 4 + buf.readUInt32BE();
    const m = JSON.parse(buf.subarray(4, end));
    buf = buf.subarray(end);
    if (m.kind === 'call' && !m.id.startsWith('h-')) process.exit(8);
    if (m.method === 'hello') {
      if (m.body.role !== 'chat' || m.scope !== null) process.exit(9);
      result(m, {workerId:m.body.workerId, piVersion:'1.10.0'});
    } else if (m.method === 'shutdown') {
      send({...m,kind:'result',body:{ok:true}}, () => process.exit(0));
    } else {
      /* ACTION */
    }
  }
});
"#;

    struct Fixture {
        dir: TempDir,
        lock: File,
    }

    impl Fixture {
        fn new(action: &str) -> Self {
            let dir = tempfile::tempdir().unwrap();
            let lock = File::create(dir.path().join("lock")).unwrap();
            lock.lock().unwrap();
            fs::write(
                dir.path().join("peer.cjs"),
                PEER.replace("/* ACTION */", action),
            )
            .unwrap();
            Self { dir, lock }
        }

        async fn start(&self) -> Result<(Worker, Incoming)> {
            Worker::spawn(
                Path::new("node"),
                &self.dir.path().join("peer.cjs"),
                self.dir.path(),
                "chat",
                &self.lock,
            )
            .await
        }
    }

    #[tokio::test]
    async fn child_keeps_lock_until_clean_shutdown_even_after_host_fd_closes() {
        let fixture = Fixture::new("result(m,{ok:true});");
        let (worker, mut incoming) = fixture.start().await.unwrap();
        assert_eq!(
            worker.pid().to_string(),
            fs::read_to_string(fixture.dir.path().join("pid")).unwrap()
        );
        let next = File::open(fixture.dir.path().join("lock")).unwrap();
        drop(fixture.lock);
        assert!(matches!(
            next.try_lock(),
            Err(std::fs::TryLockError::WouldBlock)
        ));
        assert_eq!(
            worker.call("ping", None, Value::Null).await.unwrap(),
            json!({"ok":true})
        );
        worker.shutdown().await.unwrap();
        assert!(incoming.recv().await.is_none());
        assert!(!worker.is_alive());
        next.try_lock().unwrap();
        worker.terminate().await.unwrap();
    }

    #[tokio::test]
    async fn rejects_wrong_pi_version_and_reaps_before_returning() {
        let fixture = Fixture::new("");
        fs::write(
            fixture.dir.path().join("peer.cjs"),
            PEER.replace("1.10.0", "1.9.9"),
        )
        .unwrap();
        let result = fixture.start().await;
        assert!(result.is_err());
        let next = File::open(fixture.dir.path().join("lock")).unwrap();
        drop(fixture.lock);
        next.try_lock().unwrap();
    }

    #[tokio::test]
    async fn shutdown_waits_for_exit_after_ack_and_checks_status() {
        for status in [0, 1] {
            let fixture = Fixture::new("");
            let exit = format!(
                "setTimeout(() => {{ fs.writeFileSync('drained', 'yes'); process.exit({status}); }}, 30)"
            );
            fs::write(
                fixture.dir.path().join("peer.cjs"),
                PEER.replace("process.exit(0)", &exit),
            )
            .unwrap();
            let (worker, _incoming) = fixture.start().await.unwrap();
            assert_eq!(worker.shutdown().await.is_ok(), status == 0);
            assert!(fixture.dir.path().join("drained").is_file());
            assert!(!worker.is_alive());
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn concurrent_calls_reuse_one_worker_and_release_waiters() {
        let fixture = Fixture::new(
            r#"
if (m.scope.sessionId === 'delayed') setImmediate(() => result(m, {outcome:'stopping'}));
else result(m, {outcome:'absent'});
"#,
        );
        let (worker, _incoming) = fixture.start().await.unwrap();
        let worker = Arc::new(worker);
        let mut tasks = tokio::task::JoinSet::new();
        for i in 0..8 {
            let worker = worker.clone();
            tasks.spawn(async move {
                let (session, outcome) = if i % 2 == 0 {
                    ("delayed", "stopping")
                } else {
                    ("fast", "absent")
                };
                for _ in 0..128 {
                    let answer = worker
                        .call("stop", Some(scope(session)), json!({"workId":"job"}))
                        .await
                        .unwrap();
                    assert_eq!(answer["outcome"], outcome);
                }
            });
        }
        tasks.join_all().await;
        assert!(worker.link.out.lock().unwrap().pending.is_empty());
        worker.shutdown().await.unwrap();
    }

    #[tokio::test]
    async fn reverse_rpc_can_complete_inside_a_host_call_even_under_progress_load() {
        let fixture = Fixture::new(
            r#"
if (m.method === 'inspect') {
  saved = m;
  for(let i=1; i<=100; i++) send({v:1, kind:'event', scope:m.scope, seq:i, event:'progress', body:{workId:'job',text:'字'}});
  send({v:1,kind:'call',scope:m.scope,id:'w-1',method:'permit',body:{workId:'job',attemptId:'a',resource:'model'}});
} else if (m.method === 'permit' && m.kind === 'result' && m.id === 'w-1' && m.scope.epoch === 7 && m.body.granted) {
  result(saved, {submission:{status:'absent'},wake:{active:false,atMs:null},busy:false});
} else if (m.method === 'ping') {
  send({v:1,id:m.id,scope:null,method:'ping',kind:'error',code:'busy'});
}
"#,
        );
        let (worker, mut incoming) = fixture.start().await.unwrap();
        let call = worker.call("inspect", Some(scope("test")), json!({"workId":"job"}));
        let handle = async {
            loop {
                let frame = incoming.recv().await.unwrap();
                if frame["kind"] == "call" {
                    worker
                        .reply(&frame, Ok(json!({"granted":true,"permitId":"p"})))
                        .await
                        .unwrap();
                    break;
                }
                assert_eq!(frame["body"]["text"], "字");
            }
        };
        let (reply, ()) = timeout(Duration::from_secs(3), async { tokio::join!(call, handle) })
            .await
            .unwrap();
        assert_eq!(reply.unwrap()["submission"]["status"], "absent");
        let busy = worker.call("ping", None, Value::Null).await.unwrap_err();
        assert_eq!(error_code(&busy), Some("busy"));
        worker.shutdown().await.unwrap();
    }

    #[tokio::test]
    async fn malformed_or_cross_epoch_reply_disconnects_and_reaps() {
        for action in [
            "process.stdout.write(Buffer.alloc(4));",
            "result({...m,scope:{...m.scope,epoch:8}},{ok:true});",
            "process.exit(17);",
        ] {
            let fixture = Fixture::new(action);
            let (worker, mut incoming) = fixture.start().await.unwrap();
            let call = worker.call(
                "watch",
                Some(scope("a")),
                json!({"workId":"job","enabled":true}),
            );
            let error = timeout(Duration::from_secs(2), call)
                .await
                .unwrap()
                .unwrap_err();
            assert_eq!(error_code(&error), None);
            assert!(incoming.recv().await.is_none());
            worker.terminate().await.unwrap();
            assert!(!worker.is_alive());
        }
    }

    #[tokio::test]
    async fn timeout_and_last_handle_drop_do_not_leave_a_child_or_lock() {
        for wait in [true, false] {
            let fixture = Fixture::new("");
            let (worker, mut incoming) = fixture.start().await.unwrap();
            let next = File::open(fixture.dir.path().join("lock")).unwrap();
            drop(fixture.lock);
            if wait {
                let err = worker
                    .call_with_timeout("ping", None, Value::Null, Duration::from_millis(50), None)
                    .await
                    .unwrap_err();
                assert!(err.to_string().contains("timed out"));
                assert!(!worker.is_alive());
            }
            drop(worker);
            assert!(
                timeout(Duration::from_secs(2), incoming.recv())
                    .await
                    .unwrap()
                    .is_none()
            );
            next.try_lock().unwrap();
        }
    }

    #[tokio::test]
    async fn cancelling_an_unanswered_call_retires_the_uncertain_connection() {
        let fixture = Fixture::new("");
        let (worker, mut incoming) = fixture.start().await.unwrap();
        let call = worker.call("stop", Some(scope("a")), json!({"workId":"job"}));
        assert!(timeout(Duration::from_millis(40), call).await.is_err());
        assert!(
            timeout(Duration::from_secs(2), incoming.recv())
                .await
                .unwrap()
                .is_none()
        );
        assert!(worker.link.out.lock().unwrap().pending.is_empty());
        assert!(!worker.is_alive());
    }
}
