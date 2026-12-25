package dev.wthor.wtbot

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.abs
import kotlinx.coroutines.delay

sealed interface Page {
    data object Settings : Page
    data object Desktop : Page
    class BotEditor(val pin: String, val deviceId: String, val bot: String? = null, editAvatar: Boolean = false) : Page {
        // Keep edits through recreation, without serializing private instructions with chat history.
        internal var draft by mutableStateOf<BotDraft?>(null)
        internal var avatarMenu by mutableStateOf(editAvatar)
        internal var photo by mutableStateOf<AvatarPhoto?>(null)
        internal var cropSource by mutableStateOf<android.graphics.Bitmap?>(null)
    }
    data class Archive(val contact: String) : Page
    data object Memory : Page
    data object Library : Page
    data class Confirmations(val contact: String? = null) : Page
    // Each search level owns its query and scroll, including while reading a match.
    class Directory(val sharing: Boolean = false, val contact: String? = null, initial: String = "") : Page {
        var query by mutableStateOf(initial)
        val list = LazyListState()
        var focusOnOpen = !sharing && initial.isEmpty()
    }
    data class Article(val version: Int, val stop: Int = -1) : Page
    data class Block(val body: String, val isCode: Boolean, val source: QuoteSource.Message?) : Page
    data class Preview(val item: Attachment, val page: Int = 0) : Page
    data object Share : Page
}

sealed interface Sheet {
    data class Add(val onMention: (String) -> Unit) : Sheet
    data object Extras : Sheet
    data object DesktopTools : Sheet
    data class Mention(val onMention: (String) -> Unit) : Sheet
    data class Manage(val id: String) : Sheet
    data class Actions(val line: Line) : Sheet
    class EditQueued(val contact: String, val pending: Pending) : Sheet {
        var text by mutableStateOf(pending.draft.text)
    }
    data class ChangeRequest(val id: String) : Sheet
    data class EditMemory(val note: Memory) : Sheet
    data object Drafts : Sheet
    data class Confirm(val title: String, val message: String, val button: String, val confirm: () -> Unit) : Sheet
}

// A temporary visit can return to a result list, a group, or a particular place in a chat.
data class ChatLocation(
    val contact: String,
    val anchor: Anchor,
    val pane: ChatPane,
    val pages: List<Page>,
)

data class ChatJump(val contact: String, val anchor: Anchor, val highlight: Boolean, val range: TextRange? = null)

class Nav(val model: ChatModel, val context: Context, val drawer: DrawerMotion, val unfocus: () -> Unit) {
    var pages: List<Page>
        get() = model.pages
        private set(value) { model.pages = value }
    private var transientSheet by mutableStateOf<Sheet?>(null)
    var sheet: Sheet?
        get() = model.queueEditor ?: transientSheet
        set(value) {
            // Navigation may interrupt editing. Leave that item held until
            // the user explicitly saves, cancels or removes it.
            model.queueEditor = value as? Sheet.EditQueued
            transientSheet = value.takeUnless { it is Sheet.EditQueued }
        }
    var focusInput by mutableIntStateOf(0)
    val visiting get() = model.visits.isNotEmpty()
    val localFiles = LocalFiles(context)

    fun slide(pane: ChatPane) {
        unfocus()
        drawer.slide(pane)
    }

    fun go(page: Page) {
        unfocus()
        sheet = null
        // Reopening Android's share target must not stack previews for the same pending draft.
        val existing = pages.indexOf(page)
        pages = if (existing < 0) pages + page else pages.take(existing + 1)
    }

    fun back() {
        unfocus()
        if (pages.isNotEmpty()) {
            pages = pages.dropLast(1)
            return
        }
        val origin = model.visits.lastOrNull() ?: return
        model.visits = model.visits.dropLast(1)
        model.open(origin.contact)
        model.jump = if (model.workspace.value?.get(origin.contact)?.lines.isNullOrEmpty()) null
            else ChatJump(origin.contact, origin.anchor, highlight = false)
        pages = origin.pages
        drawer.slide(origin.pane)
    }

    private fun closeOverlays(pane: ChatPane = ChatPane.Chat) {
        sheet = null
        pages = emptyList()
        slide(pane)
    }

    // Choosing a chat in the drawer is a new root. Do not replay previous switches on Back.
    fun show(contact: String, pane: ChatPane = ChatPane.Chat) {
        model.visits = emptyList()
        model.jump = null
        model.open(contact)
        closeOverlays(pane)
    }

