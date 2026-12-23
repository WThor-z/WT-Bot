package dev.wthor.wtbot

import android.content.Context
import android.util.Base64
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.*

internal enum class DesktopStatus(val label: String) {
    Connected("已连接"), Connecting("连接中"), Offline("已离线"),
    Unpaired("未配对"), Revoked("授权失效"), Failed("连接异常"),
}

/** One account, at most four streams shared by UI and service. All mutations run on Main. */
internal class DesktopSync(private val model: ChatModel, context: Context) {
    private val client = RemoteClient(context)
    val avatars = AvatarCache(context)
    private val scope get() = model.scope
    private val visibleActivities = MutableStateFlow(0)
    val background = DesktopBackground(context, model)
    private var restored = false
    private var discovery: Job? = null
    private val sessions = mutableMapOf<String, Job>()
    private val interrupts = mutableMapOf<String, Channel<Unit>>()
    private val failures = mutableStateMapOf<String, String>()
    private val progress = mutableStateMapOf<String, LiveText>()
    private data class LiveText(val id: String, val epoch: Long, val seq: Long, val text: String)

    var device by mutableStateOf<RemoteDevice?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var revoked by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    private var catalog by mutableStateOf(BotCatalog.Empty)
    val bots get() = catalog.bots
    val models get() = catalog.models
    val avatarImages get() = catalog.avatarImages
    val canManage get() = connected && !busy && !revoked && catalog.canManage
    val relayUrl get() = catalog.relayUrl?.takeIf { connected && !busy && !revoked && !device?.host.isNullOrEmpty() }
    var paused by mutableStateOf(false)
        private set
    var connected by mutableStateOf(false)
        private set

    private fun errorText(e: Exception) = when ((e as? RemoteError)?.code) {
        "unauthorized" -> "此设备的授权已失效，请重新配对"
        "invalid_invite" -> "配对码无效或已过期，请在电脑上重新生成"
        "tls_error" -> "无法验证桌面证书，请核对配对码与电脑上的服务"
        "relay_tls_error" -> "中继证书验证失败，请核对中继地址和证书"
        "relay_denied" -> "中继接入凭据已失效，请通过直连更新远程访问或重新配对"
        "relay_changed" -> "中继地址已变更，请重新连接并核对"
        "relay_error" -> "中继连接中断，正在重试"
        "host_offline" -> "中继暂时联系不到电脑，请检查桌面服务"
        "invalid_response" -> "收到无法识别的回复，请确认两端版本"
        "credentials_error" -> "无法读写本机凭据，请重新配对"
        "conflict" -> "请求号与桌面记录不一致，已保留待确认消息"
        "too_large", "invalid_request" -> "桌面无法接收这条消息，请检查内容"
        "blocked" -> "桌面会话需要修复，请在电脑上检查数据"
        "busy" -> "桌面繁忙，稍后自动重试"
        else -> "暂时无法连接桌面，请检查网络和电脑上的服务"
    }

