use super::*;
use serde::Deserialize;
use serde_json::json;

/// Only these fields may enter or leave the management API. The service resolves
/// the provider's credential reference separately from the client's selection.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct BotProfile {
    pub bot_id: String,
    pub display_name: String,
    pub avatar: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub avatar_id: Option<String>,
    pub version: i64,
    pub provider: String,
    pub model_id: String,
    pub instructions: String,
    pub thinking: String,
}

#[derive(Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct BotSummary {
    pub bot_id: String,
    pub display_name: String,
    pub avatar: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avatar_id: Option<String>,
    pub version: i64,
}

fn valid_new_id(id: &str) -> bool {
    (1..=64).contains(&id.len())
        && id.as_bytes()[0].is_ascii_alphanumeric()
        && id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'_' | b'-'))
}

fn valid_label(s: &str, limit: usize) -> bool {
    s.trim().chars().count() <= limit && !s.chars().any(char::is_control)
}

fn valid_thinking(s: &str) -> bool {
    matches!(
        s,
        "default" | "off" | "minimal" | "low" | "medium" | "high" | "xhigh" | "max"
    )
}

fn valid_instructions(s: &str) -> bool {
    s.len() <= 32 * 1024 && !s.contains('\0')
}

impl BotProfile {
    fn normalize(&mut self) -> Result<()> {
        ensure!(
            (0..=MAX_SAFE_INTEGER).contains(&self.version)
                && check_text(&self.bot_id, "bot ID", 256).is_ok()
                && !self.display_name.trim().is_empty()
                && valid_label(&self.display_name, 64)
                && valid_label(&self.avatar, 8)
                && self.avatar_id.as_ref().is_none_or(|id| id.is_empty()
                    || (self.avatar.trim().is_empty()
                        && id.len() == 64
                        && id
                            .bytes()
                            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())))
                && valid_instructions(&self.instructions)
                && check_text(&self.provider, "provider", 256).is_ok()
                && check_text(&self.model_id, "model ID", 256).is_ok()
                && valid_thinking(&self.thinking),
            "invalid_request"
        );
        self.display_name = self.display_name.trim().to_owned();
        self.avatar = self.avatar.trim().to_owned();
        Ok(())
    }

    fn config(&self, credential: &str) -> Value {
        let mut config = json!({
            "botId":self.bot_id, "version":self.version,
            "provider":self.provider, "modelId":self.model_id,
            "instructions":self.instructions, "credentialRef":credential,
            "workspaceId":"default", "tools":[], "extensions":[],
        });
        // Keep the exact v1 encoding for defaults, including retries of the
        // original local create command after upgrading an existing database.
        if self.display_name != self.bot_id {
            config["displayName"] = json!(self.display_name);
        }
        if !self.avatar.is_empty() {
            config["avatar"] = json!(self.avatar);
        }
        if self.thinking != "default" {
            config["thinking"] = json!(self.thinking);
        }
        config
    }
}

fn create(tx: &Transaction<'_>, bot: &str, config: &str, avatar_id: Option<&str>) -> Result<()> {
    let discussion = Uuid::new_v4().to_string();
    tx.execute(
        "INSERT INTO bots(bot_id,created_at_ms) VALUES (?1,?2)",
        params![bot, now_ms()?],
    )?;
    tx.execute(
        "INSERT INTO bot_versions(bot_id,version,config_json,avatar_id) VALUES (?1,1,?2,?3)",
        params![bot, config, avatar_id],
    )?;
    tx.execute(
        "INSERT INTO discussions(discussion_id,bot_id) VALUES (?1,?2)",
        params![discussion, bot],
    )?;
    tx.execute(
        "INSERT INTO sessions(session_id,discussion_id,role) VALUES (?1,?2,'chat')",
        params![Uuid::new_v4().to_string(), discussion],
    )?;
    Ok(())
}

fn profile(db: &Connection, bot: &str, version: Option<i64>) -> Result<Option<BotProfile>> {
    Ok(db
        .query_row(
            "SELECT bot_id, version,
                COALESCE(json_extract(config_json,'$.displayName'), bot_id),
                COALESCE(json_extract(config_json,'$.avatar'), ''),
                json_extract(config_json,'$.provider'), json_extract(config_json,'$.modelId'),
                json_extract(config_json,'$.instructions'),
                COALESCE(json_extract(config_json,'$.thinking'), 'default'), avatar_id
         FROM bot_versions WHERE bot_id=?1 AND version=COALESCE(
            ?2, (SELECT MAX(version) FROM bot_versions WHERE bot_id=?1)
         )",
            params![bot, version],
            |r| {
                Ok(BotProfile {
                    bot_id: r.get(0)?,
                    version: r.get(1)?,
                    display_name: r.get(2)?,
                    avatar: r.get(3)?,
                    provider: r.get(4)?,
                    model_id: r.get(5)?,
                    instructions: r.get(6)?,
                    thinking: r.get(7)?,
                    avatar_id: r.get(8)?,
                })
            },
        )
        .optional()?)
}

