//! TLS transport for the personal host. This allow-list is separate from local admin commands.
use super::*;
use tokio::net::TcpListener;

const CONNECTIONS: usize = 16;
const LIVE_STREAMS: usize = 8;
const POLL_LIMIT_MS: u64 = 16_000;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Invitation {
    command: String,
    secret: String,
    name: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Authenticated {
    token: String,
    request: Box<serde_json::value::RawValue>,
}

#[derive(Deserialize)]
#[serde(
    tag = "command",
    rename_all = "camelCase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
enum Request {
    List {
        after: Option<String>,
    },
    BotCatalog {
        after: Option<String>,
    },
    GetBot {
        bot: String,
    },
    GetBotAvatar {
        bot: String,
        avatar_id: String,
    },
    SaveBot {
        profile: BotProfile,
        avatar_image: Option<String>,
    },
    Send {
        bot: String,
        request_id: String,
        text: String,
    },
    Withdraw {
        bot: String,
        request_id: String,
        text: String,
    },
    Get {
        id: String,
    },
    Stop {
        id: String,
    },
    Watch {
        id: String,
    },
    History {
        bot: String,
        before: Option<i64>,
        limit: usize,
    },
    Changes {
        bot: String,
        after: i64,
        limit: usize,
        #[serde(default)]
        wait_ms: u64,
    },
    RelayAccess,
    Unpair,
}

// Do not export Pi internals, the session path component or model configuration.
pub(super) fn public_fields(value: &mut Value) {
    if let Some(map) = value.as_object_mut() {
        map.retain(|key, _| {
            matches!(
                key.as_str(),
                "workId"
                    | "botId"
                    | "deviceId"
                    | "requestId"
                    | "position"
                    | "revision"
                    | "receivedAtMs"
                    | "finishedAtMs"
                    | "input"
                    | "reply"
                    | "state"
                    | "stopRequested"
                    | "reason"
                    | "stopReason"
                    | "blockedReason"
                    | "retryAtMs"
            )
        });
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Visible<'a> {
    work_id: &'a str,
    bot_id: &'a str,
    device_id: &'a str,
    request_id: &'a str,
    position: i64,
    revision: i64,
    received_at_ms: i64,
    finished_at_ms: Option<i64>,
    input: &'a Value,
    reply: &'a Option<Value>,
    state: &'a str,
    stop_requested: bool,
    reason: &'a Option<String>,
    stop_reason: &'a Option<String>,
}
impl<'a> From<&'a Work> for Visible<'a> {
    fn from(w: &'a Work) -> Self {
        Self {
            work_id: &w.work_id,
            bot_id: &w.bot_id,
            device_id: &w.device_id,
            request_id: &w.request_id,
            position: w.position,
            revision: w.revision,
            received_at_ms: w.received_at_ms,
            finished_at_ms: w.finished_at_ms,
            input: &w.input,
            reply: &w.reply,
            state: &w.state,
            stop_requested: w.stop_requested,
            reason: &w.reason,
            stop_reason: &w.stop_reason,
        }
    }
}

fn code(err: &anyhow::Error) -> &'static str {
    match err.to_string().as_str() {
        "unauthorized" => "unauthorized",
        "forbidden" => "forbidden",
        "relay_disabled" => "relay_disabled",
        "version_conflict" => "version_conflict",
        "model_unavailable" => "model_unavailable",
        "invalid_invite" => "invalid_invite",
        "invalid_request" | "message is empty" | "invalid input text" | "invalid request ID" => {
            "invalid_request"
        }
        "request conflict" => "conflict",
        "unknown bot" => "unknown_bot",
        "input too large" | "too_large" => "too_large",
        "bot disabled, session blocked or missing configuration" => "blocked",
        s if s.starts_with("session blocked") => "blocked",
        s if s.contains("busy") || s == "pending work limit reached" => "busy",
        _ => "unavailable",
    }
}

impl Shared {
    pub(crate) async fn listen_mobile(self, socket: Option<TcpListener>) -> Result<()> {
        let slots = Arc::new(Semaphore::new(CONNECTIONS));
        let streams = Arc::new(Semaphore::new(LIVE_STREAMS));
        let relay = async {
            let Some(remote) = self.relay.clone() else {
                return std::future::pending().await;
            };
            remote
                .run(self.clone(), slots.clone(), streams.clone())
                .await
        };
        tokio::pin!(relay);
        let mut tasks = JoinSet::new();
        loop {
            tokio::select! {
                biased;
                Some(_)=tasks.join_next(),if !tasks.is_empty()=>{},
                result=&mut relay=>return result,
                stream=async {socket.as_ref().unwrap().accept().await}, if socket.is_some()=>{
                    let Ok((tcp,_))=stream else {
                        tokio::time::sleep(Duration::from_millis(200)).await;
                        continue
                    };
                    let Ok(slot)=slots.clone().try_acquire_owned() else {continue};
                    let (host,streams)=(self.clone(),streams.clone());
                    tasks.spawn(async move{
                        let _slot=slot;
                        let _=tcp.set_nodelay(true);
                        host.serve_phone(tcp,streams,None).await;
                    });
                }
            }
        }
    }

