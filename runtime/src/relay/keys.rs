//! Read only the local self-hosted keys, including 0.6.1 named files.
use super::*;
use std::collections::HashSet;

pub struct FileRoutes(pub PathBuf);
impl FileRoutes {
    pub fn named(&self) -> Result<Vec<(String, String)>> {
        let dir = &self.0;
        let meta = fs::symlink_metadata(dir)?;
        ensure!(
            meta.is_dir() && meta.mode() & 0o077 == 0,
            "insecure relay directory"
        );
        let mut paths = vec![];
        if dir.join("desktop.key").try_exists()? {
            paths.push(("default".to_owned(), dir.join("desktop.key")));
        }
        let managed = dir.join("desktops");
        if managed.try_exists()? {
            let meta = fs::symlink_metadata(&managed)?;
            ensure!(
                meta.is_dir() && meta.mode() & 0o077 == 0,
                "insecure desktops directory"
            );
            for entry in fs::read_dir(&managed)? {
                let file = entry?.file_name();
                let Some(name) = file.to_str().and_then(|s| s.strip_suffix(".key")) else {
                    continue;
                };
                if name != "default"
                    && (1..=48).contains(&name.len())
                    && name
                        .bytes()
                        .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
                {
                    ensure!(paths.len() < 256, "too many desktop keys");
                    paths.push((name.to_string(), managed.join(file)));
                }
            }
        }
        Ok(paths
            .into_iter()
            .filter_map(|(name, path)| desktop_key(&path).ok().map(|key| (name, proof(&key))))
            .collect())
    }
}

impl gateway::Registry for FileRoutes {
    fn refresh(&self, _: &[gateway::Usage]) -> Result<HashSet<String>> {
        Ok(self.named()?.into_iter().map(|(_, route)| route).collect())
    }
}
