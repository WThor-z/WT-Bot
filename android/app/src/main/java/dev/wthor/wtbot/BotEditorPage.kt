package dev.wthor.wtbot

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun managementError(error: Exception): String = when ((error as? RemoteError)?.code) {
    "forbidden", "unauthorized" -> "此设备没有管理权限，请使用管理配对码重新配对。"
    "version_conflict" -> "这个 ID 已经存在，请换一个 Bot ID。"
    "invalid_request", "too_large" -> "桌面未接受这些设置，请检查输入内容。"
    "model_unavailable" -> "此模型在桌面上不可用，请更换模型或重新连接。"
    else -> "暂时无法完成操作，请检查桌面连接后重试。"
}

@Composable
internal fun BotEditorPage(page: Page.BotEditor) {
    val nav = LocalNav.current
    val sync = nav.model.desktop
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    val device = sync.device
    val allowed = sync.canManage && device?.deviceId == page.deviceId && device.pin == page.pin
    var error by remember(page) { mutableStateOf<String?>(null) }
    var retry by remember(page) { mutableIntStateOf(0) }
    var saving by remember(page) { mutableStateOf(false) }
    val draft = page.draft
    val dirty = draft != null && draft.value != draft.base
    val invalid = draft?.value?.validationError(sync.models)
    val ready = allowed && dirty && invalid == null && draft.conflicts.isEmpty() && !saving

    LaunchedEffect(page, allowed, retry) {
        if (allowed && page.draft == null) {
            error = null
            try {
                val value = page.bot?.let { sync.getBot(page.deviceId, it) } ?: BotProfile.new(sync.models)
                page.draft = BotDraft(value)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = managementError(e) }
        }
    }

    fun back() {
        if (saving) return
        if (dirty) nav.sheet = Sheet.Confirm("放弃修改？", "未保存的 Bot 设置将丢失。", "放弃修改") { nav.back() }
        else nav.back()
    }

    fun save() {
        if (!ready || saving) return
        nav.unfocus()
        saving = true
        error = null
        scope.launch {
            try {
                val saved = try {
                    sync.saveBot(page.deviceId, draft.value, page.photo)
                } catch (e: RemoteError) {
                    if (e.code != "version_conflict" || page.bot == null) throw e
                    // Read again only to compare. A second write requires an explicit save.
                    val latest = sync.getBot(page.deviceId, page.bot)
                    val comparison = draft.compare(latest)
                    page.draft = comparison
                    error = if (comparison.conflicts.isEmpty())
                        "桌面配置有更新，已合并未冲突的修改。请核对后再保存。"
                    else "桌面配置有更新，请选择要保留的内容。"
                    scroll.scrollTo(0)
                    return@launch
                }
                nav.model.notice = if (page.bot == null) "已创建「${saved.displayName}」" else "已保存 Bot 设置"
                if (nav.pages.lastOrNull() === page) nav.back()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = managementError(e)
                scroll.scrollTo(0)
            } finally { saving = false }
        }
    }

    BackHandler(onBack = ::back)
    Column(Modifier.fillMaxSize().imePadding()) {
        TopBar(if (page.bot == null) "新建 Bot" else "管理 Bot", onBack = ::back) {
            Pill(if (saving) "保存中…" else "保存", main = true, enabled = ready, onClick = ::save)
        }
        if (allowed && dirty && invalid != null) {
            Label(invalid, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), color = Danger, size = 13)
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll)
            .padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                !allowed -> {
                    Label(if (sync.connected || sync.revoked) "当前设备没有管理权限。" else "请连接原桌面后继续编辑。")
                    if (!sync.revoked) Pill("重新连接", G.Reset) { sync.refresh() }
                }
                draft == null -> {
                    Label(error ?: "正在读取 Bot 设置…")
                    if (error != null) Pill("重试") { retry++ }
                }
                else -> {
                    error?.let { Label(it, color = Danger) }
                    if (sync.models.isEmpty()) {
                        Label("电脑尚未提供模型，请在电脑上配置后重新连接。", size = 13)
                        Pill("重新连接", G.Reset) { sync.refresh() }
                    }
                    for (field in draft.conflicts) {
                        CompareField(field, draft.base, page.pin) { local ->
                            val next = draft.choose(field, local)
                            page.draft = next
                            if (next.conflicts.isEmpty()) error = "已核对桌面修改，请确认后保存。"
                        }
                    }
                    BotForm(page, draft, sync.models, !saving) { value ->
                        page.draft = draft.copy(value = value)
                        if (draft.conflicts.isEmpty()) error = null
                    }
                    Label("设置从电脑收到的下一条消息开始生效。已接收的消息仍使用原设置。", size = 13)
                }
            }
        }
    }
    AvatarEditor(page, allowed && !saving)
}

private fun thinkingLabel(value: String) = when (value) {
    "default" -> "默认"
    "off" -> "关闭"
    "low" -> "低"
    "medium" -> "中"
    "high" -> "高"
    else -> value
}

