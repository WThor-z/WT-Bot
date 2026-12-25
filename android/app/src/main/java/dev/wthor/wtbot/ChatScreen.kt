package dev.wthor.wtbot

import androidx.compose.animation.*
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
        val extras = (if (chat.queue.isNotEmpty()) 52 else 0) +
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
                Avatar(chat, 29)
                Label(chat.person.name, Modifier.weight(1f, fill = false), Ink, 18, true, 1)
                if (chat.person.group) Glyph(G.People, 16, Muted, "群聊")
                if (chat.desktop != null) {
                    val status = nav.model.desktop.status(chat.desktop.pin, state.offline, chat.contact)
                    val color = when (status) {
                        DesktopStatus.Connected -> Tint
                        DesktopStatus.Connecting, DesktopStatus.Reconnecting, DesktopStatus.Offline -> Muted
                        else -> Danger
                    }
                    Row(Modifier.clip(CircleShape).clickable { nav.go(Page.Desktop) }
                        .semantics { contentDescription = "桌面连接，${status.label}" }.padding(vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.size(6.dp).background(color, CircleShape))
                        Label(if (status == DesktopStatus.Connected) "桌面" else status.label, color = color, size = 12, lines = 1)
                    }
                }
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
                Label("已离线，待发消息保留在本机", Modifier.weight(1f), size = 13)
                Label("恢复连接", color = Tint, size = 13, strong = true)
            }
        }
        if (chat.desktop != null && !state.offline && !short) DesktopNotice(chat)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            // A landscape keyboard can leave only a few pixels between the header and composer.
            if (maxHeight >= 56.dp) {
                val shown = nav.model.desktop.present(chat)
                if (shown.lines.isEmpty()) EmptyChat(shown) else Messages(state, shown, maxHeight < 220.dp)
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
        Avatar(chat, 78)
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
    val start = remember { chat.visibleIndex(chat.anchor.message) }
    // The per-contact anchor owns restoration. Saving a second pixel index via rememberSaveable
    // would put readers at the previous top line after a font or orientation change.
    val list = remember {
        LazyListState(if (start < 0) end else start, if (start < 0) 0 else chat.anchor.offset)
    }
    var follow by remember { mutableStateOf(start < 0) }
    val latestEnd by rememberUpdatedState(end)
    val latestChat by rememberUpdatedState(chat)
    val keys = remember(chat.desktop?.works, chat.desktop?.outgoing) { chat.desktop?.messageKeys().orEmpty() }
    var lastRequest by remember { mutableIntStateOf(model.scrollRequest) }
    fun saveAnchor() {
        val item = latestChat.visibleLine(list.firstVisibleItemIndex)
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
        // The list can publish canScrollForward during measurement. Request the next layout
        // instead of forcing a second measure from inside that notification.
        snapshotFlow {
            if (follow && !list.isScrollInProgress && list.canScrollForward &&
                list.layoutInfo.totalItemsCount > 0 && model.jump == null) latestEnd else null
        }.collect { endIndex -> endIndex?.let { list.requestScrollToItem(it) } }
    }
    LaunchedEffect(model.scrollRequest) {
        if (lastRequest != model.scrollRequest) {
            lastRequest = model.scrollRequest
            list.requestScrollToItem(latestEnd)
            follow = true
        }
    }
    var highlight by remember { mutableStateOf<ChatJump?>(null) }
    LaunchedEffect(highlight) {
        if (highlight != null) { delay(1800); highlight = null }
    }
    LaunchedEffect(model.jump) {
        val target = model.jump?.takeIf { it.contact == chat.contact } ?: return@LaunchedEffect
        val index = latestChat.visibleIndex(target.anchor.message)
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
            itemsIndexed(chat.lines, key = { _, it -> keys[it.id] ?: it.id }, contentType = { _, it -> if (it.mine) "user" else "bot" }) { i, line ->
                if (i > 0 && line.time - chat.lines[i - 1].time >= 10_800_000) {
                    Box(Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 21.dp), contentAlignment = Alignment.Center) {
                        Label(stamp(line.time), size = 12)
                    }
                }
                val match = highlight?.takeIf { it.anchor.message == line.id }
                val glow by animateColorAsState(if (match != null) Tint.copy(.14f) else Color.Transparent, label = "搜索结果")
                Column(Modifier.fillMaxWidth().background(glow, RoundedCornerShape(16.dp))) {
                    if (line.mine) UserLine(line, chat, match) else BotLine(line, chat, data, match)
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
                if (chat.playing != null || chat.desktop?.active != null) Label("  正在回复", color = Ink, size = 13)
            }
        }
    }
}

