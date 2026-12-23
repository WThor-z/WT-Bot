package dev.wthor.wtbot

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt in only on an unpaired debug emulator and a disposable management-enabled faux host. */
class BotManagementUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun createEditAndCompareConcurrentChanges() {
        val invite = InstrumentationRegistry.getArguments().getString("wtbotManageInvite")
        assumeTrue(!invite.isNullOrBlank())
        lateinit var model: ChatModel
        ui.runOnUiThread {
            check(ui.activity.packageName.endsWith(".debug"))
            model = ui.activity.model
        }
        fun waitFor(check: () -> Boolean) = ui.waitUntil(20_000) { check() }
        fun text(value: String) = ui.onNodeWithText(value)
        fun icon(value: String) = ui.onNodeWithContentDescription(value)
        fun field(name: String, value: String) = icon(name).performScrollTo().performTextReplacement(value)
        fun workspace() = model.workspace.value!!
        fun editor() = (model.pages.lastOrNull() as? Page.BotEditor)?.draft
        waitFor { model.workspace.value != null && !model.desktop.busy }
        val sync = model.desktop
        check(sync.device == null) { "Use an unpaired debug installation" }
        val group = workspace()["club"]
        ui.runOnIdle { sync.pair(requireNotNull(invite)) }
        try {
            waitFor { sync.connected || sync.problem != null }
            assertNull(sync.problem)
            assertTrue(sync.canManage)
            check(sync.models.filter { it.provider == "faux" }.map { it.modelId }.containsAll(listOf("faux-1", "faux-2")))
            val device = checkNotNull(sync.device)
            val bot = "android-edit-" + newId().take(8)
            val contact = desktopContact(device.pin, bot)
            icon("打开侧栏").performClick()
            text("设置").performClick()
            text("桌面 Runtime").performClick()
            text("新建 Bot").performScrollTo().performClick()
            waitFor { editor() != null }
            field("Bot ID", bot)
            field("显示名称", "管理测试助手")
            icon("更换头像").performScrollTo().performClick()
            text("文字或 emoji").performClick()
            icon("头像").performTextReplacement("书")
            text("使用头像").performClick()
            text("faux").performScrollTo().performClick()
            text("faux-1").performScrollTo().performClick()
            field("系统提示词", "  请保留缩进\n第二行")
            text("保存").assertIsEnabled().performClick()
            waitFor { model.pages.lastOrNull() == Page.Desktop && contact in workspace().chats }
            assertEquals("书", workspace()[contact].desktop!!.avatar)
            text("管理测试助手").performScrollTo().performClick()
            waitFor { model.current == contact }
            icon("消息输入框").performTextInput("这是聊天草稿")
            icon("对话详情").performClick()
            text("管理 Bot").performScrollTo().performClick()
            waitFor { editor()?.base?.version == 1L }
            val original = checkNotNull(editor()).base
            assertEquals(bot, original.botId)
            assertEquals("faux-1", original.modelId)
            assertEquals("  请保留缩进\n第二行", original.instructions)
            field("显示名称", "修订的助手")
            text("faux-2").performScrollTo().performClick()
            field("系统提示词", "手机上的新提示词")
            ui.activityRule.scenario.recreate()
            waitFor { sync.canManage && editor()?.value?.instructions == "手机上的新提示词" }

            // A separate request wins first. The editor must not overwrite it silently.
            val other = runBlocking {
                withContext(Dispatchers.Main) {
                    sync.saveBot(device.deviceId, original.copy(avatar = "新", instructions = "另一处修改"))
                }
            }
            assertEquals(2L, other.version)
            text("保存").assertIsEnabled().performClick()
            waitFor { editor()?.conflicts == setOf(BotField.Instructions) }
            assertEquals("手机上的新提示词", editor()!!.value.instructions)
            assertEquals("新", editor()!!.value.avatar)
            text("保存").assertIsNotEnabled()
            text("保留我的修改").performScrollTo().performClick()
            text("保存").assertIsEnabled().performClick()
            waitFor { workspace()[contact].desktop?.profileVersion == 3L && editor() == null }
            val final = runBlocking { withContext(Dispatchers.Main) { sync.getBot(device.deviceId, bot) } }
            assertEquals(other.copy(version = 3, displayName = "修订的助手", modelId = "faux-2",
                instructions = "手机上的新提示词"), final)
            assertEquals("修订的助手", workspace()[contact].person.name)
            assertTrue(sync.avatarImages)
            icon("更换 Bot 头像").performScrollTo().performClick()
            waitFor { editor() != null }
            text("从相册选择").assertIsDisplayed()
            text("拍照").assertIsDisplayed()
            // Exercise the crop, save and subsequent network read using a
            // synthetic image. The system picker is also checked manually.
            ui.runOnIdle {
                val page = model.pages.last() as Page.BotEditor
                page.avatarMenu = false
                page.cropSource = android.graphics.Bitmap.createBitmap(800, 400,
                    android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
            }
            icon("头像裁剪预览").performTouchInput { swipeLeft() }
            icon("头像缩放").performTouchInput { click(percentOffset(.7f, .5f)) }
            text("使用头像").performClick()
            waitFor { editor()?.value?.avatarId != null }
            text("保存").assertIsEnabled().performClick()
            waitFor { workspace()[contact].desktop?.profileVersion == 4L && editor() == null }
            val id = checkNotNull(workspace()[contact].desktop?.avatarId)
            val image = runBlocking {
                val data = RemoteClient(ui.activity.applicationContext).request(device,
                    kotlinx.serialization.json.Json.parseToJsonElement(
                        """{"command":"getBotAvatar","bot":"$bot","avatarId":"$id"}"""
                    ) as kotlinx.serialization.json.JsonObject)
                val bytes = android.util.Base64.decode((data as kotlinx.serialization.json.JsonPrimitive).content, 0)
                assertTrue(bytes.size <= 65536)
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
            assertEquals(256, image.width)
            assertEquals(256, image.height)
            icon("更换 Bot 头像").performScrollTo().performClick()
            waitFor { editor()?.base?.avatarId == id }
            text("恢复默认头像").performScrollTo().performClick()
            text("保存").performClick()
            waitFor { workspace()[contact].desktop?.profileVersion == 5L && editor() == null }
            assertNull(workspace()[contact].desktop?.avatarId)
            assertEquals("这是聊天草稿", workspace()[contact].draft.text)
            assertEquals(group, workspace()["club"])
        } finally {
            ui.runOnIdle { sync.forget() }
            waitFor { !sync.busy }
        }
    }
}