@Composable
private fun CompareField(field: BotField, latest: BotProfile, pin: String, choose: (Boolean) -> Unit) {
    val text = when (field) {
        BotField.Name -> latest.displayName
        BotField.Avatar -> latest.avatar
        BotField.Model -> "${latest.provider} · ${latest.modelId} · ${thinkingLabel(latest.thinking)}"
        BotField.Instructions -> latest.instructions
    }
    Column(Modifier.fillMaxWidth().background(Wash, RoundedCornerShape(16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Label("桌面的${field.title}", strong = true)
        if (field == BotField.Avatar) BotAvatar(latest.avatar, 54, latest.botId, pin, latest.avatarId)
        else SelectionContainer { Label(text.ifEmpty { "（空）" }, color = Ink) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill("采用桌面版本") { choose(false) }
            Pill("保留我的修改") { choose(true) }
        }
    }
}

@Composable
private fun BotForm(
    page: Page.BotEditor, draft: BotDraft, models: List<BotModel>, enabled: Boolean, change: (BotProfile) -> Unit,
) {
    val nav = LocalNav.current
    val value = draft.value
    val current = models.find { it.provider == value.provider && it.modelId == value.modelId }
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        EditablePortrait("更换头像", enabled, { nav.unfocus(); page.avatarMenu = true }) {
            BotAvatar(value.avatar, 86, value.botId, page.pin, value.avatarId,
                page.photo?.takeIf { it.id == value.avatarId }?.bitmap)
        }
        Label("更换头像", Modifier.clickable(enabled = enabled) { nav.unfocus(); page.avatarMenu = true }
            .padding(horizontal = 12.dp, vertical = 9.dp), Tint, 13, true)
    }
    BotText("显示名称", value.displayName, enabled, placeholder = value.botId) { change(value.copy(displayName = it)) }
    if (value.version == 0L) {
        BotText("Bot ID", value.botId, enabled, ascii = true) { change(value.copy(botId = it)) }
        Label("创建后 ID 固定。可用英文字母、数字、点、下划线和连字符。", size = 13)
    } else {
        SelectionContainer { Label("ID · ${value.botId}    /    版本 ${value.version}", Modifier.padding(start = 4.dp), size = 13) }
    }
    FormSection(G.Tune, "模型与思考强度")
    BotOptions("模型提供方", models.map { it.provider }.distinct(), value.provider, enabled) { name ->
        change(value.select(models.first { it.provider == name }))
    }
    if (value.provider != draft.base.provider && draft.base.version != 0L) {
        Label("切换提供方后，后续请求可能将已有对话内容发送给新的模型提供方。", color = Danger, size = 13)
    }
    val available = models.filter { it.provider == value.provider }
    BotOptions("模型", available.map { it.modelId }, value.modelId, enabled) { name ->
        change(value.select(available.first { it.modelId == name }))
    }
    BotOptions("思考强度", current?.thinking.orEmpty(), value.thinking, enabled, ::thinkingLabel) {
        change(value.copy(thinking = it))
    }
    FormSection(G.Edit, "角色与偏好")
    BotText("系统提示词", value.instructions, enabled, single = false,
        placeholder = "描述角色、任务和回答偏好") { change(value.copy(instructions = it)) }
    Label("保留原始换行和缩进，最多 32 KiB。", size = 13)
}

@Composable
private fun FormSection(icon: G, label: String) {
    Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(1.dp).background(DividerInk))
    Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, 19, Tint)
        Label(label, color = Ink, size = 17, strong = true)
    }
}

@Composable
private fun BotOptions(
    title: String, options: List<String>, selected: String, enabled: Boolean,
    label: (String) -> String = { it }, choose: (String) -> Unit,
) {
    Label(title, size = 13)
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (option in options) {
            Pill(label(option), icon = if (selected == option) G.Check else null, main = selected == option, enabled = enabled) { choose(option) }
        }
    }
    if (selected.isNotEmpty() && selected !in options) Label("原选项 ${label(selected)} 不可用，请重新选择。", color = Danger)
}

@Composable
private fun BotText(
    title: String, value: String, enabled: Boolean, single: Boolean = true,
    ascii: Boolean = false, placeholder: String = "", change: (String) -> Unit,
) {
    OutlinedTextField(
        value = value, onValueChange = change, enabled = enabled,
        label = { Text(title) }, placeholder = { Text(placeholder) },
        shape = RoundedCornerShape(16.dp),
        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = DividerInk, focusedBorderColor = Tint,
            unfocusedTextColor = Ink, focusedTextColor = Ink),
        singleLine = single, minLines = if (single) 1 else 5, maxLines = if (single) 1 else 12,
        keyboardOptions = if (ascii) KeyboardOptions(keyboardType = KeyboardType.Ascii) else KeyboardOptions.Default,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = title },
    )
}
