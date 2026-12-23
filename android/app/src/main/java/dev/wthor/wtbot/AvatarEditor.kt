package dev.wthor.wtbot

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun EditablePortrait(label: String, enabled: Boolean, edit: () -> Unit, portrait: @Composable () -> Unit) {
    Box(Modifier.clickable(enabled = enabled, onClickLabel = label, onClick = edit)
        .semantics { contentDescription = label }) {
        portrait()
        if (enabled) Box(Modifier.align(Alignment.BottomEnd).size(27.dp).border(2.dp, Paper, CircleShape)
            .background(Tint, CircleShape), Alignment.Center) {
            Glyph(G.Camera, 15, MaterialTheme.colorScheme.onPrimary)
        }
    }
}

private fun Context.captureFile() = File(cacheDir, "camera/avatar.jpg")

/** Keep launchers registered while the system picker temporarily suspends the desktop connection. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AvatarEditor(page: Page.BotEditor, enabled: Boolean) {
    val nav = LocalNav.current
    val sync = nav.model.desktop
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var textEditor by rememberSaveable { mutableStateOf(false) }

    fun update(text: String = "", photo: AvatarPhoto? = null) {
        val draft = page.draft ?: return
        page.photo = photo
        page.draft = draft.copy(value = draft.value.copy(avatar = text, avatarId = photo?.id))
        page.avatarMenu = false
    }

    fun open(uri: Uri, capture: File? = null) {
        loading = true
        scope.launch {
            try { page.cropSource = readAvatarSource(context, uri) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { nav.model.notice = "无法读取这张照片，请选择其他图片。" }
            finally {
                capture?.delete()
                loading = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri -> if (uri != null) open(uri) }
    fun cameraUri() = FileProvider.getUriForFile(context, "${context.packageName}.files", context.captureFile())
    val camera = rememberLauncherForActivityResult(TakePicture()) { ok ->
        if (ok) open(cameraUri(), context.captureFile()) else context.captureFile().delete()
    }
    fun launch(action: () -> Unit) {
        page.avatarMenu = false
        try { action() }
        catch (_: android.content.ActivityNotFoundException) { nav.model.notice = "没有可用的应用，请换一种方式选择头像。" }
        catch (_: SecurityException) { nav.model.notice = "暂时无法访问照片或相机。" }
    }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (granted) launch {
            val file = context.captureFile()
            file.parentFile?.mkdirs()
            file.delete()
            camera.launch(cameraUri())
        } else nav.model.notice = "没有相机权限，仍可从相册选择照片。"
    }

    if (loading) {
        // Local photos usually decode within a frame. Avoid flashing a second window.
        var slow by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { delay(350); slow = true }
        if (slow) Dialog(onDismissRequest = {}) { CircularProgressIndicator(color = Tint) }
    }
    val source = page.cropSource
    if (source != null) {
        AvatarCropDialog(source, cancel = { page.cropSource = null }) {
            update(photo = it)
            page.cropSource = null
        }
    }
    val value = page.draft?.value ?: return
    if (page.avatarMenu && enabled) {
        ModalBottomSheet(
            onDismissRequest = { page.avatarMenu = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
            containerColor = Paper, contentColor = Ink,
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(bottom = 22.dp)) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    BotAvatar(value.avatar, 60, value.botId, page.pin, value.avatarId, page.photo?.takeIf { it.id == value.avatarId }?.bitmap)
                    Column {
                        Label("更换头像", color = Ink, size = 19, strong = true)
                        Label(if (sync.avatarImages) "保存后同步到已配对的设备" else "更新电脑上的 Runtime 后可设置照片", size = 13)
                    }
                }
                if (sync.avatarImages) {
                    Option(G.Image, "从相册选择", arrow = false) {
                        launch { picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
                    }
                    Option(G.Camera, "拍照", arrow = false) { launch { permission.launch(Manifest.permission.CAMERA) } }
                }
                Option(G.Smile, "文字或 emoji", arrow = false) {
                    page.avatarMenu = false
                    textEditor = true
                }
                if (value.avatar.isNotEmpty() || value.avatarId != null) {
                    Option(G.Reset, "恢复默认头像", arrow = false) { update() }
                }
            }
        }
    }
    if (textEditor) {
        var text by rememberSaveable { mutableStateOf(value.avatar) }
        val short = text.trim()
        val valid = short.codePointCount(0, short.length) in 1..8 && !text.any(Char::isISOControl)
        AlertDialog(
            onDismissRequest = { textEditor = false },
            title = { Label("文字或 emoji", color = Ink, size = 19, strong = true) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        listOf("🌱", "🐈", "📚", "🌤️", "🌊", "🤖").forEach { emoji ->
                            Box(Modifier.weight(1f).height(44.dp).clip(CircleShape).clickable { text = emoji },
                                Alignment.Center) { Label(emoji, size = 22) }
                        }
                    }
                    OutlinedTextField(text, { text = it }, label = { Text("头像") }, singleLine = true,
                        isError = text.isNotEmpty() && !valid,
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "头像" })
                    Label("最多 8 个字符。小头像显示首字或单个 emoji。", size = 13)
                }
            },
            confirmButton = { TextButton(enabled = valid, onClick = {
                update(short)
                textEditor = false
            }) { Text("使用头像") } },
            dismissButton = { TextButton(onClick = { textEditor = false }) { Text("取消") } },
        )
    }
}

@Composable
internal fun AvatarCropDialog(source: Bitmap, cancel: () -> Unit, apply: (AvatarPhoto) -> Unit) {
    val scope = rememberCoroutineScope()
    val image = remember(source) { source.asImageBitmap() }
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    var x by rememberSaveable { mutableFloatStateOf(.5f) }
    var y by rememberSaveable { mutableFloatStateOf(.5f) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    fun frame() = AvatarCrop(zoom, x, y)
    fun set(next: AvatarCrop) {
        zoom = next.zoom
        x = next.centerX
        y = next.centerY
    }
    Dialog(onDismissRequest = { if (!busy) cancel() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(Paper).safeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 58.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Action(G.Close, "取消裁剪") { if (!busy) cancel() }
                Label("裁剪头像", Modifier.weight(1f).padding(horizontal = 8.dp), Ink, 19, true)
                Pill(if (busy) "处理中…" else "使用头像", main = true, enabled = !busy) {
                    if (busy) return@Pill
                    busy = true
                    val selected = frame()
                    scope.launch {
                        try { apply(AvatarPhoto.crop(source, selected)) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = true }
                        finally { busy = false }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 26.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center) {
                Canvas(Modifier.widthIn(max = 420.dp).aspectRatio(1f).clip(CircleShape)
                    .background(androidx.compose.ui.graphics.Color.White)
                    .semantics { contentDescription = "头像裁剪预览" }
                    .pointerInput(source, busy) {
                        if (!busy) detectTransformGestures { center, pan, scale, _ ->
                            val side = size.width.toFloat().coerceAtLeast(1f)
                            set(frame().move(source.width, source.height, zoom * scale, pan.x / side, pan.y / side,
                                center.x / side - .5f, center.y / side - .5f))
                        }
                    }) {
                    val (left, top, side) = frame().square(source.width, source.height)
                    drawImage(image, srcOffset = IntOffset(left, top), srcSize = IntSize(side, side),
                        dstSize = IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.Medium)
                }
            }
            if (error) Label("处理失败，请换一张照片。", color = Danger)
            else Label("拖动调整位置，双指或滑杆缩放")
            Row(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Slider(value = zoom, onValueChange = { set(frame().move(source.width, source.height, it)) },
                    colors = SliderDefaults.colors(inactiveTrackColor = Mist),
                    valueRange = 1f..5f, enabled = !busy, modifier = Modifier.weight(1f)
                        .semantics { contentDescription = "头像缩放" })
                Action(G.Reset, "重置裁剪", 20, Tint) { if (!busy) set(AvatarCrop()) }
            }
        }
    }
}
