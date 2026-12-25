// Exercise the actual WSS gateway, outbound desktop and mobile protocol without
// an Android SDK, a listening desktop TCP socket or a model provider.
use super::*;
use crate::db::Db;
use wtbot_runtime::mobile::Mobile;

#[test]
fn keys_and_endpoints_are_explicit_and_private() -> Result<()> {
    use std::os::unix::fs::PermissionsExt;
    let root = tempfile::tempdir()?;
    let dir = root.path().join("relay");
    initialize(&dir, "localhost".into())?;
    assert!(initialize(&dir, "localhost".into()).is_err());
    let key = dir.join("desktop.key");
    for bad in [
        "ws://localhost/",
        "wss://name@localhost/",
        "wss://localhost/?key=x",
        "wss://localhost/#foo",
        "wss://localhost:65536",
        "wss://localhost:0",
        "wss://localhost:",
    ] {
        assert!(Desktop::new(bad, &key, None).is_err(), "{bad}");
    }
    assert!(Desktop::new("wss://[::1]:443/phone", &key, None).is_ok());
    fs::set_permissions(&key, fs::Permissions::from_mode(0o644))?;
    assert!(Desktop::new("wss://localhost/", &key, None).is_err());
    Ok(())
}

async fn phone(remote: &Desktop, tls: &TlsConnector, grant: &str, input: Value) -> Result<Value> {
    let stream = remote
        .open(Frame::Connect {
            route: proof(&remote.key),
            access: grant.into(),
        })
        .await?;
    let (phone, pipe) = tokio::io::duplex(CHUNK * 2);
    let request = async move {
        let mut conn = tls
            .connect(ServerName::try_from("wtbot.local")?, phone)
            .await?;
        let bytes = serde_json::to_vec(&input)?;
        conn.write_u32(bytes.len() as u32).await?;
        conn.write_all(&bytes).await?;
        conn.flush().await?;
        let n = conn.read_u32().await? as usize;
        ensure!(n <= 1024 * 1024, "unexpected response size");
        let mut payload = vec![0; n];
        conn.read_exact(&mut payload).await?;
        Ok(serde_json::from_slice(&payload)?)
    };
    let (reply, _) = tokio::join!(request, bridge(stream, pipe));
    reply
}

#[tokio::test]
async fn wss_relay_authenticates_both_layers_and_reconnects() -> Result<()> {
    timeout(Duration::from_secs(20), exercise_relay()).await?
}

