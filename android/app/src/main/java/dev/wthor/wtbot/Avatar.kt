package dev.wthor.wtbot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

// Each portrait uses the same 100-unit viewport, from the title bar to the large profile.
private class Panorama(val sky: Brush, val paint: DrawScope.() -> Unit)

private fun sky(top: Long, horizon: Long) = Brush.verticalGradient(
    listOf(Color(top), Color(horizon)), endY = 66f,
)

private fun DrawScope.disc(x: Int, y: Int, radius: Int, color: Long) {
    drawCircle(Color(color), radius.toFloat(), Offset(x.toFloat(), y.toFloat()))
}

private fun landscape(palette: Brush, content: Landscape.() -> Unit): Panorama {
    val layers = Landscape().apply(content).layers
    return Panorama(palette) { layers.forEach { it() } }
}

private class Landscape {
    val layers = mutableListOf<DrawScope.() -> Unit>()
    fun sun(x: Int, y: Int, radius: Int, color: Long = 0xFFFFF8D9) {
        layers.add { disc(x, y, radius, color) }
    }

    fun layer(color: Long, data: String) {
        val path = PathParser().parsePathString(data).toPath()
        layers.add { drawPath(path, Color(color)) }
    }
}

private val islands by lazy {
    mapOf(
        "isle" to landscape(sky(0xFF7ABBDC, 0xFFFFF2D6)) {
            sun(33, 34, 12)
            layer(0xFF7CA6AB, "M0 44Q15 45 22 52L40 59L72 46L92 51L100 40V67H0Z")
            layer(0xFF5894AC, "M0 57H100V100H0Z")
            layer(0xFF2C6782, "M0 70Q44 75 100 64V100H0Z")
            layer(0xFF47849D, "M0 84L87 78L35 88L0 89Z")
            layer(0xFF275550, "M100 31L91 39L86 38L79 49L74 50L69 56L60 57L53 62H100Z")
            layer(0xFFFFFEF2, "M45 38L45 69H25L43 42ZM48 47L59 69H48ZM22 72H61L55 77H30Z")
            layer(0xFFADC1BA, "M27 81H52L32 83M46 87H63L53 89Z")
        },
        "club" to landscape(sky(0xFFF4AF76, 0xFFFFE6AD)) {
            sun(62, 42, 21)
            layer(0xFFD6915D, "M0 45L14 40L24 47L33 46L54 56L72 52L100 42V100H0Z")
            layer(0xFFAE624A, "M0 60L21 55L38 61L64 64L83 54L100 58V100H0Z")
            layer(0xFF774849, "M0 57Q13 62 34 70L83 83L100 100H0Z")
            layer(0xFF513640, "M100 62Q47 79 15 100H100Z")
            layer(0xFF513640, "M17 24Q22 24 26 28Q30 25 35 26Q29 27 26 32Q23 27 17 24ZM32 19Q37 18 40 21Q43 18 48 19Q43 20 40 24Q38 21 32 19Z")
        },
        "leaf" to landscape(sky(0xFFA9C6BD, 0xFFF2EFCB)) {
            sun(57, 37, 14)
            layer(0xFF93B0A1, "M0 27Q18 28 48 50L100 60V100H0Z")
            layer(0xFF689786, "M0 70Q47 61 78 38L100 31V100H0Z")
            layer(0xFF417866, "M0 44Q30 48 52 72L100 85V100H0Z")
            layer(0xFF245045, "M0 97L41 82L40 79L46 70H43L49 57L54 70H51L57 78L61 76L54 76L63 62H58L67 47H63L71 26L78 47H75L84 62H79L86 69L91 56L100 65V100H0Z")
            layer(0xFF143D3D, "M0 64L12 54L16 68H14L23 79L18 80L53 94L100 98V100H0Z")
        },
        "lens" to landscape(sky(0xFFE8B1A9, 0xFFFCE6D7)) {
            sun(44, 42, 22, 0xFFDC6E59)
            layer(0xFFB08794, "M0 40L13 45L24 55L40 58L62 49L75 45L88 48L100 45V65H0Z")
            layer(0xFF795A78, "M0 49Q16 61 26 59L55 65L77 54L100 51V80H0Z")
            layer(0xFFEAABB1, "M0 65H100V100H0Z")
            layer(0xFFF9D8B5, "M17 67H75L31 70ZM25 73L56 72L51 76ZM24 82L65 79L40 83L61 88L27 86Z")
            layer(0xFF4C405E, "M100 44L87 49L72 66H86L75 72H100ZM0 61L22 67L30 74H0ZM0 78L68 98L100 90V100H0Z")
        },
        "code" to landscape(sky(0xFF192839, 0xFF7891AE)) {
            sun(63, 27, 11, 0xFFF9E8CA)
            sun(22, 34, 2)
            sun(43, 16, 1)
            sun(79, 41, 1)
            layer(0xFF586F8E, "M0 48L23 44L45 57L77 39L100 58V100H0Z")
            layer(0xFF2D4765, "M0 76L37 34L74 75L100 60V100H0Z")
            layer(0xFFCED9E0, "M19 55L37 34L49 48L41 45L38 56L32 49Z")
            layer(0xFF1B314B, "M0 60Q29 73 46 87L84 53L100 51V100H0Z")
            layer(0xFF102539, "M0 91L21 79L83 96L100 78V100H0Z")
        },
    )
}