@Composable
private fun UserLine(line: Line, chat: Conversation, match: ChatJump?) {
    val nav = LocalNav.current
    val size = LocalChatSize.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (line.files.isNotEmpty()) Column(Modifier.fillMaxWidth(.88f), horizontalAlignment = Alignment.End) {
            line.files.forEach { item ->
                if (item.imageRatio != null) Photo(item)
                else FileChip(item) { nav.go(Page.Preview(item)) }
                Spacer(Modifier.height(6.dp))
            }
        }
        if (line.text.isNotEmpty() || line.quote.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(if (chat.desktop != null) 1f else .88f),
                horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                // Reserve the same gutter after receipt, so even long messages keep their wrapping.
                if (chat.desktop != null) {
                    val pending = chat.desktop.outgoing?.takeIf { it.lineId == line.id }
                    if (pending != null) DeliveryMark(chat, pending) else Spacer(Modifier.width(38.dp))
                }
                Column(Modifier.weight(1f, fill = false).clip(RoundedCornerShape(21.dp, 21.dp, 7.dp, 21.dp)).background(Mist)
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
private fun DeliveryMark(chat: Conversation, pending: Outgoing) {
    val nav = LocalNav.current
    val sync = nav.model.desktop
    val failed = sync.issue(chat.contact)
    val delayed by produceState(false, pending.requestId) {
        delay(600)
        value = true
    }
    val device = sync.device
    val same = device != null && device.pin == chat.desktop?.pin && device.deviceId == pending.deviceId
    Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
        when {
            !same && sync.busy -> Unit
            !same || sync.revoked -> Action(G.Alert, "查看连接问题", 19, Danger, 38) { nav.go(Page.Desktop) }
            failed != null -> Action(G.Alert, "重试发送", 20, Danger, 38) {
                sync.retryOutgoing(chat.contact, pending)
            }
            pending.stopRequested -> Glyph(G.Clock, 16, Muted, "正在撤回")
            delayed -> Glyph(G.Clock, 16, Muted, "等待桌面确认")
        }
    }
}

@Composable
private fun ReplyDots() {
    val size = LocalChatSize.current
    val height = with(LocalDensity.current) { (size + 9).sp.toDp() }
    val color = Tint
    val phase = rememberInfiniteTransition(label = "回复进度").animateFloat(
        0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "回复圆点",
    )
    Canvas(Modifier.height(height).width(44.dp).semantics { contentDescription = "正在回复" }) {
        repeat(3) { index ->
            val value = (1f - kotlin.math.abs((phase.value - .17f * index) * 3.2f - 1f)).coerceIn(0f, 1f)
            drawCircle(color.copy(alpha = .32f + .68f * value), 3.dp.toPx(),
                Offset((5 + index * 11).dp.toPx(), center.y - 3.dp.toPx() * value))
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
    if (line.text.isEmpty() && chat.desktop?.let {
            line.id == "${it.active?.workId}/reply" || line.id == "${it.outgoing?.lineId}/reply"
        } == true) ReplyDots()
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
    if (state.showReplyStats) chat.desktop?.let { desktop ->
        val work = remember(desktop.works, line.id) {
            desktop.works.firstOrNull { it.workId == line.id.removeSuffix("/reply") }
        }
        work?.statistics()?.let { Label(it, Modifier.padding(top = 6.dp), size = 12) }
    }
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
    if (text.isEmpty()) {
        if (playback.frozenAt != null) Label("等待恢复连接") else ReplyDots()
    }
    else RichText(text, playback.line.origin(chat.person))
    Spacer(Modifier.height(if (tight) 6.dp else 30.dp))
}

@Composable
fun WaitingRows(chat: Conversation, offline: Boolean, compact: Boolean = false) {
    val nav = LocalNav.current
    val model = nav.model
    val items = if (compact) chat.queue.take(1) else chat.queue
    if (items.isEmpty()) return
    val waiting = offline || chat.desktop?.let { desk ->
        model.desktop.status(desk.pin, offline, chat.contact) != DesktopStatus.Connected
    } == true
    val label = if (waiting) "待发送" else "接着答"
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach { item ->
            key(item.id) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (compact) Mist else Wash)
                    .padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    val count = chat.queue.size
                    Row(Modifier.weight(1f).heightIn(min = 42.dp).then(
                        if (!compact) Modifier else Modifier.clickable(onClickLabel = "查看排队消息") {
                            nav.unfocus()
                            nav.sheet = Sheet.Extras
                        }
                    ), verticalAlignment = Alignment.CenterVertically) {
                        Glyph(G.Clock, 15, Tint)
                        val status = if (item.held) "编辑中" else label
                        Label("$status · ${item.draft.summary}", Modifier.weight(1f)
                            .padding(horizontal = 7.dp, vertical = if (compact) 0.dp else 7.dp),
                            Ink, size = 13, lines = if (compact) 1 else 3)
                        if (compact && count > 1) Label("${count} 条", color = Tint, size = 13, strong = true)
                    }
                    Action(G.Edit, "编辑排队消息", 17, Muted, 42) {
                        // The row may have been submitted while the pointer was down.
                        if (model.workspace.value?.get(chat.contact)?.queue?.contains(item) == true) {
                            val held = item.copy(held = true)
                            model.update(chat.contact) { it.editQueued(held) }
                            nav.sheet = Sheet.EditQueued(chat.contact, held)
                        }
                    }
                    Action(G.Close, "撤回排队消息", 16, Muted, 42) {
                        if (model.workspace.value?.get(chat.contact)?.queue?.contains(item) == true) {
                            model.update(chat.contact) { it.copy(queue = it.queue - item) }
                            model.notice = "已从本机队列撤回"
                        }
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
            .clickable(enabled = !model.importing) { nav.unfocus(); nav.sheet = Sheet.Drafts }.padding(horizontal = 12.dp),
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