    fun visit(contact: String, message: String? = null, excerpt: String = "", offset: Int? = null) {
        val state = model.workspace.value ?: return
        val origin = model.current
        model.visits = model.visits + ChatLocation(origin, state[origin].anchor, drawer.target, pages)
        model.jump = message?.let { id ->
            val text = state[contact].lines.firstOrNull { it.id == id }?.text.orEmpty()
            val start = offset ?: text.indexOf(excerpt, ignoreCase = true)
            val range = if (excerpt.isNotBlank() && start >= 0 && excerpt.length < text.length &&
                text.startsWith(excerpt, start, ignoreCase = true)) TextRange(start, start + excerpt.length) else null
            ChatJump(contact, Anchor(id), highlight = true, range = range)
        }
        model.open(contact)
        closeOverlays()
    }

    fun quote(text: String, source: QuoteSource?) {
        if (model.workspace.value?.get(model.current)?.desktop != null) {
            model.notice = "桌面私聊暂不支持引用，请复制所需文字。"
            sheet = null
            return
        }
        model.draft(model.current) { it.copy(quote = text, source = source) }
        closeOverlays()
        focusInput++
    }

    fun openSource(source: QuoteSource, excerpt: String) {
        val chat = model.workspace.value?.get(model.current) ?: return
        sheet = null
        when (source) {
            is QuoteSource.Message -> {
                if (chat.lines.any { it.id == source.id }) visit(chat.contact, source.id, excerpt, source.start)
                else model.notice = "原消息已不在当前对话中"
            }
            is QuoteSource.File -> {
                val item = chat.attachment(source.key)
                if (item != null && localFiles.path(item).isFile) go(Page.Preview(item, source.page))
                else model.notice = "原附件已不在当前对话中"
            }
            is QuoteSource.Route -> go(Page.Article(source.version, source.stop))
        }
    }

    fun share(text: String) {
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }, "分享"))
    }

    fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("WT-Bot", text))
        if (android.os.Build.VERSION.SDK_INT < 33) model.notice = "已复制"
    }
}

val LocalNav = staticCompositionLocalOf<Nav> { error("Missing navigation") }

@Composable
fun BotApp(model: ChatModel) {
    val data by model.workspace.collectAsStateWithLifecycle()
    val state = data
    val context = LocalContext.current
    val drawer = rememberDrawerMotion(rememberCoroutineScope())
    val focus = LocalFocusManager.current
    val nav = remember(model, drawer) { Nav(model, context, drawer) { focus.clearFocus() } }
    BotTheme(state?.appearance ?: Appearance.System, state?.font ?: 17) {
        val light = Paper.luminance() > .5f
        SideEffect {
            (context as? Activity)?.window?.let { window ->
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = light
                    isAppearanceLightNavigationBars = light
                }
            }
        }
        CompositionLocalProvider(LocalNav provides nav) {
            Box(Modifier.fillMaxSize().background(Paper).safeDrawingPadding().clipToBounds()) {
                if (state != null) {
                    val chat = state.chats[model.current] ?: state[state.active]
                    LaunchedEffect(model.shareRequested) {
                        if (model.shareRequested) {
                            nav.go(Page.Share)
                            model.shareRequested = false
                        }
                    }
                    val top = nav.pages.lastOrNull()
                    Box(if (top != null) Modifier.clearAndSetSemantics {} else Modifier) {
                        SlidingChat(state, chat)
                    }
                    if (top != null) {
                        BackHandler { nav.back() }
                        Box(Modifier.fillMaxSize().background(Paper).clickable(
                            interactionSource = null, indication = null, onClick = nav.unfocus,
                        ), contentAlignment = Alignment.TopCenter) {
                            Box(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                                when (top) {
                                    Page.Settings -> SettingsPage(state)
                                    Page.Desktop -> DesktopPage(state)
                                    is Page.BotEditor -> BotEditorPage(top)
                                    is Page.Archive -> ArchivePage(state[top.contact])
                                    Page.Memory -> MemoriesPage(state, chat)
                                    Page.Library -> LibraryPage(chat)
                                    is Page.Confirmations -> ApprovalPage(state, top.contact)
                                    is Page.Directory -> DirectoryPage(state, top)
                                    is Page.Article -> GuidePage(top.version, top.stop)
                                    is Page.Block -> BlockPage(top)
                                    is Page.Preview -> PreviewPage(top.item, top.page)
                                    Page.Share -> SharePage(state)
                                }
                            }
                        }
                    }
                    Sheets(state, chat)
                }
                if (model.importing) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter), color = Tint)
                model.notice?.let { text ->
                    LaunchedEffect(text) { delay(2700); model.notice = null }
                    Box(Modifier.align(Alignment.BottomCenter).padding(20.dp)
                        .clip(RoundedCornerShape(16.dp)).background(Ink).clickable { model.notice = null }.padding(16.dp, 10.dp)) {
                        Label(text, color = Paper)
                    }
                }
                model.issue?.let { text ->
                    AlertDialog(onDismissRequest = {}, title = { Text("本机存储") }, text = { Text(text) },
                        confirmButton = { TextButton(onClick = { if (state == null) model.load() else model.retrySave() }) { Text("重试") } })
                }
            }
        }
    }
}