    private fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem = errorText(e) }
            finally { busy = false; reconcile() }
        }
    }

    fun restore() {
        if (restored) return
        restored = true
        action {
            device = client.load()
            device?.let { background.restore(it) }
        }
    }

    fun pair(code: String) {
        if (device != null) return
        action {
            device = client.pair(code.trim(), android.os.Build.MODEL.take(70).ifBlank { "Android" })
            revoked = false
        }
    }

    fun forget() {
        val old = device ?: return
        action {
            background.disable()
            cancelConnections()
            val removed = try {
                withTimeoutOrNull(4_000) {
                    client.request(old, request("unpair"))
                    true
                } ?: false
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { (e as? RemoteError)?.code == "unauthorized" }
            client.forget()
            device = null
            paused = false
            revoked = false
            catalog = BotCatalog.Empty
            if (!removed) problem = "已在本机断开。请在电脑上使用 revoke 撤销旧设备。"
        }
    }

    fun foreground(value: Boolean) {
        visibleActivities.value += if (value) 1 else -1
        check(visibleActivities.value >= 0)
        reconcile()
    }

    fun refresh() {
        paused = false
        device?.probeDirect()
        cancelConnections()
        problem = null
        reconcile()
    }

    fun enableRelay(url: String) {
        val old = device ?: return
        if (url != relayUrl) return
        action {
            cancelConnections()
            try {
                device = client.enableRelay(old, url)
                model.notice = "远程访问已启用，直连不可达时会使用中继"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { model.notice = errorText(e) }
        }
    }

    fun issue(contact: String): String? = failures[contact] ?: problem

    fun status(pin: String, offline: Boolean, contact: String? = null): DesktopStatus = when {
        busy && device == null -> DesktopStatus.Connecting
        device?.pin != pin -> DesktopStatus.Unpaired
        revoked -> DesktopStatus.Revoked
        offline -> DesktopStatus.Offline
        paused || problem != null || failures[contact] != null -> DesktopStatus.Failed
        !connected -> DesktopStatus.Connecting
        else -> DesktopStatus.Connected
    }

    fun retryOutgoing(contact: String, pending: Outgoing) {
        val current = remote(contact)
        val target = device ?: return
        if (target.pin != current.pin || revoked || current.outgoingFor(target.deviceId) != pending) return
        // Only interrupt the existing retry delay. Never create a new submission.
        if (connected) {
            failures.remove(contact)
            wake(contact)
        } else refresh()
    }

    private fun cancelConnections() {
        discovery?.cancel()
        discovery = null
        connected = false
        sessions.values.forEach { it.cancel() }
        sessions.clear()
        interrupts.clear()
        failures.clear()
        progress.clear()
    }

    private fun failed(e: Exception, id: String? = null) {
        if (e is CancellationException) throw e
        val code = (e as? RemoteError)?.code
        if (code in setOf("unauthorized", "tls_error", "relay_tls_error", "relay_denied", "invalid_response")) {
            revoked = code == "unauthorized"
            paused = !revoked
            background.disable()
            cancelConnections()
            problem = errorText(e)
        } else if (id == null) problem = errorText(e)
        else failures[id] = errorText(e)
    }

    private fun discover(target: RemoteDevice) = scope.launch {
        var backoff = 1000L
        while (isActive) {
            try {
                val directory = withContext(Dispatchers.Default) {
                    readBotCatalog { client.request(target, it) }
                }
                ensureActive()
                if (device !== target) return@launch
                catalog = directory
                problem = null
                model.change { it.withBotCards(target.pin, directory.bots) }
                connected = true
                reconcile()
                return@launch
            } catch (e: Exception) {
                ensureActive()
                if (device !== target) return@launch
                failed(e)
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000)
            }
        }
    }

    suspend fun getBot(deviceId: String, bot: String): BotProfile =
        profile(deviceId, bot, request("getBot") { put("bot", bot) })

    suspend fun avatar(pin: String, bot: String, id: String): androidx.compose.ui.graphics.ImageBitmap? {
        val target = device?.takeIf { it.pin == pin && connected && !revoked && avatarImages }
        return avatars.load(id) {
            if (target == null) null else client.request(target, request("getBotAvatar") {
                put("bot", bot)
                put("avatarId", id)
            }).jsonPrimitive.content
        }
    }

    suspend fun saveBot(deviceId: String, value: BotProfile, photo: AvatarPhoto? = null): BotProfile {
        if (value.validationError(models) != null) throw RemoteError("invalid_request")
        if (value.avatarId != null && !avatarImages) throw RemoteError("invalid_request")
        val normalized = value.normalized().let {
            // Omit the new field when talking to an older runtime. On new hosts
            // the empty string explicitly switches back to text or the default.
            if (avatarImages && it.avatarId == null) it.copy(avatarId = "") else it
        }
        val saved = profile(deviceId, value.botId, request("saveBot") {
            put("profile", Json.encodeToJsonElement(normalized))
            if (photo != null && photo.id == value.avatarId) {
                put("avatarImage", Base64.encodeToString(photo.jpeg, Base64.NO_WRAP))
            }
        })
        if (photo != null && saved.avatarId == photo.id) avatars.remember(photo)
        return saved
    }

    private suspend fun profile(deviceId: String, bot: String, body: JsonObject): BotProfile {
        val target = device?.takeIf { canManage && it.deviceId == deviceId }
            ?: throw RemoteError("forbidden")
        val result = try {
            val data = client.request(target, body)
            withContext(Dispatchers.Default) { Json.decodeFromJsonElement<BotProfile>(data) }
        } catch (e: RemoteError) {
            if (device === target) when (e.code) {
                "unauthorized" -> failed(e)
                "forbidden" -> catalog = catalog.copy(canManage = false, models = emptyList())
            }
            throw e
        }
        currentCoroutineContext().ensureActive()
        if (device !== target || !canManage) throw RemoteError("forbidden")
        if (result.botId != bot || result.version < 1) throw RemoteError("invalid_response")
        val card = result.card()
        if (bots.none { it.botId == bot && it.version >= card.version }) {
            catalog = catalog.copy(bots = (bots.filterNot { it.botId == bot } + card).sortedBy { it.botId })
        }
        model.change { it.withBotCards(target.pin, listOf(card)) }
        return result
    }

    fun reconcile() {
        val target = device
        val state = model.workspace.value
        if (target == null || state == null || state.offline || revoked || paused) {
            background.stop()
            cancelConnections()
            return
        }
        val visible = visibleActivities.value > 0
        val wanted = state.syncContacts(target, model.current, model.editing, background.enabled)
        if (wanted.isEmpty()) background.stop()
        else if (visible) background.startIfEnabled()
        if (!visible && !background.requested) {
            cancelConnections()
            return
        }
        if (busy) return
        if (!connected) {
            if (discovery?.isActive != true) discovery = discover(target)
            return
        }
        for (id in sessions.keys - wanted) {
            sessions.remove(id)?.cancel()
            interrupts.remove(id)
            progress.remove(id)
            failures.remove(id)
        }
        // A worker may immediately freeze an outgoing message and re-enter reconcile().
        val starting = (wanted - sessions.keys).map { id ->
            val signal = Channel<Unit>(Channel.CONFLATED)
            interrupts[id] = signal
            scope.launch(start = CoroutineStart.LAZY) { sync(target, id, signal) }
                .also { sessions[id] = it }
        }
        starting.forEach { it.start() }
    }

    fun wake(id: String) { interrupts[id]?.trySend(Unit) }

    fun stop(chat: Conversation) {
        model.update(chat.contact) { current ->
            // A tap on a stale frame cannot stop the next work.
            if (current.desktop?.active?.workId == chat.desktop?.active?.workId &&
                current.desktop?.outgoing?.requestId == chat.desktop?.outgoing?.requestId) current.stopDesktop()
            else current
        }
        wake(chat.contact)
    }

    private fun chat(id: String) = checkNotNull(model.workspace.value)[id]
    private fun remote(id: String) = checkNotNull(chat(id).desktop)

    private suspend fun sync(target: RemoteDevice, id: String, interrupt: Channel<Unit>) {
        var backoff = 1_000L
        while (currentCoroutineContext().isActive) {
            try {
                // Only a long read is interruptible. A send with an uncertain receipt keeps its ID.
                val chat = chat(id)
                val desk = remote(id)
                val out = desk.outgoingFor(target.deviceId)
                val stop = desk.stopWorkId
                when {
                    stop != null -> {
                        model.awaitSaved()
                        if (remote(id).stopWorkId != stop) continue
                        val receipt = client.request(target, request("stop") { put("id", stop) })
                        applyReceipt(id, receipt)
                    }
                    out != null -> {
                        model.awaitSaved()
                        if (remote(id).outgoing != out) continue
                        val receipt = client.request(target, request(if (out.stopRequested) "withdraw" else "send") {
                            put("bot", desk.bot)
                            put("requestId", out.requestId)
                            put("text", out.text)
                        })
                        applyReceipt(id, receipt)
                    }
                    !desk.initialized -> fetch(target, id, initial = true)
                    desk.active != null -> interruptible(interrupt) { watch(target, id, desk.active!!.workId) }
                    desk.outgoing == null && chat.queue.isNotEmpty() && chat.queue.first().id != model.editing -> {
                        check(chat.queue.first().draft.desktopReady)
                        model.update(id) { it.freezeDesktop(target.deviceId, model.editing) }
                    }
                    else -> interruptible(interrupt) { fetch(target, id, initial = false) }
                }
                failures.remove(id)
                backoff = 1_000L
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                failed(e, id)
                withTimeoutOrNull(backoff) { interrupt.receive() }
                backoff = (backoff * 2).coerceAtMost(30_000)
            }
        }
    }

    private suspend fun interruptible(signal: Channel<Unit>, operation: suspend () -> Unit) = coroutineScope {
        val read = async { operation() }
        try {
            select<Unit> {
                read.onAwait {}
                signal.onReceive {}
            }
        } finally { read.cancel() }
    }

    private suspend fun fetch(target: RemoteDevice, id: String, initial: Boolean) {
        val desk = remote(id)
        val data = client.request(target, request(if (initial) "history" else "changes") {
            put("bot", desk.bot)
            put("limit", 32)
            if (!initial) {
                put("after", desk.cursor)
                put("waitMs", 16_000)
            }
        })
        val page = withContext(Dispatchers.Default) { Json.decodeFromJsonElement<List<DesktopWork>>(data) }
        model.update(id) { if (initial) it.mergeDesktopHistory(page) else it.mergeDesktopChanges(page) }
        // A full idle poll already took 16 s. Avoid another pair of WSS/TLS
        // handshakes until roughly a minute has passed. Foreground, send and
        // stop interrupt the wait. An active reply uses watch(), never this path.
        if (!initial && page.isEmpty() && visibleActivities.value == 0) {
            withTimeoutOrNull(44_000) { visibleActivities.first { it > 0 } }
        }
    }

    private suspend fun applyReceipt(id: String, data: JsonElement) {
        val w = withContext(Dispatchers.Default) { Json.decodeFromJsonElement<DesktopWork>(data) }
        model.update(id) { it.mergeDesktop(w) }
        if (w.finished && progress[id]?.id == w.workId) progress.remove(id)
    }

    private suspend fun watch(target: RemoteDevice, id: String, workId: String) {
        client.watch(target, workId) { frame ->
            withContext(Dispatchers.Main.immediate) {
                if (remote(id).active?.workId != workId) return@withContext
                failures.remove(id)
                when (frame.getValue("event").jsonPrimitive.content) {
                    "state" -> applyReceipt(id, frame.getValue("work"))
                    "progress" -> {
                        val epoch = frame.getValue("epoch").jsonPrimitive.long
                        val seq = frame.getValue("seq").jsonPrimitive.long
                        val old = progress[id]
                        if (old == null || old.id != workId || epoch > old.epoch || epoch == old.epoch && seq > old.seq) {
                            progress[id] = LiveText(workId, epoch, seq, frame.getValue("text").jsonPrimitive.content)
                        }
                    }
                }
            }
        }
    }

    // Temporary text is only part of the rendered conversation, never the saved snapshot.
    fun present(chat: Conversation): Conversation {
        val desk = chat.desktop ?: return chat
        val active = desk.active
        val out = desk.outgoing
        if (out == null && active == null) return chat
        val lines = chat.lines.toMutableList()
        if (active != null) {
            val index = lines.indexOfFirst { it.id == "${active.workId}/user" } + 1
            val live = progress[chat.contact]?.takeIf { it.id == active.workId }?.text
            val label = when {
                active.stopRequested || desk.stopWorkId == active.workId -> "正在停止…"
                !live.isNullOrEmpty() -> live
                else -> ""
            }
            lines.add(index, Line(id = "${active.workId}/reply", time = active.receivedAtMs, text = label))
        }
        if (out != null) {
            lines.add(Line(id = out.lineId, time = chat.changed, mine = true, text = out.text))
            if (active == null && !out.stopRequested && connected && device?.pin == desk.pin &&
                device?.deviceId == out.deviceId && issue(chat.contact) == null) {
                lines.add(Line(id = "${out.lineId}/reply", time = chat.changed, text = ""))
            }
        }
        return chat.copy(lines = lines)
    }

    suspend fun history(chat: Conversation, before: Long?): List<DesktopWork> {
        val desk = checkNotNull(chat.desktop)
        val target = device?.takeIf { it.pin == desk.pin } ?: throw RemoteError("unauthorized")
        val data = client.request(target, request("history") {
            put("bot", desk.bot)
            put("limit", 20)
            before?.let { put("before", it) }
        })
        val page = withContext(Dispatchers.Default) { Json.decodeFromJsonElement<List<DesktopWork>>(data) }
        // After pairing again an old receipt may only be visible in the archive. Confirm
        // that exact request without moving the changes cursor or caching the entire page.
        val pending = remote(chat.contact).outgoing
        if (pending != null) {
            page.firstOrNull { it.matches(pending) }?.let { work ->
                model.update(chat.contact) { it.mergeDesktop(work) }
                wake(chat.contact)
            }
        }
        return page
    }

    private fun request(method: String, body: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("command", method)
        body()
    }
}

// With background sync enabled, a reply stays subscribed even after switching
// chats. Idle private chats other than the current one never acquire a socket.
internal fun Workspace.syncContacts(
    target: RemoteDevice, current: String, editing: String?, background: Boolean,
): Set<String> = chats.values.asSequence().filter {
    val remote = it.desktop ?: return@filter false
    remote.pin == target.pin && (it.contact == current || remote.stopWorkId != null ||
        remote.outgoingFor(target.deviceId) != null || (background && remote.active != null) ||
        (it.queue.isNotEmpty() && it.queue.first().id != editing && remote.outgoing == null))
}.sortedByDescending { it.contact == current }.take(4).map { it.contact }.toSet()