impl Store {
    /// Page by stable ID. Do not materialize a page of potentially large
    /// instructions, private credential references or past configurations.
    pub fn bot_catalog(&self, after: Option<&str>) -> Result<Vec<BotSummary>> {
        ensure!(
            after.is_none_or(|id| id.len() <= 256 && !id.contains('\0')),
            "invalid_request"
        );
        let mut query = self.conn.prepare_cached(
            "SELECT b.bot_id,v.version,
                    COALESCE(json_extract(v.config_json,'$.displayName'), b.bot_id),
                    COALESCE(json_extract(v.config_json,'$.avatar'), ''), v.avatar_id
             FROM bots b JOIN bot_versions v ON v.bot_id=b.bot_id
                AND v.version=(SELECT MAX(version) FROM bot_versions WHERE bot_id=b.bot_id)
             WHERE b.bot_id>?1 ORDER BY b.bot_id LIMIT ?2",
        )?;
        Ok(query
            .query_map(params![after.unwrap_or(""), MAX_PAGE as i64], |r| {
                Ok(BotSummary {
                    bot_id: r.get(0)?,
                    version: r.get(1)?,
                    display_name: r.get(2)?,
                    avatar: r.get(3)?,
                    avatar_id: r.get(4)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?)
    }

    pub fn get_bot(&self, bot: &str) -> Result<BotProfile> {
        check_text(bot, "bot ID", 256).context("invalid_request")?;
        profile(&self.conn, bot, None)?.context("unknown bot")
    }

    /// A local partial edit applies to the version the caller saw, even on retry.
    pub fn bot_version(&self, bot: &str, version: i64) -> Result<BotProfile> {
        checked_id(version).context("invalid_request")?;
        profile(&self.conn, bot, Some(version))?.context("version_conflict")
    }

    pub fn create_local_bot(&mut self, mut profile: BotProfile, credential: &str) -> Result<()> {
        profile.normalize()?;
        ensure!(profile.avatar_id.is_none(), "invalid_request");
        profile.version = 1;
        self.create_bot(&profile.bot_id, &profile.config(credential))
    }

    /// Compare the submitted base version and append under the same write lock.
    /// A lost response can be retried safely without appending another version.
    pub fn save_bot(&mut self, desired: BotProfile, credential: &str) -> Result<BotProfile> {
        self.save_bot_with_image(desired, credential, None)
    }

    pub fn save_bot_with_image(
        &mut self,
        mut desired: BotProfile,
        credential: &str,
        image: Option<AvatarImage>,
    ) -> Result<BotProfile> {
        desired.normalize()?;
        let expected = desired.version;
        ensure!(
            expected != 0 || valid_new_id(&desired.bot_id),
            "invalid_request"
        );
        if let Some(upload) = &image {
            ensure!(
                desired.avatar_id.as_ref() == Some(&upload.id),
                "invalid_request"
            );
        }
        let tx = self.write()?;
        let current = profile(&tx, &desired.bot_id, None)?;
        let previous_id = current.as_ref().and_then(|c| c.avatar_id.as_ref());
        // An older client only knows the empty text fallback. It must not
        // erase a photo when changing other settings. "" explicitly clears it.
        if desired.avatar_id.is_none() && desired.avatar.is_empty() && expected != 0 {
            // Resolve from the submitted base even on retries after a lost response.
            // A newer photo from another device must still cause a version conflict.
            desired.avatar_id = if current.as_ref().is_some_and(|c| c.version == expected) {
                previous_id.cloned()
            } else {
                tx.query_row(
                    "SELECT avatar_id FROM bot_versions WHERE bot_id=?1 AND version=?2",
                    params![desired.bot_id, expected],
                    |row| row.get(0),
                )
                .optional()?
                .context("version_conflict")?
            };
        }
        desired.avatar_id = desired.avatar_id.filter(|id| !id.is_empty());
        if let Some(current) = &current {
            desired.version = current.version;
            if desired == *current && expected <= current.version {
                tx.commit()?;
                return Ok(desired);
            }
            ensure!(expected == current.version, "version_conflict");
            ensure!(expected < MAX_SAFE_INTEGER, "version_conflict");
            desired.version = expected + 1;
            let config = config_json(
                &desired.bot_id,
                desired.version,
                &desired.config(credential),
            )?;
            tx.execute(
                "INSERT INTO bot_versions(bot_id,version,config_json,avatar_id) VALUES (?1,?2,?3,?4)",
                params![desired.bot_id, desired.version, config, desired.avatar_id],
            )?;
        } else {
            ensure!(expected == 0, "version_conflict");
            desired.version = 1;
            let config = config_json(&desired.bot_id, 1, &desired.config(credential))?;
            create(&tx, &desired.bot_id, &config, desired.avatar_id.as_deref())?;
        }
        if let Some(id) = &desired.avatar_id {
            if let Some(upload) = image {
                tx.execute(
                    "INSERT INTO bot_avatars(bot_id,jpeg) VALUES (?1,?2)
                     ON CONFLICT(bot_id) DO UPDATE SET jpeg=excluded.jpeg",
                    params![desired.bot_id, upload.jpeg],
                )?;
            } else {
                ensure!(previous_id == Some(id), "invalid_request");
            }
        } else if previous_id.is_some() {
            tx.execute("DELETE FROM bot_avatars WHERE bot_id=?1", [&desired.bot_id])?;
        }
        tx.commit()?;
        Ok(desired)
    }

    pub fn list_bots(&self, after: Option<&str>) -> Result<Vec<String>> {
        let mut query = self
            .conn
            .prepare_cached("SELECT bot_id FROM bots WHERE bot_id>?2 ORDER BY bot_id LIMIT ?1")?;
        Ok(query
            .query_map(params![MAX_PAGE as i64, after.unwrap_or("")], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?)
    }

    pub fn create_bot(&mut self, bot_id: &str, config: &Value) -> Result<()> {
        let config = config_json(bot_id, 1, config)?;
        let tx = self.write()?;
        let original: Option<(String, Option<String>)> = tx
            .query_row(
                "SELECT config_json, avatar_id FROM bot_versions WHERE bot_id=?1 AND version=1",
                [bot_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        if let Some((original, avatar)) = original {
            ensure!(
                original == config && avatar.is_none(),
                "bot already exists with different configuration"
            );
        } else {
            create(&tx, bot_id, &config, None)?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Provide the next version explicitly for an idempotent configuration change.
    pub fn update_bot(&mut self, bot_id: &str, config: &Value) -> Result<i64> {
        let tx = self.write()?;
        let (current, previous): (i64,String) = tx.query_row(
            "SELECT version,config_json FROM bot_versions WHERE bot_id=?1 ORDER BY version DESC LIMIT 1",
            [bot_id], |r| Ok((r.get(0)?,r.get(1)?))).context("unknown bot")?;
        let version = config
            .get("version")
            .and_then(Value::as_i64)
            .unwrap_or(current + 1);
        let text_avatar = config
            .get("avatar")
            .and_then(Value::as_str)
            .is_some_and(|s| !s.is_empty());
        let config = config_json(bot_id, version, config)?;
        if version == current {
            ensure!(config == previous, "configuration conflict");
        } else {
            ensure!(
                version == current + 1,
                "expected bot version {}",
                current + 1
            );
            tx.execute(
                "INSERT INTO bot_versions(bot_id,version,config_json,avatar_id)
                 SELECT bot_id,?2,?3,CASE WHEN ?5 THEN NULL ELSE avatar_id END
                 FROM bot_versions WHERE bot_id=?1 AND version=?4",
                params![bot_id, version, config, current, text_avatar],
            )?;
            if text_avatar {
                tx.execute("DELETE FROM bot_avatars WHERE bot_id=?1", [bot_id])?;
            }
        }
        tx.commit()?;
        Ok(version)
    }
}

fn config_json(bot_id: &str, version: i64, config: &Value) -> Result<String> {
    checked_id(version)?;
    check_text(bot_id, "bot ID", 256)?;
    let mut object = config
        .as_object()
        .context("expected bot configuration")?
        .clone();
    object.entry("botId").or_insert_with(|| Value::from(bot_id));
    object
        .entry("version")
        .or_insert_with(|| Value::from(version));
    ensure!(
        object["botId"] == bot_id && object["version"] == version,
        "bot ID or version mismatch"
    );
    for field in ["provider", "modelId", "credentialRef", "workspaceId"] {
        check_text(
            object
                .get(field)
                .and_then(Value::as_str)
                .with_context(|| format!("missing {field}"))?,
            field,
            256,
        )?;
    }
    ensure!(
        object
            .get("instructions")
            .and_then(Value::as_str)
            .is_some_and(valid_instructions),
        "invalid instructions"
    );
    for field in ["tools", "extensions"] {
        let items = object
            .get(field)
            .and_then(Value::as_array)
            .with_context(|| format!("missing {field}"))?;
        ensure!(items.len() <= 64, "too many {field}");
        for item in items {
            check_text(
                item.as_str().context("expected tool or extension name")?,
                field,
                256,
            )?;
        }
    }
    // Reject unknown keys, in particular raw API keys alongside credentialRef.
    let mut expected = 9;
    for field in ["displayName", "avatar", "thinking"] {
        if let Some(value) = object.get(field) {
            let value = value.as_str().context("invalid configuration field")?;
            let valid = match field {
                "displayName" => !value.is_empty() && valid_label(value, 64),
                "avatar" => valid_label(value, 8),
                _ => valid_thinking(value),
            };
            ensure!(valid && value == value.trim(), "invalid {field}");
            expected += 1;
        }
    }
    ensure!(object.len() == expected, "unknown configuration fields");
    let json = serde_json::to_string(&object)?;
    ensure!(json.len() <= MAX_CONFIG_BYTES, "configuration too large");
    Ok(json)
}
