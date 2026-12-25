package dev.wthor.wtbot

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID

internal fun newId() = UUID.randomUUID().toString()
internal fun now() = System.currentTimeMillis()

@Serializable
data class Attachment(
    val key: String,
    val name: String,
    val mime: String,
    val size: Long,
    val duration: Int = 0,
    val imageRatio: Float? = null,
)

// The original text stays readable even when its source is gone, or predates links.
@Serializable
sealed interface QuoteSource {
    @Serializable @SerialName("message")
    data class Message(val id: String, val speaker: String = "", val start: Int = 0) : QuoteSource

    @Serializable @SerialName("file")
    data class File(val key: String, val page: Int = 0) : QuoteSource

    @Serializable @SerialName("route")
    data class Route(val version: Int, val stop: Int = -1) : QuoteSource
}

@Serializable
data class Draft(
    val text: String = "",
    val files: List<Attachment> = emptyList(),
    val quote: String = "",
    val source: QuoteSource? = null,
) {
    val ready get() = text.isNotBlank() || files.isNotEmpty()
    val blank get() = !ready && quote.isBlank()
    val summary get() = text.trim().ifBlank { files.joinToString { it.name } }
}

@Serializable
data class Line(
    val id: String = newId(),
    val time: Long = now(),
    val text: String,
    val mine: Boolean = false,
    val author: String = "",
    val files: List<Attachment> = emptyList(),
    val quote: String = "",
    val guide: Int = 0,
    val reasoning: String = "",
    val approval: String = "",
    val stopped: Boolean = false,
    val source: QuoteSource? = null,
) {
    fun asDraft() = Draft(text, files, quote, source)

    fun origin(person: Person, start: Int = 0): QuoteSource.Message {
        val speaker = when {
            !person.group -> ""
            mine -> "我"
            else -> contacts[author]?.name ?: person.name
        }
        return QuoteSource.Message(id, speaker, start)
    }

    val summary get() = text.ifBlank { files.joinToString { it.name } }
}

@Serializable
data class Pending(val draft: Draft, val id: String = newId(), val held: Boolean = false)

// The final reply is stored once. Only its visible prefix changes on screen.
@Serializable
data class Playback(
    val line: Line,
    val started: Long,
    val frozenAt: Long? = null,
    val following: List<Line> = emptyList(),
) {
    val duration get() = 720L + line.text.length * 56L
    fun elapsed(at: Long) = ((frozenAt ?: at) - started).coerceIn(0, duration)
    fun visible(at: Long): String {
        val count = ((elapsed(at) - 720) / 56).toInt().coerceAtLeast(0)
        // Keep UTF-16 pairs intact.
        return line.text.take(if (line.text.getOrNull(count)?.isLowSurrogate() == true) count - 1 else count)
    }
    fun pause(at: Long) = if (frozenAt == null) copy(frozenAt = at) else this
    fun resume(at: Long) = if (frozenAt != null) copy(started = at - elapsed(at), frozenAt = null) else this
}

@Serializable
data class Anchor(val message: String = "", val offset: Int = 0)

@Serializable
data class Conversation(
    val contact: String,
    val changed: Long = now(),
    val lines: List<Line> = emptyList(),
    val draft: Draft = Draft(),
    val queue: List<Pending> = emptyList(),
    val playing: Playback? = null,
    val anchor: Anchor = Anchor(),
    val pinned: Boolean = false,
    val savedDrafts: List<Draft> = emptyList(),
    val desktop: DesktopChat? = null,
) {
    val person get() = desktop?.person ?: contacts.getValue(contact)
    val allFiles get() = lines.flatMap { it.files }.distinctBy { it.key }
    val hasGuide get() = lines.any { it.guide > 0 }

    // Multiple unsent drafts can exist only after upgrading a 0.1 installation.
    // Never concatenate their attachments or implicitly put a draft on the send queue.
    fun switchDraft(index: Int): Conversation {
        val next = savedDrafts.getOrNull(index) ?: return this
        val others = savedDrafts.toMutableList()
        if (draft.blank) others.removeAt(index) else others[index] = draft
        return copy(draft = next, savedDrafts = others)
    }

    fun attachment(key: String): Attachment? = sequence {
        yieldAll(draft.files)
        for (item in queue) yieldAll(item.draft.files)
        for (line in lines.asReversed()) yieldAll(line.files)
    }.firstOrNull { it.key == key }

    fun editQueued(item: Pending): Conversation = copy(
        queue = queue.map { if (it.id == item.id) item else it }
    )

    fun finish(at: Long, stop: Boolean = false): Conversation {
        val playback = playing ?: return this
        val line = if (stop) playback.line.copy(
            text = playback.visible(at), stopped = true, guide = 0, reasoning = "",
        ) else playback.line
        val next = if (stop) null else playback.following.firstOrNull()?.let {
            Playback(it.copy(time = at), at, following = playback.following.drop(1))
        }
        return copy(lines = lines + line, playing = next)
    }

    // Playback occupies the next row until finish() appends the same line.
    fun visibleLine(index: Int) = if (index == lines.size) playing?.line else lines.getOrNull(index)

    fun visibleIndex(id: String) = if (playing?.line?.id == id) lines.size else lines.indexOfFirst { it.id == id }

    fun startNext(at: Long): Conversation {
        if (desktop != null) return this
        val item = queue.firstOrNull() ?: return this
        if (playing != null || item.held) return this
        val message = Line(
            id = item.id, time = at, text = item.draft.text.trim(),
            mine = true, files = item.draft.files, quote = item.draft.quote, source = item.draft.source,
        )
        val replies = SampleContent.replies(this, message, at)
        return copy(
            changed = at, queue = queue.drop(1),
            lines = lines + message,
            playing = Playback(replies.first(), at, following = replies.drop(1)),
        )
    }
}

