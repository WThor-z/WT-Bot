@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.wthor.wtbot

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import java.nio.charset.CharacterCodingException

internal const val DESKTOP_QUEUE_LIMIT = 32
private const val MAX_INPUT_BYTES = 256 * 1024
private const val MAX_RECENT_WORKS = 64
private const val MAX_RECENT_BYTES = 2 * 1024 * 1024
private val workStates = setOf("queued", "dispatching", "admitted", "done", "stopped", "failed")

fun desktopContact(pin: String, bot: String) = "desktop:$pin:$bot"

/** Stable Compose keys across the receipt. Durable anchors still use the host's work ID. */
internal fun DesktopChat.messageKeys(): Map<String, String> = buildMap {
    fun key(device: String, request: String) = "chat/${device.length}/$device/$request"
    val used = mutableSetOf<String>()
    for (work in works) {
        val token = key(work.deviceId, work.requestId)
        if (!used.add(token)) continue // Use the durable line ID for an inconsistent history row.
        put("${work.workId}/user", "$token/user")
        put("${work.workId}/reply", "$token/reply")
    }
    // If the same request ID has different text, reconciliation keeps both
    // rows for review. Leave the pending row on its own key in that case.
    outgoing?.let {
        val token = key(it.deviceId, it.requestId)
        if (token !in used) {
            put(it.lineId, "$token/user")
            put("${it.lineId}/reply", "$token/reply")
        }
    }
}

/** The phone never assigns a Pi ID, a host position or a device sequence number. */
@Serializable
data class Outgoing(
    val requestId: String,
    val text: String,
    val deviceId: String,
    val stopRequested: Boolean = false,
) {
    val lineId get() = "pending/$requestId"
}

@Serializable
@JsonIgnoreUnknownKeys
data class DesktopBody(val text: String, val usage: DesktopUsage? = null)

@Serializable
@JsonIgnoreUnknownKeys
data class DesktopUsage(
    val input: Long, val output: Long, val cacheRead: Long, val cacheWrite: Long, val totalTokens: Long,
)

@Serializable
@JsonIgnoreUnknownKeys
data class DesktopWork(
    val workId: String,
    val position: Long,
    val revision: Long,
    val state: String,
    val requestId: String,
    val deviceId: String,
    val receivedAtMs: Long,
    val input: DesktopBody,
    val stopRequested: Boolean = false,
    val finishedAtMs: Long? = null,
    val reply: DesktopBody? = null,
    val reason: String? = null,
    val botId: String? = null,
) {
    init {
        require(workId.isNotBlank() && '/' !in workId && position > 0 && revision >= position)
        require(deviceId.isNotBlank() && requestId.isNotBlank())
        require(state in workStates)
    }

    val finished get() = state == "done" || state == "stopped" || state == "failed"

    internal fun statistics(): String? {
        if (state != "done") return null
        return listOfNotNull(
            finishedAtMs?.takeIf { receivedAtMs >= 0 && it >= receivedAtMs }?.let {
                val ms = it - receivedAtMs
                if (ms < 1000) "桌面耗时 ${ms} ms" else "桌面耗时 ${ms / 1000}.${ms % 1000 / 100} 秒"
            },
            reply?.usage?.totalTokens?.takeIf { it > 0 }?.let { "$it tokens" },
        ).joinToString("  ·  ").ifEmpty { null }
    }

    // Count the UTF-8 payload once per snapshot, not once per merge. Line shares the same text.
    @Transient
    internal val bytes = input.text.encodeToByteArray().size + (reply?.text?.encodeToByteArray()?.size ?: 0) +
        (reason?.encodeToByteArray()?.size ?: 0)

    internal fun matches(item: Outgoing) =
        deviceId == item.deviceId && requestId == item.requestId && input.text == item.text

    internal fun userLine() = Line(
        id = "$workId/user", time = receivedAtMs, text = input.text, mine = true,
    )

    internal fun replyLine() = Line(
        id = "$workId/reply", time = finishedAtMs ?: receivedAtMs,
        text = when (state) {
            "failed" -> reason?.let { "回复失败（$it）" } ?: "回复失败"
            else -> reply?.text.orEmpty()
        },
        stopped = state == "stopped",
    )
}

