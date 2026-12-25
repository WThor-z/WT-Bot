//! Dedicated private SQLite store for one pinned server identity and the
//! bounded device registry. An existing, unreadable identity fails closed.

use std::{fs, path::Path, sync::Arc, time::Duration};

use anyhow::{Result, ensure};
use rusqlite::{Connection, OpenFlags, params};
use tokio_rustls::{
    TlsAcceptor,
    rustls::{self, ServerConfig, pki_types::PrivatePkcs8KeyDer},
};
use zeroize::Zeroizing;

use super::{Device, MAX_DEVICES, hash, valid_name};

const FILE: &str = "mobile.sqlite";

pub(super) fn open(dir: &Path) -> Result<Connection> {
    let path = dir.join(FILE);
    let fresh = !path.try_exists()?;
    #[cfg(windows)]
    {
        crate::windows::private_dir(dir)?;
        if fresh {
            fs::File::create_new(&path)?;
        }
        crate::windows::check_file(&path)?;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
        let root = fs::symlink_metadata(dir)?;
        // SAFETY: geteuid has no arguments or preconditions.
        let uid = unsafe { libc::geteuid() };
        ensure!(
            root.is_dir() && root.uid() == uid && root.mode() & 0o777 == 0o700,
            "mobile data directory must be private (0700)"
        );
        let meta = fs::OpenOptions::new()
            .write(true)
            .read(true)
            .create_new(fresh)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(&path)?
            .metadata()?;
        ensure!(
            meta.is_file()
                && meta.uid() == uid
                && meta.nlink() == 1
                && meta.mode() & 0o777 == 0o600,
            "mobile database must be a private regular file (0600)"
        );
    }
    let mut db = Connection::open_with_flags(
        path,
        OpenFlags::SQLITE_OPEN_READ_WRITE
            | OpenFlags::SQLITE_OPEN_NOFOLLOW
            | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )?;
    db.busy_timeout(Duration::from_millis(500))?;
    db.execute_batch(
        "PRAGMA trusted_schema=OFF;
                      PRAGMA synchronous=FULL;
                      PRAGMA secure_delete=ON;
                      PRAGMA cache_size=-128;",
    )?;
    if fresh {
        let identity =
            rcgen::generate_simple_self_signed(vec!["wtbot.local".into(), "localhost".into()])?;
        let key = Zeroizing::new(identity.signing_key.serialize_der());
        let tx = db.transaction()?;
        tx.execute_batch(include_str!("../../migrations/mobile_v3.sql"))?;
        tx.execute(
            "INSERT INTO identity VALUES (1, ?1, ?2)",
            params![identity.cert.der().as_ref(), &key[..]],
        )?;
        tx.commit()?;
    } else {
        let version: i64 = db.pragma_query_value(None, "user_version", |row| row.get(0))?;
        if matches!(version, 1 | 2) {
            let tx = db.transaction()?;
            if version == 1 {
                tx.execute_batch("ALTER TABLE devices ADD COLUMN can_manage INTEGER NOT NULL DEFAULT 0 CHECK (can_manage IN (0,1));")?;
            }
            tx.execute_batch(
                "ALTER TABLE devices ADD COLUMN relay_hash BLOB CHECK (relay_hash IS NULL OR length(relay_hash)=32);
                 PRAGMA user_version=3;",
            )?;
            tx.commit()?;
        } else {
            ensure!(version == 3, "unrecognized mobile database");
        }
    }
    Ok(db)
}

pub(super) fn identity(db: &Connection) -> Result<(TlsAcceptor, String)> {
    let (cert, key): (Vec<u8>, Vec<u8>) = db.query_row(
        "SELECT cert,key FROM identity WHERE id=1 AND length(cert)<=16384 AND length(key)<=16384",
        [],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )?;
    let pin = hash(&cert).iter().map(|b| format!("{b:02x}")).collect();
    let mut config = ServerConfig::builder_with_provider(Arc::new(
        rustls::crypto::aws_lc_rs::default_provider(),
    ))
    .with_safe_default_protocol_versions()?
    .with_no_client_auth()
    .with_single_cert(vec![cert.into()], PrivatePkcs8KeyDer::from(key).into())?;
    config.session_storage = rustls::server::ServerSessionMemoryCache::new(MAX_DEVICES);
    config.send_tls13_tickets = 1;
    Ok((TlsAcceptor::from(Arc::new(config)), pin))
}

pub(super) fn devices(db: &Connection) -> Result<Vec<Device>> {
    let mut select = db.prepare(
        "SELECT device_id,name,paired_at_ms,token_hash,can_manage,relay_hash FROM devices ORDER BY rowid LIMIT ?1",
    )?;
    let mut rows = select.query([MAX_DEVICES as i64 + 1])?;
    let mut devices = Vec::new();
    while let Some(row) = rows.next()? {
        let device = Device {
            device_id: row.get(0)?,
            name: row.get(1)?,
            paired_at_ms: row.get(2)?,
            token_hash: row.get(3)?,
            relay_hash: row.get(5)?,
            can_manage: row.get::<_, i64>(4)? == 1,
        };
        ensure!(
            devices.len() < MAX_DEVICES && valid_name(&device.name) && !device.device_id.is_empty(),
            "invalid mobile device registry"
        );
        devices.push(device);
    }
    Ok(devices)
}
