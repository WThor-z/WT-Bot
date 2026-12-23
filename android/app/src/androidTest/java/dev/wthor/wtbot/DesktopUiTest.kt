package dev.wthor.wtbot

import android.app.Notification
import android.app.NotificationManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Use an unpaired debug installation and an isolated host. Live calls require explicit opt-in. */
class DesktopUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun privateChatSurvivesNetworkLossAndRecreation() {
        val args = InstrumentationRegistry.getArguments()
        val liveInvite = args.getString("wtbotLiveInvite")
        val live = !liveInvite.isNullOrBlank()
        val testBackground = !live && args.getString("wtbotBackground") == "true"
        val invite = if (live) liveInvite else args.getString("wtbotUiInvite")
        assumeTrue(!invite.isNullOrBlank())
        lateinit var model: ChatModel
        ui.runOnUiThread {
            check(ui.activity.packageName.endsWith(".debug"))
            model = ui.activity.model
        }
        fun state() = model.workspace.value!!
        fun text(value: String) = ui.onNodeWithText(value)
        fun icon(label: String) = ui.onNodeWithContentDescription(label)
        fun waitFor(check: () -> Boolean) = ui.waitUntil(15_000) { check() }
        waitFor { model.workspace.value != null && !model.desktop.busy }
        check(model.desktop.device == null) { "Test requires an unpaired debug installation" }
        val group = state()["club"]
        icon("打开侧栏").performClick()
        text("设置").performClick()
        text("桌面 Runtime").performClick()
        text("扫描二维码").assertIsEnabled()
        text("配对电脑").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextReplacement(requireNotNull(invite))
        text("配对电脑").performScrollTo().performClick()
        waitFor { model.desktop.connected || model.desktop.problem != null }
        assertNull(model.desktop.problem)
        try {
            assertFalse(model.desktop.canManage)
            text("新建 Bot").assertDoesNotExist()
            val background = model.desktop.background
            val scenario = ui.activityRule.scenario
            val notifications = checkNotNull(ui.activity.getSystemService(NotificationManager::class.java))
            fun ongoing() = notifications.activeNotifications.map { it.notification }
                .filter { it.flags and Notification.FLAG_FOREGROUND_SERVICE != 0 }
            if (testBackground) {
                assertFalse(background.enabled)
                scenario.moveToState(Lifecycle.State.CREATED)
                assertFalse(model.desktop.connected)
                assertFalse(background.requested)
                scenario.moveToState(Lifecycle.State.RESUMED)
                waitFor { model.desktop.connected }
                icon("后台连接").performScrollTo().assertIsOff().performClick()
                waitFor { background.enabled }
            }
            text(if (live) "android-live" else "reader").performScrollTo().performClick()
            waitFor { state()[model.current].desktop?.initialized == true }
            if (testBackground) waitFor { background.running && ongoing().size == 1 }
            val id = model.current
            fun works() = state()[id].desktop!!.works
            val count = works().size
            val prompt = if (live) "请仅原样输出这一行测试代号，不要解释：青松-7284" else "离线排队后只交付一次".repeat(5)
            ui.runOnIdle { model.change { it.setOffline(true, now()) } }
            if (testBackground) waitFor { !background.running && ongoing().isEmpty() }
            icon("消息输入框").performTextInput(prompt)
            icon("发送").performClick()
            val request = state()[id].queue.single().id
            ui.activityRule.scenario.recreate()
            ui.waitForIdle()
            ui.runOnIdle { model.change { it.setOffline(false, now()) } }
            if (testBackground) {
                waitFor { background.running }
                scenario.moveToState(Lifecycle.State.CREATED)
                assertTrue(background.running)
                assertFalse(works().any { it.requestId == request && it.finished })
            }
            ui.waitUntil(if (live) 130_000 else 15_000) {
                model.desktop.problem != null || works().any { it.requestId == request && it.finished }
            }
            if (testBackground) {
                assertEquals(Lifecycle.State.CREATED, scenario.state)
                assertTrue(background.running)
                val notice = ongoing().single()
                assertFalse(notice.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains(prompt))
                notice.actions.single { it.title == "停止后台连接" }.actionIntent.send()
                waitFor { !background.enabled && !model.desktop.connected && ongoing().isEmpty() }
                scenario.moveToState(Lifecycle.State.RESUMED)
                waitFor { model.desktop.connected }
                assertFalse(background.requested)
                ui.runOnIdle { background.changeEnabled(true) }
                waitFor { background.running }
            }
            assertNull(model.desktop.problem)
            val received = works().single { it.requestId == request }
            assertEquals("done", received.state)
            val stats = checkNotNull(received.statistics())
            text(stats).assertDoesNotExist()
            ui.runOnIdle { model.change { it.copy(showReplyStats = true) } }
            text(stats).assertIsDisplayed()
            ui.runOnIdle { model.change { it.copy(showReplyStats = false) } }
            if (live) {
                assertEquals("青松-7284", received.reply?.text?.trim())
                text("青松-7284").assertIsDisplayed()
            } else assertEquals("收到：$prompt", received.reply?.text)
            assertEquals(count + 1, works().size)
            assertTrue(state()[id].queue.isEmpty())
            assertNull(state()[id].playing)
            assertEquals(group, state()["club"])
            // The offline provider streams at 15 characters/s. Leave enough
            // time to edit the draft even on a software-rendered emulator.
            icon("消息输入框").performTextInput(
                if (live) "请写一篇约 400 字的虚构森林旅行日记，按时间顺序分段。" else "请逐字处理这条较长的消息".repeat(60)
            )
            icon("发送").performClick()
            waitFor { works().last().state == "admitted" }
            icon("消息输入框").performTextInput("不要丢失这个草稿")
            assertEquals("admitted", works().last().state)
            icon("停止生成").assertIsDisplayed().performClick()
            waitFor { works().last().finished }
            assertEquals("stopped", works().last().state)
            assertEquals("不要丢失这个草稿", state()[id].draft.text)
            assertEquals(group, state()["club"])
        } finally {
            if (ui.activityRule.scenario.state == Lifecycle.State.CREATED) {
                ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            }
            ui.runOnIdle { model.desktop.forget() }
            waitFor { !model.desktop.busy }
            assertFalse(model.desktop.background.enabled)
            assertFalse(model.desktop.background.running)
        }
    }
}