async fn exercise_relay() -> Result<()> {
    let root = tempfile::tempdir()?;
    let dir = root.path().join("gateway");
    let data = root.path().join("host");
    crate::private_dir(&data)?;
    initialize(&dir, "127.0.0.1".into())?;
    let listener = TcpListener::bind("127.0.0.1:0").await?;
    let addr = listener.local_addr()?;
    let endpoint = format!("wss://{addr}/phone");
    let key = dir.join("desktop.key");
    let remote = Desktop::new(&endpoint, &key, Some(dir.join("relay.der")))?;
    let start = |listener| -> Result<_> {
        Ok(tokio::spawn(gateway::run(
            listener,
            Some(acceptor(&dir)?),
            dir.clone(),
            keys::routes(&dir)?,
        )))
    };
    let hub = start(listener)?;
    let bad = remote.open(Frame::Register { key: secret() }).await;
    assert!(matches!(bad,Err(e) if e.to_string()=="relay denied"));
    let mobile = Mobile::open_for_routes(&data, None)?;
    let db = Db::open(data.join("host.sqlite")).await?;
    let shared = Shared::new(db.clone(), Some(mobile.clone()), None, Some(remote.clone()));
    let slots = Arc::new(Semaphore::new(4));
    let streams = Arc::new(Semaphore::new(1));
    let daemon = tokio::spawn(remote.clone().run(shared, slots.clone(), streams.clone()));
    let wait = async |online: bool| {
        while (remote.status()["state"] == "online") != online {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    };
    wait(true).await;
    let code = mobile.invite_routes(None, Some(remote.route()), false)?;
    let invite: Value =
        serde_json::from_slice(&URL_SAFE_NO_PAD.decode(code.strip_prefix("wtbot2.").unwrap())?)?;
    let pairing = invite["relay"]["access"].as_str().unwrap();
    let cert: Vec<u8> = rusqlite::Connection::open(data.join("mobile.sqlite"))?.query_row(
        "SELECT cert FROM identity",
        [],
        |row| row.get(0),
    )?;
    assert_eq!(fingerprint(&cert), invite["pin"]);
    let mut roots = rustls::RootCertStore::empty();
    roots.add(cert.into())?;
    let inner = TlsConnector::from(Arc::new(
        rustls::ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()?
        .with_root_certificates(roots)
        .with_no_client_auth(),
    ));
    let reply = phone(
        &remote,
        &inner,
        pairing,
        json!({"command":"pair","name":"test","secret":invite["secret"]}),
    )
    .await?;
    let receipt = &reply["data"];
    let grant = receipt["relayAccess"]
        .as_str()
        .context("missing relay grant")?;
    let request = |req: Value| json!({"token":receipt["token"],"request":req});
    let list = request(json!({"command":"list"}));
    assert!(phone(&remote, &inner, pairing, list.clone()).await.is_err());
    let bad_auth = json!({"token":secret(),"request":{"command":"list"}});
    assert_eq!(
        phone(&remote, &inner, grant, bad_auth).await?["error"],
        "unauthorized"
    );
    let update = request(json!({"command":"relayAccess"}));
    assert_eq!(
        phone(&remote, &inner, grant, update).await?["error"],
        "forbidden"
    );
    // Several WSS frames and TLS records, still a single length-prefixed request.
    let large = request(json!({"command":"list","unknown":"x".repeat(6*CHUNK)}));
    assert_eq!(
        phone(&remote, &inner, grant, large).await?["error"],
        "invalid_request"
    );
    hub.abort();
    let _ = hub.await;
    wait(false).await;
    let restarted = start(TcpListener::bind(addr).await?)?;
    wait(true).await;
    assert_eq!(
        phone(&remote, &inner, grant, list.clone()).await?["data"],
        json!([])
    );
    db.run(|store| {
        store.create_bot(
            "reader",
            &json!({
                "provider":"example","modelId":"m1","credentialRef":"key","workspaceId":"default",
                "instructions":"","tools":[],"extensions":[]
            }),
        )
    })
    .await?;
    let changes = request(json!({
        "command":"changes","bot":"reader","after":0,"limit":1,"waitMs":16000
    }));
    // A dropped phone must release its subscription before the poll deadline.
    // Keep the future in this block so dropping it also closes the actual WSS.
    {
        let poll = phone(&remote, &inner, grant, changes.clone());
        tokio::pin!(poll);
        tokio::select! {
            _ = &mut poll => bail!("long poll ended before disconnect"),
            result = async {
                while streams.available_permits() != 0 {
                    tokio::time::sleep(Duration::from_millis(5)).await;
                }
                // A full subscription pool still admits other operations.
                assert_eq!(phone(&remote, &inner, grant, changes).await?["error"],"busy");
                assert_eq!(phone(&remote, &inner, grant, list.clone()).await?["data"],json!(["reader"]));
                Ok::<_,anyhow::Error>(())
            } => result?
        }
    }
    timeout(Duration::from_secs(2), async {
        while slots.available_permits() != 4 || streams.available_permits() != 1 {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .context("disconnect leaked a relay slot")?;
    mobile.revoke(receipt["deviceId"].as_str().unwrap())?;
    assert!(
        matches!(phone(&remote,&inner,grant,list).await,Err(e) if e.to_string()=="relay denied")
    );
    daemon.abort();
    restarted.abort();
    db.shutdown().await?;
    Ok(())
}

#[test]
fn registration_files_are_scoped_and_never_overwritten() -> Result<()> {
    use std::os::unix::fs::{PermissionsExt, symlink};
    let root = tempfile::tempdir()?;
    let dir = root.path().join("gateway");
    initialize(&dir, "localhost".into())?;
    let default = keys::routes(&dir)?;
    assert_eq!(default.len(), 1);
    for bad in [
        "",
        ".",
        "../other",
        "a/b",
        "name.key",
        "default",
        &"x".repeat(49),
    ] {
        assert!(keys::add(&dir, bad).is_err());
    }
    keys::add(&dir, "lab-2")?;
    let both = keys::routes(&dir)?;
    assert_eq!(both.len(), 2);
    assert!(keys::add(&dir, "lab-2").is_err());
    assert!(keys::routes(&dir)? == both);
    let file = dir.join("desktops/lab-2.key");
    assert_eq!(fs::metadata(&file)?.mode() & 0o777, 0o600);
    fs::set_permissions(&file, fs::Permissions::from_mode(0o644))?;
    assert!(keys::routes(&dir)? == default);
    keys::revoke(&dir, "lab-2")?;
    symlink(dir.join("desktop.key"), &file)?;
    assert!(keys::add(&dir, "lab-2").is_err());
    keys::revoke(&dir, "lab-2")?;
    keys::add(&dir, "lab-2")?;
    assert!(keys::routes(&dir)? != both);
    keys::revoke(&dir, "default")?;
    assert!(keys::routes(&dir)?.is_disjoint(&default));
    assert!(keys::revoke(&dir, "default").is_err());
    Ok(())
}

async fn register(endpoint: &Desktop) -> Result<Socket> {
    endpoint
        .open(Frame::Register {
            key: endpoint.key.to_string(),
        })
        .await
}

async fn incoming(ws: &mut Socket) -> Result<String> {
    while let Some(msg) = ws.next().await {
        match msg? {
            Message::Ping(_) => ws.flush().await?,
            Message::Pong(_) => (),
            other => {
                let Frame::Incoming { ticket, .. } = parse(other)? else {
                    bail!("expected incoming")
                };
                return Ok(ticket);
            }
        }
    }
    bail!("control connection closed")
}

async fn pending(
    remote: &Arc<Desktop>,
    ws: &mut Socket,
) -> Result<(String, tokio::task::JoinHandle<Result<Socket>>)> {
    let client = remote.clone();
    let handle = tokio::spawn(async move {
        client
            .open(Frame::Connect {
                route: proof(&client.key),
                access: secret(),
            })
            .await
    });
    Ok((incoming(ws).await?, handle))
}

#[tokio::test]
async fn shared_relay_isolates_tickets_capacity_replacement_and_live_revocation() -> Result<()> {
    timeout(Duration::from_secs(15), async {
        let root = tempfile::tempdir()?;
        let dir = root.path().join("gateway");
        initialize(&dir, "127.0.0.1".into())?;
        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let endpoint = format!("wss://{}/", listener.local_addr()?);
        let hub = tokio::spawn(gateway::run(
            listener,
            Some(acceptor(&dir)?),
            dir.clone(),
            keys::routes(&dir)?,
        ));
        let desktop =
            |file: &str| Desktop::new(&endpoint, &dir.join(file), Some(dir.join("relay.der")));
        let a = desktop("desktop.key")?;
        let mut first = register(&a).await?;
        keys::add(&dir, "second")?;
        let b = desktop("desktops/second.key")?;
        let mut second = loop {
            if let Ok(ws) = register(&b).await {
                break ws;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        };

        let mut waiting = vec![];
        for _ in 0..16 {
            waiting.push(pending(&a, &mut first).await?.1);
        }
        assert!(
            a.open(Frame::Connect {
                route: proof(&a.key),
                access: secret()
            })
            .await
            .is_err()
        );
        let (ticket, phone) = pending(&b, &mut second).await?;
        // Even knowing another route's ticket cannot redeem or consume it.
        assert!(
            a.open(Frame::Join {
                key: a.key.to_string(),
                ticket: ticket.clone()
            })
            .await
            .is_err()
        );
        let mut replacement = register(&a).await?;
        for task in waiting {
            assert!(task.await?.is_err());
        }
        let mut host = b
            .open(Frame::Join {
                key: b.key.to_string(),
                ticket: ticket.clone(),
            })
            .await?;
        let mut client = phone.await??;
        assert!(
            b.open(Frame::Join {
                key: b.key.to_string(),
                ticket
            })
            .await
            .is_err()
        );
        send(&mut client, Message::Binary(vec![17].into())).await?;
        assert_eq!(host.next().await.unwrap()?.into_data().as_ref(), &[17]);

        let (ticket, next) = pending(&a, &mut replacement).await?;
        keys::revoke(&dir, "second")?;
        assert!(!matches!(client.next().await, Some(Ok(Message::Binary(_)))));
        assert!(register(&b).await.is_err());
        let mut host_a = a
            .open(Frame::Join {
                key: a.key.to_string(),
                ticket,
            })
            .await?;
        let mut phone_a = next.await??;
        send(&mut host_a, Message::Binary(vec![42].into())).await?;
        assert_eq!(phone_a.next().await.unwrap()?.into_data().as_ref(), &[42]);
        hub.abort();
        Ok::<_, anyhow::Error>(())
    })
    .await?
}
