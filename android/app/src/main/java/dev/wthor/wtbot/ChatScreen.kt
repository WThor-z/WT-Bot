package dev.wthor.wtbot

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun stamp(millis: Long): String {
    val time = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
    val today = LocalDate.now()
    val date = when (time.toLocalDate()) {
        today -> "今天"
        today.minusDays(1) -> "昨天"
        else -> time.format(DateTimeFormatter.ofPattern("M 月 d 日"))
    }
    val hour = time.format(DateTimeFormatter.ofPattern("HH:mm"))
    return "$date  $hour"
}

@Composable
fun ChatScreen(state: Workspace, chat: Conversation) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val extras = minOf(chat.queue.size * 52, 118) +
            (if (chat.draft.files.isEmpty()) 0 else 84) +
            (if (chat.draft.quote.isBlank()) 0 else 80) +
            (if (chat.savedDrafts.isNotEmpty()) 48 else 0) +
            (if (state.offline) 55 else 0)
        ChatLayout(state, chat, maxHeight < (268 + extras).dp, maxHeight < 190.dp)
    }
}

@Composable
private fun ChatLayout(state: Workspace, chat: Conversation, compact: Boolean, short: Boolean) {
    val nav = LocalNav.current
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().heightIn(min = if (short) 48.dp else 61.dp).padding(horizontal = 9.dp)) {
            Box(Modifier.align(Alignment.CenterStart)) {
                if (nav.visiting) Action(G.Back, "返回", 22) { nav.back() }
                else Action(G.Menu, "打开侧栏", 22) { nav.slide(ChatPane.Conversations) }
            }
            Row(Modifier.align(Alignment.Center).padding(horizontal = 55.dp).heightIn(min = 48.dp)
                .clip(CircleShape).clickable(onClickLabel = "查看对话详情") { nav.slide(ChatPane.Details) }.padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Avatar(chat.contact, 29)
                Label(chat.person.name, Modifier.weight(1f, fill = false), Ink, 18, true, 1)
                if (chat.person.group) Glyph(G.People, 16, Muted, "群聊")
            }
            Box(Modifier.align(Alignment.CenterEnd)) {
                Action(G.More, "对话详情", 22) { nav.slide(ChatPane.Details) }
            }
        }
        if (state.offline && !compact) {
            Row(Modifier.fillMaxWidth().background(Wash).clickable { nav.model.change { it.setOffline(false, now()) } }
                .padding(horizontal = 18.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Glyph(G.Network, 17, Muted)
                Label("已模拟断线，消息会保留在本机", Modifier.weight(1f), size = 13)
                Label("恢复连接", color = Tint, size = 13, strong = true)
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            // A landscape keyboard can leave only a few pixels between the header and composer.
            if (maxHeight >= 56.dp) {
                if (chat.lines.isEmpty()) EmptyChat(chat) else Messages(state, chat, maxHeight < 220.dp)
            }
        }
        Composer(chat, state.offline, compact, short)
    }
}

@Composable
private fun EmptyChat(chat: Conversation) {
    val nav = LocalNav.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Avatar(chat.contact, 78)
        Spacer(Modifier.height(15.dp))
        Label(chat.person.name, color = Ink, size = 24, strong = true)
        Label(chat.person.description, Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(32.dp))
        chat.person.starters.forEach { starter ->
            Box(Modifier.padding(bottom = 10.dp)) {
                Pill(starter) {
                    nav.model.draft(chat.contact) { it.copy(text = it.text + starter) }
                    nav.focusInput++
                }
            }
        }
    }
}