@Composable
private fun SlidingChat(state: Workspace, chat: Conversation) {
    val nav = LocalNav.current
    val drawer = nav.drawer
    val radius = 24.dp
    val edge = Ink.copy(alpha = if (Paper.luminance() < .5f) .16f else .055f)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val height = maxHeight
        val width = (maxWidth * .85f).coerceAtMost(366.dp)
        val distance = with(LocalDensity.current) { width.toPx() }
        val visible by remember(drawer) { derivedStateOf { ChatPane.visible(drawer.fraction) } }
        val exposed = visible != ChatPane.Chat
        val onTop = nav.pages.isEmpty() && nav.sheet == null
        BackHandler(onTop && (exposed || nav.visiting)) {
            if (exposed) nav.slide(ChatPane.Chat) else nav.back()
        }
        // A drag that springs back must leave the editor and keyboard alone.
        LaunchedEffect(drawer.target) { if (drawer.target != ChatPane.Chat) nav.unfocus() }
        Box(Modifier.fillMaxSize().slideDrawer(drawer, distance, onTop)) {
            var prepared by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { withFrameNanos { }; prepared = true }
            // Both drawers live behind the chat. Read the changing fraction only in graphicsLayer.
            if (exposed || prepared) {
                fun panel(side: ChatPane, title: String): Modifier {
                    val left = side == ChatPane.Conversations
                    val active = side == visible
                    return Modifier.align(if (left) AbsoluteAlignment.TopLeft else AbsoluteAlignment.TopRight)
                        .width(width).fillMaxHeight()
                        .then(if (active) Modifier.semantics { paneTitle = title } else Modifier.clearAndSetSemantics {})
                        .graphicsLayer {
                            val sign = side.position
                            val amount = drawer.fraction * sign
                            translationX = if (amount > 0) sign * (amount - 1f) * distance * .19f else -sign * distance
                            alpha = if (amount > 0) 1f else 0f
                        }
                }
                Box(panel(ChatPane.Conversations, "对话")) { DrawerContents(state, chat, height) }
                Box(panel(ChatPane.Details, "对话详情")) {
                    // Switching to a group member should not replace the profile during dismissal.
                    val showingDetails = visible == ChatPane.Details
                    val owner = remember(showingDetails) { chat.contact }
                    val details = if (showingDetails) state[owner] else chat
                    key(details.contact) { DetailsDrawer(state, details, showingDetails, height) }
                }
            }
            Box(Modifier.fillMaxSize().graphicsLayer {
                val offset = drawer.fraction
                val reveal = abs(offset)
                translationX = offset * distance
                // Scale from the exposed edge so it stays under the finger on either side.
                transformOrigin = TransformOrigin(if (offset >= 0f) 0f else 1f, .5f)
                scaleX = 1f - .03f * reveal
                scaleY = scaleX
                // An ambient shadow stays soft at the system bar boundaries.
                shadowElevation = 8.dp.toPx() * reveal
                spotShadowColor = Color.Transparent
                clip = reveal > 0f
                if (clip) shape = RoundedCornerShape(radius * reveal)
            }.background(Paper), contentAlignment = Alignment.TopCenter) {
                Box(Modifier.widthIn(max = 760.dp).fillMaxSize().then(if (exposed) Modifier.clearAndSetSemantics {} else Modifier)) {
                    key(chat.contact) { ChatScreen(state, chat) }
                }
                if (exposed) {
                    // Only the inner half of the stroke survives the card clip.
                    Spacer(Modifier.matchParentSize().drawBehind {
                        val reveal = abs(drawer.fraction)
                        drawRoundRect(edge, cornerRadius = CornerRadius(radius.toPx() * reveal),
                            style = Stroke(1.5.dp.toPx()), alpha = reveal)
                    })
                }
            }
            if (exposed) {
                // Keep the dismiss target full height, including the gaps above and below the card.
                val label = if (visible == ChatPane.Details) "收起详情" else "收起侧栏"
                Box(Modifier.fillMaxSize().graphicsLayer { translationX = drawer.fraction * distance }
                    .clickable(null, null, onClickLabel = label) { nav.slide(ChatPane.Chat) })
            }
        }
    }
}

@Composable
fun TopBar(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    val nav = LocalNav.current
    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Action(G.Back, "返回", 23) { if (onBack != null) onBack() else nav.back() }
        Label(title, Modifier.weight(1f).padding(start = 6.dp), Ink, 19, true, 1)
        actions()
    }
}
