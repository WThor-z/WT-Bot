package dev.wthor.wtbot

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun DesktopPage(state: Workspace) {
    val nav = LocalNav.current
    val sync = nav.model.desktop
    val device = sync.device
    LaunchedEffect(sync) { sync.retryIfNeeded() }
    Column(Modifier.fillMaxSize().imePadding()) {
        TopBar("桌面连接")
        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (state.offline) item {
                Option(G.Network, "恢复连接", "当前处于离线模式，消息和草稿保留在本机。") {
                    nav.model.change { it.setOffline(false, now()) }
                }
            }
            sync.problem?.let { item { Label(it, color = Danger) } }
            if (device == null) {
                item(key = "pair") {
                    PairPanel(sync, state.offline)
                }
            } else {
                item {
                    ConnectionPanel(sync, device, state.offline)
                    Row(Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Label("桌面 Bot", Modifier.weight(1f), Ink, 18, true)
                        if (sync.canManage) Pill("新建 Bot", G.Plus, main = true) {
                            nav.go(Page.BotEditor(device.pin, device.deviceId))
                        }
                    }
                    if (!sync.connected && sync.problem == null && !state.offline) Label("正在读取 Bot 列表…")
                    if (sync.connected && sync.bots.isEmpty()) Label("这台电脑上还没有 Bot。")
                }
                items(sync.bots, key = { it.botId }) { card ->
                    val contact = desktopContact(device.pin, card.botId)
                    val chat = state.chats[contact] ?: return@items
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).clickable(onClickLabel = "打开私聊") { nav.show(contact) }
                            .heightIn(min = 52.dp).padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Avatar(chat)
                            Column(Modifier.weight(1f)) {
                                Label(chat.person.name, color = Ink, size = 16, strong = true, lines = 1)
                                Label(if (chat.person.name == card.botId) "打开私聊" else "ID · ${card.botId}", size = 13, lines = 1)
                            }
                        }
                        if (sync.canManage) Action(G.Edit, "编辑 ${card.botId}", 20) {
                            nav.go(Page.BotEditor(device.pin, device.deviceId, card.botId))
                        }
                    }
                }
                if (sync.connected && !sync.canManage) item {
                    Label("此设备可以私聊。要管理 Bot，请在电脑上勾选管理权限后重新配对。", size = 13)
                }
            }
        }
    }
}

@Composable
private fun PairPanel(sync: DesktopSync, offline: Boolean) {
    val nav = LocalNav.current
    var code by remember { mutableStateOf("") }
    val preview = remember(code) { previewInvite(code) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Mist).padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Glyph(G.Desktop, 32, Tint)
        Label("配对你的电脑", color = Ink, size = 22, strong = true)
        Label("在电脑上打开 WT-Bot Runtime，点击「生成配对二维码」。二维码 5 分钟内有效。", color = Ink)
        PairScanner(!sync.busy && !offline) { code = it }
    }
    Label("也可以粘贴配对码", Modifier.padding(top = 22.dp), Ink, 15, true)
    OutlinedTextField(
        value = code, onValueChange = { if (it.length <= 2048) code = it.trim() },
        label = { Text("配对码") }, singleLine = true, enabled = !sync.busy,
        shape = RoundedCornerShape(16.dp),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 12.dp)
            .semantics { contentDescription = "桌面配对码" },
    )
    if (preview != null) {
        Column(Modifier.fillMaxWidth().padding(bottom = 12.dp).background(Wash, RoundedCornerShape(16.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Label("确认电脑 · 指纹 ${preview.pin.take(12)}", color = Ink, strong = true)
            if (preview.host.isNotEmpty()) Label("直连 ${preview.host} · 端口 ${preview.port}", size = 13)
            preview.relay?.let { Label("中继 ${it.url}", size = 13) }
        }
    } else if (code.isNotEmpty()) Label("请检查配对码是否完整。", Modifier.padding(bottom = 10.dp), color = Danger)
    Pill(if (sync.busy) "正在连接…" else "配对电脑", G.Desktop, main = true,
        enabled = preview != null && !offline && !sync.busy) {
        nav.unfocus()
        // Keep the code in memory for a manual retry. PairPanel leaves composition on success.
        sync.pair(code)
    }
    Label("仅配对自己的电脑。配对后可查看所有桌面 Bot 私聊、发送消息和停止回复。消息由电脑交给模型服务，本地示例和群聊不上传。",
        Modifier.padding(top = 16.dp, bottom = 12.dp), size = 13)
    AdvancedToggle("命令行配对说明", advanced) { advanced = !advanced }
    if (advanced) {
        Label("管理 Bot 时加 --manage-bots。去掉 --qr 可复制文本配对码。", Modifier.padding(vertical = 10.dp), size = 13)
        SelectionContainer {
            Label("wtbot-runtime pair --host <电脑地址> --qr\nwtbot-runtime pair --relay --qr",
                Modifier.fillMaxWidth().background(Wash, RoundedCornerShape(16.dp)).padding(14.dp), Ink, 13)
        }
    }
}

@Composable
private fun AdvancedToggle(label: String, open: Boolean, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = toggle)
        .heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Label(label, Modifier.weight(1f), size = 14, strong = true)
        Glyph(if (open) G.Down else G.Next, 16, Muted)
    }
}