    pub(crate) async fn serve_phone(
        &self,
        stream: impl AsyncRead + AsyncWrite + Unpin,
        streams: Arc<Semaphore>,
        proof: Option<[u8; 32]>,
    ) {
        let Ok(mobile) = self.mobile() else { return };
        let Ok(Ok(mut conn)) = timeout(IO_TIMEOUT, mobile.acceptor().accept(stream)).await else {
            return;
        };
        if let Err(e) = self.handle_mobile(&mut conn, &streams, proof).await {
            let bytes = json!({"error":code(&e)}).to_string();
            let _ = write_bytes(&mut conn, bytes.as_bytes(), SMALL_RESPONSE).await;
        }
        let _ = timeout(Duration::from_secs(1), conn.shutdown()).await;
    }

    async fn handle_mobile(
        &self,
        conn: &mut (impl AsyncRead + AsyncWrite + Unpin),
        streams: &Semaphore,
        proof: Option<[u8; 32]>,
    ) -> Result<()> {
        let size = timeout(IO_TIMEOUT, conn.read_u32()).await?? as usize;
        ensure!((1..=MAX_COMMAND).contains(&size), "invalid_request");
        let budget = self
            .limits
            .read
            .try_acquire_many(size as u32)
            .context("busy")?;
        let mut bytes = zeroize::Zeroizing::new(vec![0; size]);
        timeout(IO_TIMEOUT, conn.read_exact(&mut bytes)).await??;
        let mobile = self.mobile()?.clone();
        // Authenticate before decoding the command. Untagged matching would materialize
        // arbitrary arrays and objects while parsing even an unauthenticated request.
        let auth = match serde_json::from_slice::<Authenticated>(&bytes) {
            Ok(auth) => auth,
            Err(_) => {
                ensure!(size <= 4096, "invalid_request");
                let invite: Invitation =
                    serde_json::from_slice(&bytes).context("invalid_request")?;
                ensure!(
                    invite.command == "pair"
                        && invite.secret.len() <= 128
                        && invite.name.len() <= 320,
                    "invalid_invite"
                );
                let pair = tokio::task::spawn_blocking(move || {
                    mobile.pair_via(&invite.secret, &invite.name, proof)
                })
                .await?
                .context("invalid_invite")?;
                return self.send(conn, encoded(pair)?).await;
            }
        };
        drop(bytes);
        let mut revoked = mobile.changes();
        ensure!(auth.token.len() <= 128, "unauthorized");
        let device = mobile
            .authorize_via(&auth.token, proof)
            .context("unauthorized")?;
        let request: Request =
            serde_json::from_str(auth.request.get()).context("invalid_request")?;
        drop(auth.request);
        if matches!(request, Request::RelayAccess) {
            ensure!(proof.is_none(), "forbidden");
            let mut route = self.relay.as_ref().context("relay_disabled")?.route();
            let access =
                tokio::task::spawn_blocking(move || mobile.enable_relay(&device)).await??;
            route["access"] = json!(access);
            return self.send(conn, encoded(route)?).await;
        }
        if matches!(request, Request::Unpair) {
            tokio::task::spawn_blocking(move || mobile.revoke(&device)).await??;
            return self.send(conn, encoded(json!({"ok":true}))?).await;
        }
        let live = matches!(
            request,
            Request::Watch { .. } | Request::Changes { wait_ms: 1.., .. }
        );
        let _stream = if live {
            ensure!(size <= 4096, "invalid_request");
            drop(budget);
            Some(streams.try_acquire().context("busy")?)
        } else {
            None
        };
        let operation = self.remote_request(conn, device, request);
        tokio::pin!(operation);
        loop {
            tokio::select! {
                biased;
                r=revoked.changed()=>{
                    r?;
                    mobile.authorize_via(&auth.token,proof).context("unauthorized")?;
                }
                r=&mut operation=>return r,
            }
        }
    }

