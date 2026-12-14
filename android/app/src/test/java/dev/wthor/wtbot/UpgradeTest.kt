package dev.wthor.wtbot

import org.junit.Assert.*
import org.junit.Test

class UpgradeTest {
    // Serialized in the 0.1 shape. Order in the drawer need not match the time of the messages.
    private val data = """
        {
          "active":"coast", "offline":true, "font":19, "appearance":"Night",
          "shared":{"text":"未发送的分享"}, "shareTarget":"packing",
          "memories":[{"contact":"isle","text":"慢慢走","from":"路线","id":"memory"}],
          "approvals":[{"id":"approval","discussion":"album","action":"选图","scope":"封面","expires":90000}],
          "discussions":[
            {
              "id":"coast","contact":"isle","title":"路线","changed":800,
              "lines":[{"id":"a","time":100,"text":"白沙湾"},{"id":"c","time":680,"text":"终点"}],
              "draft":{"text":"未写完","quote":"第一处","files":[{"key":"f","name":"f.txt","mime":"text/plain","size":2}]},
              "anchor":{"message":"c","offset":41},
              "queue":[{"id":"q2","draft":{"text":"排队二"}}],
              "playing":{"line":{"id":"in-flight","time":800,"text":"还在生成"},"started":800,"frozenAt":840}
            },
            {
              "id":"packing","contact":"isle","title":"行李","pinned":true,"changed":500,
              "lines":[{"id":"b","time":200,"text":"带什么","files":[{"key":"pic","name":"相片","mime":"image/jpeg","size":24}]}],
              "draft":{"text":"另一份","quote":"引用二","files":[{"key":"audio","name":"语音","mime":"audio/mp4","size":33}]},
              "queue":[{"id":"q1","draft":{"text":"排队一"}}],
              "playing":{"line":{"id":"past","time":500,"text":"带水"},"started":500,"frozenAt":520}
            },
            {
              "id":"album","contact":"club","changed":300,
              "lines":[{"id":"group","time":250,"author":"isle","text":"群里的内容","approval":"approval"}]
            }
          ]
        }
    """.trimIndent()

    @Test fun mergeHistoriesAndReferencesWithoutReplayingOrSendingDrafts() {
        val state = WorkspaceStorage.decode(data)
        assertEquals(contacts.keys, state.chats.keys)
        assertEquals("isle", state.active)
        assertEquals("isle", state.shareTarget)
        assertEquals("未发送的分享", state.shared?.text)
        assertEquals("club", state.approvals.single().contact)
        assertEquals("群里的内容", state["club"].lines.single().text)
        assertTrue(state["leaf"].lines.isEmpty())
        assertEquals("慢慢走", state.memories.single().text)
        assertEquals(Appearance.Night, state.appearance)
        assertTrue(state.offline)
        assertEquals(19, state.font)
        val chat = state["isle"]
        assertEquals(listOf("a", "b", "past", "c"), chat.lines.map { it.id })
        assertEquals(listOf("q1", "q2"), chat.queue.map { it.id })
        assertEquals("in-flight", chat.playing?.line?.id)
        assertEquals(840L, chat.playing?.frozenAt)
        assertEquals(Anchor("c", 41), chat.anchor)
        assertTrue(chat.pinned)
        assertEquals(state, state.advance(100_000))
        val modern = WorkspaceStorage.encode(state)
        assertFalse(modern.contains("discussions"))
        assertEquals(state, WorkspaceStorage.decode(modern))
    }

    @Test fun keepOldDraftsSeparateWithFilesAndQuotes() {
        val state = WorkspaceStorage.decode(data)
        assertEquals(setOf("pic", "f", "audio"), state.attachmentKeys())
        val chat = state["isle"]
        val other = chat.switchDraft(0)
        assertEquals("未写完", chat.draft.text)
        assertEquals("另一份", other.draft.text)
        assertEquals("引用二", other.draft.quote)
        assertEquals("audio", other.draft.files.single().key)
        assertEquals(chat, other.switchDraft(0))
        assertEquals(other, other.switchDraft(1))
        val sent = state.submit("isle", 1000)
        assertEquals(chat.draft, sent["isle"].queue.last().draft)
        val remaining = sent["isle"].switchDraft(0)
        assertEquals(other.draft, remaining.draft)
        assertTrue(remaining.savedDrafts.isEmpty())
        assertEquals(setOf("f","audio"), state.clearHistory("isle").attachmentKeys())
    }

    @Test fun rejectUnresolvableRecordsInsteadOfSilentlyDroppingUserData() {
        assertThrows(Exception::class.java) { WorkspaceStorage.decode(data.replace("\"isle\"", "\"unknown\"")) }
        assertThrows(Exception::class.java) { WorkspaceStorage.decode(data.replace("\"album\",\"action\"", "\"missing\",\"action\"")) }
        assertThrows(Exception::class.java) { WorkspaceStorage.decode(data.take(180)) }
    }
}