@Serializable
data class DesktopChat(
    val pin: String,
    val bot: String,
    val outgoing: Outgoing? = null,
    val works: List<DesktopWork> = emptyList(),
    val cursor: Long = 0,
    val initialized: Boolean = false,
    val stopWorkId: String? = null,
    // Ignore late snapshots of already evicted terminal work, especially stale "queued" ACKs.
    val evictedThrough: Long = 0,
    val displayName: String = bot,
    val avatar: String = "",
    val profileVersion: Long = 0,
    val avatarId: String? = null,
) {
    init {
        require(pin.length == 64 && pin.all { it in 'a'..'f' || it in '0'..'9' })
        require(bot.isNotBlank() && '\u0000' !in bot && bot.encodeToByteArray().size <= 256)
        require(cursor >= 0 && evictedThrough >= 0)
        require(works.zipWithNext().all { (a, b) -> a.position < b.position })
        require(works.distinctBy { it.workId }.size == works.size)
        require(works.all { it.botId == null || it.botId == bot })
    }

    @Transient
    val contact = desktopContact(pin, bot)
    @Transient
    val person = Person(displayName.ifBlank { bot }, "桌面 Bot · $bot", emptyList())
    val active get() = works.firstOrNull { !it.finished }

    fun outgoingFor(deviceId: String) = outgoing?.takeIf { it.deviceId == deviceId }

    internal fun lines() = buildList {
        for (work in works) {
            add(work.userLine())
            if (work.finished) add(work.replyLine())
        }
    }
}

val Draft.desktopReady: Boolean
    get() {
        if (files.isNotEmpty() || quote.isNotEmpty() || source != null || text.isBlank() ||
            '\u0000' in text || text.length > MAX_INPUT_BYTES) return false
        return try {
            val json = Json.encodeToString(DesktopBody(text))
            json.encodeToByteArray(throwOnInvalidSequence = true).size <= MAX_INPUT_BYTES
        } catch (_: CharacterCodingException) {
            false
        }
    }

/** Refreshing discovery must not replace a conversation if the same host is paired again. */
fun Workspace.withDesktopBots(pin: String, bots: List<String>): Workspace =
    withBotCards(pin, bots.map { BotCard(it, it, "", 0) })

/** Persist this snapshot before sending outgoingFor(deviceId). Retries reuse it verbatim. */
fun Conversation.freezeDesktop(deviceId: String): Conversation {
    val chat = desktop ?: return this
    val first = queue.firstOrNull() ?: return this
    if (deviceId.isBlank() || chat.outgoing != null || chat.active != null ||
        first.held || !first.draft.desktopReady) return this
    return copy(
        queue = queue.drop(1),
        desktop = chat.copy(outgoing = Outgoing(first.id, first.draft.text, deviceId)),
    )
}

/** Explicitly abandon only the specified local receipt, never cancel work on the host. */
fun Conversation.forgetDesktopOutgoing(requestId: String, deviceId: String): Conversation {
    val chat = desktop ?: return this
    if (chat.outgoingFor(deviceId)?.requestId != requestId) return this
    return copy(desktop = chat.copy(outgoing = null))
}

// A receipt may replace the pending bubble between drawing the stop button
// and dispatching the tap. Never transfer a tap to a different request.
internal fun Conversation.stopFrom(rendered: Conversation): Conversation {
    val shown = rendered.desktop ?: return this
    val current = desktop ?: return this
    if (current.contact != shown.contact) return this
    val pending = shown.outgoing
    if (pending != null) {
        if (current.outgoing == pending) return stopDesktop()
        val target = current.works.singleOrNull { it.matches(pending) } ?: return this
        if (target.finished || target.stopRequested || current.stopWorkId != null) return this
        return copy(desktop = current.copy(stopWorkId = target.workId))
    }
    val id = shown.active?.workId ?: return this
    return if (current.outgoing == null && current.active?.workId == id) stopDesktop() else this
}

