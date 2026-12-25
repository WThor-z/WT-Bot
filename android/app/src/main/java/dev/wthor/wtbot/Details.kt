package dev.wthor.wtbot

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.delay

@Composable
fun approvalTime(approvals: List<Approval>): Long {
    val time by produceState(now(), approvals) {
        while (true) {
            value = now()
            val next = approvals.filter { it.status(value) == Verdict.Pending }.minOfOrNull { it.expires } ?: break
            delay((next - value).coerceAtLeast(1L))
        }
    }
    return time
}

@Composable
fun DetailsDrawer(state: Workspace, chat: Conversation, visible: Boolean, height: Dp) {
    val nav = LocalNav.current
    val person = chat.person
    val dense = height < 600.dp
    val scroll = rememberScrollState()
    LaunchedEffect(visible) { if (!visible) scroll.scrollTo(0) }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = if (dense) 56.dp else 70.dp).padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Label("对话详情", Modifier.weight(1f), Ink, 22, true, 1)
            Action(G.Close, "收起详情", 21) { nav.slide(ChatPane.Chat) }
        }
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(bottom = 18.dp)) {
            Column(Modifier.fillMaxWidth().padding(top = if (dense) 4.dp else 18.dp, bottom = if (dense) 12.dp else 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                val sync = nav.model.desktop
                val device = sync.device
                val desktop = chat.desktop
                val size = if (dense) 54 else 76
                if (device != null && desktop != null && device.pin == desktop.pin && sync.canManage) {
                    EditablePortrait("更换 Bot 头像", true, {
                        nav.go(Page.BotEditor(device.pin, device.deviceId, desktop.bot, editAvatar = true))
                    }) { Avatar(chat, size) }
                } else Avatar(chat, size)
                Label(person.name, Modifier.padding(top = 12.dp), Ink, 22, true)
                Label(person.description, Modifier.padding(top = 4.dp))
            }
            if (person.group) {
                FlowRow(Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                    person.members.forEach { id ->
                        Row(Modifier.clip(RoundedCornerShape(16.dp))
                            .clickable(onClickLabel = "打开私聊") { nav.visit(id) }
                            .heightIn(min = 48.dp).padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Avatar(id, 30)
                            Label(contacts.getValue(id).name, color = Ink, size = 15)
                        }
                    }
                }
            }
            Option(G.Search, "查找聊天记录") { nav.go(Page.Directory(contact = chat.contact)) }
            if (chat.desktop == null) {
                Option(G.Folder, "文件与版本") { nav.go(Page.Library) }
                Option(G.Memory, "记忆") { nav.go(Page.Memory) }
            } else {
                val sync = nav.model.desktop
                val device = sync.device
                if (device != null && device.pin == chat.desktop.pin && sync.canManage) {
                    Option(G.Tune, "管理 Bot", "头像、名称、模型和提示词") {
                        nav.go(Page.BotEditor(device.pin, device.deviceId, chat.desktop.bot))
                    }
                }
                Option(G.Clock, "桌面历史记录") { nav.go(Page.Archive(chat.contact)) }
                Option(G.Desktop, "桌面连接", sync.status(chat.desktop.pin, state.offline, chat.contact).label) { nav.go(Page.Desktop) }
            }
            if (state.approvals.any { it.contact == chat.contact }) {
                Option(G.Shield, "授权与记录") { nav.go(Page.Confirmations(chat.contact)) }
            }
            Box(Modifier.padding(horizontal = 12.dp, vertical = 14.dp).height(1.dp).fillMaxWidth().background(DividerInk))
            Option(G.Pin, if (chat.pinned) "取消置顶" else "置顶对话", arrow = false) {
                nav.model.update(chat.contact) { it.copy(pinned = !it.pinned) }
            }
            if (chat.desktop == null && (chat.lines.isNotEmpty() || chat.queue.isNotEmpty())) {
                Option(G.Trash, "清空聊天记录", color = Danger, arrow = false) {
                    nav.sheet = Sheet.Confirm("清空聊天记录？",
                        "将删除「${person.name}」的本机消息、排队内容、附件副本和授权记录。草稿和记忆会保留。此操作无法撤销。", "清空") {
                        nav.model.change { it.clearHistory(chat.contact) }
                        nav.slide(ChatPane.Chat)
                    }
                }
            }
            Label(if (chat.desktop == null) "消息和附件仅存本机。" else "电脑保存完整对话，手机缓存近期消息。草稿只保存在手机上。", Modifier.padding(12.dp), size = 13)
        }
    }
}

