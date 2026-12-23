package dev.wthor.wtbot

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class AvatarPhotoTest {
    @Test fun scaleCropAndCacheOnlyValidatedJpegs() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName.endsWith(".debug"))
        val file = File(app.cacheDir, "camera/test-avatar.png")
        file.parentFile!!.mkdirs()
        try {
            val source = Bitmap.createBitmap(2048, 1024, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(source)
            canvas.drawColor(Color.GREEN)
            canvas.drawRect(1024f, 0f, 2048f, 1024f, android.graphics.Paint().apply { color = Color.RED })
            file.outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
            val decoded = readAvatarSource(app, uri)
            assertEquals(1024, decoded.width)
            assertEquals(512, decoded.height)
            val right = AvatarCrop().move(decoded.width, decoded.height, 2f, dx = -3f)
            val photo = AvatarPhoto.crop(decoded, right)
            assertEquals(256, photo.bitmap.width)
            val copy = android.graphics.BitmapFactory.decodeByteArray(photo.jpeg, 0, photo.jpeg.size)
            assertTrue(Color.red(copy.getPixel(128, 128)) > 245)
            assertTrue(Color.green(copy.getPixel(128, 128)) < 10)
            val encoded = Base64.encodeToString(photo.jpeg, Base64.NO_WRAP)
            val cached = File(app.cacheDir, "bot-avatars/${photo.id}")
            cached.parentFile!!.mkdirs()
            cached.writeText("bad previous bytes")
            val cache = AvatarCache(app)
            val calls = AtomicInteger()
            val loads = List(8) { async {
                cache.load(photo.id) {
                    calls.incrementAndGet()
                    delay(40)
                    encoded
                }
            } }.awaitAll()
            assertEquals(1, calls.get())
            assertTrue(loads.all { it != null && it === loads.first() })
            assertNotNull(AvatarCache(app).load(photo.id) { error("offline") })
            val bad = runCatching { cache.load("0".repeat(64)) { encoded } }
            assertTrue(bad.isFailure)
            assertNull(cache.load("../invalid") { error("invalid path") })
            assertTrue(file.exists())
            cached.delete()
        } finally {
            file.delete()
        }
        Unit
    }
}
