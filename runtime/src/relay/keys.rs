//! Local operator commands. A private file is the authority for each route.
//! The gateway keeps only route digests, and never writes to the directory.
use super::*;
use std::{collections::HashSet, fs::File};

const LIMIT: usize = 256;
const DEFAULT: &str = "default";

fn filename(name: &str) -> Result<String> {
    ensure!(
        (1..=48).contains(&name.len())
            && name
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_')),
        "use 1-48 ASCII letters, digits, hyphens or underscores"
    );
    Ok(if name == DEFAULT {
        "desktop.key".into()
    } else {
        format!("desktops/{name}.key")
    })
}

fn names(dir: &Path) -> Result<Vec<String>> {
    let mut names = vec![];
    if dir.join("desktop.key").try_exists()? {
        names.push(DEFAULT.to_owned());
    }
    let managed = dir.join("desktops");
    if managed.try_exists()? {
        let meta = fs::symlink_metadata(&managed)?;
        ensure!(
            meta.is_dir() && meta.mode() & 0o077 == 0,
            "insecure desktops directory"
        );
        for entry in fs::read_dir(managed)? {
            let file = entry?.file_name();
            let Some(name) = file.to_str().and_then(|s| s.strip_suffix(".key")) else {
                continue;
            };
            if name == DEFAULT || filename(name).is_err() {
                continue;
            }
            ensure!(names.len() < LIMIT, "too many desktop keys");
            names.push(name.to_owned());
        }
    }
    names.sort();
    Ok(names)
}

fn lock(dir: &Path) -> Result<File> {
    ensure!(dir.is_dir(), "relay directory not found");
    crate::private_dir(dir)?;
    let folder = File::open(dir)?;
    folder.lock()?;
    Ok(folder)
}

pub(crate) fn add(dir: &Path, name: &str) -> Result<()> {
    let file = filename(name)?;
    let folder = lock(dir)?;
    let existing = names(dir)?;
    ensure!(
        dir.join("relay.der").is_file() || !existing.is_empty(),
        "run relay-init first"
    );
    ensure!(existing.len() < LIMIT, "desktop key limit reached");
    ensure!(!existing.iter().any(|n| n == name), "name already exists");
    if name != DEFAULT {
        crate::private_dir(&dir.join("desktops"))?;
    }
    save(dir, &file, Zeroizing::new(secret()).as_bytes())?;
    if name != DEFAULT {
        File::open(dir.join("desktops"))?.sync_all()?;
    }
    folder.sync_all()?;
    println!("Created {file} (0600). Deliver it privately to one desktop.");
    Ok(())
}

pub(crate) fn revoke(dir: &Path, name: &str) -> Result<()> {
    let file = filename(name)?;
    let folder = lock(dir)?;
    ensure!(names(dir)?.iter().any(|n| n == name), "unknown desktop");
    fs::remove_file(dir.join(file)).context("cannot remove desktop key")?;
    if name != DEFAULT {
        File::open(dir.join("desktops"))?.sync_all()?;
    }
    folder.sync_all()?;
    println!("Removed {name}. Running relays disconnect it on their next reload.");
    Ok(())
}

pub(crate) fn list(dir: &Path) -> Result<()> {
    let _folder = lock(dir)?;
    for name in names(dir)? {
        let state = if desktop_key(&dir.join(filename(&name)?)).is_ok() {
            "enabled"
        } else {
            "invalid"
        };
        println!("{name}\t{state}");
    }
    Ok(())
}

pub(super) fn routes(dir: &Path) -> Result<HashSet<String>> {
    let meta = fs::symlink_metadata(dir)?;
    ensure!(
        meta.is_dir() && meta.mode() & 0o077 == 0,
        "insecure relay directory"
    );
    let mut routes = HashSet::new();
    for name in names(dir)? {
        // Ignore one malformed/replaced file without interrupting healthy peers.
        if let Ok(key) = desktop_key(&dir.join(filename(&name)?)) {
            routes.insert(proof(&key));
        }
    }
    Ok(routes)
}
