//! WT-Bot's local desktop runtime.

pub mod desktop_model;
pub mod library;
pub mod mobile;
pub mod relay;
pub mod store;
#[cfg(windows)]
pub mod windows;
pub mod worker;

// Keep the IPC and persistent reply allow-lists identical. Only token counters
// may accompany the visible text, never provider metadata or hidden reasoning.
fn inline_reply(body: &serde_json::Value) -> bool {
    let Some(map) = body.as_object() else {
        return false;
    };
    if body["kind"] != "inline" || !body["text"].is_string() {
        return false;
    }
    let Some(usage) = map.get("usage") else {
        return map.len() == 2;
    };
    const COUNTERS: [&str; 5] = ["input", "output", "cacheRead", "cacheWrite", "totalTokens"];
    map.len() == 3
        && usage.as_object().is_some_and(|u| u.len() == COUNTERS.len())
        && COUNTERS.iter().all(|key| {
            usage[*key]
                .as_u64()
                .is_some_and(|n| n <= 9_007_199_254_740_991)
        })
}

#[cfg(test)]
mod tests {
    use super::inline_reply;
    use serde_json::json;

    #[test]
    fn only_visible_text_and_exact_usage_counters_cross_the_boundary() {
        let mut body = json!({"kind":"inline", "text":"hello"});
        assert!(inline_reply(&body));
        body["usage"] = json!({"input":2,"output":5,"cacheRead":7,"cacheWrite":0,"totalTokens":14});
        assert!(inline_reply(&body));
        let mut extended = body.clone();
        extended["usage"]["cost"] = json!({});
        assert!(!inline_reply(&extended));
        extended = body.clone();
        extended["reasoning"] = json!("hidden");
        assert!(!inline_reply(&extended));
        for value in [
            json!(null),
            json!(-1),
            json!(1.5),
            json!(9007199254740992_u64),
        ] {
            body["usage"]["output"] = value;
            assert!(!inline_reply(&body));
        }
    }
}
