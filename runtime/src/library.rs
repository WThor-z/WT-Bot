//! Desktop model library. Only the local editor and worker see the full profile.
//! The phone catalog is projected from an explicit allow-list on every refresh.
use anyhow::{Context, Result, ensure};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::HashSet,
    fs,
    io::{IsTerminal, Read, Write},
    path::{Path, PathBuf},
    sync::OnceLock,
};
use zeroize::Zeroizing;

const FILE: &str = "model-library.bin";
const LIMIT: u64 = 2 * 1024 * 1024;
static DIRECTORY: OnceLock<PathBuf> = OnceLock::new();
pub fn initialize(dir: &Path) {
    let _ = DIRECTORY.set(dir.to_owned());
}
#[derive(Deserialize)]
struct Profile {
    revision: String,
    providers: Vec<Provider>,
}
#[derive(Deserialize)]
struct Provider {
    id: String,
    models: Vec<Model>,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Model {
    id: String,
    enabled: bool,
    reasoning: bool,
    #[serde(default)]
    thinking_level_map: std::collections::HashMap<String, Option<String>>,
}
pub struct Entry {
    pub provider: String,
    pub id: String,
    pub thinking: Vec<String>,
}

fn projection(raw: &[u8]) -> Result<(String, Vec<Entry>)> {
    let profile: Profile =
        serde_json::from_slice(raw).map_err(|_| anyhow::anyhow!("invalid model library"))?;
    let mut entries = vec![];
    let mut seen = HashSet::new();
    ensure!(
        profile.providers.len() <= 64 && profile.revision.len() <= 64,
        "library limit"
    );
    for p in profile.providers {
        ensure!(
            p.id.starts_with("wt:")
                && p.id.len() <= 256
                && !p.id.chars().any(char::is_control)
                && seen.insert(p.id.clone()),
            "invalid provider"
        );
        let mut ids = HashSet::new();
        for m in p.models {
            ensure!(
                !m.id.trim().is_empty()
                    && m.id.len() <= 256
                    && !m.id.chars().any(char::is_control)
                    && ids.insert(m.id.clone()),
                "invalid model"
            );
            if !m.enabled {
                continue;
            }
            let mut thinking = vec!["default".to_string()];
            if m.reasoning {
                for level in ["off", "minimal", "low", "medium", "high", "xhigh", "max"] {
                    if m.thinking_level_map.get(level).is_some_and(Option::is_some) {
                        thinking.push(level.into());
                    }
                }
            }
            entries.push(Entry {
                provider: p.id.clone(),
                id: m.id,
                thinking,
            });
        }
    }
    ensure!(entries.len() <= 512, "too many enabled models");
    Ok((profile.revision, entries))
}

fn read(dir: &Path) -> Result<Zeroizing<Vec<u8>>> {
    let path = dir.join(FILE);
    if !path.try_exists()? {
        return Ok(Zeroizing::new(
            br#"{"revision":"","providers":[]}"#.to_vec(),
        ));
    }
    #[cfg(windows)]
    crate::windows::check_file(&path)?;
    let meta = fs::symlink_metadata(&path)?;
    ensure!(
        meta.is_file() && meta.len() <= LIMIT + 65536,
        "invalid model file"
    );
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        ensure!(
            meta.mode() & 0o077 == 0 && meta.nlink() == 1,
            "private model file required"
        );
        Ok(Zeroizing::new(fs::read(path)?))
    }
    #[cfg(windows)]
    crate::windows::protect(&fs::read(path)?, false)
}

pub fn configured(dir: &Path) -> bool {
    read(dir)
        .and_then(|v| projection(&v))
        .is_ok_and(|(_, m)| !m.is_empty())
}
pub fn catalog() -> Vec<Entry> {
    DIRECTORY
        .get()
        .and_then(|dir| read(dir).and_then(|v| projection(&v)).ok())
        .map(|(_, m)| m)
        .unwrap_or_default()
}

// Only IDs and current model bindings are needed to edit per-bot overrides.
fn bindings(dir: &Path) -> Result<Vec<Value>> {
    let file = dir.join("host.sqlite");
    if !file.is_file() {
        return Ok(vec![]);
    }
    let db =
        rusqlite::Connection::open_with_flags(file, rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    let mut query = db.prepare(
        "SELECT v.bot_id,
                json_extract(v.config_json, '$.provider'),
                json_extract(v.config_json, '$.modelId'),
                COALESCE(json_extract(v.config_json, '$.thinking'), 'default')
         FROM bot_versions v
         WHERE v.version = (SELECT MAX(version) FROM bot_versions WHERE bot_id = v.bot_id)
         ORDER BY v.bot_id LIMIT 4097",
    )?;
    let rows = query
        .query_map([], |r| {
            Ok(json!({
                "botId": r.get::<_, String>(0)?,
                "provider": r.get::<_, String>(1)?,
                "modelId": r.get::<_, String>(2)?,
                "thinking": r.get::<_, String>(3)?
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    ensure!(rows.len() <= 4096, "too many bots");
    Ok(rows)
}

fn save(dir: &Path, raw: &[u8]) -> Result<()> {
    let (revision, entries) = projection(raw)?;
    let lock_path = dir.join("model-library.lock");
    #[cfg(unix)]
    let lock = {
        use std::os::unix::fs::OpenOptionsExt;
        fs::OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .custom_flags(libc::O_NOFOLLOW)
            .mode(0o600)
            .open(lock_path)?
    };
    #[cfg(windows)]
    let lock = crate::windows::exclusive(&lock_path)?;
    lock.try_lock()?;
    let (current, old) = projection(&read(dir)?)?;
    ensure!(revision == current, "stale revision");
    for bot in bindings(dir)? {
        let bound = |m: &Entry| {
            bot["provider"] == m.provider
                && bot["modelId"] == m.id
                && m.thinking.iter().any(|t| bot["thinking"] == *t)
        };
        ensure!(
            !old.iter().any(bound) || entries.iter().any(bound),
            "model in use"
        );
    }
    let mut next: Value = serde_json::from_slice(raw)?;
    next["revision"] = json!(uuid::Uuid::new_v4().to_string());
    let bytes = Zeroizing::new(serde_json::to_vec(&next)?);
    ensure!(bytes.len() <= LIMIT as usize, "library too large");
    #[cfg(windows)]
    let bytes = crate::windows::protect(&bytes, true)?;
    let name = format!(".models-{}", uuid::Uuid::new_v4());
    let candidate = dir.join(&name);
    let dest = dir.join(FILE);
    let result = crate::relay::save(dir, &name, &bytes).and_then(|()| {
        #[cfg(windows)]
        {
            crate::windows::replace(&candidate, &dest)
        }
        #[cfg(unix)]
        {
            fs::rename(&candidate, &dest)?;
            fs::File::open(dir)?.sync_all()?;
            Ok(())
        }
    });
    if result.is_err() {
        let _ = fs::remove_file(&candidate);
    }
    result
}

pub fn pipe(dir: &Path, write: bool, bots: bool) -> Result<()> {
    ensure!(!std::io::stdout().is_terminal(), "private pipe required");
    crate::relay::private_dir(dir)?;
    if bots {
        serde_json::to_writer(std::io::stdout(), &bindings(dir)?)?;
        return Ok(());
    }
    if write {
        let mut buf = Zeroizing::new(Vec::new());
        std::io::stdin().take(LIMIT + 1).read_to_end(&mut buf)?;
        ensure!(buf.len() <= LIMIT as usize, "library too large");
        save(dir, &buf)?;
    }
    std::io::stdout()
        .write_all(&read(dir)?)
        .context("model storage pipe")
}