@Composable
private fun Messages(data: Workspace, chat: Conversation, tight: Boolean) {
    val nav = LocalNav.current
    val model = nav.model
    val scope = rememberCoroutineScope()
    val end = chat.lines.size + if (chat.playing != null) 1 else 0
    val start = remember { chat.lines.indexOfFirst { it.id == chat.anchor.message } }
    // The per-contact anchor owns restoration. Saving a second pixel index via rememberSaveable
    // would put readers at the previous top line after a font or orientation change.
    val list = remember {
        LazyListState(if (start < 0) end else start, if (start < 0) 0 else chat.anchor.offset)
    }
    var follow by remember { mutableStateOf(start < 0) }
    val latestEnd by rememberUpdatedState(end)
    val latestChat by rememberUpdatedState(chat)
    var lastRequest by remember { mutableIntStateOf(model.scrollRequest) }
    fun saveAnchor() {
        val item = latestChat.lines.getOrNull(list.firstVisibleItemIndex)
        val anchor = if (follow || item == null || !list.canScrollForward) Anchor()
            else Anchor(item.id, list.firstVisibleItemScrollOffset)
        if (anchor != latestChat.anchor) model.update(chat.contact) { it.copy(anchor = anchor) }
    }

    LaunchedEffect(list) {
        var scrolled = false
        snapshotFlow { list.isScrollInProgress }.collect { moving ->
            if (moving) {
                scrolled = true
                follow = false
            } else if (scrolled) {
                scrolled = false
                follow = !list.canScrollForward
                saveAnchor()
            }
        }
    }
    DisposableEffect(list) { onDispose { saveAnchor() } }
    LaunchedEffect(list) {
        // Keep the bottom visible as text grows or the keyboard moves, until the reader scrolls.
        snapshotFlow {
            follow && !list.isScrollInProgress && list.canScrollForward &&
                list.layoutInfo.totalItemsCount > 0 && model.jump == null
        }.collect { if (it) list.scrollToItem(latestEnd) }
    }
    LaunchedEffect(model.scrollRequest) {
        if (lastRequest != model.scrollRequest) {
            lastRequest = model.scrollRequest
            list.scrollToItem(latestEnd)
            follow = true
        }
    }
    var highlight by remember { mutableStateOf<ChatJump?>(null) }
    LaunchedEffect(highlight) {
        if (highlight != null) { delay(1800); highlight = null }
    }
    LaunchedEffect(model.jump) {
        val target = model.jump?.takeIf { it.contact == chat.contact } ?: return@LaunchedEffect
        val index = latestChat.lines.indexOfFirst { it.id == target.anchor.message }
        follow = false
        if (index >= 0) list.scrollToItem(index, target.anchor.offset)
        else list.scrollToItem(latestEnd)
        follow = !list.canScrollForward
        saveAnchor()
        highlight = target.takeIf { it.highlight && index >= 0 }
        model.jump = null
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = list, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 22.dp, vertical = if (tight) 8.dp else 22.dp)) {
            itemsIndexed(chat.lines, key = { _, it -> it.id }, contentType = { _, it -> if (it.mine) "user" else "bot" }) { i, line ->
                if (i > 0 && line.time - chat.lines[i - 1].time >= 10_800_000) {
                    Box(Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 21.dp), contentAlignment = Alignment.Center) {
                        Label(stamp(line.time), size = 12)
                    }
                }
                val match = highlight?.takeIf { it.anchor.message == line.id }
                val glow by animateColorAsState(if (match != null) Tint.copy(.14f) else Color.Transparent, label = "搜索结果")
                Column(Modifier.fillMaxWidth().background(glow, RoundedCornerShape(16.dp))) {
                    if (line.mine) UserLine(line, match) else BotLine(line, chat, data, match)
                }
                Spacer(Modifier.height(if (tight && i == chat.lines.lastIndex) 6.dp else if (line.mine) 23.dp else 30.dp))
            }
            chat.playing?.let { playback ->
                item(key = playback.line.id, contentType = "bot") {
                    Streaming(playback, chat, tight)
                }
            }
            item(key = "bottom") { Spacer(Modifier.height(6.dp)) }
        }
        val away by remember { derivedStateOf { !follow && list.canScrollForward && !list.isScrollInProgress } }
        AnimatedVisibility(away, Modifier.align(Alignment.BottomCenter).padding(10.dp), enter = fadeIn(), exit = fadeOut()) {
            Row(Modifier.shadow(5.dp, CircleShape).background(Paper).clickable {
                scope.launch {
                    list.scrollToItem(latestEnd)
                    follow = true
                }
            }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(G.Bottom, 19, Ink, "回到最新")
                if (chat.playing != null) Label("  正在回复", color = Ink, size = 13)
            }
        }
    }
}

