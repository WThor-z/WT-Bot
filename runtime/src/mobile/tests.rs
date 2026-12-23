use std::{
    fs,
    os::unix::fs::{PermissionsExt, symlink},
    sync::Barrier,
};

use super::*;
use tempfile::TempDir;
use tokio::time::timeout;
use tokio_rustls::{
    TlsConnector,
    rustls::{self, ClientConfig, RootCertStore},
};

fn private_dir() -> TempDir {
    tempfile::Builder::new()
        .permissions(fs::Permissions::from_mode(0o700))
        .tempdir()
        .unwrap()
}

fn fixture() -> (TempDir, Mobile) {
    let dir = private_dir();
    let mobile = Mobile::open(dir.path(), 4040).unwrap();
    (dir, mobile)
}

fn invite(mobile: &Mobile, host: &str) -> Value {
    let code = mobile.invite(host).unwrap();
    let payload = code.strip_prefix("wtbot1.").unwrap();
    assert!(!payload.contains('='));
    let data: Value = serde_json::from_slice(&URL_SAFE_NO_PAD.decode(payload).unwrap()).unwrap();
    assert_eq!(data["host"], host);
    assert_eq!(data["port"], 4040);
    assert_eq!(data.as_object().unwrap().len(), 4);
    let pin = data["pin"].as_str().unwrap();
    assert_eq!(pin.len(), 64);
    assert!(
        pin.bytes()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
    );
    assert_eq!(
        URL_SAFE_NO_PAD
            .decode(data["secret"].as_str().unwrap())
            .unwrap()
            .len(),
        32
    );
    data
}

fn secret(mobile: &Mobile) -> String {
    invite(mobile, "10.0.2.2")["secret"]
        .as_str()
        .unwrap()
        .into()
}

fn pair(mobile: &Mobile, name: &str) -> (String, String) {
    let pair = mobile.pair(&secret(mobile), name).unwrap();
    let id = pair["deviceId"].as_str().unwrap().into();
    let token = pair["token"].as_str().unwrap();
    assert_eq!(URL_SAFE_NO_PAD.decode(token).unwrap().len(), 32);
    (id, token.into())
}

#[test]
fn invitations_are_short_lived_replaced_and_never_persisted() {
    let (dir, mobile) = fixture();
    assert!(mobile.invite("http://127.0.0.1:4040").is_err());
    let old = secret(&mobile);
    let next = secret(&mobile);
    assert_ne!(old, next);
    assert!(mobile.pair(&old, "phone").is_err());
    assert!(mobile.pair(&next, "").is_err());
    assert!(mobile.pair(&next, "bad\nname").is_err());
    assert!(mobile.pair(&next, &"x".repeat(81)).is_err());
    assert!(mobile.pair(&next, "phone").is_ok());
    assert!(mobile.pair(&next, "phone").is_err());

    assert_eq!(INVITE_LIFETIME, Duration::from_secs(300));
    let stale = secret(&mobile);
    mobile.0.invite.lock().unwrap().as_mut().unwrap().issued -= INVITE_LIFETIME;
    assert!(mobile.pair(&stale, "phone").is_err());
    let slept = secret(&mobile);
    mobile.0.invite.lock().unwrap().as_mut().unwrap().wall_time -= INVITE_LIFETIME;
    assert!(mobile.pair(&slept, "phone").is_err());
    let pending = secret(&mobile);
    drop(mobile);
    let mobile = Mobile::open(dir.path(), 4040).unwrap();
    assert!(mobile.pair(&pending, "phone").is_err());
    assert_eq!(mobile.devices().as_array().unwrap().len(), 1);
}

#[test]
fn parallel_redemption_mints_only_one_device() {
    let (_dir, mobile) = fixture();
    let code = secret(&mobile);
    let barrier = Barrier::new(8);
    std::thread::scope(|threads| {
        let jobs: Vec<_> = (0..8)
            .map(|_| {
                threads.spawn(|| {
                    barrier.wait();
                    mobile.pair(&code, "phone")
                })
            })
            .collect();
        let accepted = jobs
            .into_iter()
            .filter_map(|job| job.join().unwrap().ok())
            .count();
        assert_eq!(accepted, 1);
    });
    assert_eq!(mobile.devices().as_array().unwrap().len(), 1);
}

