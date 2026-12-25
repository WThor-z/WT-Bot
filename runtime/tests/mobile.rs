//! Loopback integration with the real CLI, TLS listener, SQLite and Pi Durable.
//! From runtime/ run `(cd worker && npm ci && npm run build)` then
//! `cargo test --test mobile -- --ignored`. No provider credentials are used.

use std::{
    net::SocketAddr,
    path::Path,
    process::{Child, Command, Stdio},
    sync::Arc,
    time::Duration,
};

use aws_lc_rs::digest::{SHA256, digest};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use rusqlite::{Connection, OpenFlags};
use serde_json::{Value, json};
use tempfile::TempDir;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpStream,
    time::{sleep, timeout},
};
use tokio_rustls::{
    TlsConnector,
    client::TlsStream,
    rustls::{self, ClientConfig, RootCertStore, pki_types::ServerName},
};

type Stream = TlsStream<TcpStream>;

struct Host {
    root: TempDir,
    child: Child,
}

fn command(root: &Path) -> Command {
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_wtbot-runtime"));
    cmd.env_clear()
        .env("PATH", std::env::var_os("PATH").unwrap())
        .env("WTBOT_TEST_FAUX", "1")
        .arg("--data-dir")
        .arg(root.join("data"));
    cmd
}

impl Host {
    async fn start() -> Self {
        let root = tempfile::tempdir().unwrap();
        let child = command(root.path())
            .args(["serve", "--listen", "127.0.0.1:0"])
            .stdin(Stdio::null())
            .spawn()
            .unwrap();
        let mut host = Self { root, child };
        while !host.root.path().join("data/runtime.sock").exists() {
            assert!(host.child.try_wait().unwrap().is_none(), "daemon exited");
            sleep(Duration::from_millis(20)).await;
        }
        host
    }

    fn cli(&self, args: &[&str]) -> String {
        let out = command(self.root.path()).args(args).output().unwrap();
        assert!(out.status.success(), "CLI {} failed", args[0]);
        String::from_utf8(out.stdout).unwrap().trim().to_owned()
    }

    fn json(&self, args: &[&str]) -> Value {
        serde_json::from_str(&self.cli(args)).unwrap()
    }

    fn invite(&self) -> Value {
        self.invite_with_access(false)
    }

    fn invite_with_access(&self, manage: bool) -> Value {
        let mut args = vec!["pair", "--host", "127.0.0.1"];
        if manage {
            args.push("--manage-bots");
        }
        let code = self.cli(&args);
        let payload = code
            .strip_prefix("wtbot1.")
            .expect("plain-text pairing code");
        let invite: Value =
            serde_json::from_slice(&URL_SAFE_NO_PAD.decode(payload).unwrap()).unwrap();
        assert_eq!(invite["host"], "127.0.0.1");
        invite
    }

    // Trust only this test's public certificate for standard WebPKI validation.
    // Independently check the advertised pin on every connection before sending.
    fn client(&self, invite: &Value) -> Client {
        let addr: SocketAddr = self.json(&["status"])["listen"]
            .as_str()
            .unwrap()
            .parse()
            .unwrap();
        assert!(addr.ip().is_loopback());
        assert_eq!(invite["port"], addr.port());
        let db = Connection::open_with_flags(
            self.root.path().join("data/mobile.sqlite"),
            OpenFlags::SQLITE_OPEN_READ_ONLY,
        )
        .unwrap();
        let cert: Vec<u8> = db
            .query_row("SELECT cert FROM identity", [], |row| row.get(0))
            .unwrap();
        let mut roots = RootCertStore::empty();
        roots.add(cert.into()).unwrap();
        let config = ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_root_certificates(roots)
        .with_no_client_auth();
        Client {
            addr,
            pin: invite["pin"].as_str().unwrap().into(),
            connector: TlsConnector::from(Arc::new(config)),
        }
    }

