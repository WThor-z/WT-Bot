package dev.wthor.wtbot

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun SharePage(state: Workspace) {
    val nav = LocalNav.current
    val draft = state.shared ?: return
    val target = state.shareTarget?.let { state[it] }
    Column(Modifier.fillMaxSize()) {
        TopBar("分享至 WT-Bot") {
            Action(G.Trash, "丢弃分享") {
                nav.sheet = Sheet.Confirm("丢弃这次分享？", "原来的聊天草稿会保留。", "丢弃") {
                    nav.model.change { it.copy(shared = null, shareTarget = null) }
                    nav.back()
                }
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(18.dp)) {
            Label("接收方", strong = true)
            Row(Modifier.padding(vertical = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Wash)
                .clickable { nav.go(Page.Directory(sharing = true)) }.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (target == null) {
                    Glyph(G.People, 24)
                    Label("选择私聊或群聊", Modifier.weight(1f), Ink, 16)
                } else {
                    Avatar(target)
                    Label(target.person.name + if (target.person.group) " · 群聊" else "", Modifier.weight(1f), Ink, 16, true)
                }
                Glyph(G.Next, 16, Muted)
            }
            if (target?.person?.group == true) {
                Label("群成员包括" + target.person.members.joinToString("、") { contacts.getValue(it).name } + "。", color = Danger)
            }
            if (target?.desktop != null) {
                Label("仅发送纯文本。内容会交给桌面及其配置的模型服务。", color = Tint)
            }
            Label("分享内容", Modifier.padding(top = 20.dp, bottom = 12.dp), strong = true)
            draft.files.forEach { item ->
                FileChip(item, onDelete = {
                    nav.model.change { it.copy(shared = draft.copy(files = draft.files - item)) }
                }) { nav.go(Page.Preview(item)) }
                Spacer(Modifier.height(10.dp))
            }
            InputBox(draft.text, "补充一句话", 128) { value -> nav.model.change { it.copy(shared = draft.copy(text = value)) } }
            Label("原草稿会保留。返回后可以从侧栏继续分享。", Modifier.padding(top = 12.dp))
        }
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.End) {
            Pill(if (state.offline) "加入待发送" else "发送", G.Up, main = true, enabled = draft.ready && target != null) {
                if (target != null) {
                    nav.model.send(target.contact, fromShare = true)
                    if (nav.model.workspace.value?.shared == null) nav.show(target.contact)
                }
            }
        }
    }
}

@Composable
private fun InputBox(value: String, hint: String, height: Int = 76, focus: Boolean = false, onChange: (String) -> Unit) {
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (focus) requester.requestFocus() }
    BasicTextField(value, onChange, Modifier.fillMaxWidth().focusRequester(requester).clip(RoundedCornerShape(16.dp))
        .background(Wash).heightIn(min = height.dp).padding(14.dp).semantics { contentDescription = hint },
        maxLines = 6, textStyle = TextStyle(color = Ink, fontSize = 16.sp, lineHeight = 25.sp), cursorBrush = SolidColor(Tint),
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth()) {
                if (value.isEmpty()) Label(hint, size = 16)
                inner()
            }
        })
}

