package dev.wthor.wtbot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Ink @Composable get() = MaterialTheme.colorScheme.onSurface
val Paper @Composable get() = MaterialTheme.colorScheme.surface
val Muted @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
val Wash @Composable get() = MaterialTheme.colorScheme.surfaceContainer
val DividerInk @Composable get() = MaterialTheme.colorScheme.outlineVariant
val Tint @Composable get() = MaterialTheme.colorScheme.primary
val Mist @Composable get() = MaterialTheme.colorScheme.primaryContainer
val Danger @Composable get() = MaterialTheme.colorScheme.error
val LocalChatSize = compositionLocalOf { 17 }

@Composable
fun BotTheme(appearance: Appearance, font: Int, content: @Composable () -> Unit) {
    val dark = when (appearance) {
        Appearance.System -> isSystemInDarkTheme()
        Appearance.Day -> false
        Appearance.Night -> true
    }
    val colors = if (dark) darkColorScheme(
        primary = Color(0xFF95D2BF), onPrimary = Color(0xFF0C3530),
        primaryContainer = Color(0xFF263C37), onPrimaryContainer = Color(0xFFC5EBDC),
        surface = Color(0xFF161A1A), onSurface = Color(0xFFEDEFEA),
        surfaceContainer = Color(0xFF222727), onSurfaceVariant = Color(0xFFABB4B1),
        surfaceContainerHighest = Color(0xFF36423F), outline = Color(0xFF8D9D96),
        outlineVariant = Color(0xFF343A38), surfaceContainerHigh = Color(0xFF292F2D),
    ) else lightColorScheme(
        primary = Color(0xFF216D60), onPrimary = Color.White,
        primaryContainer = Color(0xFFEBF2EE), onPrimaryContainer = Color(0xFF183D35),
        surface = Color(0xFFFEFDFB), onSurface = Color(0xFF222825),
        surfaceContainer = Color(0xFFF3F3EF), onSurfaceVariant = Color(0xFF707773),
        surfaceContainerHighest = Color(0xFFE6ECE9), outline = Color(0xFF74817B),
        outlineVariant = Color(0xFFE6E7E2), surfaceContainerHigh = Color(0xFFF2F2EE),
        error = Color(0xFFB94138),
    )
    CompositionLocalProvider(LocalChatSize provides font) {
        MaterialTheme(colorScheme = colors) {
            CompositionLocalProvider(LocalContentColor provides Ink, content = content)
        }
    }
}