    async fn stop(&mut self) {
        // SAFETY: this still-running, unreaped child belongs to this test.
        assert!(self.child.try_wait().unwrap().is_none());
        assert_eq!(
            unsafe { libc::kill(self.child.id() as i32, libc::SIGTERM) },
            0
        );
        loop {
            if let Some(status) = self.child.try_wait().unwrap() {
                assert!(status.success());
                return;
            }
            sleep(Duration::from_millis(20)).await;
        }
    }
}

impl Drop for Host {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

struct Client {
    addr: SocketAddr,
    pin: String,
    connector: TlsConnector,
}

impl Client {
    async fn begin(&self, packet: Value) -> Stream {
        let socket = TcpStream::connect(self.addr).await.unwrap();
        let name = ServerName::try_from("wtbot.local").unwrap();
        let mut conn = self.connector.connect(name, socket).await.unwrap();
        let leaf = &conn.get_ref().1.peer_certificates().unwrap()[0];
        let actual: String = digest(&SHA256, leaf.as_ref())
            .as_ref()
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        assert_eq!(actual, self.pin);
        let msg = serde_json::to_vec(&packet).unwrap();
        conn.write_u32(msg.len() as u32).await.unwrap();
        conn.write_all(&msg).await.unwrap();
        conn.flush().await.unwrap();
        conn
    }

    async fn exchange(&self, packet: Value) -> Value {
        read(&mut self.begin(packet).await).await
    }

    async fn pair(&self, invite: &Value, name: &str) -> Value {
        assert_eq!(invite["pin"], self.pin);
        let request = json!({"command":"pair", "name":name, "secret":invite["secret"]});
        let response = self.exchange(request.clone()).await;
        assert!(response["data"]["deviceId"].is_string());
        assert!(response["data"]["token"].is_string());
        assert_eq!(self.exchange(request).await["error"], "invalid_invite");
        response["data"].clone()
    }

    async fn request(&self, user: &Value, request: Value) -> Value {
        self.exchange(auth(user, request)).await
    }