@Composable
fun SettingsPage(state: Workspace) {
    val nav = LocalNav.current
    Column(Modifier.fillMaxSize()) {
        TopBar("应用设置")
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp).padding(bottom = 30.dp)) {
            val desktop = nav.model.desktop
            Section("连接")
            Option(G.Desktop, "桌面 Runtime", desktop.device?.let { desktop.status(it.pin, state.offline).label }
                ?: "配对电脑，使用桌面 Bot") { nav.go(Page.Desktop) }
            Section("外观")
            FlowRow(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Appearance.entries.forEach { mode ->
                    Pill(mode.label, main = mode == state.appearance) { nav.model.change { it.copy(appearance = mode) } }
                }
            }
            Section("对话字号")
            FlowRow(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(15 to "小", 17 to "标准", 19 to "大", 21 to "特大").forEach { (size, label) ->
                    Pill(label, main = state.font == size) { nav.model.change { it.copy(font = size) } }
                }
            }
            Box(Modifier.padding(horizontal = 10.dp, vertical = 16.dp).fillMaxWidth()
                .clip(RoundedCornerShape(16.dp)).background(Wash).padding(16.dp)) {
                RichText("沿着海岸走，刚好能赶上傍晚的光。")
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Label("显示回复统计", color = Ink, size = 16, strong = true)
                    Label("显示桌面耗时和 Token 用量。关闭后仍可长按回复查看。", Modifier.padding(top = 5.dp), size = 13)
                }
                Switch(checked = state.showReplyStats, onCheckedChange = { value ->
                    nav.model.change { it.copy(showReplyStats = value) }
                }, modifier = Modifier.semantics { contentDescription = "显示回复统计" })
            }
            Section("离线与授权")
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Label("离线模式", color = Ink, size = 16, strong = true)
                    Label("暂停桌面同步和本地回复，恢复后按顺序发送。", Modifier.padding(top = 5.dp))
                }
                Switch(checked = state.offline, onCheckedChange = { value -> nav.model.change { it.setOffline(value, now()) } })
            }
            Option(G.Shield, "授权与记录") { nav.go(Page.Confirmations()) }
            Label("WT-Bot  ${BuildConfig.VERSION_NAME}", Modifier.padding(start = 12.dp, top = 28.dp), Ink, 15, true)
            Label("本地示例与群聊保留在手机上。配对后，标有「桌面」的私聊通过电脑调用模型。", Modifier.padding(12.dp))
        }
    }
}

@Composable
fun MemoriesPage(state: Workspace, chat: Conversation) {
    val nav = LocalNav.current
    val notes = state.memories.filter { it.contact == chat.contact }
    Column(Modifier.fillMaxSize()) {
        TopBar("记忆") {
            Action(G.Plus, "添加记忆") { nav.sheet = Sheet.EditMemory(Memory(chat.contact, "", "手动添加")) }
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item { Label("仅在「${chat.person.name}」中使用。") }
            if (notes.isEmpty()) item { BlankHint(G.Memory, "还没有记忆", "点右上角添加一条偏好") }
            items(notes, key = { it.id }) { note ->
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Wash).padding(16.dp)) {
                    Label(note.text, color = Ink, size = 16)
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Label("来源 · ${note.from}", Modifier.weight(1f), size = 13, lines = 2)
                        Action(G.Edit, "编辑记忆", 19, Ink, 42) { nav.sheet = Sheet.EditMemory(note) }
                        Action(G.Trash, "删除记忆", 19, Danger, 42) {
                            nav.sheet = Sheet.Confirm("删除记忆？", note.text, "删除") {
                                nav.model.change { it.copy(memories = it.memories - note) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ApprovalPage(state: Workspace, contact: String?) {
    val requests = state.approvals.filter { contact == null || it.contact == contact }
    val at = remember { now() }
    // Keep rows in place for this visit so a second tap never authorizes the next item.
    val initial = remember { requests.filter { it.status(at) == Verdict.Pending }.map { it.id }.toSet() }
    val history = remember { requests.map { it.id }.toSet() - initial }
    val rows = requests.filter { it.id !in history }
    val records = requests.filter { it.id in history }
    Column(Modifier.fillMaxSize()) {
        TopBar("授权与记录")
        LazyColumn(contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item { Label("本地演示会保存决定，不会实际执行操作。") }
            if (rows.isEmpty()) item { BlankHint(G.Shield, "没有待确认的操作", "需要你决定时，侧栏会显示数量") }
            items(rows, key = { it.id }) { ApprovalCard(it, state, true) }
            if (records.isNotEmpty()) item { Section("历史记录") }
            items(records, key = { it.id }) { ApprovalCard(it, state, true) }
            item { Spacer(Modifier.height(8.dp)) }
        }
    }
}

@Composable
fun ApprovalCard(request: Approval, state: Workspace, source: Boolean) {
    val nav = LocalNav.current
    val status = request.status(approvalTime(listOf(request)))
    val density = LocalDensity.current
    var reserved by remember(request.id, density) { mutableStateOf(0.dp) }
    val chat = state.get(request.contact)
    val requester = chat.lines.firstOrNull { it.approval == request.id }?.author
        ?.takeIf { it.isNotBlank() } ?: chat.contact
    fun decide(verdict: Verdict) {
        nav.model.change { it.decide(request.id, verdict, now()) }
    }
    Column(Modifier.fillMaxWidth().heightIn(min = reserved).onSizeChanged { size ->
        if (status == Verdict.Pending) reserved = with(density) { size.height.toDp() }
    }.clip(RoundedCornerShape(18.dp)).background(Wash).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (source) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Avatar(requester, 28)
                Label(contacts.getValue(requester).name, Modifier.weight(1f), Ink, 15, true)
                if (chat.person.group) Label(chat.person.name, size = 13)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!source) Glyph(G.Shield, 18, Tint)
            Label(request.action, color = Ink, size = 16, strong = true)
        }
        Label(request.scope)
        if (request.change.isNotBlank()) Label("修改为「${request.change}」", color = Ink)
        if (status == Verdict.Pending) {
            Label("有效至 ${stamp(request.expires)}", size = 13)
            if (state.offline) Label("请恢复连接后再决定", color = Danger)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Pill("仅允许这次", main = true, enabled = !state.offline) { decide(Verdict.Agreed) }
                Pill("改一下", enabled = !state.offline) { nav.sheet = Sheet.ChangeRequest(request.id) }
                Pill("拒绝", enabled = !state.offline) { decide(Verdict.Denied) }
            }
        } else {
            Label(status.label, color = if (status == Verdict.Agreed) Tint else Muted, size = 14, strong = true)
        }
    }
}
