package dev.wthor.wtbot

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

/** All versions use the same AtomicFile. A failed conversion never produces a partial snapshot. */
internal object WorkspaceStorage {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // For desktop conversations the host snapshots own all message text. The Line list is
    // only a presentation of those snapshots, never a second copy on disk or live progress.
    fun encode(state: Workspace): String = json.encodeToString(state.desktopLines(restore = false))

    private fun Workspace.desktopLines(restore: Boolean): Workspace {
        if (chats.values.none { it.desktop != null }) return this
        return copy(chats = chats.mapValues { (_, chat) ->
            val desktop = chat.desktop ?: return@mapValues chat
            chat.copy(lines = if (restore) desktop.lines() else emptyList())
        })
    }

    fun decode(data: String): Workspace {
        try {
            return json.decodeFromString<Workspace>(data).desktopLines(restore = true)
        } catch (failure: SerializationException) {
            val legacy = json.parseToJsonElement(data).jsonObject
            if ("chats" in legacy || "discussions" !in legacy) throw failure
            return migrate(legacy)
        }
    }

    private fun migrate(root: JsonObject): Workspace {
        val old = root.getValue("discussions").jsonArray.map { item ->
            val id = item.jsonObject.getValue("id").jsonPrimitive.content
            id to json.decodeFromJsonElement<Conversation>(item)
        }
        val byId = old.toMap()
        require(byId.size == old.size && byId.values.all { it.contact in contacts })
        fun contact(id: String) = byId.getValue(id).contact

        val active = root.getValue("active").jsonPrimitive.content
        val chats = contacts.keys.associateWith { key ->
            val history = old.filter { it.second.contact == key }.sortedBy { it.second.changed }
            if (history.isEmpty()) Conversation(key, changed = 0)
            else merge(history.map { it.second }, history.find { it.first == active }?.second)
        }
        val updated = buildJsonObject {
            root.forEach { (key, value) ->
                if (key !in setOf("discussions", "active", "approvals", "shareTarget")) put(key, value)
            }
            put("chats", json.encodeToJsonElement(chats))
            put("active", contact(active))
            root["shareTarget"]?.jsonPrimitive?.contentOrNull?.let { put("shareTarget", contact(it)) }
            putJsonArray("approvals") {
                root["approvals"]?.jsonArray?.forEach { value ->
                    val fields = value.jsonObject
                    val owner = fields.getValue("discussion").jsonPrimitive.content
                    add(JsonObject(fields - "discussion" + ("contact" to JsonPrimitive(contact(owner)))))
                }
            }
        }
        return json.decodeFromJsonElement(updated)
    }

    private fun merge(history: List<Conversation>, active: Conversation?): Conversation {
        if (history.size == 1) return history.single()
        val latest = history.last()
        val primary = active ?: latest
        val drafts = buildList {
            add(primary.draft)
            for (chat in history.asReversed()) if (chat !== primary) add(chat.draft)
        }.filter { it != Draft() }

        // 0.1 stores each simulated reply in full. Keep the latest animation and materialize
        // earlier replies in time order, without replaying any already-submitted prompts.
        val lines = buildList {
            for (chat in history) {
                addAll(chat.lines)
                if (chat !== latest) chat.playing?.let { add(it.line); addAll(it.following) }
            }
        }.sortedBy { it.time }
        return latest.copy(
            lines = lines,
            draft = drafts.firstOrNull() ?: Draft(),
            savedDrafts = drafts.drop(1),
            queue = history.flatMap { it.queue },
            anchor = primary.anchor,
            pinned = history.any { it.pinned },
        )
    }
}
