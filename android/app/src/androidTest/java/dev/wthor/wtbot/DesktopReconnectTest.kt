package dev.wthor.wtbot

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.Socket

/** mobile.ts interrupts idle polls. No incoming message or manual refresh can mask a stale error. */
class DesktopReconnectTest {
    @Test fun returningToAnIdleChatRechecksTheConnection() = runBlocking<Unit> {
        val invite = InstrumentationRegistry.getArguments().getString("wtbotReconnectInvite")
        assumeTrue(!invite.isNullOrBlank())
        val port = checkNotNull(InstrumentationRegistry.getArguments().getString("wtbotInterruptPort")).toInt()
        suspend fun interruptPoll() = withContext(Dispatchers.IO) {
            Socket("10.0.2.2", port).use { socket ->
                socket.soTimeout = 3_000
                assertEquals(-1, socket.getInputStream().read())
            }
        }
        suspend fun until(step: String, timeout: Long = 15_000, condition: () -> Boolean) {
            assertTrue(step, withTimeoutOrNull(timeout) {
                while (!condition()) delay(50)
                true
            } == true)
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var model: ChatModel
            activity.onActivity { model = it.model }
            val sync = model.desktop
            withContext(Dispatchers.Main) {
                until("workspace") { model.workspace.value != null && !sync.busy }
                check(sync.device == null)
                model.open("isle")
                sync.pair(checkNotNull(invite))
                until("pair and catalog") { sync.connected && !sync.busy }
                val target = checkNotNull(sync.device)
                val id = desktopContact(target.pin, "reader")
                model.open(id)
                sync.background.changeEnabled(true)
                until("initial history and notification") { model.workspace.value!![id].desktop?.initialized == true && sync.background.running }
                model.draft(id) { Draft("回到聊天时保留这条草稿") }
            }
            try {
                activity.moveToState(Lifecycle.State.CREATED)
                interruptPoll()
                withContext(Dispatchers.Main) {
                    until("background disconnect") { sync.issue(model.current) != null }
                    assertTrue(sync.background.running)
                    assertFalse(sync.paused)
                }
                activity.moveToState(Lifecycle.State.RESUMED)
                withContext(Dispatchers.Main) {
                    until("resume", 6_000) { sync.issue(model.current) == null && sync.connected }
                    // Drop another poll, this time with no lifecycle event to help the retry.
                    interruptPoll()
                    until("foreground disconnect", 6_000) { sync.issue(model.current) != null }
                    until("automatic retry", 6_000) { sync.issue(model.current) == null && sync.connected }
                    assertEquals("回到聊天时保留这条草稿", model.workspace.value!![model.current].draft.text)
                    assertTrue(sync.background.running)
                }
            } finally {
                if (activity.state == Lifecycle.State.CREATED) activity.moveToState(Lifecycle.State.RESUMED)
                withContext(Dispatchers.Main) {
                    model.draft(model.current) { Draft() }
                    model.awaitSaved()
                    sync.forget()
                    until("unpair") { !sync.busy && sync.device == null }
                }
            }
        }
    }
}