/** Keep cancellation durable until the host acknowledges it or returns the actual result. */
fun Conversation.stopDesktop(): Conversation {
    val chat = desktop ?: return this
    val outgoing = chat.outgoing
    if (outgoing != null) return copy(desktop = chat.copy(outgoing = outgoing.copy(stopRequested = true)))
    val target = chat.active ?: return this
    if (target.stopRequested || chat.stopWorkId != null) return this
    return copy(desktop = chat.copy(stopWorkId = target.workId))
}

fun Conversation.mergeDesktop(work: DesktopWork): Conversation =
    mergeDesktopPage(listOf(work), advance = false)

fun Conversation.mergeDesktopHistory(page: List<DesktopWork>): Conversation =
    mergeDesktopPage(page, advance = desktop?.initialized == false)

fun Conversation.mergeDesktopChanges(page: List<DesktopWork>): Conversation =
    mergeDesktopPage(page, advance = true)

private fun Conversation.mergeDesktopPage(page: List<DesktopWork>, advance: Boolean): Conversation {
    val chat = desktop ?: return this
    if (page.isEmpty() && (!advance || chat.initialized)) return this
    val merged = chat.works.associateByTo(mutableMapOf()) { it.workId }
    val outgoing = chat.outgoing
    var cursor = chat.cursor
    for (work in page) {
        require(work.botId == null || work.botId == chat.bot)
        if (advance) cursor = maxOf(cursor, work.revision)
        val previous = merged[work.workId]
        if (previous == null) {
            // An ACK may still be in transit while a large history page advances the window.
            // Always reconcile our own frozen request, even if its final row no longer fits.
            val unseenActive = advance && !work.finished && work.revision > chat.cursor
            if (work.position <= chat.evictedThrough && !unseenActive &&
                outgoing?.let(work::matches) != true) continue
        } else {
            if (previous.revision >= work.revision || previous.finished) continue
            require(previous.position == work.position && previous.requestId == work.requestId &&
                previous.deviceId == work.deviceId && previous.input == work.input)
        }
        merged[work.workId] = work
    }

    // A history page or a changes batch can acknowledge a request before its send response.
    val ack = outgoing?.let { item -> merged.values.firstOrNull { it.matches(item) } }
    var stop = if (outgoing?.stopRequested == true && ack != null) ack.workId else chat.stopWorkId
    if (stop != null && merged[stop]?.let { it.finished || it.stopRequested } == true) stop = null
    val reading = if (ack == null) anchor else when (anchor.message) {
        outgoing.lineId -> anchor.copy(message = "${ack.workId}/user")
        "${outgoing.lineId}/reply" -> anchor.copy(message = "${ack.workId}/reply")
        else -> anchor
    }

    // Unsettled work and the reader's anchor survive window trimming.
    val sorted = merged.values.sortedBy { it.position }
    val anchorId = reading.message.substringBeforeLast('/', "")
    val keep = mutableSetOf<String>()
    var bytes = 0L
    var evicted = chat.evictedThrough
    for (work in sorted) {
        if (!work.finished || work.workId == anchorId) {
            keep += work.workId
            bytes += work.bytes
        }
    }
    // Retain a contiguous newest suffix even when messages differ greatly in size.
    for (work in sorted.asReversed()) {
        if (work.workId in keep) continue
        if (keep.size >= MAX_RECENT_WORKS || bytes + work.bytes > MAX_RECENT_BYTES) {
            evicted = maxOf(evicted, work.position)
            break
        } else {
            keep += work.workId
            bytes += work.bytes
        }
    }
    val next = chat.copy(
        outgoing = if (ack == null) outgoing else null,
        stopWorkId = stop,
        works = sorted.filter { it.workId in keep },
        cursor = cursor,
        initialized = chat.initialized || advance,
        evictedThrough = evicted,
    )
    if (next == chat) return this
    return copy(
        desktop = next,
        anchor = reading,
        lines = if (next.works == chat.works) lines else next.lines(),
        changed = maxOf(changed, next.works.maxOfOrNull { it.finishedAtMs ?: it.receivedAtMs } ?: 0),
    )
}
