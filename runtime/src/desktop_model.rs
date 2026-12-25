//! Desktop-supplied Chat Completions endpoint. The endpoint and key stay local.
//! Bind the provider ID to the URL so changing it cannot redirect an existing bot.
use anyhow::{Result, ensure};
use aws_lc_rs::digest::{SHA256, digest};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use tokio_tungstenite::tungstenite::http::Uri;

pub fn selector(url: &str, id: &str) -> Result<String> {
    let url = url.trim_end_matches('/');
    let uri = url.parse::<Uri>().ok();
    ensure!(
        url.len() <= 2048
            && url.starts_with("https://")
            && !url.contains(['@', '#', '?', '\\', '\''])
            && !url.ends_with("/chat/completions")
            && uri.is_some_and(|u| u.host().is_some_and(|h| !h.is_empty())
                && u.authority()
                    .is_some_and(|a| a.as_str() == a.host() || a.port_u16().is_some())),
        "请填写 HTTPS Base URL，例如 https://api.example.org/v1，不含 /chat/completions。"
    );
    ensure!(
        !id.is_empty()
            && id.len() <= 256
            && !id.contains('\'')
            && !id.chars().any(|c| c.is_control() || c.is_whitespace()),
        "请填写模型 ID，最多 256 字节，不含空格或单引号。"
    );
    let hash = digest(&SHA256, url.as_bytes());
    Ok(format!(
        "desktop-{}/{id}",
        URL_SAFE_NO_PAD.encode(&hash.as_ref()[..12])
    ))
}

pub struct Selection {
    pub name: String,
    pub endpoint: Option<(String, zeroize::Zeroizing<String>)>,
}

pub fn selected() -> Option<Selection> {
    if let Ok(url) = std::env::var("WTBOT_CHAT_URL")
        && !url.is_empty()
    {
        let id = std::env::var("WTBOT_CHAT_MODEL").ok()?;
        let key = zeroize::Zeroizing::new(std::env::var("WTBOT_CHAT_KEY").ok()?);
        if key.is_empty() || key.len() > 8192 || !key.bytes().all(|b| b.is_ascii_graphic()) {
            return None;
        }
        return Some(Selection {
            name: selector(&url, &id).ok()?,
            endpoint: Some((url, key)),
        });
    }
    let name = std::env::var("WTBOT_PI_MODEL")
        .ok()
        .filter(|s| !s.is_empty())?;
    Some(Selection {
        name,
        endpoint: None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn endpoint_changes_require_reselection() {
        let first = selector("https://example.org/v1", "org/chat").unwrap();
        assert!(first.ends_with("/org/chat") && !first.contains("example.org"));
        assert_eq!(
            first,
            selector("https://example.org/v1/", "org/chat").unwrap()
        );
        assert_ne!(
            first,
            selector("https://example.org/v2", "org/chat").unwrap()
        );
        for url in [
            "http://example.org",
            "https://",
            "https://a@b",
            "https://a#secret",
            "https://a?key=test",
            "https://a/v1/chat/completions",
            "https://a:bad",
        ] {
            assert!(selector(url, "chat").is_err());
        }
        assert!(selector("https://example.org:8443/v1", "bad\nid").is_err());
    }
}