    async fn data(&self, user: &Value, request: Value) -> Value {
        let response = self.request(user, request).await;
        assert!(
            response["error"].is_null(),
            "RPC failed: {}",
            response["error"]
        );
        response["data"].clone()
    }
}

fn auth(user: &Value, request: Value) -> Value {
    json!({"token":user["token"], "request":request})
}

async fn read(stream: &mut Stream) -> Value {
    let n = stream.read_u32().await.unwrap() as usize;
    assert!((1..=8 * 1024 * 1024).contains(&n));
    let mut body = vec![0; n];
    stream.read_exact(&mut body).await.unwrap();
    serde_json::from_slice(&body).unwrap()
}

fn check_visible(row: &Value) {
    let keys = [
        "workId",
        "botId",
        "deviceId",
        "requestId",
        "position",
        "revision",
        "receivedAtMs",
        "finishedAtMs",
        "input",
        "reply",
        "state",
        "stopRequested",
        "reason",
        "stopReason",
    ];
    let fields = row.as_object().unwrap();
    assert_eq!(fields.len(), keys.len());
    assert!(keys.iter().all(|key| fields.contains_key(*key)));
    assert!(!row.to_string().contains("private-test-instructions"));
}

async fn exercise() {
    let mut host = Host::start().await;
    host.json(&[
        "create",
        "bot",
        "--provider",
        "faux",
        "--model",
        "faux-1",
        "--instructions",
        "private-test-instructions",
    ]);
    let invite = host.invite();
    let client = host.client(&invite);
    let list = json!({"command":"list"});
    assert_eq!(
        client.exchange(json!({"request":list})).await["error"],
        "invalid_request"
    );
    assert_eq!(
        client.exchange(json!({"token":"", "request":list})).await["error"],
        "unauthorized"
    );

    let phone = client.pair(&invite, "phone").await;
    let tablet = client.pair(&host.invite(), "tablet").await;
    assert_ne!(phone["deviceId"], tablet["deviceId"]);
    let devices = host.json(&["devices"]);
    assert_eq!(devices.as_array().unwrap().len(), 2);
    assert_eq!(devices[0]["deviceId"], phone["deviceId"]);
    assert!(devices[0].get("token").is_none());
    assert_eq!(client.data(&phone, list.clone()).await, json!(["bot"]));

    let send = json!({"command":"send","bot":"bot","requestId":"same-id","text":"你好"});
    for field in ["device", "deviceId"] {
        let mut forged = send.clone();
        forged[field] = tablet["deviceId"].clone();
        assert_eq!(
            client.request(&phone, forged).await["error"],
            "invalid_request"
        );
    }
    for admin in [
        json!({"command":"devices"}),
        json!({"command":"status"}),
        json!({"command":"create","bot":"extra"}),
        json!({"command":"revoke","deviceId":tablet["deviceId"]}),
        json!({"command":"pair","host":"127.0.0.1"}),
    ] {
        assert_eq!(
            client.request(&phone, admin).await["error"],
            "invalid_request"
        );
    }

    // A withdrawal may arrive before an offline send is replayed. The replay
    // and its retries must not start Pi or reserve a second position.
    let mut withdraw = send.clone();
    withdraw["command"] = "withdraw".into();
    let first = client.data(&phone, withdraw.clone()).await;
    check_visible(&first);
    assert_eq!(first["deviceId"], phone["deviceId"]);
    assert_eq!(first["state"], "stopped");
    assert_eq!(first["reason"], "withdrawn");
    assert_eq!(client.data(&phone, send.clone()).await, first);
    assert_eq!(client.data(&phone, withdraw).await, first);
    let mut different = send.clone();
    different["text"] = "other".into();
    assert_eq!(client.request(&phone, different).await["error"], "conflict");
    assert!(host.json(&["status"])["workerPid"].is_null());

    // The other device owns an independent request namespace. This time a
    // real worker performs a full Pi turn, using only the local faux provider.
    let second = client.data(&tablet, send.clone()).await;
    assert_ne!(second["workId"], first["workId"]);
    assert_eq!(second["deviceId"], tablet["deviceId"]);
    let mut watch = client
        .begin(auth(
            &tablet,
            json!({"command":"watch","id":second["workId"]}),
        ))
        .await;
    let done = loop {
        let data = read(&mut watch).await;
        assert!(data["error"].is_null());
        let work = &data["data"]["work"];
        if work["finishedAtMs"].is_number() {
            break work.clone();
        }
    };
    assert_eq!(done["state"], "done");
    assert_eq!(done["reply"]["text"], "收到：你好");
    check_visible(&done);
    assert_eq!(client.data(&tablet, send).await, done);
    let history = client
        .data(&phone, json!({"command":"history","bot":"bot","limit":10}))
        .await;
    assert_eq!(history, json!([done, first]));
    let changes = client
        .data(
            &phone,
            json!({"command":"changes","bot":"bot","after":0,"limit":10}),
        )
        .await;
    assert_eq!(changes, json!([first, done]));
    for row in history
        .as_array()
        .unwrap()
        .iter()
        .chain(changes.as_array().unwrap())
    {
        check_visible(row);
    }

    // No more revisions. Confirm the poll is in flight before revocation,
    // then require the server to deny it well before the 16 s poll deadline.
    let request =
        json!({"command":"changes","bot":"bot","after":done["revision"],"limit":10,"waitMs":16000});
    let mut poll = client.begin(auth(&phone, request)).await;
    assert!(
        timeout(Duration::from_millis(150), poll.read_u8())
            .await
            .is_err()
    );
    host.json(&["revoke", phone["deviceId"].as_str().unwrap()]);
    timeout(Duration::from_secs(3), async {
        assert_eq!(read(&mut poll).await["error"], "unauthorized");
        assert_eq!(poll.read(&mut [0]).await.unwrap(), 0);
    })
    .await
    .unwrap();
    assert_eq!(
        client.request(&phone, list.clone()).await["error"],
        "unauthorized"
    );
    assert_eq!(client.data(&tablet, list.clone()).await, json!(["bot"]));
    assert_eq!(
        client.data(&tablet, json!({"command":"unpair"})).await,
        json!({"ok":true})
    );
    assert_eq!(client.request(&tablet, list).await["error"], "unauthorized");
    assert_eq!(host.json(&["devices"]), json!([]));
    host.stop().await;
}

#[tokio::test]
#[ignore = "build runtime/worker first with npm ci and npm run build"]
async fn paired_phones_are_authorized_for_private_chat_only() {
    timeout(Duration::from_secs(30), exercise())
        .await
        .expect("mobile test timeout");
}

async fn manage_bots() {
    let mut host = Host::start().await;
    let invite = host.invite();
    let client = host.client(&invite);
    let forged =
        json!({"command":"pair","secret":invite["secret"],"name":"phone","canManage":true});
    assert_eq!(client.exchange(forged).await["error"], "invalid_request");
    let user = client.pair(&invite, "phone").await;
    let admin = client.pair(&host.invite_with_access(true), "tablet").await;
    let devices = host.json(&["devices"]);
    assert_eq!(devices[0]["canManage"], false);
    assert_eq!(devices[1]["canManage"], true);

    let catalog = json!({"command":"botCatalog"});
    let get = json!({"command":"getBot","bot":"reader"});
    let save = |profile: &Value| json!({"command":"saveBot","profile":profile});
    let mut original = json!({
        "botId":"reader", "displayName":"  助手 ", "avatar":" 📚 ", "version":0,
        "provider":"faux", "modelId":"faux-1", "instructions":"private-test-instructions",
        "thinking":"default"
    });
    for request in [get.clone(), save(&original)] {
        assert_eq!(client.request(&user, request).await["error"], "forbidden");
    }
    let models = json!([
        {"provider":"faux","modelId":"faux-1","thinking":["default"]},
        {"provider":"faux","modelId":"faux-2","thinking":["default"]},
    ]);
    assert_eq!(host.json(&["models"]), models);
    assert_eq!(
        client.data(&admin, catalog.clone()).await,
        json!({"canManage":true,"avatarImages":true,"bots":[],"models":models})
    );

    for field in [
        "apiKey",
        "credentialRef",
        "workspaceId",
        "extensions",
        "tools",
        "baseUrl",
    ] {
        let mut extra = original.clone();
        extra[field] = json!("forbidden");
        assert_eq!(
            client.request(&admin, save(&extra)).await["error"],
            "invalid_request"
        );
    }
    let mut unavailable = original.clone();
    unavailable["provider"] = "deepseek".into();
    unavailable["modelId"] = "deepseek-flash".into();
    assert_eq!(
        client.request(&admin, save(&unavailable)).await["error"],
        "model_unavailable"
    );
    let mut unsupported = original.clone();
    unsupported["thinking"] = "high".into();
    assert_eq!(
        client.request(&admin, save(&unsupported)).await["error"],
        "invalid_request"
    );
    let create = save(&original);
    let first = client.data(&admin, create.clone()).await;
    original["displayName"] = "助手".into();
    original["avatar"] = "📚".into();
    original["version"] = 1.into();
    assert_eq!(first, original);
    assert_eq!(client.data(&admin, create).await, first);
    assert_eq!(client.data(&admin, get.clone()).await, first);
    assert_eq!(host.json(&["get-bot", "reader"]), first);
    assert_eq!(
        client.data(&user, catalog.clone()).await,
        json!({
            "canManage":false, "avatarImages":true, "models":[],
            "bots":[{"botId":"reader","displayName":"助手","avatar":"📚","version":1}],
        })
    );
    assert_eq!(
        client.data(&user, json!({"command":"list"})).await,
        json!(["reader"])
    );
    assert_eq!(
        client
            .data(&admin, json!({"command":"botCatalog","after":"reader"}))
            .await["bots"],
        json!([])
    );
    assert!(host.json(&["status"])["workerPid"].is_null());

    // Multiple sends are already durable when the model selection changes.
    // The worker has to finish them using v1, then apply v2 in the same chat.
    let one = host.json(&["send", "reader", "开始第一条消息"]);
    let two = host.json(&["send", "reader", "旧配置"]);
    let mut edit = first.clone();
    edit["modelId"] = "faux-2".into();
    edit["instructions"] = "  updated\n".into();
    let edited = client.data(&admin, save(&edit)).await;
    assert_eq!(edited["version"], 2);
    assert_eq!(client.data(&admin, save(&edit)).await, edited);
    assert_eq!(
        client.request(&admin, save(&first)).await["error"],
        "version_conflict"
    );
    assert_eq!(
        client.request(&user, get.clone()).await["error"],
        "forbidden"
    );
    let three = host.json(&["send", "reader", "新配置"]);
    assert_eq!(one["sessionId"], two["sessionId"]);
    assert_eq!(two["sessionId"], three["sessionId"]);
    assert_eq!(two["configVersion"], 1);
    assert_eq!(three["configVersion"], 2);

    let args = [
        "edit",
        "reader",
        "--version",
        "2",
        "--display-name",
        "本机重命名",
        "--avatar",
        "新",
    ];
    let renamed = host.json(&args);
    assert_eq!(renamed["version"], 3);
    assert_eq!(renamed["modelId"], "faux-2");
    assert_eq!(renamed["instructions"], "  updated\n");
    assert_eq!(host.json(&args), renamed);
    assert_eq!(client.data(&admin, get.clone()).await, renamed);
    let visible = json!([{"botId":"reader","displayName":"本机重命名","avatar":"新","version":3}]);
    assert_eq!(client.data(&user, catalog.clone()).await["bots"], visible);
    assert_eq!(host.json(&["bot-catalog"])["bots"], visible);
    let mut stream = client
        .begin(auth(&user, json!({"command":"watch","id":three["workId"]})))
        .await;
    loop {
        let event = read(&mut stream).await;
        assert!(event["error"].is_null());
        if event["data"]["work"]["finishedAtMs"].is_number() {
            break;
        }
    }
    let history = client
        .data(&user, json!({"command":"history","bot":"reader","limit":3}))
        .await;
    assert_eq!(history[2]["reply"]["text"], "收到：开始第一条消息");
    assert_eq!(history[1]["reply"]["text"], "收到：旧配置");
    assert_eq!(history[0]["reply"]["text"], "第二模型：新配置");
    for row in history.as_array().unwrap() {
        check_visible(row);
    }
    // Two editors with the same base version cannot silently overwrite one another.
    let mut left = renamed.clone();
    let mut right = renamed;
    left["displayName"] = "left".into();
    right["displayName"] = "right".into();
    let (a, b) = tokio::join!(
        client.request(&admin, save(&left)),
        client.request(&admin, save(&right)),
    );
    let (accepted, rejected) = if a.get("data").is_some() {
        (a, b)
    } else {
        (b, a)
    };
    assert_eq!(accepted["data"]["version"], 4);
    assert_eq!(rejected["error"], "version_conflict");
    assert_eq!(client.data(&admin, get.clone()).await, accepted["data"]);
    host.json(&["revoke", admin["deviceId"].as_str().unwrap()]);
    assert_eq!(client.request(&admin, get).await["error"], "unauthorized");
    assert_eq!(client.data(&user, catalog).await["canManage"], false);
    host.stop().await;
}

#[tokio::test]
#[ignore = "build runtime/worker first with npm ci and npm run build"]
async fn bot_management_requires_a_grant_and_preserves_private_chat_versions() {
    timeout(Duration::from_secs(30), manage_bots())
        .await
        .expect("bot management test timeout");
}

#[tokio::test]
#[ignore = "loopback TLS phone + disposable runtime"]
async fn photo_is_versioned_private_to_paired_devices_and_can_be_cleared() {
    use base64::engine::general_purpose::STANDARD;
    let mut host = Host::start().await;
    let invite = host.invite();
    let client = host.client(&invite);
    let user = client.pair(&invite, "phone").await;
    let admin = client.pair(&host.invite_with_access(true), "tablet").await;
    let bytes = include_bytes!("fixtures/avatar.jpg");
    let jpeg = STANDARD.encode(bytes);
    let id: String = digest(&SHA256, bytes)
        .as_ref()
        .iter()
        .map(|x| format!("{x:02x}"))
        .collect();
    let submit = json!({
        "command":"saveBot","avatarImage":jpeg,
        "profile":{"botId":"photo","displayName":"影集","avatar":"","avatarId":id,
                   "version":0,"provider":"faux","modelId":"faux-1","instructions":"","thinking":"default"}
    });
    assert_eq!(
        client.request(&user, submit.clone()).await["error"],
        "forbidden"
    );
    let mut bad = submit.clone();
    bad["avatarImage"] = json!(STANDARD.encode(vec![0; 65537]));
    assert_eq!(client.request(&admin, bad).await["error"], "too_large");
    let mut bad = submit.clone();
    bad["avatarImage"] = json!(STANDARD.encode("not a jpeg"));
    assert_eq!(
        client.request(&admin, bad).await["error"],
        "invalid_request"
    );
    let mut bad = submit.clone();
    bad["profile"]["avatarId"] = json!("0".repeat(64));
    assert_eq!(
        client.request(&admin, bad).await["error"],
        "invalid_request"
    );
    let first = client.data(&admin, submit.clone()).await;
    assert_eq!(first["version"], 1);
    assert_eq!(first["avatarId"], id);
    assert_eq!(first, client.data(&admin, submit).await);
    let catalog = client.data(&user, json!({"command":"botCatalog"})).await;
    assert_eq!(catalog["bots"][0]["avatarId"], id);
    assert!(!catalog.to_string().contains(&jpeg));
    let get = json!({"command":"getBotAvatar","bot":"photo","avatarId":id});
    assert_eq!(client.data(&user, get.clone()).await, jpeg);
    let mut stale = first.clone();
    stale["avatarId"] = json!("");
    let mut legacy = first;
    legacy.as_object_mut().unwrap().remove("avatarId");
    legacy["displayName"] = json!("新版");
    let mut renamed = client
        .data(&admin, json!({"command":"saveBot","profile":legacy}))
        .await;
    assert_eq!(renamed["avatarId"], id);
    assert_eq!(renamed["version"], 2);
    assert_eq!(
        client
            .data(&admin, json!({"command":"saveBot","profile":legacy}))
            .await,
        renamed
    );
    assert_eq!(
        client
            .request(&admin, json!({"command":"saveBot","profile":stale}))
            .await["error"],
        "version_conflict"
    );
    assert_eq!(client.data(&user, get.clone()).await, jpeg);
    renamed["avatarId"] = json!("");
    let cleared = client
        .data(&admin, json!({"command":"saveBot","profile":renamed}))
        .await;
    assert_eq!(cleared["version"], 3);
    assert!(cleared["avatarId"].is_null());
    assert_eq!(
        client
            .request(&admin, json!({"command":"saveBot","profile":legacy}))
            .await["error"],
        "version_conflict"
    );
    assert_eq!(
        client.request(&user, get).await["error"],
        "version_conflict"
    );
    assert!(host.json(&["status"])["workerPid"].is_null());
    host.stop().await;
}
