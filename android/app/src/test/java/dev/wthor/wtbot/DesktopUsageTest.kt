package dev.wthor.wtbot

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DesktopUsageTest {
    private val work = DesktopWork("id", 1, 2, "done", "r", "d", 100, DesktopBody("hi"),
        finishedAtMs = 1350, reply = DesktopBody("ok"))

    @Test fun supportsOldRepliesAndKeepsInputShape() {
        assertEquals("""{"text":"hi"}""", Json.encodeToString(work.input))
        assertTrue(Draft(text = "hi").desktopReady)
        assertEquals("桌面耗时 1.2 秒", Json.decodeFromString<DesktopWork>(Json.encodeToString(work)).statistics())
        assertNull(work.copy(finishedAtMs = 10).statistics())
        assertNull(work.copy(state = "stopped").statistics())
    }

    @Test fun onlyValidReportedTotalsAccompanyVisibleText() {
        val body = Json.decodeFromString<DesktopBody>(
            """{"kind":"inline","text":"ok","usage":{"input":2,"output":5,"cacheRead":7,"cacheWrite":0,"totalTokens":14}}""")
        val done = work.copy(reply = body, finishedAtMs = 210)
        assertEquals("桌面耗时 110 ms  ·  14 tokens", done.statistics())
        assertEquals("ok", done.replyLine().text)
        assertEquals("14 tokens", done.copy(finishedAtMs = null).statistics())
        assertEquals("桌面耗时 110 ms", done.copy(reply = body.copy(usage = body.usage!!.copy(totalTokens = 0))).statistics())
    }
}
