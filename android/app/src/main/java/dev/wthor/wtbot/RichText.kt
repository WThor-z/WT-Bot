package dev.wthor.wtbot

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val bold = Regex("\\*\\*([^*]+)\\*\\*")

@Composable
fun MessageText(body: AnnotatedString, size: Int, height: Int, match: TextRange?) {
    if (match == null || match.collapsed) {
        Text(body, color = Ink, fontSize = size.sp, lineHeight = height.sp)
        return
    }
    // For a long answer, bring the quoted line itself into the viewport.
    val start = match.start
    val requester = remember { BringIntoViewRequester() }
    var bounds by remember(start) { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    val accent = Tint
    val selected = buildAnnotatedString {
        append(body)
        addStyle(SpanStyle(color = accent, background = accent.copy(.13f)), start, match.end)
    }
    Text(selected, Modifier.bringIntoViewRequester(requester), color = Ink, fontSize = size.sp,
        lineHeight = height.sp, onTextLayout = { bounds = it.getBoundingBox(start) })
    LaunchedEffect(bounds) { bounds?.let { requester.bringIntoView(it) } }
}

// Selections use offsets in the original text. The renderer hides paired ** markers.
private fun String.displayIndex(raw: Int): Int {
    var result = raw
    for (span in bold.findAll(this)) {
        result -= (raw - span.range.first).coerceIn(0, 2)
        result -= (raw - (span.range.last - 1)).coerceIn(0, 2)
    }
    return result
}

@Composable
private fun Modifier.revealBlock(active: Boolean): Modifier {
    if (!active) return this
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(requester) { requester.bringIntoView() }
    return bringIntoViewRequester(requester)
}

@Composable
fun RichText(text: String, source: QuoteSource.Message? = null, match: TextRange? = null) {
    val size = LocalChatSize.current
    val parts = remember(text) { text.split("\n\n") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        var offset = 0
        for (part in parts) {
            val start = offset
            val end = start + part.length
            offset = end + 2
            // Only the first selected paragraph may move the viewport.
            val selected = match?.takeIf { it.start in start until end }
            when {
                part.startsWith("```") -> CodeBlock(part, source?.copy(start = start), selected != null)
                part.startsWith("|") -> TableBlock(part, source = source?.copy(start = start), reveal = selected != null)
                else -> {
                    val body = remember(part) {
                        buildAnnotatedString {
                            var start = 0
                            for (match in bold.findAll(part)) {
                                append(part.substring(start, match.range.first))
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(match.groupValues[1]) }
                                start = match.range.last + 1
                            }
                            append(part.substring(start))
                        }
                    }
                    val range = selected?.let {
                        TextRange(part.displayIndex(it.start - start), part.displayIndex(minOf(end, it.end) - start))
                    }
                    MessageText(body, size, size + 11, range)
                }
            }
        }
    }
}

@Composable
private fun CodeBlock(part: String, source: QuoteSource.Message?, reveal: Boolean) {
    val nav = LocalNav.current
    val code = part.substringAfter('\n', "").removeSuffix("```").trimEnd()
    Column(Modifier.revealBlock(reveal).fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(Wash)) {
        Row(Modifier.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Label(part.substringBefore('\n').removePrefix("```"), Modifier.weight(1f), strong = true)
            Action(G.Copy, "复制代码", 17, Muted, 42) { nav.copy(code) }
            Action(G.Expand, "展开代码", 17, Muted, 42) { nav.go(Page.Block(code, true, source?.copy(start = source.start + part.indexOf(code)))) }
        }
        Text(code, Modifier.keepHorizontalGestures().horizontalScroll(rememberScrollState()).padding(14.dp, 4.dp, 14.dp, 16.dp),
            color = Ink, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp)
    }
}

@Composable
private fun TableBlock(part: String, expanded: Boolean = false, source: QuoteSource.Message? = null, reveal: Boolean = false) {
    val nav = LocalNav.current
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.revealBlock(reveal).clip(shape).border(1.dp, DividerInk, shape)) {
        if (!expanded) {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Label("表格", Modifier.weight(1f), strong = true)
                Action(G.Copy, "复制表格", 17, Muted, 42) { nav.copy(part) }
                Action(G.Expand, "展开表格", 17, Muted, 42) { nav.go(Page.Block(part, false, source)) }
            }
        }
        TableRows(part)
    }
}

@Composable
private fun TableRows(part: String) {
    Column(Modifier.keepHorizontalGestures().horizontalScroll(rememberScrollState())) {
        part.lines().forEachIndexed { row, line ->
            Row(Modifier.background(if (row == 0) Wash else Paper)) {
                line.trim('|').split('|').forEach {
                    Label(it.trim(), Modifier.width(110.dp).padding(11.dp), Ink, 15, row == 0)
                }
            }
        }
    }
}

@Composable
fun BlockPage(block: Page.Block) {
    val nav = LocalNav.current
    var wrap by remember { mutableStateOf(true) }
    Column(Modifier.fillMaxSize()) {
        TopBar(if (block.isCode) "代码" else "表格") {
            Action(G.Copy, "复制全部") { nav.copy(block.body) }
            Action(G.Share, "分享内容") { nav.share(block.body) }
        }
        SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            if (block.isCode) {
                Text(block.body, if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState()),
                    color = Ink, fontFamily = FontFamily.Monospace, fontSize = 15.sp, lineHeight = 24.sp)
            } else TableBlock(block.body, expanded = true)
        }
        Row(Modifier.padding(16.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (block.isCode) Pill(if (wrap) "取消换行" else "自动换行") { wrap = !wrap }
            Spacer(Modifier.weight(1f))
            Pill("继续问", G.Quote, true) { nav.quote(block.body, block.source) }
        }
    }
}
