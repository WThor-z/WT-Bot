package dev.wthor.wtbot

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Opt-in only. The disposable emulator has no secure keyguard or personal chats. */
class DesktopBackgroundTest {
    @Test fun serviceFinishesAfterLastActivityAndReleasesWorkspace() = runBlocking<Unit> {
        val invite = InstrumentationRegistry.getArguments().getString("wtbotSleepInvite")
        assumeTrue(!invite.isNullOrBlank())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".debug"))
        val automation = instrumentation.uiAutomation
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command)
        ).bufferedReader().use { it.readText().trim() }
        check(shell("getprop ro.kernel.qemu") == "1")
        val power = checkNotNull(context.getSystemService(PowerManager::class.java))
        val notifications = checkNotNull(context.getSystemService(NotificationManager::class.java))
        suspend fun until(check: () -> Boolean) = withTimeout(30_000) {
            while (!check()) delay(50)
        }
        val prompt = "关闭聊天页面并熄屏后继续同步。".repeat(10)
        val draft = "保留这个草稿"
        lateinit var model: ChatModel
        lateinit var id: String
        lateinit var request: String
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { model = it.model }
            withContext(Dispatchers.Main) {
                val sync = model.desktop
                val background = sync.background
                until { model.workspace.value != null && !sync.busy }
                check(sync.device == null)
                sync.pair(checkNotNull(invite))
                until { sync.connected && !sync.busy }
                id = desktopContact(checkNotNull(sync.device).pin, "reader")
                model.open(id)
                until { model.workspace.value!![id].desktop?.initialized == true }
                if (Build.VERSION.SDK_INT >= 33) {
                    background.changeEnabled(true)
                    assertTrue(background.needsNotifications)
                    assertFalse(background.requested)
                    assertTrue(sync.connected)
                    automation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
                    until { notifications.areNotificationsEnabled() }
                }
                background.changeEnabled(true)
                until { background.running }
                model.draft(id) { Draft(prompt) }
                model.send()
                until { model.workspace.value!![id].desktop?.active?.state == "admitted" }
                request = model.workspace.value!![id].desktop!!.active!!.requestId
                model.draft(id) { Draft(draft) }
                model.open("isle")
                model.change { it.copy(active = "isle") }
                model.awaitSaved()
                assertTrue(background.running)
            }
        }
        // There are now zero Activity owners. The service must finish the reply,
        // commit it, then stop because the selected chat is local.
        try {
            shell("input keyevent KEYCODE_SLEEP")
            until { !power.isInteractive }
            withContext(Dispatchers.Main) {
                assertTrue(model.desktop.background.running)
                assertEquals(request, model.workspace.value!![id].desktop!!.active?.requestId)
                until { !model.scope.isActive }
            }
            until { notifications.activeNotifications.isEmpty() }
            assertFalse(power.isInteractive)
            val saved = WorkspaceStorage.decode(File(context.filesDir, "conversations.json").readText())[id]
            assertEquals(draft, saved.draft.text)
            assertTrue(saved.queue.isEmpty())
            val work = saved.desktop!!.works.single { it.requestId == request }
            assertEquals("done", work.state)
            assertEquals("收到：$prompt", work.reply?.text)
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var reopened: ChatModel
            activity.onActivity { reopened = it.model }
            assertNotSame(model, reopened)
            withContext(Dispatchers.Main) {
                val sync = reopened.desktop
                until { sync.connected && !sync.busy }
                assertTrue(sync.background.enabled)
                assertFalse(sync.background.requested)
                reopened.open(id)
                until { sync.background.running }
                sync.forget()
                until { !sync.busy && sync.device == null }
                assertFalse(sync.background.enabled)
                until { notifications.activeNotifications.isEmpty() }
            }
        }
    }
}
