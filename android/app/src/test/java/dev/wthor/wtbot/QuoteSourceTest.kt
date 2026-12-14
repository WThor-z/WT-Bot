package dev.wthor.wtbot

import org.junit.Assert.*
import org.junit.Test

class QuoteSourceTest {
    @Test fun previousVersionKeepsUnlinkedTextWithoutGuessing() {
        val initial = SampleContent.initial().update("isle") { chat ->
            chat.copy(
                lines = chat.lines + Line(text = "追问", mine = true, quote = "旧引用"),
                draft = Draft("继续问", quote = "未发送的引用"),
            )
        }
        val previous = WorkspaceStorage.encode(initial).replace(",\"source\":null", "")
        assertFalse(previous.contains("\"source\""))
        val chat = WorkspaceStorage.decode(previous)["isle"]
        assertEquals("旧引用", chat.lines.last().quote)
        assertNull(chat.lines.last().source)
        assertEquals(initial["isle"].draft, chat.draft)
    }

    @Test fun quotedGroupReplySurvivesEditQueueResumeAndRelaunch() {
        val state = SampleContent.initial()
        val chat = state["club"]
        val line = chat.lines.last()
        val source = line.origin(chat.person)
        assertEquals("拾光", source.speaker)
        assertEquals("我", chat.lines.first().origin(chat.person).speaker)
        val draft = Draft("请解释", quote = line.text.take(7), source = source)
        val pending = state.setOffline(true, 100).update("club") { it.copy(draft = draft) }.submit("club", 101)
        val edited = WorkspaceStorage.decode(WorkspaceStorage.encode(pending)).update("club") {
            val item = it.queue.single()
            it.editQueued(item.copy(draft = item.draft.copy(text = "请仔细解释")))
        }
        val resumed = edited.setOffline(false, 110).advance(111)
        val sent = WorkspaceStorage.decode(WorkspaceStorage.encode(resumed))["club"].lines.last()
        assertEquals(draft.copy(text = "请仔细解释"), sent.asDraft())
        assertEquals(line.id, (sent.source as QuoteSource.Message).id)
    }

    @Test fun fileAndRouteUseIdentityInsteadOfTheirDisplayedNames() {
        val a = Attachment("file-a", "报告.pdf", "application/pdf", 10)
        val b = a.copy(key = "file-b")
        val draft = Draft("问题", listOf(b), "报告.pdf · 第 3 页", QuoteSource.File(b.key, 2))
        val route = Draft("比较", quote = "白色灯塔", source = QuoteSource.Route(1, 0))
        val ws = SampleContent.initial().update("isle") {
            it.copy(lines = it.lines + Line(text = "", files = listOf(a)), draft = draft, savedDrafts = listOf(route))
        }
        val chat = WorkspaceStorage.decode(WorkspaceStorage.encode(ws))["isle"]
        assertEquals(b, chat.attachment((chat.draft.source as QuoteSource.File).key))
        assertEquals(route, chat.switchDraft(0).draft)
        assertEquals(draft, chat.switchDraft(0).switchDraft(0).draft)
        assertEquals(b, ws.submit("isle", 100)["isle"].attachment(b.key))
        assertNull(ws.submit("isle", 100).clearHistory("isle")["isle"].attachment(b.key))
    }
}