#[tokio::test]
async fn revocation_invalidates_existing_watches_and_survives_restart() {
    let (dir, mobile) = fixture();
    let (first, token) = pair(&mobile, "测试手机");
    let (second, other) = pair(&mobile, "tablet");
    let mut changes = mobile.changes();
    let reader = mobile.clone();
    assert_eq!(reader.authorize(&token).unwrap(), first);
    assert!(reader.authorize(&first).is_err());
    let listed = mobile.devices();
    assert_eq!(listed[0]["name"], "测试手机");
    assert_eq!(listed[0].as_object().unwrap().len(), 4);
    assert_eq!(listed[0]["canManage"], false);
    assert!(listed[0]["pairedAtMs"].is_number());
    assert!(listed[0].get("tokenHash").is_none());
    assert_eq!(listed[0]["deviceId"], first);

    mobile.revoke(&first).unwrap();
    timeout(Duration::from_secs(1), changes.changed())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(*changes.borrow_and_update(), 1);
    assert!(reader.authorize(&token).is_err());
    assert_eq!(reader.authorize(&other).unwrap(), second);
    assert!(mobile.revoke(&first).is_err());
    assert!(!changes.has_changed().unwrap());
    drop(reader);
    drop(mobile);
    let reopened = Mobile::open(dir.path(), 4040).unwrap();
    assert!(reopened.authorize(&token).is_err());
    assert_eq!(reopened.authorize(&other).unwrap(), second);
    assert_eq!(reopened.devices().as_array().unwrap().len(), 1);
}

#[test]
fn only_token_digest_is_stored_and_failed_commit_does_not_publish() {
    let (dir, mobile) = fixture();
    let code = secret(&mobile);
    let receipt = mobile.pair(&code, "phone").unwrap();
    let token = receipt["token"].as_str().unwrap();
    let id = receipt["deviceId"].as_str().unwrap();
    assert!(mobile.authorize(&code).is_err());
    let path = dir.path().join("mobile.sqlite");
    assert_eq!(
        fs::metadata(&path).unwrap().permissions().mode() & 0o777,
        0o600
    );
    let raw = fs::read(path).unwrap();
    for private in [&code[..], token] {
        assert!(!raw.windows(private.len()).any(|w| w == private.as_bytes()));
    }
    let digest = hash(token.as_bytes());
    assert!(raw.windows(digest.len()).any(|w| w == digest));
    let changes = mobile.changes();
    mobile
        .0
        .db
        .lock()
        .unwrap()
        .execute_batch("PRAGMA query_only=ON")
        .unwrap();
    assert!(mobile.revoke(id).is_err());
    assert!(!changes.has_changed().unwrap());
    assert_eq!(mobile.authorize(token).unwrap(), id);
    assert!(mobile.pair(&secret(&mobile), "tablet").is_err());
    assert_eq!(mobile.devices().as_array().unwrap().len(), 1);
}

#[test]
fn rejects_untrusted_storage_without_silently_changing_identity() {
    let dir = private_dir();
    fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o755)).unwrap();
    assert!(Mobile::open(dir.path(), 4040).is_err());
    fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o700)).unwrap();
    let path = dir.path().join("mobile.sqlite");
    let other = dir.path().join("other");
    fs::write(&other, b"unrelated").unwrap();
    symlink(&other, &path).unwrap();
    assert!(Mobile::open(dir.path(), 4040).is_err());
    assert_eq!(fs::read(&other).unwrap(), b"unrelated");
    fs::remove_file(&path).unwrap();
    let mobile = Mobile::open(dir.path(), 4040).unwrap();
    mobile
        .0
        .db
        .lock()
        .unwrap()
        .execute("DELETE FROM identity", [])
        .unwrap();
    drop(mobile);
    assert!(Mobile::open(dir.path(), 4040).is_err());
}

