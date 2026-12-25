@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.wthor.wtbot

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.nio.charset.CharacterCodingException

/** Public data can be cached with the conversation. A profile stays in the active editor. */
@Serializable
@JsonIgnoreUnknownKeys
internal data class BotCard(
    val botId: String, val displayName: String, val avatar: String, val version: Long,
    val avatarId: String? = null,
)

@Serializable
@JsonIgnoreUnknownKeys
internal data class BotModel(val provider: String, val modelId: String, val thinking: List<String>)

@Serializable
@JsonIgnoreUnknownKeys
internal data class BotCatalog(
    val canManage: Boolean,
    val bots: List<BotCard>,
    val models: List<BotModel>,
    val relayUrl: String? = null,
    val avatarImages: Boolean = false,
) {
    companion object {
        val Empty = BotCatalog(false, emptyList(), emptyList())
    }
}

/** Older desktops reject the unknown command. Never treat an authorization error as legacy. */
internal suspend fun readBotCatalog(request: suspend (JsonObject) -> JsonElement): BotCatalog {
    val cards = linkedMapOf<String, BotCard>()
    var previous: BotCatalog? = null
    var legacy = false
    while (cards.size < 512) {
        val after = previous?.bots?.lastOrNull()?.botId
        val data = try {
            request(buildJsonObject {
                put("command", if (legacy) "list" else "botCatalog")
                if (after != null) put("after", after)
            })
        } catch (e: RemoteError) {
            if (legacy || after != null || e.code != "invalid_request") throw e
            legacy = true
            continue
        }
        val page = remoteData {
            val decoded = if (legacy) {
                BotCatalog.Empty.copy(bots = Json.decodeFromJsonElement<List<String>>(data).map {
                    BotCard(it, it, "", 0)
                })
            } else Json.decodeFromJsonElement<BotCatalog>(data)
            require(decoded.bots.size <= 128)
            for (card in decoded.bots) {
                require(card.botId.isNotBlank() && '\u0000' !in card.botId && card.botId.encodeToByteArray().size <= 256)
                require(cards.put(card.botId, card) == null)
            }
            decoded
        }
        previous = page
        if (page.bots.size < 128) break
    }
    val page = checkNotNull(previous)
    return page.copy(bots = cards.values.toList(), models = if (page.canManage) page.models else emptyList())
}

internal fun Workspace.withBotCards(pin: String, cards: List<BotCard>): Workspace {
    val changed = mutableMapOf<String, Conversation>()
    for (card in cards) {
        val key = desktopContact(pin, card.botId)
        val previous = chats[key]
        val old = previous?.desktop ?: DesktopChat(pin, card.botId)
        if (previous != null && old.profileVersion >= card.version) continue
        val remote = old.copy(displayName = card.displayName, avatar = card.avatar,
            avatarId = card.avatarId, profileVersion = card.version)
        changed[key] = previous?.copy(desktop = remote) ?: Conversation(key, changed = 0, desktop = remote)
    }
    return if (changed.isEmpty()) this else copy(chats = chats + changed)
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class BotProfile(
    val botId: String,
    val displayName: String,
    val avatar: String,
    val version: Long,
    val provider: String,
    val modelId: String,
    val instructions: String,
    val thinking: String,
    val avatarId: String? = null,
) {
    fun card() = BotCard(botId, displayName, avatar, version, avatarId)

    fun select(model: BotModel): BotProfile = copy(
        provider = model.provider, modelId = model.modelId,
        thinking = thinking.takeIf { it in model.thinking } ?: model.thinking.firstOrNull().orEmpty(),
    )

    fun normalized() = copy(
        displayName = displayName.trim().let { if (version == 0L && it.isEmpty()) botId else it },
        avatar = avatar.trim(),
    )

    fun validationError(models: List<BotModel>): String? {
        val value = normalized()
        return when {
            version == 0L && !newIdPattern.matches(botId) ->
                "ID 需以英文字母或数字开头，最多 64 位，可包含点、下划线和连字符。"
            displayName.any(Char::isISOControl) || !value.displayName.shortText(1..64) ->
                "显示名称需为 1 到 64 个字符，不能包含控制符。"
            avatar.any(Char::isISOControl) || !value.avatar.shortText(0..8) ->
                "头像最多 8 个字符，不能包含控制符。"
            avatarId != null && (value.avatar.isNotEmpty() || !avatarDigest.matches(avatarId)) ->
                "头像图片无效，请重新选择。"
            '\u0000' in instructions || !instructions.fits(32 * 1024) -> "系统提示词需为有效文本，最多 32 KiB。"
            models.none { it.provider == provider && it.modelId == modelId && thinking in it.thinking } ->
                "请从桌面提供的选项中选择模型和思考强度。"
            else -> null
        }
    }

    companion object {
        private val newIdPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        fun new(models: List<BotModel>): BotProfile {
            val empty = BotProfile("", "", "", 0, "", "", "", "default")
            return models.firstOrNull()?.let(empty::select) ?: empty
        }
    }
}

internal val avatarDigest = Regex("[0-9a-f]{64}")

private fun String.shortText(range: IntRange) = codePointCount(0, length) in range && fits(range.last * 4)

private fun String.fits(bytes: Int): Boolean = try {
    length <= bytes && encodeToByteArray(throwOnInvalidSequence = true).size <= bytes
} catch (_: CharacterCodingException) {
    false
}

/** Provider, model and thinking form a single choice. Never combine incompatible settings. */
internal enum class BotField(val title: String) {
    Name("显示名称"), Avatar("头像"), Model("模型与思考强度"), Instructions("系统提示词");

    fun replacing(target: BotProfile, source: BotProfile): BotProfile = when (this) {
        Name -> target.copy(displayName = source.displayName)
        Avatar -> target.copy(avatar = source.avatar, avatarId = source.avatarId)
        Model -> target.copy(provider = source.provider, modelId = source.modelId, thinking = source.thinking)
        Instructions -> target.copy(instructions = source.instructions)
    }
}

/** A stale write never resubmits automatically. The user reviews overlapping edits first. */
internal data class BotDraft(
    val base: BotProfile,
    val value: BotProfile = base,
    val conflicts: Set<BotField> = emptySet(),
) {
    fun compare(latest: BotProfile): BotDraft {
        require(base.version > 0 && latest.botId == base.botId && latest.version >= base.version)
        var merged = value.copy(version = latest.version)
        val unresolved = mutableSetOf<BotField>()
        for (field in BotField.entries) {
            val local = field.replacing(base, value)
            val remote = field.replacing(base, latest)
            if (local == base) merged = field.replacing(merged, latest)
            else if (remote != base && local != remote) unresolved += field
        }
        return BotDraft(latest, merged, unresolved)
    }

    fun choose(field: BotField, keepLocal: Boolean) = copy(
        value = if (keepLocal) value else field.replacing(value, base),
        conflicts = conflicts - field,
    )
}