@Serializable
enum class Verdict(val label: String) {
    Pending("待确认"), Agreed("已允许这一次"), Denied("已拒绝"), Revised("原请求已作废"), Expired("已过期")
}

@Serializable
data class Approval(
    val id: String,
    val contact: String,
    val action: String,
    val scope: String,
    val expires: Long,
    val result: Verdict = Verdict.Pending,
    val change: String = "",
) {
    fun status(at: Long) = if (result == Verdict.Pending && at >= expires) Verdict.Expired else result
}

@Serializable
data class Memory(val contact: String, val text: String, val from: String, val id: String = newId())

@Serializable
enum class Appearance(val label: String) { System("跟随系统"), Day("浅色"), Night("深色") }

@Serializable
data class Workspace(
    val chats: Map<String, Conversation>,
    val active: String,
    val approvals: List<Approval> = emptyList(),
    val memories: List<Memory> = emptyList(),
    val offline: Boolean = false,
    val appearance: Appearance = Appearance.System,
    val font: Int = 17,
    val shared: Draft? = null,
    val shareTarget: String? = null,
    val showReplyStats: Boolean = false,
) {
    init {
        require(chats.keys.containsAll(contacts.keys))
        require(chats.all { (key, chat) ->
            key == chat.contact && when (val remote = chat.desktop) {
                null -> key in contacts
                else -> key == remote.contact && chat.playing == null
            }
        })
        require(active in chats && (shareTarget == null || shareTarget in chats))
        require(approvals.all { it.contact in chats })
    }

    fun attachmentKeys(): Set<String> = buildSet {
        shared?.files?.forEach { add(it.key) }
        for (chat in chats.values) {
            chat.lines.forEach { line -> line.files.forEach { add(it.key) } }
            chat.draft.files.forEach { add(it.key) }
            chat.savedDrafts.forEach { draft -> draft.files.forEach { add(it.key) } }
            chat.playing?.let { playback ->
                playback.line.files.forEach { add(it.key) }
                playback.following.forEach { line -> line.files.forEach { add(it.key) } }
            }
            chat.queue.forEach { item -> item.draft.files.forEach { add(it.key) } }
        }
    }

    val ordered get() = chats.values.sortedWith(
        compareByDescending<Conversation> { it.pinned }.thenByDescending { it.changed }
    )

    operator fun get(contact: String) = chats.getValue(contact)

    fun update(contact: String, change: (Conversation) -> Conversation): Workspace {
        val before = get(contact)
        val after = change(before)
        return if (before == after) this else copy(chats = chats + (contact to after))
    }

    fun clearHistory(contact: String): Workspace {
        // A desktop chat belongs to the host. Never discard a frozen request or the queue here.
        if (get(contact).desktop != null) return this
        return update(contact) {
            it.copy(lines = emptyList(), queue = emptyList(), playing = null, anchor = Anchor(), changed = 0)
        }.copy(approvals = approvals.filterNot { it.contact == contact })
    }

    fun submit(id: String, at: Long, fromShare: Boolean = false): Workspace {
        val chat = get(id)
        if (fromShare && shareTarget != id) return this
        val content = if (fromShare) shared ?: return this else chat.draft
        if (!content.ready) return this
        if (chat.desktop != null && (chat.queue.size >= DESKTOP_QUEUE_LIMIT || !content.desktopReady)) return this
        return update(id) {
            it.copy(
                changed = at, draft = if (fromShare) it.draft else Draft(), anchor = Anchor(),
                queue = it.queue + Pending(content),
            )
        }.copy(
            active = id,
            shared = if (fromShare) null else shared,
            shareTarget = if (fromShare) null else shareTarget,
        )
    }

    fun setOffline(value: Boolean, at: Long) = copy(
        offline = value,
        chats = chats.mapValues { (_, chat) ->
            val p = chat.playing ?: return@mapValues chat
            chat.copy(playing = if (value) p.pause(at) else p.resume(at))
        },
    )

    fun advance(at: Long): Workspace {
        if (offline || chats.values.none { it.desktop == null && (it.playing != null || it.queue.isNotEmpty()) }) return this
        return copy(chats = chats.mapValues { (_, chat) ->
            val p = chat.playing
            val current = if (p != null && p.elapsed(at) >= p.duration) chat.finish(at) else chat
            current.startNext(at)
        })
    }

    fun decide(id: String, verdict: Verdict, at: Long, changes: String = ""): Workspace {
        val request = approvals.find { it.id == id } ?: return this
        if (request.status(at) != Verdict.Pending || offline) return this
        val revised = verdict == Verdict.Revised
        if (revised && changes.isBlank()) return this
        val replacement = if (revised) Approval(
            newId(), request.contact, changes.trim(), request.scope, at + 3_600_000,
        ) else null
        val updated = copy(approvals = approvals.map {
            if (it.id == id) it.copy(result = verdict, change = changes.trim()) else it
        } + listOfNotNull(replacement))
        return if (replacement == null) updated else updated.update(request.contact) { chat ->
            val author = chat.lines.firstOrNull { it.approval == id }?.author.orEmpty()
            chat.copy(lines = chat.lines + Line(
                text = "请重新确认修改后的操作。", author = author, approval = replacement.id, time = at,
            ))
        }
    }
}
