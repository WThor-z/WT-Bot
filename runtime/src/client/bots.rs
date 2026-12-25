//! The daemon chooses provider IDs, model IDs and credential references.
//! Only the serializable subset is returned to management clients.
use super::*;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Model {
    provider: String,
    model_id: String,
    thinking: Vec<String>,
    #[serde(skip)]
    credential: &'static str,
}

fn levels(names: &[&str]) -> Vec<String> {
    names.iter().map(|s| s.to_string()).collect()
}

fn catalog(deepseek: bool, pi: Option<&str>, custom: bool, faux: bool) -> Vec<Model> {
    let mut models = Vec::new();
    if deepseek {
        models.push(Model {
            provider: "deepseek".into(),
            model_id: "deepseek-flash".into(),
            thinking: levels(&["default", "off", "low", "high"]),
            credential: "DEEPSEEK_API_KEY",
        });
        models.push(Model {
            provider: "deepseek".into(),
            model_id: "deepseek-v4-pro".into(),
            thinking: levels(&["default", "off", "high"]),
            credential: "DEEPSEEK_API_KEY",
        });
    }
    if let Some((source, id)) = pi.and_then(|s| s.split_once('/'))
        && !source.trim().is_empty()
        && !id.trim().is_empty()
        && source.len() + 3 <= 256
        && id.len() <= 256
        && !source.chars().chain(id.chars()).any(char::is_control)
    {
        models.push(Model {
            provider: format!("pi:{source}"),
            model_id: id.into(),
            thinking: levels(if custom {
                &["default"]
            } else {
                &["default", "low", "medium", "high"]
            }),
            credential: "PI_MODEL",
        });
    }
    if faux {
        for id in ["faux-1", "faux-2"] {
            models.push(Model {
                provider: "faux".into(),
                model_id: id.into(),
                thinking: levels(&["default"]),
                credential: "test",
            });
        }
    }
    models
}

pub(super) fn models(local_create: bool) -> Vec<Model> {
    let pi = wtbot_runtime::desktop_model::selected();
    let mut list = catalog(
        local_create || std::env::var("DEEPSEEK_API_KEY").is_ok_and(|s| !s.trim().is_empty()),
        pi.as_ref().map(|p| p.name.as_str()),
        pi.as_ref().is_some_and(|p| p.endpoint.is_some()),
        std::env::var("WTBOT_TEST_FAUX").as_deref() == Ok("1"),
    );
    for entry in wtbot_runtime::library::catalog() {
        list.push(Model {
            provider: entry.provider,
            model_id: entry.id,
            thinking: entry.thinking,
            credential: "MODEL_LIBRARY",
        });
    }
    list
}

pub(super) fn credential(profile: &BotProfile, local_create: bool) -> Result<&'static str> {
    let model = models(local_create)
        .into_iter()
        .find(|m| m.provider == profile.provider && m.model_id == profile.model_id)
        .context("model_unavailable")?;
    ensure!(
        model.thinking.contains(&profile.thinking),
        "invalid_request"
    );
    Ok(model.credential)
}

impl Shared {
    pub(super) async fn bot_catalog(
        &self,
        after: Option<String>,
        can_manage: bool,
    ) -> Result<Value> {
        let bots = self
            .db
            .run(move |db| db.bot_catalog(after.as_deref()))
            .await?;
        let models = if can_manage {
            models(false)
        } else {
            Vec::new()
        };
        Ok(json!({"canManage":can_manage,"bots":bots,"models":models}))
    }

    pub(super) async fn get_bot(&self, bot: String) -> Result<Value> {
        self.db.run(move |db| Ok(json!(db.get_bot(&bot)?))).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn server_selection_is_exact_and_does_not_export_credential_references() {
        assert!(catalog(false, None, false, false).is_empty());
        assert!(catalog(false, Some("missing-model"), false, false).is_empty());
        assert!(catalog(false, Some("/missing-provider"), false, false).is_empty());
        assert_eq!(
            json!(catalog(true, Some("集群/org/model"), false, true)),
            json!([
                {"provider":"deepseek","modelId":"deepseek-flash","thinking":["default","off","low","high"]},
                {"provider":"deepseek","modelId":"deepseek-v4-pro","thinking":["default","off","high"]},
                {"provider":"pi:集群","modelId":"org/model","thinking":["default","low","medium","high"]},
                {"provider":"faux","modelId":"faux-1","thinking":["default"]},
                {"provider":"faux","modelId":"faux-2","thinking":["default"]},
            ])
        );
    }

    #[test]
    fn existing_control_socket_pairing_has_no_implicit_admin_access() {
        let command: Command =
            serde_json::from_value(json!({"command":"pair", "host":"localhost"})).unwrap();
        assert!(matches!(
            command,
            Command::Pair {
                manage_bots: false,
                qr: false,
                ..
            }
        ));
    }
}