@Composable
private fun UserLine(line: Line, match: ChatJump?) {
    val nav = LocalNav.current
    val size = LocalChatSize.current
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Column(Modifier.fillMaxWidth(.88f), horizontalAlignment = Alignment.End) {
            line.files.forEach { item ->
                if (item.imageRatio != null) Photo(item)
                else FileChip(item) { nav.go(Page.Preview(item)) }
                Spacer(Modifier.height(6.dp))
            }
            if (line.text.isNotEmpty() || line.quote.isNotEmpty()) {
                Column(Modifier.clip(RoundedCornerShape(21.dp, 21.dp, 7.dp, 21.dp)).background(Mist)
                    .combinedClickable(onClick = { nav.unfocus() }, onLongClickLabel = "消息操作",
                        onLongClick = { nav.sheet = Sheet.Actions(line) }).padding(horizontal = 17.dp, vertical = 11.dp)) {
                    if (line.quote.isNotEmpty()) {
                        Quote(line.quote, line.source)
                        Spacer(Modifier.height(6.dp))
                    }
                    if (line.text.isNotEmpty()) MessageText(
                        AnnotatedString(line.text), size, size + 9, match?.range,
                    )
                }
            }
        }
    }
}

@Composable
private fun Quote(text: String, source: QuoteSource?, modifier: Modifier = Modifier, lines: Int = 3) {
    val nav = LocalNav.current
    val speaker = (source as? QuoteSource.Message)?.speaker.orEmpty()
    val link = if (source == null) Modifier else Modifier.clip(RoundedCornerShape(6.dp))
        .clickable(onClickLabel = "查看原文") { nav.openSource(source, text) }
    Row(modifier.then(link).height(IntrinsicSize.Min).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(Tint.copy(.65f), CircleShape))
        Column(Modifier.weight(1f, fill = false)) {
            if (speaker.isNotEmpty()) Label(speaker, color = Tint, size = 13, strong = true, lines = 1)
            Label(text, lines = lines)
        }
        if (source != null) Glyph(G.Open, 14, Muted, "查看原文")
    }
}

@Composable
private fun Author(chat: Conversation, line: Line) {
    if (!chat.person.group) return
    val id = line.author.ifBlank { chat.contact }
    val nav = LocalNav.current
    val person = contacts.getValue(id)
    Row(Modifier.padding(bottom = 8.dp).clip(CircleShape)
        .clickable(enabled = id in chat.person.members, onClickLabel = "打开与${person.name}的私聊") { nav.visit(id) }
        .heightIn(min = 32.dp).padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Avatar(id, 25)
        Label(person.name, color = Ink, size = 15, strong = true)
    }
}

@Composable
private fun BotLine(line: Line, chat: Conversation, state: Workspace, match: ChatJump?) {
    val nav = LocalNav.current
    Author(chat, line)
    if (line.text.isNotEmpty()) {
        Box(Modifier.fillMaxWidth().combinedClickable(
            onClick = nav.unfocus, onLongClickLabel = "消息操作", onLongClick = { nav.sheet = Sheet.Actions(line) },
        )) { RichText(line.text, line.origin(chat.person), match?.range) }
    }
    if (line.guide > 0) {
        Spacer(Modifier.height(17.dp))
        GuideCard(line.guide) { nav.sheet = Sheet.Actions(line) }
    }
    if (line.stopped) Label("已停止生成", Modifier.padding(top = 6.dp), size = 13)
    if (line.approval.isNotEmpty()) {
        state.approvals.find { it.id == line.approval }?.let {
            Spacer(Modifier.height(12.dp))
            ApprovalCard(it, state, false)
        }
    }
}

