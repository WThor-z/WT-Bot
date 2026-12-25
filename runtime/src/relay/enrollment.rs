//! Enrollment never sends this computer's existing relay credentials to a new site.
use super::*;
use serde::{Deserialize, Serialize};
use std::io::{BufRead, Read};

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Profile {
    url: String,
    cert: Option<String>,
    key: String,
    invitation_digest: String,
}

impl Profile {
    fn client(&self) -> Result<Arc<Desktop>> {
        ensure!(valid_token(&self.key), "invalid relay key");
        let cert = self
            .cert
            .as_deref()
            .map(|s| URL_SAFE_NO_PAD.decode(s))
            .transpose()?;
        Desktop::connect_to(&self.url, Zeroizing::new(self.key.clone()), cert, true)
    }
}

fn read_profile(path: &Path) -> Result<Profile> {
    serde_json::from_slice(&read_key(path)?).map_err(|_| anyhow::anyhow!("invalid relay profile"))
}

pub(crate) fn profile(dir: &Path) -> Result<Option<Arc<Desktop>>> {
    let path = dir.join("relay.json");
    if !path.try_exists()? {
        return Ok(None);
    }
    private_dir(dir)?;
    Ok(Some(read_profile(&path)?.client()?))
}

fn store(dir: &Path, name: &str, data: &Profile) -> Result<()> {
    let temp = format!(".enroll-{}", uuid::Uuid::new_v4());
    save(dir, &temp, &Zeroizing::new(serde_json::to_vec(data)?))?;
    #[cfg(windows)]
    wtbot_runtime::windows::replace(&dir.join(temp), &dir.join(name))?;
    #[cfg(unix)]
    fs::rename(dir.join(temp), dir.join(name))?;
    #[cfg(unix)]
    fs::File::open(dir)?.sync_all()?;
    Ok(())
}

pub(crate) async fn enroll(dir: &Path, replace: bool) -> Result<()> {
    let mut line = Zeroizing::new(String::new());
    std::io::stdin().lock().take(8194).read_line(&mut line)?;
    ensure!(line.len() <= 8193, "invalid invitation");
    let invite = Invitation::decode(&line).map_err(|_| anyhow::anyhow!("invalid invitation"))?;
    private_dir(dir)?;
    #[cfg(unix)]
    let lock = fs::File::open(dir)?;
    #[cfg(windows)]
    let lock = wtbot_runtime::windows::exclusive(&dir.join("enroll.lock"))?;
    lock.try_lock().context("enrollment busy")?;
    let current = dir.join("relay.json");
    let pending = dir.join("relay.pending");
    let digest = proof(&invite.invite);
    if current.try_exists()? {
        let active = read_profile(&current)?;
        if active.invitation_digest == digest
            && active.url == invite.url
            && active.cert == invite.cert
        {
            println!("Already enrolled. Restart the desktop service to apply.");
            return Ok(());
        }
        ensure!(replace, "relay already configured, use --replace to switch");
    }
    // Keep the candidate across a lost acknowledgement. Only the same
    // invitation and exact endpoint may ever reuse that candidate.
    let saved = if pending.try_exists()? {
        Some(read_profile(&pending)?)
    } else {
        None
    };
    let data = saved
        .filter(|p| p.invitation_digest == digest && p.url == invite.url && p.cert == invite.cert)
        .unwrap_or_else(|| Profile {
            url: invite.url,
            cert: invite.cert,
            key: secret(),
            invitation_digest: digest,
        });
    let client = data.client()?;
    store(dir, "relay.pending", &data)?;
    let response = client
        .open(Frame::Enroll {
            invite: invite.invite,
            route: proof(&client.key),
        })
        .await?;
    drop(response);
    #[cfg(windows)]
    wtbot_runtime::windows::replace(&pending, &current)?;
    #[cfg(unix)]
    fs::rename(&pending, &current)?;
    #[cfg(unix)]
    lock.sync_all()?;
    println!("Enrolled. Restart the desktop service to apply.");
    Ok(())
}