#[test]
fn active_device_limit_is_released_by_revocation() {
    let (_dir, mobile) = fixture();
    let (first, _) = pair(&mobile, "phone");
    for _ in 1..MAX_DEVICES {
        pair(&mobile, "tablet");
    }
    assert!(mobile.pair(&secret(&mobile), "more").is_err());
    mobile.revoke(&first).unwrap();
    pair(&mobile, "replacement");
    assert_eq!(mobile.devices().as_array().unwrap().len(), MAX_DEVICES);
}

#[tokio::test]
async fn advertised_pin_matches_tls_leaf_across_addresses_protocols_and_restarts() {
    let (dir, mobile) = fixture();
    let original = invite(&mobile, "10.0.2.2");
    drop(mobile);
    let mobile = Mobile::open(dir.path(), 4040).unwrap();
    assert_eq!(invite(&mobile, "127.0.0.1")["pin"], original["pin"]);
    let der: Vec<u8> = mobile
        .0
        .db
        .lock()
        .unwrap()
        .query_row("SELECT cert FROM identity", [], |row| row.get(0))
        .unwrap();
    let mut roots = RootCertStore::empty();
    roots.add(der.into()).unwrap();
    let acceptor = mobile.acceptor();
    for version in [&rustls::version::TLS12, &rustls::version::TLS13] {
        let config = ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_protocol_versions(&[version])
        .unwrap()
        .with_root_certificates(roots.clone())
        .with_no_client_auth();
        let connector = TlsConnector::from(Arc::new(config));
        let (server_io, client_io) = tokio::io::duplex(16 * 1024);
        let name = ServerName::try_from("wtbot.local").unwrap();
        let (server, client) = timeout(Duration::from_secs(3), async {
            tokio::join!(
                acceptor.accept(server_io),
                connector.connect(name, client_io)
            )
        })
        .await
        .unwrap();
        let _server = server.unwrap();
        let client = client.unwrap();
        let leaf = &client.get_ref().1.peer_certificates().unwrap()[0];
        let pin: String = hash(leaf.as_ref())
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        assert_eq!(original["pin"], pin);
    }
    let (_dir, another) = fixture();
    assert_ne!(invite(&another, "10.0.2.2")["pin"], original["pin"]);
}

#[test]
fn documented_device_schema_matches_the_runtime() {
    assert_eq!(
        include_str!("../../../docs/runtime/mobile.sql"),
        include_str!("../../migrations/mobile_v3.sql")
    );
}

#[test]
fn migrate_chat_devices_and_grant_management_only_by_local_invite() {
    let (dir, mobile) = fixture();
    let (old, token) = pair(&mobile, "old phone");
    let pin = mobile.0.pin.clone();
    mobile
        .0
        .db
        .lock()
        .unwrap()
        .execute_batch("ALTER TABLE devices DROP COLUMN relay_hash; ALTER TABLE devices DROP COLUMN can_manage; PRAGMA user_version=1;")
        .unwrap();
    drop(mobile);
    let mobile = Mobile::open(dir.path(), 4040).unwrap();
    assert_eq!(mobile.0.pin, pin);
    assert_eq!(mobile.authorize(&token).unwrap(), old);
    assert!(!mobile.can_manage(&old));
    let grant = mobile.invite_with_access("localhost", true).unwrap();
    let payload: Value = serde_json::from_slice(
        &URL_SAFE_NO_PAD
            .decode(grant.strip_prefix("wtbot1.").unwrap())
            .unwrap(),
    )
    .unwrap();
    assert!(payload.get("canManage").is_none());
    let data = mobile
        .pair(payload["secret"].as_str().unwrap(), "new phone")
        .unwrap();
    let id = mobile.authorize(data["token"].as_str().unwrap()).unwrap();
    assert!(mobile.can_manage(&id));
    let (ordinary, _) = pair(&mobile, "tablet");
    assert!(!mobile.can_manage(&ordinary));
    drop(mobile);
    let mobile = Mobile::open(dir.path(), 4040).unwrap();
    assert!(mobile.can_manage(&id));
    assert!(!mobile.can_manage(&old));
    mobile.revoke(&id).unwrap();
    assert!(!mobile.can_manage(&id));
}

