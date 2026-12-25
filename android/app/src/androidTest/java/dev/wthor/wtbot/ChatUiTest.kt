package dev.wthor.wtbot

import android.graphics.pdf.PdfDocument
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class ChatUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var model: ChatModel
    private fun state() = model.workspace.value!!
    private fun icon(label: String) = ui.onNodeWithContentDescription(label)
    private fun text(label: String) = ui.onNodeWithText(label)
    private fun input() = icon("消息输入框")

    @Before
    fun prepare() {
        ui.runOnUiThread { model = ui.activity.model }
        ui.waitUntil(10_000) { model.workspace.value != null }
        ui.runOnIdle {
            check(ui.activity.packageName.endsWith(".debug"))
            model.pages = emptyList()
            model.visits = emptyList()
            model.jump = null
            model.shareRequested = false
            model.change { SampleContent.initial() }
            model.open("isle")
        }
        ui.waitForIdle()
    }

    @Test fun browseAndQuoteAnEarlierVersion() {
        icon("打开路线").performClick()
        text("第二版").performClick()
        text("第一版").performClick()
        text("从灯塔走到白沙湾").assertIsDisplayed()
        text("白色灯塔").performScrollTo().performClick()
        text("引用这段").performClick()
        ui.runOnIdle {
            val quote = state().get("isle").draft.quote
            assertTrue(quote.contains("第 1 版"))
            assertTrue(quote.contains("白色灯塔"))
        }
        icon("查看原文").performClick()
        text("第一版").assertExists()
        text("引用这段").assertIsDisplayed()
        back()
        icon("取消引用").performClick()
        ui.runOnIdle { assertEquals(Draft(), state()["isle"].draft) }
    }

    @Test fun draftSurvivesSwitchAndActivityRecreation() {
        input().performTextInput("还没有发出")
        icon("打开侧栏").performClick()
        text("周末计划").performClick()
        input().performTextInput("明天见")
        ui.activityRule.scenario.recreate()
        ui.waitForIdle()
        input().assertTextContains("明天见")
        icon("打开侧栏").performClick()
        text("小屿").performClick()
        input().assertTextContains("还没有发出")
        ui.runOnIdle { assertEquals("明天见", state().get("club").draft.text) }
    }

    @Test fun recreatedEditorHoldsTheOriginalEvenWhenTheQueueCanResume() {
        ui.runOnIdle { model.change { it.setOffline(true, now()) } }
        input().performTextInput("不能误发")
        icon("发送").performClick()
        icon("编辑排队消息").performClick()
        icon("待发送内容").performTextReplacement("修改后发送")
        ui.runOnIdle { model.change { it.setOffline(false, now()) } }
        ui.activityRule.scenario.recreate()
        icon("待发送内容").assertTextContains("修改后发送")
        ui.runOnIdle {
            assertTrue(state()["isle"].queue.single().held)
            assertTrue(state()["isle"].lines.none { it.text == "不能误发" })
        }
        text("保存").performClick()
        ui.runOnIdle { assertEquals("修改后发送", state()["isle"].lines.last().text) }
    }

    @Test fun offlineQueueCanBeEditedRemovedAndResumed() {
        ui.runOnIdle { model.change { it.setOffline(true, now()) } }
        input().performTextInput("第一句")
        icon("发送").performClick()
        icon("编辑排队消息").performClick()
        icon("待发送内容").performTextReplacement("保留这一句")
        icon("待发送内容").assertTextContains("保留这一句")
        text("保存").performClick()
        ui.runOnIdle { assertEquals("保留这一句", state()["isle"].queue.single().draft.text) }
        // The dialog and the IME finish resizing the chat on separate frames.
        ui.waitUntil(5_000) { text("待发送 · 保留这一句").isDisplayed() }
        text("待发送 · 保留这一句").assertIsDisplayed()
        input().performTextInput("多余的一句")
        icon("发送").performClick()
        text("2 条").performClick()
        text("草稿和排队消息").assertIsDisplayed()
        ui.onNode(hasContentDescription("撤回排队消息") and
            hasAnySibling(hasText("待发送 · 多余的一句"))).performClick()
        icon("收起排队消息").performClick()
        text("恢复连接").performClick()
        ui.runOnIdle {
            val chat = state().get("isle")
            assertTrue(chat.queue.isEmpty())
            assertEquals("保留这一句", chat.lines.last().text)
        }
        icon("停止生成").performClick()
        text("已停止生成").assertExists()
    }

    @Test fun approvalStaysPutAndCannotBeRepeated() {
        icon("打开侧栏").performClick()
        text("2 项待确认").performClick()
        ui.onAllNodesWithText("仅允许这次")[0].performClick()
        text("已允许这一次").assertExists()
        text("仅允许这次").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(state().approvals.all { it.result == Verdict.Agreed }) }
    }

    @Test fun incomingShareNeedsARecipientAndPreservesTheDraft() {
        input().performTextInput("自己的草稿")
        ui.runOnIdle { model.receive("这是外来材料", emptyList()) }
        ui.waitForIdle()
        text("发送").assertIsNotEnabled()
        text("选择私聊或群聊").performClick()
        ui.onNode(hasText("小屿") and hasText("日常搭档")).performClick()
        text("发送").performClick()
        input().assertTextContains("自己的草稿")
        ui.runOnIdle {
            assertEquals("这是外来材料", state().get("isle").lines.last { it.mine }.text)
            assertNull(state().shared)
        }
    }

    @Test fun repeatedSelectionsAndFollowUpsStayInTheOriginalConversation() {
        val ids = state()["isle"].lines.map { it.id }
        icon("新建讨论").assertDoesNotExist()
        icon("打开侧栏").performClick()
        ui.onAllNodesWithText("小屿").assertCountEquals(1)
        text("小屿").performClick()
        input().performTextInput("展开讲讲")
        icon("发送").performClick()
        input().performTextInput("拍照点")
        icon("发送").performClick()
        ui.runOnIdle {
            val active = state()[model.current]
            assertEquals("isle", model.current)
            assertEquals("拍照点", active.queue.single().draft.text)
            assertEquals("展开讲讲", active.lines.last().text)
            assertEquals(ids, active.lines.dropLast(1).map { it.id })
            assertEquals(contacts.size, state().chats.size)
        }
        icon("撤回排队消息").performClick()
        ui.runOnIdle { assertTrue(state()["isle"].queue.isEmpty()) }
    }

    @Test fun groupMemberOpensTheSamePrivateChatAndKeepsGroupDraftSeparate() {
        input().performTextInput("私聊里的草稿")
        icon("打开侧栏").performClick()
        text("周末计划").performClick()
        input().performTextInput("群里的草稿")
        icon("对话详情").performClick()
        text("小屿").performScrollTo().performClick()
        input().assertTextContains("私聊里的草稿")
        ui.runOnIdle {
            assertEquals("isle", model.current)
            assertEquals("群里的草稿", state()["club"].draft.text)
        }
    }

    @Test fun longPressSurfacesActionsOnlyWhenNeeded() {
        text("查看依据").assertDoesNotExist()
        icon("复制回复").assertDoesNotExist()
        ui.onNodeWithText("从白沙湾走到灯塔吧", substring = true).performScrollTo()
            .performTouchInput { longClick() }
        text("查看依据").performScrollTo().performClick()
        ui.onNodeWithText("把原来的三站倒过来", substring = true).assertExists()
        text("引用").performScrollTo().performClick()
        icon("取消引用").assertExists()
        ui.runOnIdle { assertTrue(state()["isle"].draft.quote.startsWith("从白沙湾")) }
    }

    @Test fun searchHasOneEntryPerContactAndLinksToOriginalMessage() {
        icon("打开侧栏").performClick()
        icon("搜索聊天记录").performClick()
        icon("搜索").performTextInput("灯塔")
        ui.onAllNodesWithText("小屿").assertCountEquals(1)
        text("小屿").performClick()
        ui.onNodeWithText("从白沙湾", substring = true).performClick()
        ui.runOnIdle { assertEquals("isle", model.current) }
        ui.onNodeWithText("从白沙湾", substring = true).assertIsDisplayed()
    }

    @Test fun memberAvatarAndPinnedContactUseTheSamePersistentChat() {
        val original = state()["lens"]
        icon("打开侧栏").performClick()
        text("拾光").performTouchInput { longClick() }
        text("置顶对话").performClick()
        ui.runOnIdle { assertEquals("lens", state().ordered.first().contact) }
        text("周末计划").performClick()
        text("拾光").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals("lens", model.current)
            assertEquals(original.copy(pinned = true), state()["lens"])
        }
    }

    @Test fun clearDuringMemberVisitKeepsTheGroupReturnPath() {
        ui.runOnIdle { model.open("club") }
        icon("对话详情").performClick()
        text("拾光").performScrollTo().performClick()
        ui.runOnIdle { model.update { it.copy(lines = listOf(Line(text = "临时消息"))) } }
        icon("对话详情").performClick()
        text("清空聊天记录").performScrollTo().performClick()
        text("清空").performClick()
        icon("返回").performClick()
        text("对话详情").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals("club", model.current)
            assertTrue(state()["lens"].lines.isEmpty())
        }
    }

    @Test fun invalidDesktopEditKeepsQueuePaused() {
        val pin = "ab".repeat(32)
        val key = desktopContact(pin, "bot")
        ui.runOnIdle {
            model.change { it.withDesktopBots(pin, listOf("bot")).update(key) { chat ->
                chat.copy(queue = listOf(Pending(Draft("旧消息"))))
            } }
            model.open(key)
        }
        icon("编辑排队消息").performClick()
        icon("待发送内容").performTextReplacement("无效\u0000消息")
        text("保存").performClick()
        icon("待发送内容").assertExists()
        ui.runOnIdle {
            val chat = state()[key]
            assertTrue(chat.queue.single().held)
            assertEquals(chat, chat.freezeDesktop("phone"))
        }
        icon("待发送内容").performTextReplacement("新消息")
        text("保存").performClick()
        ui.runOnIdle { assertEquals("新消息", state()[key].freezeDesktop("phone").desktop!!.outgoing!!.text) }
    }

    @Test fun clearOnlyAppliesAfterConfirmationAndKeepsTheChatUsable() {
        ui.runOnIdle { model.update { it.copy(draft = Draft("留下这一句")) } }
        icon("对话详情").performClick()
        text("清空聊天记录").performScrollTo().performClick()
        text("取消").performClick()
        ui.runOnIdle { assertTrue(state()["isle"].lines.isNotEmpty()) }
        text("清空聊天记录").performScrollTo().performClick()
        text("清空").performClick()
        input().assertTextContains("留下这一句")
        icon("发送").performClick()
        ui.runOnIdle {
            assertEquals("isle", model.current)
            assertEquals("留下这一句", state()["isle"].lines.single().text)
            assertEquals(contacts.keys, state().chats.keys)
        }
    }

    @Test fun oldDraftPickerDoesNotQueueEitherDraft() {
        ui.runOnIdle { model.update { it.copy(draft = Draft("正在编辑"), savedDrafts = listOf(Draft("上一份"))) } }
        text("另有 1 份旧草稿").performClick()
        text("上一份").performClick()
        input().assertTextContains("上一份")
        ui.runOnIdle {
            assertEquals("正在编辑", state()["isle"].savedDrafts.single().text)
            assertTrue(state()["isle"].queue.isEmpty())
        }
    }

    @Test fun pdfImportPageCitationAndHtmlExport() {
        val storage = LocalFiles(ui.activity)
        val source = Attachment("source.pdf", "研读材料.pdf", "application/pdf", 0)
        val pdf = PdfDocument()
        try {
            for (i in 1..3) {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(240, 300, i).create())
                page.canvas.drawColor(android.graphics.Color.WHITE)
                page.canvas.drawText("Page $i", 30f, 70f, android.graphics.Paint())
                pdf.finishPage(page)
            }
            storage.path(source).outputStream().use(pdf::writeTo)
        } finally {
            pdf.close()
        }
        ui.runOnIdle { model.attach("isle", listOf(storage.uri(source))) }
        ui.waitUntil(5000) { state().get("isle").draft.files.isNotEmpty() }
        val copy = state().get("isle").draft.files.single()
        assertEquals("application/pdf", copy.mime)
        assertArrayEquals(storage.path(source).readBytes(), storage.path(copy).readBytes())
        text(copy.name).performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("1 / 3").fetchSemanticsNodes().isNotEmpty() }
        text("下一页").performClick()
        text("2 / 3").assertExists()
        text("问这一页").performClick()
        ui.runOnIdle {
            val draft = state()["isle"].draft
            assertTrue(draft.quote.contains("第 2 页"))
            assertEquals(QuoteSource.File(copy.key, 1), draft.source)
        }
        // The IME moves the entire composer. Compare both unclipped positions on the same frame.
        val ref = icon("查看原文").fetchSemanticsNode()
        val file = text(copy.name).fetchSemanticsNode()
        ui.runOnUiThread {
            assertTrue(ref.layoutInfo.isPlaced && file.layoutInfo.isPlaced)
            val bottom = ref.positionInRoot.y + ref.size.height
            val top = file.positionInRoot.y
            assertTrue("The PDF attachment ($top) must not cover its page citation ($bottom)", bottom <= top)
        }
        icon("查看原文").performClick()
        ui.runOnIdle { assertEquals(Page.Preview(copy, 1), model.pages.lastOrNull()) }
        ui.waitUntil(5000) { text("2 / 3").isDisplayed() }
        back()
        input().performTextInput("请解释第二页")
        icon("发送").performClick()
        icon("查看原文").performScrollTo().performClick()
        ui.waitUntil(5000) { text("2 / 3").isDisplayed() }
        back()

        val destination = Attachment("route.html", "路线.html", "text/html", 0)
        storage.export(storage.uri(destination), 1, null)
        val html = storage.path(destination).readText()
        assertTrue(html.contains(Guide.subtitle(1)))
        assertTrue(html.contains("data:image/webp;base64,"))
        assertFalse(html.contains("https://"))
    }

    @Test fun recreationFollowsLatestUnlessTheReaderScrolledAway() {
        ui.runOnIdle {
            model.update("leaf") { it.copy(lines = List(120) { i -> Line(text = "旧记录 $i 结束") }) }
            model.open("leaf")
        }
        text("旧记录 119 结束").assertIsDisplayed()
        ui.activityRule.scenario.recreate()
        ui.waitForIdle()
        text("旧记录 119 结束").assertIsDisplayed()
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(37)
        text("旧记录 37 结束").assertIsDisplayed()
        ui.activityRule.scenario.recreate()
        ui.waitForIdle()
        text("旧记录 37 结束").assertIsDisplayed()
        icon("回到最新").performClick()
        text("旧记录 119 结束").assertIsDisplayed()
    }

    @Test fun readingHistoryDoesNotJumpWhileReplyGrows() {
        val id = "leaf"
        ui.runOnIdle {
            val lines = List(1000) { n ->
                Line(text = "记录 $n" + "。散步到灯塔，沿途拍照。".repeat(n % 6), mine = n % 2 == 0)
            }
            model.change { state ->
                state.update(id) { it.copy(lines = lines, draft = Draft("详细展开")) }.submit(id, now())
            }
            model.open(id)
        }
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(30)
        ui.onNodeWithText("记录 30", substring = true).assertIsDisplayed()
        val position = ui.onNodeWithText("记录 30", substring = true).getUnclippedBoundsInRoot().top
        input().performTextInput("先不发这一句")
        ui.waitUntil(6000) { (state().get(id).playing?.visible(now())?.length ?: 0) >= 48 }
        ui.onNodeWithText("记录 30", substring = true).assertIsDisplayed()
        assertEquals(position, ui.onNodeWithText("记录 30", substring = true).getUnclippedBoundsInRoot().top)
        input().assertTextContains("先不发这一句")
        icon("回到最新").performClick()
        ui.runOnIdle { assertTrue(state().get(id).playing != null) }
    }

    @Test fun systemAndToolbarBackRestoreSearchAndOriginalDrawer() {
        icon("打开侧栏").performClick()
        icon("搜索聊天记录").performClick()
        icon("搜索").performTextInput("灯塔")
        text("小屿").performClick()
        val result = ui.onNodeWithText("从白沙湾", substring = true)
        val top = result.getUnclippedBoundsInRoot().top
        result.performClick()
        input().assertIsDisplayed()
        ui.activityRule.scenario.recreate()
        ui.waitForIdle()
        back()
        icon("搜索").assertTextContains("灯塔")
        assertEquals(top, result.getUnclippedBoundsInRoot().top)
        icon("返回").performClick()
        icon("搜索").assertTextContains("灯塔")
        text("阿栈").assertIsDisplayed()
        text("阿栈").performClick()
        ui.runOnIdle { assertEquals("code", model.current) }
        icon("返回").performClick()
        icon("搜索").assertTextContains("灯塔")
        back()
        text("对话").assertIsDisplayed()
        back()
        ui.runOnIdle { assertEquals("isle", model.current) }
        icon("打开侧栏").assertIsDisplayed()
    }

    @Test fun groupVisitsReturnToOriginButDrawerSelectionIsPermanent() {
        ui.runOnIdle { model.open("club") }
        input().performTextInput("写给群里的草稿")
        ui.runOnIdle { assertEquals("写给群里的草稿", state()["club"].draft.text) }
        // Finish the IME resize before tapping a member in the moving list.
        hideKeyboard()
        text("拾光").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("lens", model.current) }
        input().performTextInput("私聊草稿")
        ui.runOnIdle { assertEquals("私聊草稿", state()["lens"].draft.text) }
        hideKeyboard()
        back()
        input().assertTextContains("写给群里的草稿")
        icon("对话详情").performClick()
        text("拾光").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals("lens", model.current)
            assertEquals("私聊草稿", state()["lens"].draft.text)
        }
        input().assertTextContains("私聊草稿")
        icon("返回").performClick()
        text("对话详情").assertIsDisplayed()
        back()
        input().assertTextContains("写给群里的草稿")
        text("小屿").performScrollTo().performClick()
        swipeChat(.14f, .92f)
        text("知页").performClick()
        icon("打开侧栏").assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(model.visits.isEmpty())
            assertEquals("leaf", model.current)
        }
    }

    @Test fun composerGivesTheEditorItsOwnRowAndFoldsBackWithoutLosingTheDraft() {
        val initial = input().getUnclippedBoundsInRoot()
        val plus = icon("添加附件").getUnclippedBoundsInRoot()
        val send = icon("发送").getUnclippedBoundsInRoot()
        assertTrue(plus.right <= initial.left && initial.right <= send.left)
        val hint = text("问问小屿").getUnclippedBoundsInRoot()
        assertEquals((initial.left + initial.right).value, (hint.left + hint.right).value, 2f)
        input().performClick().performTextInput("下午几点出发？")
        input().assertIsFocused()
        val expanded = input().getUnclippedBoundsInRoot()
        val action = icon("发送").getUnclippedBoundsInRoot()
        assertTrue(expanded.width > initial.width && expanded.bottom <= action.top)
        input().performTextInputSelection(TextRange(2))
        input().performTextInput("大概")
        input().assertTextContains("下午大概几点出发？")
        text("想在灯塔看日落，几点出发好？").performScrollTo().performClick()
        input().assertIsNotFocused().assertTextContains("下午大概几点出发？")
        ui.waitUntil(5_000) { input().getUnclippedBoundsInRoot().width == initial.width }
        ui.runOnIdle { assertEquals("下午大概几点出发？", state()["isle"].draft.text) }
    }

    @Test fun dismissingTheKeyboardFoldsTheFocusedEditorAndAllowsReopening() {
        val initial = input().getUnclippedBoundsInRoot()
        fun openKeyboard() {
            input().performClick()
            ui.waitUntil(5_000) {
                ui.runOnUiThread {
                    ViewCompat.getRootWindowInsets(ui.activity.window.decorView)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
            }
            ui.waitUntil(5_000) { input().getUnclippedBoundsInRoot().width > initial.width }
        }
        openKeyboard()
        hideKeyboard()
        input().assertIsFocused()
        ui.waitUntil(5_000) { input().getUnclippedBoundsInRoot().width == initial.width }
        val hint = text("问问小屿").getUnclippedBoundsInRoot()
        assertEquals((initial.left + initial.right).value, (hint.left + hint.right).value, 2f)
        openKeyboard()
        input().performTextInput("保留这句话")
        hideKeyboard()
        ui.waitUntil(5_000) { input().getUnclippedBoundsInRoot().width == initial.width }
        input().assertTextContains("保留这句话")
        icon("发送").assertIsEnabled()
    }

    @Test fun groupMentionContinuesAtTheCursorFromEitherEntry() {
        ui.runOnIdle { model.open("club") }
        icon("提及成员").assertDoesNotExist()
        input().performClick()
        icon("提及成员").assertIsDisplayed().performClick()
        ui.onAllNodesWithText("拾光").onLast().performClick()
        input().assertIsFocused().performTextInput("几点到？")
        input().assertTextContains("@拾光 几点到？")
        input().performTextInputSelection(TextRange(4))
        icon("添加附件").performClick()
        text("提及成员").performClick()
        ui.onAllNodesWithText("小屿").onLast().performClick()
        input().assertIsFocused().performTextInput("明天")
        input().assertTextContains("@拾光 @小屿 明天几点到？")
        ui.runOnIdle { assertEquals("@拾光 @小屿 明天几点到？", state()["club"].draft.text) }
    }

    @Test fun multiLineComposerKeepsControlsFixedAndSendsTheEntireDraft() {
        val lines = (1..9).joinToString("\n") { "第 ${it} 行" }
        input().performClick().performTextInput("第一行")
        val singleHeight = input().getUnclippedBoundsInRoot().height
        input().performTextReplacement(lines)
        val editor = input().getUnclippedBoundsInRoot()
        assertTrue(editor.height > singleHeight && editor.height < singleHeight * 4)
        assertTrue(editor.bottom <= icon("添加附件").getUnclippedBoundsInRoot().top)
        icon("发送").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(lines, state()["isle"].lines.last { it.mine }.text) }
        input().assertIsFocused()
        icon("停止生成").assertIsDisplayed()
    }

    @Test fun canStopWhileTypingAndSendTheUnchangedFollowUp() {
        icon("发送").assertIsNotEnabled()
        icon("语音消息").assertDoesNotExist()
        input().performClick().performTextInput("展开讲讲")
        input().assertTextContains("展开讲讲").assertIsFocused()
        icon("发送").assertIsEnabled().performClick()
        ui.runOnIdle {
            val chat = state()["isle"]
            assertEquals("展开讲讲", chat.lines.last().text)
            assertNotNull(chat.playing)
        }
        icon("停止生成").assertIsDisplayed()
        input().performTextInput("我想换一个问题")
        icon("发送").assertIsEnabled()
        val sendLeft = icon("发送").getUnclippedBoundsInRoot().left
        icon("停止生成").performClick()
        input().assertTextContains("我想换一个问题").assertIsFocused()
        assertEquals(sendLeft, icon("发送").getUnclippedBoundsInRoot().left)
        ui.runOnIdle {
            assertTrue(state()["isle"].queue.isEmpty())
            assertNull(state()["isle"].playing)
            assertTrue(state()["isle"].lines.last().stopped)
        }
        icon("发送").performClick()
        ui.runOnIdle { assertEquals("我想换一个问题", state()["isle"].lines.last().text) }
    }

    @Test fun selectedGroupQuoteKeepsSpeakerAndReturnsToTheSameMessage() {
        ui.runOnIdle { model.open("club") }
        val source = state()["club"].lines.last()
        ui.onNodeWithText(source.text).performScrollTo().performTouchInput { longClick() }
        val part = "封面就留给海面的光"
        val start = source.text.indexOf(part)
        icon("消息原文").performSemanticsAction(SemanticsActions.SetSelection) {
            assertTrue(it(start, start + part.length, false))
        }
        ui.onNode(hasText("引用选中内容") and hasText("已选 ${part.length} 字")).performScrollTo().performClick()
        val ref = source.origin(state()["club"].person, start)
        ui.runOnIdle {
            assertEquals(part, state()["club"].draft.quote)
            assertEquals(ref, state()["club"].draft.source)
        }
        ui.onNode(hasText("拾光") and hasContentDescription("查看原文")).assertIsDisplayed()
        input().performTextInput("这句具体怎么做")
        icon("发送").performClick()
        ui.runOnIdle { assertEquals(ref, state()["club"].lines.last { it.mine }.source) }
        icon("查看原文").performScrollTo().performClick()
        text(source.text).assertIsDisplayed()
        back()
        text("这句具体怎么做").assertIsDisplayed()
        icon("打开侧栏").assertIsDisplayed()
    }

    @Test fun quoteJumpsByIdAndBackRestoresReadingOffset() {
        val lines = List(96) { i -> Line(text = if (i == 4 || i == 51) "相同的一句话" else "原段落 $i") }
        val reply = Line(text = "引用前一条", mine = true, quote = lines[4].text,
            source = QuoteSource.Message(lines[4].id))
        ui.runOnIdle {
            model.update("leaf") { it.copy(lines = lines.take(72) + reply + lines.drop(72)) }
            model.open("leaf")
        }
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(70)
        val top = text("原段落 70").getUnclippedBoundsInRoot().top
        icon("查看原文").performClick()
        text("原段落 5").assertIsDisplayed()
        text("原段落 52").assertDoesNotExist()
        back()
        assertEquals(top, text("原段落 70").getUnclippedBoundsInRoot().top)
        text("引用前一条").assertIsDisplayed()
    }

    @Test fun selectedPhraseDeepInLongAnswerUsesTheExactOccurrence() {
        val phrase = "同一句话"
        val paragraphs = List(78) { i -> "**第 $i 段**\n这里有$phrase" }
        val answer = Line(text = paragraphs.joinToString("\n\n"))
        val offset = answer.text.indexOf(phrase, answer.text.indexOf("第 60 段"))
        val question = Line(text = "这一段呢", mine = true, quote = phrase,
            source = QuoteSource.Message(answer.id, start = offset))
        ui.runOnIdle {
            model.update("leaf") { it.copy(lines = listOf(answer, question)) }
            model.open("leaf")
        }
        icon("查看原文").performClick()
        // The combinedClickable parent merges the entire reply. Inspect individual paragraphs.
        fun paragraph(index: Int) = ui.onNodeWithText("第 $index 段", substring = true, useUnmergedTree = true)
        ui.waitUntil(5000) { paragraph(60).isDisplayed() }
        paragraph(0).assertIsNotDisplayed()
        back()
        text("这一段呢").assertIsDisplayed()
    }

    @Test fun missingSourceKeepsSnapshotAndDoesNotJumpToAnotherMessage() {
        val draft = Draft("问题", quote = "旧引用", source = QuoteSource.Message("deleted"))
        ui.runOnIdle { model.update { it.copy(draft = draft) } }
        icon("查看原文").performClick()
        text("原消息已不在当前对话中").assertIsDisplayed()
        text("旧引用").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(draft, state()["isle"].draft)
            assertTrue(model.visits.isEmpty())
        }
    }

    @Test fun smallHorizontalDragDoesNotDismissFocusedEditor() {
        input().performTextInput("还在输入")
        swipeChat(.60f, .51f, .36f)
        input().assertTextContains("还在输入").assertIsFocused()
        swipeChat(.35f, .44f, .36f)
        input().assertIsFocused()
        swipeChat(.82f, .12f, .36f)
        icon("收起详情").performClick()
        input().assertTextContains("还在输入").assertIsNotFocused()
    }

    private fun swipeChat(from: Float, to: Float, y: Float = .74f) {
        ui.onRoot().performTouchInput {
            swipe(Offset(width * from, height * y), Offset(width * to, height * y), 420)
        }
    }

    private fun hideKeyboard() {
        val ime = WindowInsetsCompat.Type.ime()
        ui.runOnIdle {
            val window = ui.activity.window
            WindowCompat.getInsetsController(window, window.decorView).hide(ime)
        }
        ui.waitUntil(5_000) {
            ui.runOnUiThread { ViewCompat.getRootWindowInsets(ui.activity.window.decorView)?.isVisible(ime) != true }
        }
        ui.waitForIdle()
    }

    private fun back() {
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitForIdle()
    }

    @Test fun activeBotMovingToTheTopIsFullyVisibleWhenOpeningTheDrawer() {
        val pin = "e".repeat(64)
        val bots = List(20) { "bot-$it" }
        val id = desktopContact(pin, bots.last())
        ui.runOnIdle { model.change { it.withDesktopBots(pin, bots) } }
        icon("打开侧栏").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(state().ordered.lastIndex)
        text(bots.last()).performClick()
        ui.runOnIdle {
            assertEquals(id, model.current)
            model.update(id) { it.copy(changed = now() + 1_000) }
            assertEquals(id, state().ordered.first().contact)
        }
        icon("打开侧栏").performClick()
        val active = ui.onNode(isSelected() and hasText(bots.last())).assertIsDisplayed()
        val bounds = active.fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.top >= text("对话").fetchSemanticsNode().boundsInRoot.bottom)
        assertEquals(active.fetchSemanticsNode().size.height.toFloat(), bounds.height, 1f)
    }

    @Test fun desktopActionsAndReplyStatisticsStayOutOfTheConversationByDefault() {
        val pin = "b".repeat(64)
        val id = desktopContact(pin, "reader")
        val work = DesktopWork(
            "answer", 1, 1, "done", "test", "test-phone", 1000, DesktopBody("问题"),
            finishedAtMs = 1800, reply = DesktopBody("完整回复", DesktopUsage(12, 15, 5, 0, 32)),
        )
        val stats = checkNotNull(work.statistics())
        ui.runOnIdle {
            model.change { state ->
                state.withDesktopBots(pin, listOf("reader")).update(id) { it.mergeDesktop(work) }
            }
            model.open(id)
        }
        icon("桌面工具").performClick()
        text("桌面历史记录").assertIsDisplayed()
        text("照片").assertDoesNotExist()
        text("桌面连接").performClick()
        text("命令行配对说明").performScrollTo().performClick()
        ui.onNodeWithText("wtbot-runtime pair", substring = true).assertExists()
        back()
        text(stats).assertDoesNotExist()
        text("完整回复").performTouchInput { longClick() }
        text("回复统计").performScrollTo().assertIsDisplayed()
        text(stats).assertExists()
        ui.onNodeWithText("输入 12 · 输出 15", substring = true).assertExists()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) { ui.onAllNodesWithText("回复统计").fetchSemanticsNodes().isEmpty() }
        icon("打开侧栏").performClick()
        text("设置").performClick()
        icon("显示回复统计").performScrollTo().assertIsOff().performClick()
        icon("显示回复统计").assertIsOn()
        back()
        back()
        text(stats).assertIsDisplayed()
        ui.runOnIdle { assertTrue(state().showReplyStats) }
    }

    @Test fun swipeForDetailsAndBackPreservesReadingPositionAndDraft() {
        ui.runOnIdle {
            model.update("leaf") { it.copy(
                lines = List(90) { i -> Line(text = "在读第 $i 段") },
                draft = Draft("留在原处"),
            ) }
            model.open("leaf")
        }
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(37)
        val line = text("在读第 37 段")
        val top = line.getUnclippedBoundsInRoot().top
        swipeChat(.86f, .13f)
        text("对话详情").assertIsDisplayed()
        text("知页").assertIsDisplayed()
        text("对话").assertDoesNotExist()
        swipeChat(.23f, .93f)
        input().assertTextContains("留在原处")
        assertEquals(top, line.getUnclippedBoundsInRoot().top)
        swipeChat(.80f, .15f)
        text("对话详情").assertIsDisplayed()
        ui.onRoot().performTouchInput { click(Offset(width * .07f, height * .55f)) }
        input().assertTextContains("留在原处")
        assertEquals(top, line.getUnclippedBoundsInRoot().top)
    }

    @Test fun headerAndMoreOpenSameDrawerAndBackUnwindsOneLevelAtATime() {
        text("小屿").performClick()
        icon("收起详情").assertIsDisplayed()
        text("记忆").performScrollTo().performClick()
        text("仅在「小屿」中使用。").assertExists()
        ui.activityRule.scenario.recreate()
        ui.waitForIdle()
        back()
        text("对话详情").assertIsDisplayed()
        back()
        input().assertIsDisplayed()
        icon("对话详情").performClick()
        text("日常搭档").assertIsDisplayed()
        icon("收起详情").performClick()
        input().assertIsDisplayed()
    }

    @Test fun tappingAboveTheScaledChatDismissesEitherDrawer() {
        val top = ui.runOnUiThread {
            val view = ui.activity.window.decorView
            checkNotNull(ViewCompat.getRootWindowInsets(view))
                .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()).top
        }
        // Just inside the safe area, above the card's rounded top edge.
        fun tapGap(x: Float) = ui.onRoot().performTouchInput { click(Offset(width * x, top + 2f)) }

        icon("打开侧栏").performClick()
        text("对话").assertIsDisplayed()
        tapGap(.93f)
        input().assertIsDisplayed()
        icon("对话详情").performClick()
        text("对话详情").assertIsDisplayed()
        tapGap(.07f)
        input().assertIsDisplayed()
    }

    @Test fun dragReversalCancellationAndOvershootNeverCrossDrawers() {
        ui.onRoot().performTouchInput {
            val start = Offset(width * .84f, height * .68f)
            down(start)
            moveTo(Offset(width * .21f, start.y), 160)
            moveTo(start, 200)
            up()
        }
        input().assertIsDisplayed()
        swipeChat(.88f, .12f)
        text("对话详情").assertIsDisplayed()
        ui.onRoot().performTouchInput {
            down(Offset(width * .24f, height * .50f))
            moveTo(Offset(width * .83f, height * .50f), 180)
            cancel()
        }
        text("对话详情").assertIsDisplayed()
        swipeChat(.035f, .97f)
        input().assertIsDisplayed()
        swipeChat(.16f, .92f)
        text("对话").assertIsDisplayed()
        swipeChat(.97f, .035f)
        input().assertIsDisplayed()
        text("对话详情").assertDoesNotExist()
    }

    @Test fun longPressedContactOpensTheirOwnDetailsAndApprovalHistory() {
        icon("打开侧栏").performClick()
        text("知页").performTouchInput { longClick() }
        text("对话详情").performClick()
        text("读书与笔记").assertIsDisplayed()
        text("授权与记录").performScrollTo().performClick()
        text("将读图方法追加到「研读笔记」").assertExists()
        text("分享「海岸相册 · 第一版」").assertDoesNotExist()
        back()
        icon("收起详情").performClick()
        ui.runOnIdle { assertEquals("leaf", model.current) }
    }

    @Test fun codeTableAndComposerKeepHorizontalGesturesEvenAtTheirLimits() {
        ui.runOnIdle { model.open("code") }
        val scroll = SemanticsProperties.HorizontalScrollAxisRange
        val blocks = ui.onAllNodes(SemanticsMatcher.keyIsDefined(scroll), useUnmergedTree = true)
        for (index in 0..1) {
            val block = blocks[index].performScrollTo()
            fun offset() = block.fetchSemanticsNode().config[scroll].value()
            assertEquals(0f, offset(), 1f)
            block.performTouchInput { swipeRight() }
            input().assertIsDisplayed()
            block.performTouchInput { swipeLeft() }
            assertTrue(offset() > 0f)
            repeat(2) { block.performTouchInput { swipeLeft() } }
            input().assertIsDisplayed()
            repeat(3) { block.performTouchInput { swipeRight() } }
            assertEquals(0f, offset(), 1f)
            input().assertIsDisplayed()
        }
        input().performTouchInput { swipeLeft() }
        input().performTouchInput { swipeRight() }
        input().assertIsDisplayed()
        text("对话详情").assertDoesNotExist()
        text("对话").assertDoesNotExist()
    }

    @Test fun attachmentStripAndVerticalReadingDoNotMoveEitherDrawer() {
        val files = (1..3).map { Attachment("draft-$it", "附件$it.txt", "text/plain", 10) }
        ui.runOnIdle {
            model.update("leaf") { it.copy(
                lines = List(80) { i -> Line(text = "长页第 $i 条") },
                draft = Draft(files = files),
            ) }
            model.open("leaf")
        }
        val strip = ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
            useUnmergedTree = true)
        strip.performTouchInput { swipeRight() }
        text("附件1.txt").assertIsDisplayed()
        repeat(3) { strip.performTouchInput { swipeLeft() } }
        text("附件3.txt").assertIsDisplayed()
        ui.onNode(hasScrollToIndexAction()).performTouchInput {
            swipe(Offset(width * .43f, height * .18f), Offset(width * .52f, height * .87f), 530)
        }
        icon("回到最新").assertIsDisplayed()
        input().assertIsDisplayed()
        ui.runOnIdle { assertEquals(files, state()["leaf"].draft.files) }
    }

    @Test fun drawerCanReverseAndTableKeepsItsOwnGestures() {
        swipeChat(.16f, .91f)
        text("对话").assertIsDisplayed()
        ui.onRoot().performTouchInput {
            val start = Offset(width * .78f, height * .55f)
            down(start)
            moveTo(Offset(width * .20f, start.y), 160)
            moveTo(start, 220)
            up()
        }
        text("对话").assertIsDisplayed()
        text("阿栈").performScrollTo().performClick()
        text("版本").performScrollTo().performTouchInput { swipeLeft() }
        ui.onNode(hasScrollToIndexAction()).assertExists()
        text("对话").assertDoesNotExist()
        icon("展开表格").performScrollTo().performClick()
        icon("复制全部").assertIsDisplayed()
        icon("返回").performClick()
        icon("展开代码").performScrollTo().performClick()
        text("取消换行").performClick()
        text("自动换行").assertIsDisplayed()
    }
}
