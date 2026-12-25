//! IPC v1. Never include peer-supplied values or arbitrary error text in errors.
use std::io::{self, Write};

use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use tokio::{
    io::{AsyncRead, AsyncReadExt},
    time::timeout,
};

use super::{Code, RPC_TIMEOUT, Scope, queue::Pending};

pub(super) const MAX_FRAME: usize = 1 << 20;
const MAX_SAFE: i64 = (1 << 53) - 1;

struct Encoder(Vec<u8>);

impl Write for Encoder {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        if self.0.len() + data.len() > MAX_FRAME + 4 {
            return Err(io::ErrorKind::FileTooLarge.into());
        }
        self.0.extend_from_slice(data);
        Ok(data.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

pub(super) fn encode(value: &Value) -> Result<Vec<u8>> {
    let mut bytes = Encoder(vec![0; 4]);
    serde_json::to_writer(&mut bytes, value).map_err(|_| Code("too_large".into()))?;
    let len = (bytes.0.len() - 4) as u32;
    bytes.0[..4].copy_from_slice(&len.to_be_bytes());
    Ok(bytes.0)
}

pub(super) async fn read(pipe: &mut (impl AsyncRead + Unpin)) -> Result<(Value, usize)> {
    // An idle peer can be quiet indefinitely. Once a frame starts, even a
    // partial prefix has a deadline and cannot pin a buffer indefinitely.
    let first = pipe.read_u8().await?;
    let bytes = timeout(RPC_TIMEOUT, payload(pipe, first)).await??;
    let frame: Value = serde_json::from_slice(&bytes)?;
    ensure!(
        fields(&frame, 6) && frame["v"] == 1,
        "invalid worker envelope"
    );
    Ok((frame, bytes.len() + 4))
}

async fn payload(pipe: &mut (impl AsyncRead + Unpin), first: u8) -> Result<Vec<u8>> {
    let mut header = [first, 0, 0, 0];
    pipe.read_exact(&mut header[1..]).await?;
    let len = u32::from_be_bytes(header) as usize;
    ensure!(
        (1..=MAX_FRAME).contains(&len),
        "invalid worker frame length"
    );
    let mut bytes = vec![0; len];
    pipe.read_exact(&mut bytes).await?;
    Ok(bytes)
}

fn valid_scope(scope: &Scope) -> bool {
    (1..=128).contains(&scope.session_id.len())
        && scope
            .session_id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'_' || c == b'-')
        && (1..=MAX_SAFE).contains(&scope.epoch)
}

fn scope(frame: &Value) -> Result<Option<Scope>> {
    let raw = frame.get("scope").context("missing worker scope")?;
    let value = serde_json::from_value::<Option<Scope>>(raw.clone())
        .map_err(|_| anyhow::anyhow!("invalid worker scope"))?;
    ensure!(
        value.as_ref().is_none_or(valid_scope),
        "invalid worker epoch"
    );
    Ok(value)
}

pub(super) fn priority(method: &str, scope: Option<&Scope>) -> Result<bool> {
    match (method, scope) {
        ("hello" | "ping" | "shutdown", None) => Ok(true),
        ("stop" | "signal" | "prepareClose" | "close" | "isolate", Some(s)) if valid_scope(s) => {
            Ok(true)
        }
        ("open" | "inspect" | "submit" | "watch" | "resume", Some(s)) if valid_scope(s) => {
            Ok(false)
        }
        _ => Err(Code("invalid".into()).into()),
    }
}

pub(super) fn request(
    id: &str,
    method: &str,
    scope: &Option<Scope>,
    body: Value,
) -> Result<Vec<u8>> {
    let mut frame = json!({"v":1,"kind":"call","id":id,"method":method,"scope":scope});
    frame["body"] = body;
    encode(&frame)
}

fn known(code: &str) -> bool {
    matches!(
        code,
        "invalid"
            | "incompatible"
            | "stale_epoch"
            | "busy"
            | "conflict"
            | "storage_error"
            | "unavailable"
            | "blocked"
            | "unauthorized"
            | "too_large"
    )
}

pub(super) fn response(request: &Value, result: Result<Value, &str>) -> Result<Vec<u8>> {
    ensure!(
        request["kind"] == "call",
        "only worker calls accept replies"
    );
    let mut frame =
        json!({"v":1,"id":request["id"],"method":request["method"],"scope":request["scope"]});
    match result {
        Ok(body) => {
            frame["kind"] = "result".into();
            frame["body"] = body;
        }
        Err(code) => {
            ensure!(known(code), "invalid response code");
            frame["kind"] = "error".into();
            frame["code"] = code.into();
        }
    }
    encode(&frame)
}

fn number(value: &Value) -> bool {
    value.as_i64().is_some_and(|i| (1..=MAX_SAFE).contains(&i))
}

fn fields(value: &Value, count: usize) -> bool {
    value.as_object().is_some_and(|obj| obj.len() == count)
}

fn id(value: &Value) -> bool {
    value.as_str().is_some_and(|s| {
        !s.is_empty() && !s.contains('\0') && s.encode_utf16().take(257).count() <= 256
    })
}

fn wake(body: &Value) -> bool {
    fields(body, 2)
        && body["active"].is_boolean()
        && body.get("atMs").is_some_and(|ms| {
            ms.is_null() || ms.as_i64().is_some_and(|i| (0..=MAX_SAFE).contains(&i))
        })
}

fn output(body: &Value) -> bool {
    match body["kind"].as_str() {
        Some("inline") => crate::inline_reply(body),
        Some("object") => fields(body, 3) && id(&body["objectId"]) && number(&body["bytes"]),
        _ => false,
    }
}

fn settled(body: &Value, has_work_id: bool) -> bool {
    let extra = usize::from(has_work_id);
    number(&body["submissionId"])
        && match body["status"].as_str() {
            Some("done") => {
                fields(body, 5 + extra)
                    && number(&body["answerId"])
                    && output(&body["output"])
                    && body["stopReason"].is_string()
            }
            Some("unanswered") => {
                fields(body, 3 + extra + usize::from(body.get("partial").is_some()))
                    && body["reason"].is_string()
                    && body.get("partial").is_none_or(output)
            }
            _ => false,
        }
}

fn submission(body: &Value) -> bool {
    match body["status"].as_str() {
        Some("queued" | "placed") => fields(body, 2) && number(&body["submissionId"]),
        _ => settled(body, false),
    }
}

fn success(method: &str, body: &Value) -> bool {
    match method {
        "hello" => fields(body, 2) && id(&body["workerId"]) && id(&body["piVersion"]),
        "ping" | "shutdown" | "watch" | "close" | "isolate" => {
            fields(body, 1) && body["ok"] == true
        }
        "open" => fields(body, 2) && number(&body["conversationId"]) && wake(&body["wake"]),
        "inspect" => {
            let sub = &body["submission"];
            fields(body, 3)
                && ((fields(sub, 1) && sub["status"] == "absent") || submission(sub))
                && wake(&body["wake"])
                && body["busy"].is_boolean()
        }
        "submit" => submission(body),
        "stop" => {
            fields(body, 1)
                && matches!(
                    body["outcome"].as_str(),
                    Some("stopping" | "absent" | "settled" | "not_current")
                )
        }
        "resume" => wake(body),
        "signal" => {
            fields(body, 1)
                && matches!(
                    body["outcome"].as_str(),
                    Some("delivered" | "duplicate" | "invalid" | "closed" | "not_found")
                )
        }
        "prepareClose" => {
            (fields(body, 1) && body["ready"] == false)
                || (fields(body, 3)
                    && body["ready"] == true
                    && id(&body["token"])
                    && wake(&body["wake"]))
        }
        _ => false,
    }
}

/// An outer error is a broken protocol. An inner error is a valid negative
/// response to exactly one RPC, leaving all other sessions usable.
pub(super) fn result(frame: &mut Value, pending: &Pending) -> Result<Result<Value>> {
    ensure!(
        frame["method"] == pending.method && scope(frame)? == pending.scope,
        "worker response route mismatch"
    );
    if frame["kind"] == "error" {
        let code = frame["code"]
            .as_str()
            .filter(|s| known(s))
            .context("invalid worker error")?;
        return Ok(Err(Code(code.into()).into()));
    }
    ensure!(
        success(&pending.method, &frame["body"]),
        "invalid worker response"
    );
    Ok(Ok(frame["body"].take()))
}

pub(super) fn check_incoming(frame: &Value) -> Result<()> {
    ensure!(scope(frame)?.is_some(), "missing worker session");
    let body = &frame["body"];
    let valid = if frame["kind"] == "event" {
        ensure!(number(&frame["seq"]), "invalid worker event sequence");
        match frame["event"].as_str() {
            Some("wake") => wake(body),
            Some("progress") => fields(body, 2) && id(&body["workId"]) && body["text"].is_string(),
            _ => false,
        }
    } else {
        ensure!(
            id(&frame["id"])
                && frame["id"]
                    .as_str()
                    .is_some_and(|s| s.starts_with("w-") && s.len() > 2),
            "invalid worker request ID"
        );
        match frame["method"].as_str() {
            Some("settled") => id(&body["workId"]) && settled(body, true),
            Some("approval") => {
                fields(body, 9)
                    && id(&body["workId"])
                    && id(&body["operationId"])
                    && number(&body["taskId"])
                    && number(&body["expiresAtMs"])
                    && ["key", "tool", "argsDigest", "summary", "target"]
                        .iter()
                        .all(|k| body[*k].is_string())
            }
            Some("permit") => {
                fields(body, 3)
                    && id(&body["workId"])
                    && id(&body["attemptId"])
                    && matches!(body["resource"].as_str(), Some("model" | "tool"))
            }
            Some("release") => fields(body, 1) && id(&body["permitId"]),
            _ => false,
        }
    };
    if !valid {
        bail!("invalid worker call or event")
    }
    Ok(())
}