@Composable
private fun ConnectionPanel(sync: DesktopSync, device: RemoteDevice, offline: Boolean) {
    val nav = LocalNav.current
    var advanced by rememberSaveable(device.deviceId) { mutableStateOf(false) }
    val status = sync.status(device.pin, offline, nav.model.current).label
    val issue = sync.issue(nav.model.current)
    val route = when {
        device.host.isEmpty() -> "远程中继"
        device.relay == null -> "局域网直连"
        else -> "直连优先，支持中继"
    }
    Column(Modifier.fillMaxWidth().background(Mist, RoundedCornerShape(22.dp)).padding(18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(46.dp).background(Paper, CircleShape), Alignment.Center) { Glyph(G.Desktop, 25, Tint) }
            Column(Modifier.weight(1f)) {
                Label(status, color = if (sync.revoked || sync.paused || issue != null) Danger else Ink, size = 19, strong = true)
                Label(route, Modifier.padding(top = 2.dp), color = Ink, size = 13)
            }
            if (!sync.revoked && !offline && !sync.busy) {
                Action(G.Reset, "重新连接", 21, Tint, 42) { sync.refresh() }
            }
        }
        if (issue != null && sync.problem == null) {
            Label(issue, Modifier.padding(top = 12.dp), Danger, 13)
        } else if (sync.connected) Label(if (sync.canManage) "可以私聊和管理 Bot" else "可以私聊",
            Modifier.padding(top = 12.dp), Tint, 13, true)
    }
    BackgroundConnection(sync, offline)
    sync.relayUrl?.takeIf { device.relay == null || advanced }?.let { url ->
        val action = if (device.relay == null) "启用远程访问" else "更新远程访问"
        Option(G.Desktop, action, "需直连电脑，保留设备和聊天记录") {
            nav.sheet = Sheet.Confirm("${action}？", "连接 ${url}，直连不可用时通过它转发加密流量。中继可以看到连接地址、时间和流量大小。",
                "确认") { sync.enableRelay(url) }
        }
    }
    AdvancedToggle("连接详情与高级设置", advanced) { advanced = !advanced }
    if (advanced || sync.revoked) {
        Column(Modifier.fillMaxWidth().background(Wash, RoundedCornerShape(16.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (device.host.isNotEmpty()) Label("直连地址  ${device.host} · ${device.port}", color = Ink, size = 13)
                    device.relay?.let { Label("中继  ${it.url}", color = Ink, size = 13) }
                    Label("主机指纹  ${device.pin}", color = Ink, size = 13)
                    Label("本机设备 ID  ${device.deviceId}", color = Ink, size = 13)
                }
            }
            Option(G.Close, "解除配对", color = Danger, arrow = false) {
                if (!sync.busy) nav.sheet = Sheet.Confirm("解除桌面配对？",
                    "手机将删除连接凭据，保留本机草稿和近期记录。电脑上已经接收的工作会继续执行。",
                    "解除配对") { sync.forget() }
            }
        }
    }
}

