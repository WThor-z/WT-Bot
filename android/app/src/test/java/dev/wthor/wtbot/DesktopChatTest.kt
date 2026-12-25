package dev.wthor.wtbot

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DesktopChatTest {
    private val pin = "ab".repeat(32)
    private val bot = "isle"
    private val id = desktopContact(pin, bot)
    private val local: Workspace = SampleContent.initial(1_790_000_000_000)
    private val initial: Workspace = local.withDesktopBots(pin, listOf(bot))
    private val blank: Conversation = initial[id]

    @Test fun malformedWorkPausesSyncWithoutTreatingCancellationAsAProtocolError() {
        val wrong = Json.encodeToString(work(1)).replace("done", "unknown")
        for (payload in listOf("{}", wrong)) {
            val error = assertThrows(RemoteError::class.java) {
                remoteData { Json.decodeFromString<DesktopWork>(payload) }
            }
            assertEquals("invalid_response", error.code)
        }
        val cancel = java.util.concurrent.CancellationException()
        assertSame(cancel, assertThrows(cancel.javaClass) { remoteData { throw cancel } })
    }

    @Test fun receiptKeepsBothRowsInPlaceAndSeparatesDevices() {
        val sending = blank.copy(queue = listOf(Pending(Draft("hello")))).freezeDesktop("phone")
        val desk = checkNotNull(sending.desktop)
        val outgoing = checkNotNull(desk.outgoing)
        val keys = desk.messageKeys()
        val ack = sending.mergeDesktop(work(1, "queued", text = "hello", request = outgoing.requestId))
        val other = ack.mergeDesktop(work(2, "queued", text = "hello", request = outgoing.requestId, device = "second"))
        val stable = other.desktop!!.messageKeys()
        assertEquals(keys[outgoing.lineId], stable["w1/user"])
        assertEquals(keys["${outgoing.lineId}/reply"], stable["w1/reply"])
        assertEquals(4, stable.values.toSet().size)
        assertNull(other.desktop.outgoing)
    }

    @Test fun conflictingTextNeverSharesALazyListKeyWithThePendingMessage() {
        val pending = blank.copy(queue = listOf(Pending(Draft("unconfirmed")))).freezeDesktop("phone")
        val out = checkNotNull(pending.desktop?.outgoing)
        val conflict = pending.mergeDesktop(work(1, text = "other", request = out.requestId))
        assertEquals(out, conflict.desktop!!.outgoing)
        val keys = conflict.desktop.messageKeys()
        val rows = listOf(out.lineId, "${out.lineId}/reply", "w1/user", "w1/reply")
        assertEquals(4, rows.map { keys[it] ?: it }.distinct().size)
        val reading = pending.copy(anchor = Anchor("${out.lineId}/reply", 6))
        val confirmed = reading.mergeDesktop(work(1, text = out.text, request = out.requestId))
        assertEquals(Anchor("w1/reply", 6), confirmed.anchor)
    }

    private fun restart(chat: Conversation): Conversation {
        val state = initial.update(id) { chat }.copy(active = id)
        return WorkspaceStorage.decode(WorkspaceStorage.encode(state))[id]
    }

    private fun work(
        position: Long, state: String = "done", revision: Long = position,
        text: String = "问题$position", request: String = "r$position", device: String = "phone",
    ) = DesktopWork(
        workId = "w$position", position = position, revision = revision, state = state,
        deviceId = device, requestId = request, input = DesktopBody(text), receivedAtMs = position * 100,
        finishedAtMs = if (state in listOf("done", "stopped", "failed")) position * 100 + 50 else null,
        reply = if (state == "done") DesktopBody("回复$position") else null, botId = bot,
    )

    @Test fun backgroundOnlyTracksMatchingDesktopAndUnfinishedWork() {
        val phone = RemoteDevice("host", 443, pin, "phone", "test")
        val active = initial.update(id) { it.mergeDesktop(work(1, "admitted")) }
        assertEquals(setOf(id), initial.syncContacts(phone, id, true))
        assertTrue(initial.syncContacts(phone, "club", true).isEmpty())
        assertTrue(active.syncContacts(phone, "club", false).isEmpty())
        assertEquals(setOf(id), active.syncContacts(phone, "club", true))
        assertTrue(active.syncContacts(phone.copy(pin = "cd".repeat(32)), id, true).isEmpty())
        val done = active.update(id) { it.mergeDesktop(work(1, "done", 2)) }
        assertTrue(done.syncContacts(phone, "isle", true).isEmpty())
        val queued = done.update(id) { it.copy(draft = Draft("排队")) }.submit(id, 2)
        val held = queued.update(id) { it.editQueued(it.queue.first().copy(held = true)) }
        assertTrue(held.syncContacts(phone, "club", true).isEmpty())
        assertEquals(setOf(id), queued.syncContacts(phone, "club", true))
        val frozen = queued.update(id) { it.freezeDesktop("other") }
        assertTrue(frozen.syncContacts(phone, "club", true).isEmpty())
    }

    @Test fun foregroundAndServiceShareFourSlotsAndKeepTheCurrentBot() {
        val phone = RemoteDevice("host", 443, pin, "phone", "test")
        val bots = List(8) { "bot-$it" }
        var state = initial.withDesktopBots(pin, bots)
        for (name in bots) {
            val contact = desktopContact(pin, name)
            state = state.update(contact) { it.copy(draft = Draft("排队")) }.submit(contact, 2)
        }
        val wanted = state.syncContacts(phone, id, true)
        assertEquals(4, wanted.size)
        assertEquals(id, wanted.first())
    }

    @Test fun stablePrivateContactsCannotReplaceLocalPeopleOrChangeHost() {
        val other = "cd".repeat(32)
        val state = initial.withDesktopBots(other, listOf(bot, bot)).withDesktopBots(pin, listOf(bot))
        assertEquals(contacts.size + 2, state.chats.size)
        assertEquals("desktop:$pin:isle", id)
        assertEquals(bot, state[id].person.name)
        assertFalse(state[id].person.group)
        assertNotEquals(state[id].contact, state[desktopContact(other, bot)].contact)
        for (localId in contacts.keys) assertEquals(local[localId], state[localId])
        assertEquals(local.active, state.active)
        assertEquals(state, WorkspaceStorage.decode(WorkspaceStorage.encode(state)))
        assertThrows(IllegalArgumentException::class.java) { initial.withDesktopBots("not-a-pin", listOf(bot)) }
        assertThrows(IllegalArgumentException::class.java) { initial.copy(chats = initial.chats - "club") }
        assertThrows(IllegalArgumentException::class.java) { initial.update(id) { it.copy(desktop = null) } }
        assertThrows(IllegalArgumentException::class.java) {
            initial.update(id) { it.copy(desktop = DesktopChat(other, bot)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            initial.update(id) { it.copy(playing = Playback(Line(text = "示例"), 1)) }
        }
    }

    @Test fun editingAndOfflineAdvanceNeverStartSamplePlaybackOrReplaceTheDraft() {
        val text = "  原文保留 🌊\n"
        val queued = initial.update(id) { it.copy(draft = Draft(text)) }.submit(id, 1)
            .update(id) { it.copy(draft = Draft("追问")) }.submit(id, 2)
            .update(id) { it.copy(draft = Draft("还没写完"), anchor = Anchor("w1/user", 9)) }
            .setOffline(true, 2).advance(50).setOffline(false, 50).advance(80)
        val chat = queued[id]
        val item = chat.queue.first()
        assertEquals(2, chat.queue.size)
        assertNull(chat.playing)
        assertTrue(chat.lines.isEmpty())
        assertEquals(chat, chat.startNext(99))
        val held = restart(chat.editQueued(item.copy(held = true)))
        assertEquals(held, held.freezeDesktop("phone"))
        val frozen = restart(chat.freezeDesktop("phone"))
        val outgoing = Outgoing(item.id, text, "phone")
        assertEquals(outgoing, frozen.desktop!!.outgoingFor("phone"))
        assertEquals(frozen, frozen.freezeDesktop("phone"))
        assertEquals(frozen, frozen.editQueued(item.copy(draft = Draft("迟到的编辑"))))
        assertEquals("追问", frozen.queue.single().draft.text)
        val accepted = work(1, "admitted", 3, text, item.id)
        val waiting = restart(frozen.mergeDesktop(accepted))
        assertNull(waiting.desktop!!.outgoing)
        assertEquals(accepted, waiting.desktop.active)
        assertEquals(waiting, waiting.freezeDesktop("phone"))
        val done = waiting.mergeDesktop(work(1, "done", 4, text, item.id)).freezeDesktop("phone")
        assertEquals("追问", done.desktop!!.outgoing?.text)
        assertTrue(done.queue.isEmpty())
        assertEquals(chat.draft, done.draft)
        assertEquals(chat.anchor, done.anchor)
        assertEquals(done, restart(done))
    }

    @Test fun newDeviceCannotReplayOrImplicitlyDiscardAnOldRequest() {
        val localRequest = Pending(Draft("旧的输入"), "pending")
        val frozen = blank.copy(queue = listOf(localRequest, Pending(Draft("下一条")))).freezeDesktop("old")
        val restored = restart(frozen)
        assertNull(restored.desktop!!.outgoingFor("new"))
        assertEquals(restored, restored.freezeDesktop("new"))
        assertEquals(restored, restored.forgetDesktopOutgoing("pending", "new"))
        assertEquals(restored, restored.forgetDesktopOutgoing("other", "old"))
        val ignored = restored.mergeDesktop(work(1, text = "旧的输入", request = "pending", device = "new"))
        assertEquals(restored.desktop.outgoing, ignored.desktop!!.outgoing)
        val recognized = ignored.mergeDesktopHistory(listOf(work(2, text = "旧的输入", request = "pending", device = "old")))
        assertNull(recognized.desktop!!.outgoing)
        assertEquals("下一条", recognized.freezeDesktop("new").desktop!!.outgoingFor("new")?.text)
        val abandoned = restored.forgetDesktopOutgoing("pending", "old")
        assertNull(abandoned.desktop!!.outgoing)
        assertEquals(restored.queue, abandoned.queue)
        assertEquals(restored, initial.update(id) { restored }.clearHistory(id)[id])
    }

    @Test fun staleStopFollowsOnlyTheMatchingRequestAcrossReceipt() {
        val shown = blank.copy(queue = listOf(Pending(Draft("问题1"), "r1"))).freezeDesktop("phone")
        val current = shown.mergeDesktop(work(1, "admitted"))
        assertEquals("w1", restart(current.stopFrom(shown)).desktop!!.stopWorkId)
        val next = current.mergeDesktop(work(1, "done", 2)).mergeDesktop(work(2, "queued", 3))
        assertEquals(next, next.stopFrom(shown))
        assertEquals(next, next.stopFrom(current))
        for (other in listOf(work(1, "queued", device = "other"), work(1, "queued", text = "不同"))) {
            val foreign = blank.mergeDesktop(other)
            assertEquals(foreign, foreign.stopFrom(shown))
        }
    }

    @Test fun stopIntentSurvivesBeforeAndAfterReceiptButCannotOverrideAnActualAnswer() {
        val chat = blank.copy(queue = listOf(Pending(Draft("问题1"), "r1"))).freezeDesktop("phone")
        val stopped = restart(chat.stopDesktop())
        assertTrue(stopped.desktop!!.outgoing!!.stopRequested)
        val accepted = work(1, "dispatching", 2)
        val active = restart(stopped.mergeDesktopChanges(listOf(accepted)))
        assertNull(active.desktop!!.outgoing)
        assertEquals("w1", active.desktop.stopWorkId)
        assertEquals(active, active.mergeDesktop(work(1, "queued")))
        val acknowledged = active.mergeDesktop(accepted.copy(revision = 3, stopRequested = true))
        assertNull(acknowledged.desktop!!.stopWorkId)
        assertEquals(acknowledged, acknowledged.stopDesktop())
        val done = restart(acknowledged.mergeDesktop(work(1, "done", 4).copy(stopRequested = true)))
        assertEquals("回复1", done.lines.last().text)
        assertFalse(done.lines.last().stopped)
        assertEquals(done, done.mergeDesktop(accepted))
        assertEquals(done, done.stopDesktop())
        val normalStop = chat.mergeDesktop(accepted).stopDesktop()
        assertEquals("w1", normalStop.desktop!!.stopWorkId)
        val partial = normalStop.mergeDesktop(work(1, "stopped", 4).copy(reply = DesktopBody("部分")))
        assertTrue(partial.lines.last().stopped)
        assertEquals("部分", partial.lines.last().text)
        assertNull(partial.desktop!!.stopWorkId)
    }

    @Test fun singleReceiptsCannotSkipIncrementalChangesAndOrderUsesPositions() {
        val late = work(5, "done", 12)
        val previous = work(2, "admitted", 4)
        val early = blank.mergeDesktop(late)
        assertFalse(early.desktop!!.initialized)
        assertEquals(0L, early.desktop.cursor)
        val history = early.mergeDesktopHistory(listOf(work(5, "queued"), previous, work(1)))
        assertEquals(5L, history.desktop!!.cursor)
        assertTrue(history.desktop.initialized)
        assertEquals(listOf("w1/user", "w1/reply", "w2/user", "w5/user", "w5/reply"), history.lines.map { it.id })
        val settled = history.mergeDesktop(work(2, "done", 9))
        assertEquals(5L, settled.desktop!!.cursor)
        val synced = restart(settled.mergeDesktopChanges(listOf(work(6), previous.copy(revision = 8), late)))
        assertEquals(12L, synced.desktop!!.cursor)
        assertEquals(listOf(1L, 2L, 5L, 6L), synced.desktop.works.map { it.position })
        assertEquals(synced, synced.mergeDesktopChanges(listOf(previous, late)))
        assertEquals(8, synced.lines.map { it.id }.toSet().size)
        assertTrue(blank.mergeDesktopHistory(emptyList()).desktop!!.initialized)
        assertEquals(12L, synced.mergeDesktopHistory(listOf(work(7, "done", 17))).desktop!!.cursor)
    }

    @Test fun unsupportedContentRemainsEditableAndNeverLeaksIntoATextRequest() {
        val file = Attachment("private", "私密.txt", "text/plain", 2)
        for (draft in listOf(
            Draft("带附件", files = listOf(file)), Draft("带引用", quote = "摘录"),
            Draft("来源", source = QuoteSource.Message("id")), Draft("\u0000"),
            Draft("海".repeat(90_000)), Draft(" ".repeat(40)), Draft("\uD83C"),
        )) {
            assertFalse(draft.desktopReady)
            val state = initial.update(id) { it.copy(draft = draft) }.copy(shareTarget = id, shared = draft)
            assertEquals(state, state.submit(id, 3))
            assertEquals(state, state.submit(id, 3, fromShare = true))
            val queue = blank.copy(queue = listOf(Pending(draft)))
            assertEquals(queue, queue.freezeDesktop("phone"))
        }
        assertTrue(Draft("你好 🌊").desktopReady)
        val full = initial.update(id) { chat -> chat.copy(
            queue = List(DESKTOP_QUEUE_LIMIT) { Pending(Draft("排队")) },
            draft = Draft("暂不加入"),
        ) }
        assertEquals(full, full.submit(id, 2))
    }

    @Test fun onePersistedCopyOfEachTextAndNoUnconfirmedStreamPrefix() {
        val snapshot = Json.decodeFromString<DesktopWork>("""
            {"workId":"w7","botId":"isle","position":7,"revision":11,"state":"done",
             "deviceId":"phone","requestId":"r7","input":{"text":"onlyInput","files":[]},
             "reply":{"kind":"inline","text":"onlyOutput"},"extraField":true,
             "receivedAtMs":500,"finishedAtMs":550,"submissionId":2}
        """.trimIndent())
        val chat = blank.mergeDesktop(snapshot)
        val state = initial.update(id) { chat.copy(lines = chat.lines + Line(text = "transientPrefix")) }
        val encoded = WorkspaceStorage.encode(state)
        assertEquals(1, Regex("onlyInput").findAll(encoded).count())
        assertEquals(1, Regex("onlyOutput").findAll(encoded).count())
        assertFalse(encoded.contains("transientPrefix"))
        assertEquals(chat, WorkspaceStorage.decode(encoded)[id])
        assertThrows(IllegalArgumentException::class.java) { chat.mergeDesktop(snapshot.copy(botId = "other")) }
    }

    @Test fun windowKeepsOlderActiveWorkAndTheReadingAnchorWithoutResurrectingOldReceipts() {
        val active = work(1, "admitted", 2)
        val anchor = Anchor("w3/reply", 35)
        val state = blank.copy(anchor = anchor, draft = Draft("继续"))
            .mergeDesktopHistory((4L..120L).map { work(it) }.reversed() + work(3) + active)
        assertEquals(64, state.desktop!!.works.size)
        assertEquals(active, state.desktop.active)
        assertEquals(anchor, state.anchor)
        assertTrue(state.lines.any { it.id == anchor.message })
        assertEquals(state, state.mergeDesktop(work(4, "queued")))
        val update = restart(state.mergeDesktopChanges(listOf(work(1, "done", 124))))
        assertNull(update.desktop!!.active)
        assertEquals("继续", update.draft.text)
        assertEquals(124L, update.desktop.cursor)
        val large = (1L..5L).map { work(it).copy(reply = DesktopBody("海".repeat(220_000))) }
        val trimmed = blank.mergeDesktopHistory(large)
        assertEquals(listOf(3L, 4L, 5L), trimmed.desktop!!.works.map { it.position })
        assertEquals(trimmed, restart(trimmed))
    }

    @Test fun delayedAckOutsideTheHistoryWindowStillReconcilesTheFrozenRequest() {
        val chat = blank.copy(queue = listOf(Pending(Draft("问题1"), "r1"))).freezeDesktop("phone")
        val page = (2L..90L).map { work(it) }.reversed()
        val frozen = restart(chat.mergeDesktopHistory(page))
        assertNotNull(frozen.desktop!!.outgoing)
        val pending = frozen.stopDesktop().mergeDesktop(work(1, "queued"))
        assertEquals("w1", pending.desktop!!.stopWorkId)
        assertNull(pending.desktop.outgoing)
        assertEquals(1L, pending.desktop.active?.position)
        val settled = pending.mergeDesktop(work(1, "stopped", 100))
        assertNull(settled.desktop!!.active)
        assertNull(settled.desktop.stopWorkId)
        assertEquals(90L, settled.desktop.cursor)
        assertEquals(settled, settled.mergeDesktop(work(1, "queued")))
        val acknowledged = frozen.mergeDesktopChanges(listOf(work(1, "done", 105)))
        assertNull(acknowledged.desktop!!.outgoing)
        assertEquals(105L, acknowledged.desktop.cursor)
        assertEquals(64, acknowledged.desktop.works.size)
        val reading = frozen.copy(anchor = Anchor("pending/r1", 36)).mergeDesktop(work(1, "done", 105))
        assertEquals(Anchor("w1/user", 36), reading.anchor)
        assertTrue(restart(reading).lines.any { it.id == reading.anchor.message })
        val earlier = blank.mergeDesktopHistory(page).mergeDesktopChanges(listOf(work(1, "admitted", 105)))
        assertEquals("w1", earlier.desktop!!.active?.workId)
    }
}