@Composable
internal fun Avatar(chat: Conversation, size: Int = 42) {
    val desktop = chat.desktop
    if (desktop == null) Avatar(chat.contact, size) else BotAvatar(
        desktop.avatar, size, desktop.bot, desktop.pin, desktop.avatarId,
    )
}

@Composable
internal fun BotAvatar(
    avatar: String, size: Int, bot: String, pin: String, avatarId: String? = null,
    preview: ImageBitmap? = null,
) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(Mist), contentAlignment = Alignment.Center) {
        val photo = preview ?: avatarId?.let { key(pin, bot, it) { cachedPhoto(pin, bot, it) } }
        when {
            photo != null -> Image(photo, "自定义头像", Modifier.size(size.dp))
            avatar.isBlank() -> LandscapeIcon(bot, size)
            else -> {
                // Keep a whole emoji (including ZWJ sequences). Long text
                // stays editable without squeezing eight letters into 29 dp.
                val value = remember(avatar, size) {
                    val text = avatar.trim()
                    val until = android.icu.text.BreakIterator.getCharacterInstance().run {
                        setText(text)
                        next(if (size < 36) 1 else 2)
                    }
                    if (until > 0) text.take(until) else text
                }
                Text(value, Modifier.fillMaxWidth(.86f), color = Tint, maxLines = 1, softWrap = false,
                    textAlign = TextAlign.Center, autoSize = TextAutoSize.StepBased(9.sp, (size * .55f).sp))
            }
        }
    }
}

@Composable
private fun cachedPhoto(pin: String, bot: String, id: String): ImageBitmap? {
    val sync = LocalNav.current.model.desktop
    var image by remember { mutableStateOf(sync.avatars.peek(id)) }
    LaunchedEffect(sync.connected, sync.device?.pin, sync.avatarImages) {
        if (image == null) {
            repeat(2) { attempt ->
                try {
                    image = sync.avatar(pin, bot, id)
                    return@LaunchedEffect
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (attempt == 0) delay(1500) }
            }
        }
    }
    return image
}

// Seed the palette and sun by stable Bot ID. Renames keep the same portrait.
private val palettes = listOf(
    listOf(0xFF6CBEC3, 0xFFFCF4CA, 0xFF69A8A6, 0xFF347B78, 0xFF174C50),
    listOf(0xFFEF9C85, 0xFFFFE4AB, 0xFFE69C68, 0xFFA65845, 0xFF593A46),
    listOf(0xFF787DBA, 0xFFFFDCBE, 0xFF978FBC, 0xFF6965A0, 0xFF35395D),
    listOf(0xFF5693C5, 0xFFE6F5EB, 0xFF73ABB9, 0xFF357596, 0xFF174663),
    listOf(0xFF8BBEA5, 0xFFFFEFBB, 0xFF86AF76, 0xFF447D6C, 0xFF244E44),
)

@Composable
private fun LandscapeIcon(bot: String, size: Int) {
    val art = remember(bot) {
        val hash = bot.hashCode().ushr(1)
        val colors = palettes[hash % palettes.size]
        landscape(sky(colors[0], colors[1])) {
            sun(26 + hash / 7 % 48, 28 + hash / 13 % 12, 12)
            layer(colors[2], "M0 63L22 47L42 58L71 38L100 53V100H0Z")
            layer(colors[3], "M0 45Q34 48 61 74L100 62V100H0Z")
            layer(colors[4], "M0 86Q45 81 100 54V100H0Z")
        }
    }
    Portrait(art, size)
}

@Composable
fun Avatar(id: String, size: Int = 42) {
    val art = islands[id]
    if (art == null) LandscapeIcon(id, size) else Portrait(art, size)
}

@Composable
private fun Portrait(art: Panorama, size: Int) {
    Canvas(Modifier.size(size.dp).clip(CircleShape)) {
        scale(this.size.width / 100f, pivot = Offset.Zero) {
            drawRect(brush = art.sky, size = androidx.compose.ui.geometry.Size(100f, 100f))
            art.paint(this)
        }
    }
}
