package dev.wthor.wtbot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.roundToInt

private const val EDGE = 256
private const val MAX_BYTES = 64 * 1024
private const val MAX_PREVIEW = 1024
private const val MAX_DISK_FILES = 192

/** Fractions in the oriented source, not screen pixels. The preview and encoder use the same square. */
internal data class AvatarCrop(val zoom: Float = 1f, val centerX: Float = .5f, val centerY: Float = .5f) {
    fun square(width: Int, height: Int): CropSquare {
        val side = (minOf(width, height) / zoom).roundToInt().coerceIn(1, minOf(width, height))
        val x = (centerX * width - side / 2f).roundToInt().coerceIn(0, width - side)
        val y = (centerY * height - side / 2f).roundToInt().coerceIn(0, height - side)
        return CropSquare(x, y, side)
    }

    fun move(width: Int, height: Int, nextZoom: Float, dx: Float = 0f, dy: Float = 0f,
             focusX: Float = 0f, focusY: Float = 0f): AvatarCrop {
        val next = nextZoom.coerceIn(1f, 5f)
        val before = minOf(width, height) / zoom
        val after = minOf(width, height) / next
        fun axis(center: Float, span: Int, pan: Float, focus: Float): Float {
            val edge = after / (2f * span)
            return (center + (focus * (before - after) - pan * after) / span).coerceIn(edge, 1f - edge)
        }
        return AvatarCrop(next, axis(centerX, width, dx, focusX), axis(centerY, height, dy, focusY))
    }
}
internal data class CropSquare(val x: Int, val y: Int, val side: Int)

internal suspend fun readAvatarSource(context: Context, uri: Uri): Bitmap = withContext(Dispatchers.IO) {
    require(uri.scheme == "content")
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
        val w = info.size.width
        val h = info.size.height
        require(w > 0 && h > 0 && w.toLong() * h <= 200_000_000L)
        val scale = minOf(1f, MAX_PREVIEW.toFloat() / maxOf(w, h))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetSize((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
    }
}

private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

/** Only this newly rendered, metadata-free thumbnail leaves the phone. */
internal class AvatarPhoto private constructor(val id: String, val jpeg: ByteArray, val bitmap: ImageBitmap) {
    companion object {
        suspend fun crop(source: Bitmap, frame: AvatarCrop): AvatarPhoto = withContext(Dispatchers.Default) {
            val (x, y, side) = frame.square(source.width, source.height)
            val thumb = createBitmap(EDGE, EDGE)
            Canvas(thumb).apply {
                drawColor(android.graphics.Color.WHITE)
                drawBitmap(source, Rect(x, y, x + side, y + side), Rect(0, 0, EDGE, EDGE), Paint(Paint.FILTER_BITMAP_FLAG))
            }
            val output = ByteArrayOutputStream()
            for (quality in listOf(90, 80, 65, 50)) {
                output.reset()
                check(thumb.compress(Bitmap.CompressFormat.JPEG, quality, output))
                if (output.size() <= MAX_BYTES) break
            }
            val bytes = output.toByteArray()
            require(bytes.size in 1..MAX_BYTES)
            AvatarPhoto(digest(bytes), bytes, thumb.asImageBitmap())
        }
    }
}

/** Content addressed thumbnails. At most two network reads and twelve 256 px bitmaps (3 MiB). */
internal class AvatarCache(context: Context) {
    private val dir = File(context.cacheDir, "bot-avatars")
    private val memory = LruCache<String, ImageBitmap>(12)
    private val slots = Semaphore(2)
    private val locks = Array(16) { Mutex() }
    private val disk = Mutex()

    private suspend fun write(id: String, bytes: ByteArray) = disk.withLock {
        // A full cache partition must never turn a committed profile edit into a failed save.
        try {
            dir.mkdirs()
            val staging = File(dir, "new.tmp")
            staging.writeBytes(bytes)
            if (!staging.renameTo(File(dir, id))) staging.delete()
            val files = dir.listFiles().orEmpty()
            if (files.size > MAX_DISK_FILES) {
                files.sortedBy { it.lastModified() }.take(files.size - MAX_DISK_FILES).forEach { it.delete() }
            }
        } catch (_: java.io.IOException) { /* Re-fetch on the next cache miss. */ }
    }

    suspend fun remember(photo: AvatarPhoto) {
        memory.put(photo.id, photo.bitmap)
        withContext(Dispatchers.IO) { write(photo.id, photo.jpeg) }
    }

    fun peek(id: String): ImageBitmap? = memory.get(id)

    suspend fun load(id: String, fetch: suspend () -> String?): ImageBitmap? {
        if (!avatarDigest.matches(id)) return null
        peek(id)?.let { return it }
        return withContext(Dispatchers.IO) {
            locks[id.first().digitToInt(16)].withLock {
                peek(id)?.let { return@withLock it }
                slots.withPermit {
                    val file = File(dir, id)
                    val local = try {
                        if (file.length() in 1L..MAX_BYTES.toLong()) file.readBytes().takeIf { digest(it) == id } else null
                    } catch (_: java.io.IOException) { null }
                    val bytes = local ?: run {
                        val encoded = fetch() ?: return@withPermit null
                        require(encoded.length <= ((MAX_BYTES + 2) / 3) * 4)
                        Base64.decode(encoded, Base64.NO_WRAP).also {
                            require(it.size in 1..MAX_BYTES && digest(it) == id)
                        }
                    }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    require(bounds.outWidth == EDGE && bounds.outHeight == EDGE && bounds.outMimeType == "image/jpeg")
                    val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)).asImageBitmap()
                    if (local == null) write(id, bytes)
                    memory.put(id, image)
                    image
                }
            }
        }
    }
}