@Composable
fun GuideCard(version: Int, onLongClick: (() -> Unit)? = null) {
    val nav = LocalNav.current
    Box(Modifier.fillMaxWidth().aspectRatio(2.12f).clip(RoundedCornerShape(19.dp)).combinedClickable(
        onClickLabel = "打开路线", onClick = { nav.go(Page.Article(version)) },
        onLongClickLabel = "消息操作", onLongClick = onLongClick,
    )) {
        Image(nav.model.cover, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            .46f to Color.Transparent, 1f to Color(0x990F191B),
        )))
        Row(Modifier.align(Alignment.BottomStart).padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(Guide.title, Modifier.weight(1f), Color.White, fontSize = 18.sp,
                fontWeight = FontWeight.Medium, letterSpacing = 1.sp, maxLines = 1,
                style = TextStyle(shadow = Shadow(Color.Black.copy(.22f), blurRadius = 5f)))
            Glyph(G.Open, 20, Color.White, "打开路线")
        }
    }
}

@Composable
private fun Streaming(playback: Playback, chat: Conversation, tight: Boolean) {
    val text by produceState(playback.visible(now()), playback) {
        while (playback.frozenAt == null && value != playback.line.text) {
            value = playback.visible(now())
            delay(56)
        }
    }
    Author(chat, playback.line)
    if (text.isEmpty()) Label(if (playback.frozenAt != null) "等待恢复连接" else "正在整理…")
    else RichText(text, playback.line.origin(chat.person))
    Spacer(Modifier.height(if (tight) 6.dp else 30.dp))
}

@Composable
fun WaitingRows(chat: Conversation, offline: Boolean) {
    val nav = LocalNav.current
    val model = nav.model
    if (chat.queue.isNotEmpty()) {
        Column(Modifier.padding(bottom = 8.dp).heightIn(max = 118.dp).verticalScroll(rememberScrollState())) {
            chat.queue.forEach { item ->
                Row(Modifier.fillMaxWidth().padding(bottom = 3.dp).clip(RoundedCornerShape(16.dp)).background(Wash)
                    .padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Glyph(G.Clock, 16, Muted)
                    Label((if (offline) "待发送" else "接着答") + " · " + item.draft.summary,
                        Modifier.padding(horizontal = 8.dp).weight(1f), Ink, lines = 1)
                    Action(G.Edit, "编辑排队消息", 18, Muted, 42) {
                        model.hold(item.id)
                        nav.sheet = Sheet.EditQueued(item)
                    }
                    Action(G.Close, "撤回排队消息", 17, Muted, 42) {
                        model.update(chat.contact) { it.copy(queue = it.queue - item) }
                        model.notice = "已从本机队列撤回"
                    }
                }
            }
        }
    }
}

@Composable
fun DraftExtras(chat: Conversation) {
    val nav = LocalNav.current
    val model = nav.model
    val draft = chat.draft
    if (chat.savedDrafts.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).clip(RoundedCornerShape(14.dp))
            .clickable { nav.unfocus(); nav.sheet = Sheet.Drafts }.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Label("另有 ${chat.savedDrafts.size} 份旧草稿", Modifier.weight(1f), Tint)
            Glyph(G.Next, 14, Tint)
        }
    }
    if (draft.quote.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(16.dp))
            .background(Wash).padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Quote(draft.quote, draft.source, Modifier.weight(1f).padding(vertical = 6.dp), lines = 2)
            Action(G.Close, "取消引用", 16, Muted, 40) { model.draft(chat.contact) { it.copy(quote = "", source = null) } }
        }
    }
    if (draft.files.isNotEmpty()) {
        Row(Modifier.keepHorizontalGestures().horizontalScroll(rememberScrollState()).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            draft.files.forEach { file ->
                Box(Modifier.width(225.dp)) {
                    FileChip(file, onDelete = { model.draft(chat.contact) { it.copy(files = it.files - file) } }) {
                        nav.go(Page.Preview(file))
                    }
                }
            }
        }
    }
}
