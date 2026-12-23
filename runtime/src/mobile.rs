//! Authentication for the optional mobile listener. Only the local control
//! socket should expose invite, devices or revoke. Open once under the host's
//! directory lock and share clones with the listener and control socket.

use std::{
    path::Path,
    sync::{Arc, Mutex, RwLock},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use anyhow::{Result, anyhow, ensure};
use aws_lc_rs::{
    digest::{SHA256, digest},
    rand::{SecureRandom, SystemRandom},
};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use rusqlite::{Connection, params};
use serde::Serialize;
use serde_json::{Value, json};
use subtle::ConstantTimeEq;
use tokio::sync::watch;
use tokio_rustls::{TlsAcceptor, rustls::pki_types::ServerName};
use uuid::Uuid;
use zeroize::Zeroizing;

mod storage;
#[cfg(test)]
mod tests;

const INVITE_LIFETIME: Duration = Duration::from_secs(300);
const MAX_DEVICES: usize = 32;
const NAME_LIMIT: usize = 80;

#[derive(Clone)]
pub struct Mobile(Arc<Inner>);

struct Inner {
    acceptor: TlsAcceptor,
    pin: String,
    port: Option<u16>,
    invite: Mutex<Option<Invite>>,
    // Writers serialize through the database lock and publish to the small
    // read cache only after commit. Authorization never waits on disk I/O.
    db: Mutex<Connection>,
    devices: RwLock<Vec<Device>>,
    changes: watch::Sender<u64>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Device {
    device_id: String,
    name: String,
    paired_at_ms: i64,
    can_manage: bool,
    #[serde(skip)]
    token_hash: [u8; 32],
    #[serde(skip)]
    relay_hash: Option<[u8; 32]>,
}

struct Invite {
    secret_hash: [u8; 32],
    relay_hash: Option<[u8; 32]>,
    can_manage: bool,
    issued: Instant,
    wall_time: SystemTime,
}

impl Invite {
    fn fresh(&self) -> bool {
        // Also check wall time: on Linux CLOCK_MONOTONIC pauses during suspend.
        self.issued.elapsed() < INVITE_LIFETIME
            && self
                .wall_time
                .elapsed()
                .is_ok_and(|age| age < INVITE_LIFETIME)
    }

    fn matches(&self, secret: &[u8; 32]) -> bool {
        self.fresh() && bool::from(self.secret_hash.ct_eq(secret))
    }
}

fn random_credential() -> Result<String> {
    let mut bytes = Zeroizing::new([0u8; 32]);
    SystemRandom::new()
        .fill(&mut *bytes)
        .map_err(|_| anyhow!("OS randomness unavailable"))?;
    Ok(URL_SAFE_NO_PAD.encode(&bytes[..]))
}

fn hash(bytes: &[u8]) -> [u8; 32] {
    let mut out = [0; 32];
    out.copy_from_slice(digest(&SHA256, bytes).as_ref());
    out
}

fn credential_hash(credential: &str) -> Result<[u8; 32]> {
    ensure!(credential.len() == 43, "unauthorized");
    Ok(hash(credential.as_bytes()))
}

fn valid_name(name: &str) -> bool {
    !name.is_empty() && name.chars().count() <= NAME_LIMIT && !name.chars().any(char::is_control)
}

impl Mobile {
    pub fn open(dir: &Path, port: u16) -> Result<Self> {
        Self::open_for_routes(dir, Some(port))
    }

    pub fn open_for_routes(dir: &Path, port: Option<u16>) -> Result<Self> {
        ensure!(port != Some(0), "a bound mobile port is required");
        let db = storage::open(dir)?;
        let (acceptor, pin) = storage::identity(&db)?;
        let devices = storage::devices(&db)?;
        Ok(Self(Arc::new(Inner {
            acceptor,
            pin,
            port,
            invite: Mutex::new(None),
            db: Mutex::new(db),
            devices: RwLock::new(devices),
            changes: watch::channel(0).0,
        })))
    }

    pub fn acceptor(&self) -> TlsAcceptor {
        self.0.acceptor.clone()
    }

    /// Replacing the one in-memory grant also invalidates a previously copied code.
    pub fn invite(&self, host: &str) -> Result<String> {
        self.invite_with_access(host, false)
    }

    /// The grant stays on the host. Neither an edited QR code nor the pairing
    /// request can turn a chat-only invitation into a management capability.
    pub fn invite_with_access(&self, host: &str, can_manage: bool) -> Result<String> {
        self.invite_routes(Some(host), None, can_manage)
    }

    /// Only issue a route credential for an explicit relay invitation. The relay
    /// sees this credential, never the pairing secret or the device token.
    pub fn invite_routes(
        &self,
        host: Option<&str>,
        relay: Option<Value>,
        can_manage: bool,
    ) -> Result<String> {
        ensure!(
            host.is_some() || relay.is_some(),
            "specify --host or --relay"
        );
        let mut envelope = json!({"pin": self.0.pin});
        if let Some(host) = host {
            ensure!(
                ServerName::try_from(host).is_ok(),
                "expected a host name or IP address"
            );
            envelope["host"] = json!(host);
            envelope["port"] = json!(
                self.0
                    .port
                    .ok_or_else(|| anyhow!("direct listener disabled"))?
            );
        }
        let mut relay_hash = None;
        let mut prefix = "wtbot1";
        if let Some(mut route) = relay {
            ensure!(route.is_object(), "invalid relay");
            let access = random_credential()?;
            relay_hash = Some(credential_hash(&access)?);
            route["access"] = json!(access);
            envelope["relay"] = route;
            prefix = "wtbot2";
        }
        let secret = random_credential()?;
        let grant = Invite {
            secret_hash: credential_hash(&secret)?,
            relay_hash,
            can_manage,
            issued: Instant::now(),
            wall_time: SystemTime::now(),
        };
        envelope["secret"] = json!(secret);
        let encoded = URL_SAFE_NO_PAD.encode(serde_json::to_vec(&envelope)?);
        *self.0.invite.lock().unwrap() = Some(grant);
        Ok(format!("{prefix}.{encoded}"))
    }

    /// Run on a blocking thread. A valid grant is consumed atomically before
    /// storage so racing requests can never mint two device credentials.
    pub fn pair(&self, secret: &str, name: &str) -> Result<Value> {
        self.pair_via(secret, name, None)
    }

    pub fn pair_via(&self, secret: &str, name: &str, proof: Option<[u8; 32]>) -> Result<Value> {
        let name = name.trim();
        ensure!(valid_name(name), "invalid device name");
        let supplied = credential_hash(secret)?;
        let grant = {
            let mut grant = self.0.invite.lock().unwrap();
            ensure!(
                grant.as_ref().is_some_and(
                    |g| g.matches(&supplied) && proof.is_none_or(|p| g.relay_hash == Some(p))
                ),
                "unauthorized"
            );
            grant.take().unwrap()
        };
        let db = self.0.db.lock().unwrap();
        ensure!(
            self.0.devices.read().unwrap().len() < MAX_DEVICES,
            "device limit reached"
        );
        let token = random_credential()?;
        let access = grant.relay_hash.map(|_| random_credential()).transpose()?;
        let device = Device {
            device_id: format!("mobile-{}", Uuid::new_v4()),
            name: name.to_owned(),
            can_manage: grant.can_manage,
            relay_hash: access.as_deref().map(credential_hash).transpose()?,
            paired_at_ms: SystemTime::now()
                .duration_since(UNIX_EPOCH)?
                .as_millis()
                .try_into()?,
            token_hash: credential_hash(&token)?,
        };
        db.execute(
            "INSERT INTO devices(device_id,name,paired_at_ms,token_hash,can_manage,relay_hash) VALUES (?1,?2,?3,?4,?5,?6)",
            params![
                device.device_id,
                device.name,
                device.paired_at_ms,
                device.token_hash,
                device.can_manage,
                device.relay_hash
            ],
        )?;
        let mut receipt = json!({"deviceId":device.device_id, "token":token});
        if let Some(access) = access {
            receipt["relayAccess"] = json!(access);
        }
        self.0.devices.write().unwrap().push(device);
        Ok(receipt)
    }

    pub fn authorize(&self, token: &str) -> Result<String> {
        self.authorize_via(token, None)
    }

    pub fn authorize_via(&self, token: &str, proof: Option<[u8; 32]>) -> Result<String> {
        let supplied = credential_hash(token)?;
        self.0
            .devices
            .read()
            .unwrap()
            .iter()
            .find(|device| {
                bool::from(device.token_hash.ct_eq(&supplied))
                    && proof.is_none_or(|p| device.relay_hash == Some(p))
            })
            .map(|device| device.device_id.clone())
            .ok_or_else(|| anyhow!("unauthorized"))
    }

    /// Cheap admission before allocating an outbound data connection.
    /// Device authorization is checked again inside pinned TLS.
    pub fn admits_relay(&self, proof: [u8; 32]) -> bool {
        self.0
            .invite
            .lock()
            .unwrap()
            .as_ref()
            .is_some_and(|g| g.relay_hash == Some(proof) && g.fresh())
            || self
                .0
                .devices
                .read()
                .unwrap()
                .iter()
                .any(|d| d.relay_hash == Some(proof))
    }

    /// An already authenticated direct client can add or replace its relay
    /// credential without changing its device identity or pending requests.
    pub fn enable_relay(&self, id: &str) -> Result<String> {
        let access = random_credential()?;
        let digest = credential_hash(&access)?;
        let db = self.0.db.lock().unwrap();
        ensure!(
            db.execute(
                "UPDATE devices SET relay_hash=?1 WHERE device_id=?2",
                params![digest, id]
            )? == 1,
            "unauthorized"
        );
        if let Some(device) = self
            .0
            .devices
            .write()
            .unwrap()
            .iter_mut()
            .find(|d| d.device_id == id)
        {
            device.relay_hash = Some(digest);
        }
        self.0.changes.send_modify(|r| *r = r.wrapping_add(1));
        Ok(access)
    }

    pub fn can_manage(&self, device_id: &str) -> bool {
        self.0
            .devices
            .read()
            .unwrap()
            .iter()
            .any(|d| d.device_id == device_id && d.can_manage)
    }

    pub fn devices(&self) -> Value {
        json!(&*self.0.devices.read().unwrap())
    }

    /// Run on a blocking thread. Publish the invalidation after both durable
    /// state and the live authorization cache have stopped accepting the token.
    pub fn revoke(&self, id: &str) -> Result<()> {
        let db = self.0.db.lock().unwrap();
        let deleted = db.execute("DELETE FROM devices WHERE device_id=?1", [id])?;
        ensure!(deleted == 1, "unknown device");
        self.0
            .devices
            .write()
            .unwrap()
            .retain(|d| d.device_id != id);
        self.0
            .changes
            .send_modify(|revision| *revision = revision.wrapping_add(1));
        Ok(())
    }

    /// Subscribe before authorizing a long-lived request, then reauthorize its
    /// token whenever this receiver changes (including coalesced notifications).
    pub fn changes(&self) -> watch::Receiver<u64> {
        self.0.changes.subscribe()
    }
}
