package dev.wthor.wtbot

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun LibraryPage(chat: Conversation) {
    val nav = LocalNav.current
    Column(Modifier.fillMaxSize()) {
        TopBar("文件与版本")
        LazyColumn(contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (chat.hasGuide) {
                item { GuideCard(2) }
                items(listOf(2, 1)) { v ->
                    Option(G.Clock, if (v == 2) "第二版" else "第一版", Guide.subtitle(v)) { nav.go(Page.Article(v)) }
                }
            }
            if (chat.allFiles.isNotEmpty()) {
                item { Section("对话附件") }
                items(chat.allFiles.reversed(), key = { it.key }) { item -> FileChip(item) { nav.go(Page.Preview(item)) } }
            } else if (!chat.hasGuide) item { BlankHint(G.Folder, "还没有文件", "发送的附件会收在这里") }
        }
    }
}

@Composable
private fun SaveFile(version: Int = 0, item: Attachment? = null) {
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(item?.mime ?: "text/html")) { uri ->
        if (uri != null) scope.launch {
            nav.model.notice = try {
                withContext(Dispatchers.IO) { nav.localFiles.export(uri, version, item) }
                "已保存到所选位置"
            } catch (_: Exception) { "保存失败，请更换位置重试" }
        }
    }
    Action(G.Download, "另存到设备") { save.launch(item?.name ?: "${Guide.title}-V$version.html") }
}

@Composable
fun GuidePage(start: Int, stop: Int) {
    val nav = LocalNav.current
    var version by rememberSaveable { mutableIntStateOf(start) }
    var showVersions by remember { mutableStateOf(false) }
    val stops = Guide.stops(version)
    var selected by rememberSaveable { mutableIntStateOf(stop) }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = if (stop in stops.indices) stop + 1 else 0)
    Column(Modifier.fillMaxSize()) {
        TopBar(Guide.title) {
            Action(G.Share, "分享路线", 20) { nav.share(Guide.plain(version)) }
            SaveFile(version = version)
        }
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(12.dp, 10.dp, 12.dp, 18.dp)) {
            item {
                Image(nav.model.cover, "日落时分的海边灯塔", Modifier.padding(horizontal = 10.dp)
                    .fillMaxWidth().aspectRatio(2.12f).clip(RoundedCornerShape(19.dp)), contentScale = ContentScale.Crop)
                Label(Guide.subtitle(version), Modifier.padding(horizontal = 10.dp).padding(top = 24.dp), Ink, 24, true)
                Label("约 3 公里   ·   ${stops.first().time} — ${stops.last().time}",
                    Modifier.padding(horizontal = 10.dp).padding(top = 7.dp, bottom = 16.dp))
            }
            itemsIndexed(stops) { i, stop ->
                val chosen = selected == i
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (chosen) Mist else Paper)
                    .clickable(onClickLabel = if (chosen) "取消选择" else "选择这一站") { selected = if (chosen) -1 else i }
                    .padding(horizontal = 10.dp, vertical = 15.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Label(stop.time, Modifier.padding(top = 2.dp), Tint, size = 15, strong = true)
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Label(stop.title, Modifier.weight(1f), Ink, 18, true)
                            if (chosen) Glyph(G.Check, 17, Tint)
                        }
                        Label(stop.text, Modifier.padding(top = 7.dp), Ink, LocalChatSize.current - 1)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                Row(Modifier.clip(CircleShape).clickable(onClickLabel = "切换版本") { showVersions = true }
                    .heightIn(min = 48.dp).padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Label(if (version == 2) "第二版" else "第一版", color = Ink, size = 15)
                    Glyph(G.Down, 15, Muted)
                }
                DropdownMenu(expanded = showVersions, onDismissRequest = { showVersions = false },
                    shape = RoundedCornerShape(17.dp), containerColor = Paper) {
                    for (v in listOf(2, 1)) {
                        DropdownMenuItem(text = {
                            Column(Modifier.padding(vertical = 8.dp).widthIn(max = 220.dp)) {
                                Label(if (v == 2) "第二版" else "第一版", color = Ink, size = 16, strong = v == version)
                                Label(Guide.feedback(v), Modifier.padding(top = 3.dp), size = 13)
                            }
                        }, trailingIcon = { if (v == version) Glyph(G.Check, 18, Tint) }, onClick = {
                            showVersions = false
                            if (version != v) {
                                version = v
                                selected = -1
                                list.requestScrollToItem(0)
                            }
                        })
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Pill(if (selected >= 0) "引用这段" else "继续问", G.Quote, main = true) {
                val part = stops.getOrNull(selected)?.let { "\n${it.title} · ${it.text}" } ?: " · " + Guide.subtitle(version)
                nav.quote("${Guide.title} · 第 ${version} 版$part", QuoteSource.Route(version, selected))
            }
        }
    }
}

fun sizeLabel(bytes: Long) = when {
    bytes >= 1048576 -> "%.1f MB".format(bytes / 1048576f)
    bytes >= 1024 -> "%.1f KB".format(bytes / 1024f)
    else -> "$bytes B"
}