#[test]
fn relay_invites_and_grants_are_distinct_bound_to_the_device_and_revocable() {
    let dir = private_dir();
    let host = Mobile::open_for_routes(dir.path(), None).unwrap();
    assert!(host.invite("localhost").is_err());
    let code = host
        .invite_routes(None, Some(json!({"url":"wss://relay.example.org/"})), true)
        .unwrap();
    let data: Value = serde_json::from_slice(
        &URL_SAFE_NO_PAD
            .decode(code.strip_prefix("wtbot2.").unwrap())
            .unwrap(),
    )
    .unwrap();
    assert!(data.get("host").is_none() && data.get("port").is_none());
    let pairing = data["secret"].as_str().unwrap();
    let grant = credential_hash(data["relay"]["access"].as_str().unwrap()).unwrap();
    assert!(host.admits_relay(grant));
    assert!(
        host.pair_via(pairing, "wrong route", Some([1; 32]))
            .is_err()
    );
    let receipt = host.pair_via(pairing, "phone", Some(grant)).unwrap();
    let access = credential_hash(receipt["relayAccess"].as_str().unwrap()).unwrap();
    let token = receipt["token"].as_str().unwrap();
    assert!(!host.admits_relay(grant));
    assert!(host.admits_relay(access));
    let id = host.authorize_via(token, Some(access)).unwrap();
    assert!(host.can_manage(&id));
    assert!(host.authorize_via(token, Some(grant)).is_err());
    drop(host);
    let host = Mobile::open(dir.path(), 4040).unwrap();
    let (other, other_token) = pair(&host, "second phone");
    let other_access = credential_hash(&host.enable_relay(&other).unwrap()).unwrap();
    assert!(host.admits_relay(other_access));
    assert!(host.authorize_via(token, Some(other_access)).is_err());
    assert!(host.authorize_via(&other_token, Some(access)).is_err());
    assert_eq!(host.authorize_via(token, Some(access)).unwrap(), id);
    host.revoke(&id).unwrap();
    assert!(!host.admits_relay(access));
    assert!(host.authorize(token).is_err());
    assert!(host.admits_relay(other_access));
}

#[test]
fn v2_admin_keeps_identity_and_must_opt_in_to_remote_access() {
    let (dir, host) = fixture();
    let (id, token) = pair(&host, "existing phone");
    let pin = host.0.pin.clone();
    host.0.db.lock().unwrap().execute_batch(
        "UPDATE devices SET can_manage=1; ALTER TABLE devices DROP COLUMN relay_hash; PRAGMA user_version=2;"
    ).unwrap();
    drop(host);
    let host = Mobile::open(dir.path(), 4040).unwrap();
    assert_eq!(host.0.pin, pin);
    assert_eq!(host.authorize(&token).unwrap(), id);
    assert!(host.can_manage(&id));
    assert!(host.0.devices.read().unwrap()[0].relay_hash.is_none());
    let old = credential_hash(&host.enable_relay(&id).unwrap()).unwrap();
    assert!(host.admits_relay(old));
    let new = credential_hash(&host.enable_relay(&id).unwrap()).unwrap();
    assert!(!host.admits_relay(old));
    assert!(host.authorize_via(&token, Some(old)).is_err());
    assert_eq!(host.authorize_via(&token, Some(new)).unwrap(), id);
    let stored: Vec<u8> = host
        .0
        .db
        .lock()
        .unwrap()
        .query_row(
            "SELECT relay_hash FROM devices WHERE device_id=?1",
            [&id],
            |r| r.get(0),
        )
        .unwrap();
    assert_eq!(stored, new);
}
