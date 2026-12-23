package dev.wthor.wtbot

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DrawerContents(state: Workspace, current: Conversation, height: Dp) {
    val dense = height < 600.dp
    val scrollFooter = height < 430.dp
    val nav = LocalNav.current
    val at = approvalTime(state.approvals)
    val pending = state.approvals.count { it.status(at) == Verdict.Pending }
    val chats = state.ordered
    val list = rememberLazyListState()
    // This list stays composed behind the conversation. When a send moves
    // the current contact to the top, the old first key can hide the new row.
    LaunchedEffect(chats.first().contact, current.contact, dense) {
        if (nav.drawer.target == ChatPane.Chat && current.contact == chats.first().contact &&
            !list.isScrollInProgress) list.requestScrollToItem(0)
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = if (dense) 56.dp else 70.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Label("对话", Modifier.weight(1f), Ink, 23, true)
            Action(G.Search, "搜索聊天记录", 22) { nav.go(Page.Directory()) }
        }
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(vertical = if (dense) 3.dp else 6.dp),
            verticalArrangement = Arrangement.spacedBy(if (dense) 2.dp else 5.dp)) {
            items(chats, key = { it.contact }) { chat ->
                val status = when {
                    chat.desktop?.outgoing != null -> "待确认"
                    chat.queue.isNotEmpty() -> "待发送"
                    chat.desktop?.active != null -> "处理中"
                    !chat.draft.blank || chat.savedDrafts.isNotEmpty() -> "草稿"
                    chat.playing != null -> if (state.offline) "等待连接" else "正在回复"
                    else -> ""
                }
                ContactRow(chat, active = current.contact == chat.contact, status = status, dense = dense,
                    manage = { nav.sheet = Sheet.Manage(chat.contact) }) { nav.show(chat.contact) }
            }
            if (scrollFooter) item { DrawerFooter(pending, state.shared != null) }
        }
        if (!scrollFooter) DrawerFooter(pending, state.shared != null)
    }
}

@Composable
private fun DrawerFooter(pending: Int, sharing: Boolean) {
    val nav = LocalNav.current
    Column(Modifier.fillMaxWidth().padding(bottom = 9.dp)) {
        if (sharing) Option(G.Share, "继续上次的分享", arrow = false) { nav.go(Page.Share) }
        if (pending > 0) Option(G.Shield, "$pending 项待确认", arrow = false) { nav.go(Page.Confirmations()) }
        Option(G.Tune, "设置", end = if (nav.model.desktop.device != null) "已配对" else "连接桌面", arrow = false) { nav.go(Page.Settings) }
    }
}

@Composable
private fun ContactRow(chat: Conversation, active: Boolean = false, subtitle: String = "", status: String = "",
                       dense: Boolean = false, manage: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(19.dp)).background(if (active) Wash else Paper)
        .semantics { selected = active }
        .combinedClickable(onLongClick = manage, onLongClickLabel = if (manage != null) "管理对话" else null, onClick = onClick)
        .heightIn(min = if (dense) 56.dp else 68.dp).padding(horizontal = 13.dp, vertical = if (dense) 8.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(15.dp)) {
        Avatar(chat, if (dense) 36 else 42)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Label(chat.person.name, Modifier.weight(1f, fill = false), Ink, 17, active, 1)
                if (chat.person.group) Glyph(G.People, 16, Muted, "群聊")
                if (chat.desktop != null) Label("桌面", color = Tint, size = 12)
                if (chat.pinned && manage != null) Glyph(G.Pin, 14, Muted, "已置顶")
            }
            if (subtitle.isNotEmpty()) Label(subtitle, Modifier.padding(top = 3.dp), size = 13, lines = 1)
        }
        if (status.isNotBlank()) Label(status, color = Tint, size = 13)
    }
}

@Composable
fun Section(text: String) {
    Label(text, Modifier.padding(start = 12.dp, top = 22.dp, bottom = 9.dp), size = 13, strong = true)
}

private data class Match(val line: Line, val excerpt: String)

private fun findInChat(chat: Conversation, keyword: String): List<Match> {
    if (keyword.isBlank()) return emptyList()
    return chat.lines.asReversed().mapNotNull { line ->
        val value = sequenceOf(line.text, line.quote, if (line.guide > 0) Guide.title else "")
            .plus(line.files.asSequence().map { it.name })
            .firstOrNull { it.contains(keyword, ignoreCase = true) } ?: return@mapNotNull null
        val start = (value.indexOf(keyword, ignoreCase = true) - 9).coerceAtLeast(0)
        val safeStart = if (start > 0 && value[start].isLowSurrogate()) start - 1 else start
        val prefix = if (safeStart > 0) "…" else ""
        Match(line, prefix + value.substring(safeStart).replace('\n', ' '))
    }
}