@Composable
fun FileChip(item: Attachment, onDelete: (() -> Unit)? = null, onOpen: () -> Unit) {
    val nav = LocalNav.current
    val image = item.mime.startsWith("image/")
    val audio = item.mime.startsWith("audio/")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Wash).clickable(onClick = onOpen).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(Mist), Alignment.Center) {
            Glyph(when { image -> G.Image; audio -> G.Audio; else -> G.File }, 22, Tint)
            if (image) {
                val bitmap by produceState<Bitmap?>(null, item.key) {
                    value = withContext(Dispatchers.IO) { runCatching { nav.localFiles.bitmap(item, 180) }.getOrNull() }
                }
                bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            }
        }
        Column(Modifier.weight(1f)) {
            Label(item.name, color = Ink, size = 15, strong = true, lines = 1)
            Label(if (item.duration > 0) "${item.duration} 秒" else sizeLabel(item.size), size = 12)
        }
        if (onDelete != null) Action(G.Close, "移除附件", 16, Muted, 36, onDelete) else Glyph(G.Next, 16, Muted)
    }
}

private fun renderPage(file: File, index: Int): Pair<Bitmap, Int> {
    val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    fd.use {
        PdfRenderer(fd).use { pdf ->
            pdf.openPage(index).use { page ->
                val ratio = 2048f / maxOf(page.width, page.height)
                val bitmap = createBitmap((page.width * ratio).toInt().coerceAtLeast(1), (page.height * ratio).toInt().coerceAtLeast(1))
                bitmap.eraseColor(android.graphics.Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return bitmap to pdf.pageCount
            }
        }
    }
}

@Composable
private fun ZoomImage(bitmap: Bitmap) {
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)).pointerInput(bitmap) {
        detectTransformGestures { _, pan, zoom, _ ->
            scale = (scale * zoom).coerceIn(1f, 6f)
            val x = size.width * (scale - 1f) / 2
            val y = size.height * (scale - 1f) / 2
            offset = Offset((offset.x + pan.x).coerceIn(-x, x), (offset.y + pan.y).coerceIn(-y, y))
        }
    }) {
        Image(bitmap.asImageBitmap(), "文件预览", Modifier.fillMaxSize().graphicsLayer {
            scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
        }, contentScale = ContentScale.Fit)
    }
}

@Composable
fun PreviewPage(item: Attachment, startPage: Int) {
    val nav = LocalNav.current
    val path = nav.localFiles.path(item)
    val audio = item.mime.startsWith("audio/")
    val pdf = item.mime == "application/pdf"
    var index by rememberSaveable(item.key, startPage) { mutableIntStateOf(startPage) }
    var count by remember { mutableIntStateOf(0) }
    var text by remember { mutableStateOf("") }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var error by remember { mutableStateOf(false) }
    val canQuote = Page.Share !in nav.pages
    LaunchedEffect(item, index) {
        error = false
        bitmap = null
        try {
            when {
                pdf -> {
                    val page = withContext(Dispatchers.IO) { renderPage(path, index) }
                    bitmap = page.first
                    count = page.second
                }
                item.mime.startsWith("image/") -> bitmap = withContext(Dispatchers.IO) { nav.localFiles.bitmap(item, 2560) }
                item.mime.startsWith("text/") && item.size <= 1_048_576 -> text = withContext(Dispatchers.IO) {
                    path.readText().ifBlank { "文件内容为空" }
                }
                !audio -> error = true
            }
        } catch (_: Exception) { error = true }
    }
    Column(Modifier.fillMaxSize()) {
        TopBar(item.name) { SaveFile(item = item) }
        Box(Modifier.fillMaxWidth().weight(1f).padding(12.dp), Alignment.Center) {
            when {
                error -> BlankHint(G.File, "无法直接预览", "${item.mime} · ${sizeLabel(item.size)}")
                audio -> AudioPlayer(path)
                text.isNotEmpty() -> SelectionContainer(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(8.dp)) {
                    Label(text, color = Ink, size = 16)
                }
                bitmap != null -> ZoomImage(bitmap!!)
                else -> CircularProgressIndicator()
            }
        }
        if (pdf && count > 0) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Pill("上一页", enabled = index > 0) { index-- }
            Label("${index + 1} / $count", Modifier.padding(horizontal = 20.dp))
            Pill("下一页", enabled = index < count - 1) { index++ }
        }
        FlowRow(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("用其他应用打开", G.Expand) {
                try {
                    nav.context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(nav.localFiles.uri(item), item.mime)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                } catch (_: ActivityNotFoundException) { nav.model.notice = "没有能打开此格式的应用，可先另存到设备。" }
            }
            if (canQuote) Pill(if (pdf && count > 0) "问这一页" else "继续问", G.Quote, true) {
                val suffix = if (pdf && count > 0) " · 第 ${index + 1} 页" else ""
                nav.quote(item.name + suffix, QuoteSource.File(item.key, index))
            }
        }
    }
}

@Composable
fun Photo(item: Attachment) {
    val nav = LocalNav.current
    val ratio = (item.imageRatio ?: 1f).coerceIn(.72f, 1.9f)
    val image by produceState<Result<Bitmap>?>(null, item.key) {
        value = withContext(Dispatchers.IO) { runCatching { nav.localFiles.bitmap(item, 1024) } }
    }
    Box(Modifier.width(minOf(244.dp, 280.dp * ratio)).aspectRatio(ratio)
        .clip(RoundedCornerShape(18.dp)).background(Wash).clickable { nav.go(Page.Preview(item)) }, Alignment.Center) {
        val bitmap = image?.getOrNull()
        if (bitmap == null) Glyph(G.Image, 26, Muted, item.name)
        else Image(bitmap.asImageBitmap(), item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}