@Composable
private fun Editor(title: String, initial: String, hint: String, button: String = "保存", allowBlank: Boolean = false, save: (String) -> Unit) {
    var value by rememberSaveable { mutableStateOf(initial) }
    val nav = LocalNav.current
    Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Action(G.Close, "取消", 20, Muted, 40) { nav.sheet = null }
        Label(title, Modifier.weight(1f).padding(end = 6.dp), Ink, 17, true)
        Pill(button, main = true, enabled = value.isNotBlank() || allowBlank) {
            save(value.trim())
            nav.sheet = null
        }
    }
    InputBox(value, hint, focus = true) { value = it }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheets(state: Workspace, chat: Conversation) {
    val nav = LocalNav.current
    val model = nav.model
    var pickerTarget by rememberSaveable { mutableStateOf("") }
    val photos = rememberLauncherForActivityResult(PickMultipleVisualMedia(9)) { model.attach(pickerTarget, it) }
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments()) { model.attach(pickerTarget, it) }
    val camera = rememberLauncherForActivityResult(TakePicture()) { ok ->
        if (ok) model.attach(pickerTarget, listOf(nav.localFiles.camera()))
    }
    val cameraAccess = rememberLauncherForActivityResult(RequestPermission()) { allowed ->
        if (!allowed) model.notice = "没有相机权限，可以从相册选择照片。"
        else try { camera.launch(nav.localFiles.camera()) }
        catch (_: ActivityNotFoundException) { model.notice = "没有可用的相机应用，请从相册选择照片。" }
        catch (_: SecurityException) { model.notice = "相机不可用，请从相册选择照片。" }
    }
    fun launch(action: () -> Unit) {
        pickerTarget = chat.contact
        nav.sheet = null
        try { action() } catch (_: ActivityNotFoundException) { model.notice = "没有可用的应用，请尝试选择文件。" }
    }
    val sheet = nav.sheet ?: return
    if (sheet is Sheet.Confirm) {
        AlertDialog(
            onDismissRequest = { nav.sheet = null },
            title = { Label(sheet.title, color = Ink, size = 20, strong = true) },
            text = { Label(sheet.message, size = 16) },
            confirmButton = { TextButton(onClick = { nav.sheet = null; sheet.confirm() }) { Label(sheet.button, color = Danger, size = 16) } },
            dismissButton = { TextButton(onClick = { nav.sheet = null }) { Label("取消", color = Ink, size = 16) } },
        )
        return
    }
    ModalBottomSheet(
        onDismissRequest = {
            if (sheet is Sheet.EditQueued) model.finishQueueEdit(sheet, null)
            else nav.sheet = null
        }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp), containerColor = Paper, contentColor = Ink,
    ) {
        key(sheet) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 25.dp)) {
                when (sheet) {
                    Sheet.DesktopTools -> {
                        val sync = model.desktop
                        val remote = chat.desktop ?: return@Column
                        Label(chat.person.name, Modifier.padding(start = 12.dp, bottom = 8.dp), Ink, 18, true)
                        if (chat.queue.isNotEmpty() || chat.savedDrafts.isNotEmpty()) {
                            Option(G.Clock, "草稿和排队消息") { nav.sheet = Sheet.Extras }
                        }
                        Option(G.Search, "查找聊天记录") { nav.go(Page.Directory(contact = chat.contact)) }
                        Option(G.Clock, "桌面历史记录") { nav.go(Page.Archive(chat.contact)) }
                        sync.device?.takeIf { it.pin == remote.pin && sync.canManage }?.let { device ->
                            Option(G.Tune, "管理 Bot") { nav.go(Page.BotEditor(device.pin, device.deviceId, remote.bot)) }
                        }
                        Option(G.Desktop, "桌面连接", end = sync.status(remote.pin, state.offline, chat.contact).label) {
                            nav.go(Page.Desktop)
                        }
                    }
                    Sheet.Extras -> {
                        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Label("草稿和排队消息", Modifier.weight(1f), Ink, 18, true)
                            Action(G.Close, "收起排队消息", 20) { nav.sheet = null }
                        }
                        if (state.offline) {
                            Option(G.Network, "恢复连接") {
                                model.change { it.setOffline(false, now()) }
                                nav.sheet = null
                            }
                        }
                        WaitingRows(chat, state.offline)
                        DraftExtras(chat)
                        if (chat.queue.isEmpty() && chat.draft.files.isEmpty() && chat.draft.quote.isBlank() && chat.savedDrafts.isEmpty()) {
                            Label("当前没有附件或排队消息")
                        }
                    }
                    is Sheet.Add -> {
                        Option(G.Image, "照片", arrow = false) { launch { photos.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) } }
                        Option(G.Camera, "拍照", arrow = false) { launch { cameraAccess.launch(android.Manifest.permission.CAMERA) } }
                        Option(G.File, "文件", arrow = false) { launch { files.launch(arrayOf("*/*")) } }
                        if (chat.person.group) Option(G.At, "提及成员", arrow = false) { nav.sheet = Sheet.Mention(sheet.onMention) }
                    }
                    is Sheet.Mention -> chat.person.members.forEach { id ->
                        Option(G.At, contacts.getValue(id).name, arrow = false) {
                            sheet.onMention(contacts.getValue(id).name)
                            nav.sheet = null
                            nav.focusInput++
                        }
                    }
                    is Sheet.Manage -> {
                        val target = state[sheet.id]
                        Label(target.person.name, Modifier.padding(start = 10.dp, bottom = 12.dp), Ink, 18, true)
                        Option(G.Pin, if (target.pinned) "取消置顶" else "置顶对话", arrow = false) {
                            model.update(target.contact) { it.copy(pinned = !it.pinned) }
                            nav.sheet = null
                        }
                        Option(G.Search, "查找聊天记录", arrow = false) {
                            nav.go(Page.Directory(contact = target.contact))
                        }
                        Option(G.More, "对话详情", arrow = false) {
                            nav.show(target.contact, pane = ChatPane.Details)
                        }
                    }
                    Sheet.Drafts -> {
                        Label("切换草稿", Modifier.padding(start = 10.dp, bottom = 4.dp), Ink, 18, true)
                        Label("当前内容会保留，切换后可以继续编辑。", Modifier.padding(10.dp))
                        chat.savedDrafts.forEachIndexed { index, draft ->
                            Option(G.Edit, draft.summary.ifBlank { draft.quote }.take(80), arrow = false) {
                                if (model.importing) return@Option
                                model.update(chat.contact) { it.switchDraft(index) }
                                nav.sheet = null
                                nav.focusInput++
                            }
                        }
                    }
                    is Sheet.Actions -> {
                        val line = sheet.line
                        var original by remember(line.id) { mutableStateOf(TextFieldValue(line.text)) }
                        val range = original.selection
                        val snippet = line.text.substring(range.min, range.max).ifBlank { line.text }
                        val partial = snippet != line.text
                        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Label(stamp(line.time), size = 13)
                            if (line.text.isNotBlank() && !partial) Label("长按可选取片段", size = 13)
                        }
                        if (line.text.isNotBlank()) {
                            BasicTextField(
                                value = original, onValueChange = { original = it }, readOnly = true,
                                modifier = Modifier.fillMaxWidth().padding(10.dp)
                                    .semantics { contentDescription = "消息原文" },
                                textStyle = TextStyle(color = Ink, fontSize = 16.sp, lineHeight = 23.sp),
                                maxLines = 7,
                            )
                            Option(G.Copy, if (partial) "复制选中内容" else "复制", arrow = false) {
                                nav.copy(snippet)
                                nav.sheet = null
                            }
                            // Keep the selection count below the text, clear of the floating selection menu.
                            if (chat.desktop == null) Option(
                                G.Quote, if (partial) "引用选中内容" else "引用",
                                end = if (partial) "已选 ${snippet.codePointCount(0, snippet.length)} 字" else "",
                                arrow = false,
                            ) {
                                nav.quote(snippet, line.origin(chat.person, if (partial) range.min else 0))
                            }
                            Option(G.Share, "分享", arrow = false) { nav.sheet = null; nav.share(line.text) }
                            Option(G.Memory, "存入记忆", arrow = false) { nav.sheet = Sheet.EditMemory(Memory(chat.contact, line.text, stamp(line.time))) }
                        }
                        if (line.reasoning.isNotEmpty()) {
                            var expanded by remember { mutableStateOf(false) }
                            Option(G.Bulb, if (expanded) "收起依据" else "查看依据", arrow = false) { expanded = !expanded }
                            if (expanded) Label(line.reasoning, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), size = 15)
                        }
                        val index = chat.lines.indexOfFirst { it.id == line.id }
                        val prompt = if (line.mine) line else chat.lines.take(index.coerceAtLeast(0)).lastOrNull { it.mine }
                        if (prompt != null) Option(G.Edit, "再次编辑问题", "追加到当前草稿", arrow = false) {
                            model.draft(chat.contact) { draft ->
                                draft.copy(
                                    text = listOf(draft.text, prompt.text).filter { it.isNotEmpty() }.joinToString("\n"),
                                    files = (draft.files + prompt.files).distinctBy { it.key }, quote = draft.quote.ifEmpty { prompt.quote },
                                    source = if (draft.quote.isEmpty()) prompt.source else draft.source,
                                )
                            }
                            nav.sheet = null
                            nav.focusInput++
                        }
                        chat.desktop?.works?.find { line.id == "${it.workId}/reply" }?.let { work ->
                            work.statistics()?.let { stats ->
                                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)
                                    .background(Wash, RoundedCornerShape(16.dp)).padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Label("回复统计", color = Ink, size = 15, strong = true)
                                    Label(stats, color = Ink)
                                    work.reply?.usage?.let {
                                        Label("输入 ${it.input} · 输出 ${it.output} · 缓存读取 ${it.cacheRead} · 缓存写入 ${it.cacheWrite}", size = 13)
                                    }
                                }
                            }
                        }
                    }
                    is Sheet.EditQueued -> {
                        var invalid by remember { mutableStateOf(false) }
                        Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Action(G.Close, "取消", 20, Muted, 40) { model.finishQueueEdit(sheet, null) }
                            Label("编辑待发送消息", Modifier.weight(1f), Ink, 17, true)
                            Pill("保存", main = true, enabled = sheet.text.isNotBlank() || sheet.pending.draft.files.isNotEmpty()) {
                                invalid = !model.finishQueueEdit(sheet, sheet.text.trim())
                            }
                        }
                        if (invalid) Label("消息过长或格式不支持，请修改后再保存。原消息仍暂停发送。", color = Danger)
                        InputBox(sheet.text, "待发送内容", focus = true) { sheet.text = it; invalid = false }
                    }
                    is Sheet.ChangeRequest -> {
                        val request = state.approvals.first { it.id == sheet.id }
                        Editor("修改操作", request.action, "修改后的操作", "重新确认") { value ->
                            model.change { it.decide(request.id, Verdict.Revised, now(), value) }
                        }
                        Label("原请求将作废，新内容需要重新确认。", Modifier.padding(top = 12.dp))
                    }
                    is Sheet.EditMemory -> Editor("编辑记忆", sheet.note.text, "要记住的内容") { text ->
                        model.change { ws ->
                            val note = sheet.note.copy(text = text)
                            ws.copy(memories = ws.memories.filterNot { it.id == note.id } + note)
                        }
                    }
                    is Sheet.Confirm -> Unit
                }
            }
        }
    }
}