    async fn remote_request(
        &self,
        conn: &mut (impl AsyncRead + AsyncWrite + Unpin),
        device: String,
        request: Request,
    ) -> Result<()> {
        let command = match request {
            Request::BotCatalog { after } => {
                let can_manage = self.mobile()?.can_manage(&device);
                let mut catalog = self.bot_catalog(after, can_manage).await?;
                catalog["avatarImages"] = json!(true);
                if let Some(relay) = &self.relay {
                    catalog["relayUrl"] = relay.status()["url"].clone();
                }
                return self.send(conn, encoded(catalog)?).await;
            }
            Request::GetBot { bot } => {
                ensure!(self.mobile()?.can_manage(&device), "forbidden");
                let profile = self.get_bot(bot).await?;
                return self.send(conn, encoded(profile)?).await;
            }
            Request::GetBotAvatar { bot, avatar_id } => {
                let image = self
                    .db
                    .run(move |db| db.bot_avatar(&bot, &avatar_id))
                    .await?;
                return self.send(conn, encoded(json!(image))?).await;
            }
            Request::SaveBot {
                profile,
                avatar_image,
            } => {
                let mobile = self.mobile()?.clone();
                ensure!(mobile.can_manage(&device), "forbidden");
                let key = bots::credential(&profile, false)?;
                let image = if let Some(data) = avatar_image {
                    Some(
                        tokio::task::spawn_blocking(move || {
                            crate::store::AvatarImage::decode(&data)
                        })
                        .await??,
                    )
                } else {
                    None
                };
                let saved = self
                    .db
                    .run(move |db| {
                        // Permission may have been revoked while the DB job waited.
                        ensure!(mobile.can_manage(&device), "forbidden");
                        db.save_bot_with_image(profile, key, image)
                    })
                    .await?;
                return self.send(conn, encoded(saved)?).await;
            }
            Request::Watch { id } => {
                ensure!(id.len() <= 64, "invalid_request");
                let _watch = self.limits.watch.try_acquire().context("busy")?;
                return self.watch(&id, conn, true).await;
            }
            Request::History { bot, before, limit } => {
                return self.page(conn, bot, before, None, limit, 0).await;
            }
            Request::Changes {
                bot,
                after,
                limit,
                wait_ms,
            } => {
                ensure!(after >= 0, "invalid_request");
                return self
                    .page(
                        conn,
                        bot,
                        None,
                        Some(after),
                        limit,
                        wait_ms.min(POLL_LIMIT_MS),
                    )
                    .await;
            }
            Request::Send {
                bot,
                request_id,
                text,
            } => Command::Send {
                bot,
                device,
                request_id,
                seq: None,
                text,
            },
            Request::Withdraw {
                bot,
                request_id,
                text,
            } => {
                let work = self
                    .change_work(move |db, shared| {
                        let seq = match db.by_request(&device, &request_id)? {
                            Some(old) => {
                                if old.bot_id == bot && old.input["text"] == text {
                                    shared.interrupt_submit(&old.work_id);
                                }
                                old.sender_seq
                            }
                            None => db.next_seq(&bot, &device)?,
                        };
                        db.withdraw(&bot, &device, &request_id, seq, &json!({"text":text}))
                    })
                    .await?;
                return self.send(conn, encoded(Visible::from(&work))?).await;
            }
            Request::List { after } => Command::List { after },
            Request::Get { id } => Command::Get { id },
            Request::Stop { id } => Command::Stop { id },
            Request::Unpair | Request::RelayAccess => unreachable!(),
        };
        let mut result = self.request(command).await?;
        public_fields(&mut result);
        self.send(conn, encoded(result)?).await
    }

    async fn page(
        &self,
        conn: &mut (impl AsyncRead + AsyncWrite + Unpin),
        bot: String,
        before: Option<i64>,
        after: Option<i64>,
        limit: usize,
        wait_ms: u64,
    ) -> Result<()> {
        ensure!(
            (1..=128).contains(&limit) && bot.len() <= 256,
            "invalid_request"
        );
        let mut rx = self.revisions.subscribe();
        let deadline = tokio::time::Instant::now() + Duration::from_millis(wait_ms);
        loop {
            let _page = timeout(Duration::from_secs(2), self.limits.history.acquire())
                .await
                .context("busy")??;
            let key = bot.clone();
            let page = self
                .db
                .run(move |db| {
                    if let Some(cursor) = after {
                        db.changes(&key, cursor, limit)
                    } else {
                        db.history(&key, before, limit)
                    }
                })
                .await?;
            if !page.is_empty() || tokio::time::Instant::now() >= deadline {
                let bytes = encoded(page.iter().map(Visible::from).collect::<Vec<_>>())?;
                drop(page);
                return self.send(conn, bytes).await;
            }
            // Never reserve the history page budget or a DB transaction while sleeping.
            drop(_page);
            let mut byte = [0; 1];
            tokio::select! {
                _=conn.read(&mut byte)=>return Ok(()),
                _=tokio::time::sleep_until(deadline)=>return self.send(conn,encoded(json!([]))?).await,
                r=rx.changed()=>r?,
            }
        }
    }
}