@Composable
private fun BackgroundConnection(sync: DesktopSync, offline: Boolean) {
    val context = LocalContext.current
    val background = sync.background
    val permission = rememberLauncherForActivityResult(RequestPermission()) {
        background.changeEnabled(true)
    }
    Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Label("后台连接", color = Ink, size = 16, strong = true)
            Label(when {
                background.needsNotifications -> "请允许桌面私聊通知，方便随时停止后台连接。"
                !background.enabled -> "锁屏或切换应用后继续同步桌面私聊，会增加耗电和流量。"
                offline -> "离线模式下已暂停。"
                background.running && sync.issue(LocalNav.current.model.current) != null -> "后台连接已开启，正在重试。"
                background.running -> "正在同步桌面私聊，可从通知栏停止。"
                else -> "打开桌面私聊或有待发消息时启动。"
            }, Modifier.padding(top = 4.dp), size = 13)
        }
        Switch(checked = background.enabled, enabled = background.enabled || (!sync.busy && !sync.revoked && !sync.paused && !offline),
            modifier = Modifier.semantics { contentDescription = "后台连接" },
            onCheckedChange = { enable ->
                if (enable && Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                else background.changeEnabled(enable)
            })
    }
    if (background.needsNotifications) {
        Pill("通知设置") {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }
}

@Composable
internal fun DesktopNotice(chat: Conversation) {
    val nav = LocalNav.current
    val sync = nav.model.desktop
    val desk = chat.desktop ?: return
    val out = desk.outgoing
    val different = out != null && out.deviceId != sync.device?.deviceId && desk.pin == sync.device?.pin
    val problem = sync.issue(chat.contact)
    val label = when {
        sync.busy && sync.device == null -> return
        desk.pin != sync.device?.pin -> "此私聊保存在本机，请先配对原电脑"
        different -> "有一条旧设备的消息未确认，请先核对桌面历史"
        problem != null && (out == null || sync.paused || sync.revoked) -> problem
        else -> return
    }
    Row(Modifier.fillMaxWidth().background(Wash).clickable {
        when {
            different -> nav.sheet = Sheet.Confirm("放弃旧设备的待确认消息？",
                "仅移除手机上这条待确认记录。电脑可能已接收，建议先到对话详情核对桌面历史。",
                "放弃待确认记录") {
                nav.model.update(chat.contact) { it.forgetDesktopOutgoing(out.requestId, out.deviceId) }
                sync.wake(chat.contact)
            }
            problem != null && !sync.revoked -> sync.refresh()
            else -> nav.go(Page.Desktop)
        }
    }.padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Label(label, Modifier.weight(1f), size = 13)
        Label(when {
            different -> "处理"
            problem != null && !sync.revoked -> "重试"
            else -> "连接设置"
        }, color = Tint, size = 13, strong = true)
    }
}

@Composable
internal fun ArchivePage(chat: Conversation) {
    val model = LocalNav.current.model
    var cursors by remember(chat.contact) { mutableStateOf(listOf<Long?>(null)) }
    var page by remember { mutableStateOf<List<DesktopWork>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val state = model.workspace.collectAsState().value
    val offline = state?.offline == true
    LaunchedEffect(cursors, retry, offline) {
        page = null
        failed = false
        if (!offline) try {
            page = model.desktop.history(chat, cursors.last())
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    Column(Modifier.fillMaxSize()) {
        TopBar("桌面历史记录")
        val entries = page
        key(cursors.last()) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (entries.isNullOrEmpty()) item {
                    Label(when {
                        offline -> "离线模式下无法读取桌面历史。"
                        failed -> "暂时无法读取，请检查桌面连接。"
                        entries == null -> "正在读取…"
                        else -> "没有更多记录"
                    })
                    if (failed) Pill("重试") { retry++ }
                }
                items(entries.orEmpty(), key = { it.workId }) { work ->
                    Label(stamp(work.receivedAtMs), size = 12)
                    if (state?.showReplyStats == true) work.statistics()?.let { Label(it, size = 12) }
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Label(work.input.text, color = Ink, size = 16, strong = true)
                            Label(when {
                                !work.finished -> "正在处理"
                                work.state == "stopped" -> "已停止"
                                else -> work.replyLine().text
                            }, color = Ink, size = 16)
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Pill("较新记录", enabled = cursors.size > 1) { cursors = cursors.dropLast(1) }
            Pill("更早记录", enabled = !entries.isNullOrEmpty()) { cursors = cursors + entries!!.last().position }
        }
    }
}
