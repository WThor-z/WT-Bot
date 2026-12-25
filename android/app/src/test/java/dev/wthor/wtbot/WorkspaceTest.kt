package dev.wthor.wtbot

import org.junit.Assert.*
import org.junit.Test

class WorkspaceTest {
    private val clock = 1_790_000_000_000L
    private val initial = SampleContent.initial(clock)
    private fun restart(state: Workspace) = WorkspaceStorage.decode(WorkspaceStorage.encode(state))
    private fun Workspace.post(text: String, at: Long = clock, id: String = "isle") =
        update(id) { it.copy(draft = Draft(text)) }.submit(id, at).advance(at)

    @Test fun shareCannotReplaceADraftOrSendOnLaunch() {
        val local = initial.update("isle") { it.copy(draft = Draft("开个头", quote = "旧版")) }
        val draft = Draft("分享的材料")
        val staged = restart(local.copy(shared = draft))
        assertNull(staged.shareTarget)
        assertEquals(local.chats, staged.chats)
        assertEquals(staged, staged.submit("isle", clock, fromShare = true))
        val chosen = staged.copy(shareTarget = "isle")
        assertEquals(chosen, chosen.submit("club", clock, fromShare = true))
        val sent = chosen.submit("isle", clock, fromShare = true).advance(clock)
        assertNull(sent.shared)
        assertEquals(local.get("isle").draft, sent.get("isle").draft)
        assertEquals(draft, sent.get("isle").lines.last().asDraft())
        assertEquals(sent, sent.submit("isle", clock, fromShare = true))
    }

    @Test fun conversationsKeepSeparateLocationsAndDrafts() {
        val anchored = initial.update("leaf") {
            it.copy(draft = Draft("在这里继续"), anchor = Anchor(it.lines[2].id, 55))
        }
        val restored = restart(anchored.post("封面", id = "club"))
        assertEquals("club", restored.active)
        assertEquals(anchored.get("leaf"), restored.get("leaf"))
        assertEquals(contacts.keys, restored.chats.keys)
        assertEquals("club", restored.ordered.first().contact)
        assertEquals("leaf", restored.update("leaf") { it.copy(pinned = true) }.ordered.first().contact)
    }

    @Test fun offlineQueueAndDraftResumeExactlyOnceInOrder() {
        val offline = initial.setOffline(true, clock).post("第一条").post("第二条")
            .update("isle") { it.copy(draft = Draft("未发送")) }
        val restored = restart(offline).advance(clock + 60_000)
        assertEquals(2, restored.get("isle").queue.size)
        val first = restored.setOffline(false, clock + 60_000).advance(clock + 60_000)
        assertEquals("第一条", first.get("isle").lines.last().text)
        val next = restart(first).advance(clock + 120_000)
        assertEquals("第二条", next.get("isle").lines.last().text)
        val done = restart(next).advance(clock + 180_000)
        assertEquals(done, done.advance(clock + 240_000))
        val chat = done.get("isle")
        assertEquals(listOf("第一条","第二条"), chat.lines.drop(initial["isle"].lines.size).filter { it.mine }.map { it.text })
        assertEquals("未发送", chat.draft.text)
        assertEquals(initial["isle"].lines.size + 4, chat.lines.map { it.id }.toSet().size)
        assertNull(chat.playing)
        assertTrue(chat.queue.isEmpty())
    }

    @Test fun editingCanCrossTheEndOfAStreamWithoutSendingTheOldVersion() {
        val busy = initial.post("展开").post("这一条要改").post("撤回我")
        val original = busy.get("isle").queue.first()
        val held = busy.update("isle") { it.editQueued(original.copy(held = true)) }
        val editing = restart(held).advance(clock + 200_000)
        assertNull(editing.get("isle").playing)
        val edited = editing.update("isle") {
            it.copy(queue = it.queue.dropLast(1)).editQueued(original.copy(draft = Draft("只讲第一段")))
        }
        val delivered = edited.advance(clock + 200_000).get("isle")
        assertTrue(delivered.queue.isEmpty())
        assertEquals("只讲第一段", delivered.lines.last().text)
        assertEquals(original.id, delivered.lines.last().id)
        assertTrue(delivered.lines.none { it.text == "这一条要改" || it.text == "撤回我" })
    }

    @Test fun playbackAnchorAndQueueOrderSurviveCompletion() {
        val busy = initial.post("开始").post("排队").post("中间发言", clock + 1, "leaf")
        val chat = busy["isle"]
        val id = chat.playing!!.line.id
        val index = chat.visibleIndex(id)
        assertEquals(id, chat.visibleLine(index)?.id)
        val next = restart(busy).advance(clock + 200_000)
        assertEquals(index, next["isle"].visibleIndex(id))
        assertEquals(id, next["isle"].visibleLine(index)?.id)
        assertEquals("isle", next.ordered.first().contact)
    }

    @Test fun interruptedStreamKeepsItsPrefixAndNeverRestartsWhenStopped() {
        val paused = initial.post("展开").setOffline(true, clock + 1900)
        val play = paused.get("isle").playing!!
        val prefix = play.visible(clock + 1900)
        assertTrue(prefix.isNotBlank())
        val restored = restart(paused).advance(clock + 100_000)
        assertEquals(prefix, restored.get("isle").playing!!.visible(clock + 100_000))
        val stopped = restored.setOffline(false, clock + 100_000).update("isle") { it.finish(clock + 100_000, true) }
        val last = restart(stopped).advance(clock + 999_000).get("isle").lines.last()
        assertTrue(last.stopped)
        assertEquals(prefix, last.text)
        assertEquals(play.line.id, last.id)
    }

