package dev.wthor.wtbot

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp

private fun draftValue(text: String) = TextFieldValue(text, TextRange(text.length))

private fun TextFieldValue.mention(name: String): TextFieldValue {
    val start = selection.min
    val before = text.take(start)
    val prefix = when {
        before.endsWith('@') -> ""
        before.isEmpty() || before.last().isWhitespace() -> "@"
        else -> " @"
    }
    val token = "$prefix$name "
    return TextFieldValue(text.replaceRange(start, selection.max, token), TextRange(start + token.length))
}

// Read animation values during measurement, in the same frame as safeDrawingPadding.
private fun Modifier.editorInsets(
    progress: () -> Float, start: Dp, end: Dp, openInset: Dp, lift: Dp = 0.dp,
) = layout { measurable, constraints ->
    val fraction = progress()
    val left = lerp(start, openInset, fraction).roundToPx()
    val right = lerp(end, openInset, fraction).roundToPx()
    val bottom = (lift * fraction).roundToPx()
    val child = measurable.measure(constraints.offset(-left - right, -bottom))
    layout(child.width + left + right, child.height + bottom) { child.placeRelative(left, 0) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Composer(chat: Conversation, offline: Boolean, compact: Boolean, short: Boolean) {
    val nav = LocalNav.current
    val draft = chat.draft
    // Only the text belongs to the saved draft. Keep the selection and composing region local.
    var input by remember { mutableStateOf(draftValue(draft.text)) }
    val field = if (input.text == draft.text) input else draftValue(draft.text)
    if (field !== input) SideEffect { input = field }
    fun edit(next: TextFieldValue) {
        val changed = next.text != input.text
        input = next
        if (changed) nav.model.draft(chat.contact) { it.copy(text = next.text) }
    }
    // Snapshot the selection before the sheet takes focus and Android collapses it.
    fun insertMember(name: String) = edit(field.mention(name))

    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var lastFocus by remember { mutableIntStateOf(nav.focusInput) }
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val source = WindowInsets.imeAnimationSource.getBottom(density)
    val target = WindowInsets.imeAnimationTarget.getBottom(density)
    val navigation = WindowInsets.navigationBars.getBottom(density)
    val closing = source > navigation && target <= navigation
    val imeVisible = WindowInsets.isImeVisible && !closing
    // A closing IME can belong to the previous sheet. Fold visually without stealing focus
    // from an editor that has just been reopened by a mention or a quote.
    var folded by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) { folded = !imeVisible && focused }
    // Tapping a bubble clears focus before the IME starts moving. Keep following that
    // keyboard until it is hidden, but ignore the keyboard of a search field or a sheet.
    var editorIme by remember { mutableStateOf(false) }
    SideEffect {
        if (focused && imeVisible) editorIme = true
        else if (!imeVisible && !closing) editorIme = false
    }
    val editing = (focused && !folded) || (editorIme && imeVisible)
    LaunchedEffect(nav.focusInput) {
        if (lastFocus != nav.focusInput) {
            lastFocus = nav.focusInput
            focus.requestFocus()
            keyboard?.show()
        }
    }

    val context = draft.files.isNotEmpty() || draft.quote.isNotBlank()
    val keepOpen = context || '\n' in draft.text
    val expanded = !compact && (keepOpen || editing && !closing)
    val folding = closing && editorIme && !keepOpen && !compact
    val opening = animateFloatAsState(
        if (expanded || folding) 1f else 0f,
        if (expanded || folding) tween(200) else snap(), label = "展开输入栏",
    )
    // The IME already supplies an eased trajectory. Do not run a second tween after it hides.
    val progress: () -> Float = {
        when {
            compact -> 0f
            folding -> {
                val remaining = (ime.getBottom(density) - navigation).toFloat() / (source - navigation)
                remaining.coerceIn(0f, opening.value)
            }
            expanded -> opening.value
            else -> 0f
        }
    }
    val inset = if (compact) 12.dp else 22.dp
    val shape = RoundedCornerShape(27.dp)
    val dark = Paper.luminance() < .5f
    val surface = if (dark) MaterialTheme.colorScheme.surfaceContainerHigh else Color.White
    val shadow = Shadow(
        radius = 13.dp, color = Color.Black.copy(alpha = if (dark) .22f else .075f),
        offset = DpOffset(0.dp, 1.dp),
    )
    val extra = when {
        !compact -> null
        chat.queue.isNotEmpty() -> G.Clock
        draft.files.isNotEmpty() -> G.File
        draft.quote.isNotEmpty() -> G.Quote
        chat.savedDrafts.isNotEmpty() -> G.Edit
        offline -> G.Network
        else -> null
    }
    val controls = 1 + (if (chat.playing != null || chat.desktop?.active != null || chat.desktop?.outgoing != null) 1 else 0) + (if (extra != null) 1 else 0)
    val barHeight = if (short) 48.dp else 54.dp
    val gap = if (short) 0.dp else 3.dp

    Column(Modifier.fillMaxWidth().editorInsets(progress, inset, inset, 14.dp)
        .padding(top = if (short) 0.dp else 9.dp, bottom = if (short) 2.dp else 14.dp)) {
        if (!compact) Column(Modifier.fillMaxWidth().animateContentSize(tween(160))) {
            WaitingRows(chat, offline, compact = true)
        }
        Column(Modifier.fillMaxWidth().dropShadow(shape, shadow).clip(shape).background(surface)
            .border(.6.dp, Ink.copy(alpha = if (dark) .09f else .045f), shape)) {
            if (!compact && (context || chat.savedDrafts.isNotEmpty())) {
                Column(Modifier.padding(horizontal = 10.dp).padding(top = 4.dp)) { DraftExtras(chat) }
            }
            Box(Modifier.fillMaxWidth().keepHorizontalGestures()) {
                // A single editor stays attached throughout the transition, including IME composition.
                val style = TextStyle(fontSize = 18.sp, color = Ink, lineHeight = 25.sp)
                val hint = when {
                    context -> "补充说明…"
                    chat.person.group -> "发消息"
                    else -> "问问${chat.person.name}"
                }
                BasicTextField(
                    value = field,
                    onValueChange = ::edit,
                    modifier = Modifier.fillMaxWidth().editorInsets(
                        progress, 48.dp + gap, 48.dp * controls + gap, 18.dp, lift = 52.dp,
                    ).heightIn(min = barHeight).focusRequester(focus)
                        .onFocusChanged { focused = it.isFocused; folded = false }
                        .semantics { contentDescription = "消息输入框" },
                    maxLines = when {
                        short -> 1
                        compact -> 3
                        else -> 5
                    },
                    cursorBrush = SolidColor(if (folded) Color.Transparent else Tint),
                    textStyle = style,
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxWidth().padding(vertical = 11.dp), contentAlignment = Alignment.CenterStart) {
                            if (draft.text.isEmpty()) {
                                val alignment = Alignment { size, space, direction ->
                                    val bias = if (compact && editing) -1f else -progress()
                                    BiasAlignment(bias, 0f).align(size, space, direction)
                                }
                                Text(hint, Modifier.align(alignment), color = Muted.copy(alpha = .85f),
                                    style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            inner()
                        }
                    },
                )
                Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(barHeight).padding(horizontal = gap),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (chat.desktop != null) {
                        Action(G.Plus, "桌面工具", size = 28) { nav.unfocus(); nav.sheet = Sheet.DesktopTools }
                    } else {
                        Action(G.Plus, "添加附件", size = 28) { nav.unfocus(); nav.sheet = Sheet.Add(::insertMember) }
                    }
                    AnimatedVisibility(chat.person.group && expanded,
                        enter = fadeIn(tween(100, delayMillis = 100)), exit = fadeOut(tween(70))) {
                        Action(G.At, "提及成员", size = 23) { nav.unfocus(); nav.sheet = Sheet.Mention(::insertMember) }
                    }
                    Spacer(Modifier.weight(1f))
                    if (extra != null) Action(extra, "草稿和排队消息", 20, Tint) {
                        nav.unfocus()
                        nav.sheet = Sheet.Extras
                    }
                    ReplyActions(chat, offline)
                }
            }
        }
    }
}