enum class G(val d: String) {
    Menu("M2.5 8h19M2.5 16h13"),
    Open("M5 19L19 5M7 5h12v12"),
    More("M4 12h.3m7.55 0h.3m7.55 0h.3"),
    Down("M6 9l6 6 6 -6"),
    Up("M12 20V4m-7 7 7 -7 7 7"),
    Next("M9 5l7 7 -7 7"),
    Back("M20 12H4m7 -7 -7 7 7 7"),
    Bottom("M12 4v16m-7 -7 7 7 7 -7"),
    Edit("M13 4H6q-3 0 -3 3v11q0 3 3 3h11q3 0 3 -3v-7M10 14l.6 -3L18 3.5q1.2 -1.2 2.5 0t0 2.5L13 13.5Z"),
    Check("M4 12l5.5 5.5L20 6"),
    Close("M5.5 5.5l13 13M18.5 5.5l-13 13"),
    Plus("M4 12h16M12 4v16"),
    Copy("M10 8h8q3 0 3 3v7q0 3 -3 3h-8q-3 0 -3 -3v-7q0 -3 3 -3zM3 15V6q0 -3 3 -3h9"),
    Audio("M3 9v6M7.5 5v14M12 2v20M16.5 6v12M21 9v6"),
    Stop("M6 6h12v12H6z"),
    Play("M7 4v16l13 -8z"),
    Share("M12 14V3m-5 5 5 -5 5 5M5 10H3v9q0 2 2 2h14q2 0 2 -2v-9h-2"),
    Download("M12 3v12m-5 -5 5 5 5 -5M4 16v3q0 2 2 2h12q2 0 2 -2v-3"),
    Quote("M9 5l-6 6 6 6M3 11h11q7 0 7 8"),
    Search("M18 10.5a7.5 7.5 0 1 1 -15 0 7.5 7.5 0 1 1 15 0M16 16l5 5"),
    People("M13 8a4 4 0 1 1 -8 0 4 4 0 1 1 8 0M2 20a7 6 0 0 1 14 0M16 4q6 3 0 8M18 14q4 1 4 6"),
    Clock("M21 12a9 9 0 1 1 -18 0 9 9 0 1 1 18 0M12 7v5l3.5 2"),
    Memory("M5 4q6 -3 7 1 1 -4 7 -1v16q-4 -2 -7 0 -3 -2 -7 0zM12 5v15"),
    Shield("M12 2q4 3 8 3v6q0 7 -8 11 -8 -4 -8 -11V5q4 0 8 -3ZM8.5 11.5l2.5 2.5 4.5 -5"),
    Camera("M3 9q0 -2 2 -2h3l1.5 -3h5L16 7h3q2 0 2 2v9q0 2 -2 2H5q-2 0 -2 -2zM16 13a4 4 0 1 1 -8 0 4 4 0 1 1 8 0"),
    Image("M6 3h12q3 0 3 3v12q0 3 -3 3H6q-3 0 -3 -3V6q0 -3 3 -3ZM3 16l5 -5 6 7m-2 -2 5 -5 4 4M16 7.5h.2"),
    File("M14 3H6q-2 0 -2 2v14q0 2 2 2h12q2 0 2 -2V9l-6 -6V9h6M8 13h8m-8 4h5"),
    Folder("M2 6q0 -2 2 -2h5l3 3h8q2 0 2 2v9q0 2 -2 2H4q-2 0 -2 -2z"),
    Expand("M14 4h6v6m0 -6 -6 6M10 20H4v-6m0 6 6 -6"),
    Tune("M3 7h4m6 0h8M3 17h9m6 0h3M13 7a3 3 0 1 1 -6 0 3 3 0 1 1 6 0M18 17a3 3 0 1 1 -6 0 3 3 0 1 1 6 0"),
    Trash("M3 6h18M9 6V3h6v3m-10 0 1.5 15h11L19 6M10 10v7m4 0v-7"),
    Pin("M8 3h8M9 3v6l-4 5v1h14v-1l-4 -5V3M12 15v6"),
    Network("M3 3l18 18M3 9l2 -1m4 -2q7 -1 12 3m-15 4 3 -2m5 0 4 2M9 17q3 -3 6 0M12 20h.1"),
    Desktop("M5 4h14q2 0 2 2v9q0 2 -2 2H5q-2 0 -2 -2V6q0 -2 2 -2ZM12 17v4M8 21h8"),
    Smile("M21 12a9 9 0 1 1 -18 0 9 9 0 1 1 18 0M9 10h.2M15 10h.2M8.5 14q3.5 5 7 0"),
    Reset("M3 5v6h6M3.5 11a8.5 8.5 0 1 1 2.2 7"),
    Alert("M21 12a9 9 0 1 1 -18 0 9 9 0 1 1 18 0M12 7v6M12 17h.1"),
    Chart("M4 20h16M6 16v-4M12 16V5M18 16V9"),
    At("M16 12a4 4 0 1 1 -8 0 4 4 0 1 1 8 0M16 8v5q0 5 4 2c3 -3 0 -12 -8 -12a9 9 0 1 0 3 17.5"),
    Bulb("M9 17q0 -2 -2 -4a7 7 0 1 1 10 0q-2 2 -2 4zM10 21h4");

    val path by lazy { PathParser().parsePathString(d).toPath() }
}

@Composable
fun Glyph(icon: G, size: Int = 22, color: Color = Ink, description: String? = null, weight: Float = 1.8f) {
    Canvas(Modifier.size(size.dp).then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)) {
        scale(this.size.width / 24f, pivot = Offset.Zero) {
            if (icon == G.Stop || icon == G.Play) drawPath(icon.path, color)
            else drawPath(icon.path, color, style = Stroke(
                width = if (icon == G.More) 3.1f else weight, cap = StrokeCap.Round, join = StrokeJoin.Round,
            ))
        }
    }
}

@Composable
fun Action(icon: G, label: String, size: Int = 22, color: Color = Ink, space: Int = 48, onClick: () -> Unit) {
    Box(Modifier.size(space.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick), Alignment.Center) {
        Glyph(icon, size, color, label)
    }
}

@Composable
fun Label(text: String, modifier: Modifier = Modifier, color: Color = Muted, size: Int = 14, strong: Boolean = false, lines: Int = Int.MAX_VALUE) {
    Text(text, modifier, color, fontSize = size.sp, fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal,
        lineHeight = (size + 6).sp, maxLines = lines, overflow = TextOverflow.Ellipsis)
}

@Composable
fun Pill(text: String, icon: G? = null, main: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val fg = if (enabled && main) MaterialTheme.colorScheme.onPrimary else if (enabled) Ink else Muted
    Row(
        Modifier.clip(CircleShape).background(if (enabled && main) Tint else Wash)
            .clickable(enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 15.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) Glyph(icon, 16, fg)
        Label(text, color = fg, strong = main)
    }
}

@Composable
fun Option(icon: G, text: String, sub: String = "", end: String = "", color: Color = Ink, arrow: Boolean = true, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).clickable(onClick = onClick)
        .heightIn(min = 54.dp).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Glyph(icon, 21, color)
        Column(Modifier.weight(1f)) {
            Label(text, color = color, size = 16)
            if (sub.isNotEmpty()) Label(sub, size = 13)
        }
        if (end.isNotEmpty()) Label(end, color = Muted)
        if (arrow) Glyph(G.Next, 15, Muted)
    }
}