    @Test fun approvalIsSingleUseAndRevisionInvalidatesPreviousButtons() {
        val revision = initial.decide("cover", Verdict.Revised, clock, "改发第二版")
        val next = revision.approvals.last()
        assertEquals(Verdict.Revised, revision.approvals.first().result)
        assertEquals(Verdict.Pending, next.status(clock))
        assertEquals(next.id, revision.get("club").lines.last().approval)
        assertEquals(revision, revision.decide("cover", Verdict.Agreed, clock))
        val agreed = revision.decide(next.id, Verdict.Agreed, clock)
        assertEquals(agreed, agreed.decide(next.id, Verdict.Denied, clock))
        assertEquals(agreed, agreed.decide(next.id, Verdict.Revised, clock, "第三版"))
    }

    @Test fun offlineAndExpiredDecisionsCannotBeAccepted() {
        val off = initial.setOffline(true, clock)
        assertEquals(off, off.decide("cover", Verdict.Agreed, clock))
        val expiry = initial.approvals.first().expires
        assertEquals(Verdict.Expired, initial.approvals.first().status(expiry))
        assertEquals(initial, initial.decide("cover", Verdict.Agreed, expiry))
    }

    @Test fun clearingHistoryNeverDetachesTheContactOrLosesItsDraft() {
        val old = initial.post("上一条").post("下一条")
            .update("isle") { it.copy(draft = Draft("草稿"), pinned = true) }
        val empty = restart(old.chats.keys.fold(old) { state, contact -> state.clearHistory(contact) })
        assertEquals(contacts.keys, empty.chats.keys)
        assertEquals("isle", empty.active)
        assertEquals("草稿", empty["isle"].draft.text)
        assertTrue(empty["isle"].pinned)
        assertTrue(empty.chats.values.all { it.lines.isEmpty() && it.queue.isEmpty() && it.playing == null })
        assertTrue(empty.approvals.isEmpty())
        assertEquals(old.memories, empty.memories)
        assertEquals("继续", empty.post("继续")["isle"].lines.single().text)
    }

    @Test fun aSecondConversationOrRedirectedKeyIsInvalid() {
        assertThrows(IllegalArgumentException::class.java) { initial.copy(chats = initial.chats + ("copy" to initial["isle"])) }
        assertThrows(IllegalArgumentException::class.java) { initial.update("leaf") { it.copy(contact = "isle") } }
        assertThrows(IllegalArgumentException::class.java) { initial.copy(chats = initial.chats - "isle") }
        assertThrows(IllegalArgumentException::class.java) { initial.copy(active = "legacy-id") }
    }

    @Test fun groupMentionsAndSharesNeverTouchAPrivateConversation() {
        val home = initial.post("在吗").update("isle") { it.copy(draft = Draft("以后再发")) }
        val group = home.post("@小屿 @拾光 分别说说封面", id = "club")
            .copy(shared = Draft("群附件"), shareTarget = "club").submit("club", clock, true)
        val restored = restart(group)
        assertEquals(home["isle"], restored["isle"])
        assertEquals(home["lens"], restored["lens"])
        assertEquals("群附件", restored["club"].queue.single().draft.text)
        assertEquals("club", restored.active)
        assertEquals(contacts.size, restored.chats.size)
    }

    @Test fun streamingAndRestartKeepEmojiIntact() {
        val line = Line(text = "继续🌊走")
        val playback = Playback(line, clock)
        for (delta in 0L..playback.duration) {
            assertNotEquals(true, playback.visible(clock + delta).lastOrNull()?.isHighSurrogate())
        }
        assertEquals(line.text, playback.visible(clock + playback.duration))
    }

    @Test fun explicitlyNamedGroupMembersHaveSeparateRepliesBeforeTheNextQuestion() {
        val asking = initial.post("@小屿 @拾光 分别说说封面", id = "club").post("下一句", id = "club")
        val first = asking.get("club").playing!!
        val second = restart(asking).advance(clock + first.duration).get("club")
        assertEquals("isle", second.lines.last().author)
        assertEquals("lens", second.playing!!.line.author)
        assertEquals("下一句", second.queue.single().draft.text)
        val finished = restart(asking).advance(clock + first.duration).advance(clock + 50_000).get("club")
        assertEquals("lens", finished.lines[finished.lines.lastIndex - 1].author)
        assertEquals("下一句", finished.lines.last().text)
    }

    @Test fun privateCopiesAreRetainedUntilNoDraftQueueShareOrMessageRefersToThem() {
        val draft = Draft(files = listOf(Attachment("copy", "附件.pdf", "application/pdf", 10)))
        val group = initial.copy(shared = draft).update("club") { it.copy(draft = draft) }
        val queued = group.submit("club", clock)
        val sent = queued.advance(clock)
        for (state in listOf(group, queued, sent, sent.clearHistory("club"), sent.copy(shared = null))) {
            assertEquals(setOf("copy"), state.attachmentKeys())
        }
        assertTrue(sent.copy(shared = null).clearHistory("club").attachmentKeys().isEmpty())
    }

    @Test fun suggestedQuestionsLeadToTheirMatchingExample() {
        val response = initial.post("沿途哪里适合拍照？").get("isle").playing!!.line
        assertTrue(response.text.contains("白沙湾"))
        assertTrue(response.text.contains("松林"))
        for ((id, person) in contacts) {
            for (starter in person.starters) {
                val lines = SampleContent.replies(Conversation(id), Line(text = starter), clock)
                assertFalse(lines.any { it.text.contains("当前是本地演示") })
            }
        }
    }
}