@Composable
private fun ReplyActions(chat: Conversation, offline: Boolean) {
    val model = LocalNav.current.model
    val remote = chat.desktop
    val waiting = remote?.active != null || remote?.outgoing != null
    if (waiting) Action(G.Stop, "停止生成", 22, Ink) { model.desktop.stop(chat) }
    chat.playing?.let { playback ->
        Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "停止生成") {
            model.update(chat.contact) {
                if (it.playing?.line?.id == playback.line.id) it.finish(now(), stop = true) else it
            }
        }, Alignment.Center) {
            Box(Modifier.size(36.dp).background(Ink, CircleShape), Alignment.Center) {
                Glyph(G.Stop, 21, Paper, "停止生成")
            }
        }
    }
    val enabled = chat.draft.ready && !model.importing
    val action = when {
        offline -> "加入待发送"
        chat.playing != null || waiting -> "加入队列，当前回复结束后发送"
        else -> "发送"
    }
    val background by animateColorAsState(if (enabled) Tint else Wash, tween(140), label = "发送键背景")
    val foreground by animateColorAsState(
        if (enabled) MaterialTheme.colorScheme.onPrimary else Muted, tween(140), label = "发送键图标",
    )
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = action, enabled = enabled) {
        model.send(chat.contact)
    }, Alignment.Center) {
        Box(Modifier.size(36.dp).background(background, CircleShape), Alignment.Center) {
            Glyph(G.Up, 22, foreground, "发送", 2.2f)
        }
    }
}