@Composable
fun DirectoryPage(state: Workspace, page: Page.Directory) {
    val nav = LocalNav.current
    val focus = remember { FocusRequester() }
    val query = page.query
    val keyword = query.trim()
    val within = page.contact?.let { state[it] }
    val list = page.list
    fun search(text: String) {
        if (query != text) {
            page.query = text
            list.requestScrollToItem(0)
        }
    }
    val matches = remember(state.chats, keyword, page) {
        val scope = if (within == null) state.ordered else listOf(within)
        scope.mapNotNull { chat ->
            val results = if (page.sharing) emptyList() else findInChat(chat, keyword)
            if (within != null || results.isNotEmpty() || chat.person.name.contains(keyword, true) ||
                chat.person.description.contains(keyword, true)) chat to results else null
        }
    }
    LaunchedEffect(page) {
        if (page.focusOnOpen) {
            page.focusOnOpen = false
            focus.requestFocus()
        }
    }
    Column(Modifier.fillMaxSize()) {
        TopBar(if (page.sharing) "选择接收方" else within?.person?.name ?: "搜索")
        Row(Modifier.padding(horizontal = 20.dp, vertical = 6.dp).clip(RoundedCornerShape(16.dp)).background(Wash)
            .padding(start = 14.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(G.Search, 19, Muted)
            BasicTextField(query, ::search, Modifier.weight(1f).focusRequester(focus).padding(10.dp)
                .semantics { contentDescription = "搜索" }, singleLine = true, cursorBrush = SolidColor(Tint),
                textStyle = TextStyle(fontSize = 16.sp, color = Ink),
                decorationBox = { inner ->
                    Box {
                        if (query.isEmpty()) Label(when {
                            page.sharing -> "搜索 Bot 或群聊"
                            within != null -> "搜索聊天记录"
                            else -> "搜索 Bot、群聊或消息"
                        }, size = 15, lines = 1)
                        inner()
                    }
                })
            if (query.isNotEmpty()) Action(G.Close, "清空", 18) { search("") }
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 10.dp), state = list,
            contentPadding = PaddingValues(top = 9.dp, bottom = 24.dp)) {
            if (within == null) {
                items(matches, key = { it.first.contact }) { (chat, results) ->
                    val hint = when {
                        page.sharing -> chat.person.description
                        results.size > 1 -> "${results.size} 条相关消息"
                        results.size == 1 -> results.single().excerpt
                        else -> ""
                    }
                    ContactRow(chat, subtitle = hint) {
                        when {
                            page.sharing -> {
                                nav.model.change { it.copy(shareTarget = chat.contact) }
                                nav.back()
                            }
                            results.size > 1 -> nav.go(Page.Directory(contact = chat.contact, initial = keyword))
                            else -> nav.visit(chat.contact, results.singleOrNull()?.line?.id, keyword)
                        }
                    }
                }
            } else {
                val found = matches.single().second
                items(found, key = { it.line.id }) { hit ->
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .clickable { nav.visit(within.contact, hit.line.id, keyword) }.padding(14.dp)) {
                        Label(stamp(hit.line.time), size = 13)
                        val i = hit.excerpt.indexOf(keyword, ignoreCase = true)
                        val accent = Tint
                        val body = buildAnnotatedString {
                            append(hit.excerpt)
                            if (i >= 0) addStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold), i, i + keyword.length)
                        }
                        Text(body, Modifier.padding(top = 5.dp), Ink, fontSize = 16.sp, lineHeight = 24.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (matches.isEmpty() || (within != null && keyword.isNotEmpty() && matches.single().second.isEmpty())) {
                item { BlankHint(G.Search, "没找到相关内容", "换个关键词试试") }
            }
        }
    }
}

@Composable
fun BlankHint(icon: G, title: String, text: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(64.dp).background(Wash, CircleShape), Alignment.Center) { Glyph(icon, 28, Muted) }
        Label(title, Modifier.padding(top = 18.dp), Ink, 17, true)
        Label(text, Modifier.padding(top = 6.dp))
    }
}
