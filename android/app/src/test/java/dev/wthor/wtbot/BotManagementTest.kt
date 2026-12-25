package dev.wthor.wtbot

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class BotManagementTest {
    private val models = listOf(
        BotModel("faux", "faux-1", listOf("default", "off", "low", "high")),
        BotModel("faux", "faux-2", listOf("default")),
        BotModel("another", "local", listOf("default", "high")),
    )
    private val first = BotProfile(
        "reader", "阅读助手", "📚", 1, "faux", "faux-1", "  换行\n  缩进\n", "high",
    )
    private val pin = "ac".repeat(32)

    @Test fun directoryUsesLastIdAsCursorAndCapsDiscovery() = runBlocking {
        var calls = 0
        val result = readBotCatalog { request ->
            assertEquals("botCatalog", request["command"]!!.jsonPrimitive.content)
            if (calls == 0) assertFalse(request.containsKey("after"))
            else assertEquals("id-${calls * 128}", request["after"]!!.jsonPrimitive.content)
            val cards = List(128) { index ->
                val name = "id-${calls * 128 + index + 1}"
                BotCard(name, name, "", 1)
            }
            calls++
            Json.encodeToJsonElement(BotCatalog(true, cards, models))
        }
        assertEquals(4, calls)
        assertEquals(512, result.bots.size)
        assertEquals(models, result.models)
        assertTrue(result.canManage)
    }

    @Test fun oldHostFallsBackToListAndNeverGrantsManagement() = runBlocking {
        val requests = mutableListOf<String>()
        val result = readBotCatalog { request ->
            requests += request["command"]!!.jsonPrimitive.content
            if (requests.size == 1) throw RemoteError("invalid_request")
            Json.encodeToJsonElement(listOf("reader"))
        }
        assertEquals(listOf("botCatalog", "list"), requests)
        assertFalse(result.canManage)
        assertTrue(result.models.isEmpty())
        assertEquals(BotCard("reader", "reader", "", 0), result.bots.single())
        val readOnly = readBotCatalog { Json.encodeToJsonElement(BotCatalog(false, listOf(first.card()), models)) }
        assertFalse(readOnly.canManage)
        assertTrue(readOnly.models.isEmpty())
    }

    @Test fun duplicateCatalogIdsAreProtocolErrors() {
        val page = BotCatalog(true, listOf(first.card(), first.card()), models)
        val error = assertThrows(RemoteError::class.java) {
            runBlocking { readBotCatalog { Json.encodeToJsonElement(page) } }
        }
        assertEquals("invalid_response", error.code)
    }

    @Test fun anAuthorizationFailureCannotBecomeAnOldHost() {
        for (reason in listOf("forbidden", "unauthorized", "timeout")) {
            var count = 0
            val error = assertThrows(RemoteError::class.java) {
                runBlocking {
                    readBotCatalog {
                        count++
                        throw RemoteError(reason)
                    }
                }
            }
            assertEquals(reason, error.code)
            assertEquals(1, count)
        }
    }

    @Test fun publicChangesRetainContactIdentityAndAllLocalChatState() {
        val local = SampleContent.initial(100)
        val key = desktopContact(pin, first.botId)
        val ws = local.withDesktopBots(pin, listOf(first.botId)).update(key) {
            it.copy(
                draft = Draft("聊天草稿"), pinned = true, queue = listOf(Pending(Draft("准备发出")), Pending(Draft("还要编辑"))),
                lines = emptyList(), anchor = Anchor("message", 27),
            ).freezeDesktop("phone")
        }.copy(active = key)
        val edited = first.copy(displayName = "资料助手", avatar = "🌱", version = 2, instructions = "管理私密内容")
        val changed = ws.withBotCards(pin, listOf(edited.card()))
        assertEquals(ws.chats.keys, changed.chats.keys)
        assertEquals(ws.active, changed.active)
        assertEquals(ws[key].copy(desktop = changed[key].desktop), changed[key])
        assertEquals("资料助手", changed[key].person.name)
        assertEquals("🌱", changed[key].desktop!!.avatar)
        assertEquals(ws["club"], changed["club"])
        assertSame(changed, changed.withBotCards(pin, listOf(first.card())))
        assertSame(changed, changed.withDesktopBots(pin, listOf(first.botId)))
        val serialized = WorkspaceStorage.encode(changed)
        assertFalse(serialized.contains("管理私密内容"))
        assertFalse(serialized.contains("faux-1"))
        assertFalse(serialized.contains("instructions"))
        assertEquals(changed, WorkspaceStorage.decode(serialized))
    }

    @Test fun requiredFieldsAndUnicodeLimitsFollowTheHost() {
        val new = BotProfile.new(models).copy(botId = "b-2.5_test")
        assertNull(new.validationError(models))
        assertEquals(new.botId, new.normalized().displayName)
        val fields = Json.encodeToJsonElement(new.normalized()).jsonObject
        assertEquals(setOf("botId", "version", "displayName", "avatar", "provider", "modelId", "thinking", "instructions"), fields.keys)
        assertEquals(0L, fields["version"]!!.jsonPrimitive.long)
        assertEquals("default", fields["thinking"]!!.jsonPrimitive.content)
        for (bad in listOf("", "_a", "a b", "助手", "a".repeat(65))) {
            assertNotNull(new.copy(botId = bad).validationError(models))
        }
        assertNull(first.copy(botId = "旧 ID").validationError(models))
        assertNotNull(first.copy(displayName = "   ").validationError(models))
        assertNull(first.copy(displayName = "🌊".repeat(64), avatar = "🍃".repeat(8)).validationError(models))
        assertNotNull(first.copy(avatar = "🍃".repeat(9)).validationError(models))
        assertNotNull(first.copy(displayName = "甲\n乙").validationError(models))
        assertNotNull(first.copy(instructions = "\u0000").validationError(models))
        assertNotNull(first.copy(instructions = "海".repeat(11_000)).validationError(models))
        assertNull(first.copy(instructions = "a".repeat(32 * 1024)).validationError(models))
        assertEquals(first, first.copy(displayName = "  阅读助手 ", avatar = "  📚 ").normalized())
        assertEquals(first.instructions, first.normalized().instructions)
    }

    @Test fun changingModelsRetainsOnlySupportedThinkingLevels() {
        assertEquals("high", first.select(models[2]).thinking)
        assertEquals("default", first.select(models[1]).thinking)
        assertNotNull(first.copy(thinking = "medium").validationError(models))
        assertNotNull(first.copy(provider = "missing").validationError(models))
        assertNotNull(first.copy(modelId = "missing").validationError(models))
    }

    @Test fun staleDraftKeepsBothSidesAndRequiresAnExplicitChoiceForOverlappingChanges() {
        val mine = first.copy(displayName = "我的显示名", instructions = "我的编辑稿").select(models[1])
        val other = first.copy(avatar = "新", instructions = "另一个设备写的", version = 2).select(models[2])
        val next = BotDraft(first, mine).compare(other)
        assertEquals(other, next.base)
        assertEquals(other.version, next.value.version)
        assertEquals("我的显示名", next.value.displayName)
        assertEquals("新", next.value.avatar)
        assertEquals("我的编辑稿", next.value.instructions)
        assertEquals(setOf(BotField.Model, BotField.Instructions), next.conflicts)
        val decided = next.choose(BotField.Model, keepLocal = false).choose(BotField.Instructions, keepLocal = true)
        assertTrue(decided.conflicts.isEmpty())
        assertEquals(other.copy(displayName = "我的显示名", instructions = "我的编辑稿"), decided.value)
        assertThrows(IllegalArgumentException::class.java) { next.compare(other.copy(botId = "someone-else")) }
    }
}
