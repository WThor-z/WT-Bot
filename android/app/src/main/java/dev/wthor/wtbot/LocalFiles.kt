package dev.wthor.wtbot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.core.content.FileProvider
import java.io.File

class LocalFiles(private val context: Context) {
    private val resolver = context.contentResolver
    private val dir get() = File(context.filesDir, "attachments").apply { mkdirs() }
    fun path(item: Attachment) = File(dir, item.key)
    fun uri(item: Attachment): Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", path(item), item.name)
    fun camera(): Uri {
        val folder = File(context.cacheDir, "camera").apply { mkdirs() }
        return FileProvider.getUriForFile(context, "${context.packageName}.files", File(folder, "拍摄.jpg"))
    }

    fun import(uris: List<Uri>): List<Attachment> {
        require(uris.size <= 9)
        val created = mutableListOf<File>()
        try {
            return uris.map { uri ->
                if (uri.scheme != "content") throw SecurityException()
                val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }?.substringAfterLast('/')?.take(180)?.ifBlank { null } ?: "附件"
                val type = resolver.getType(uri) ?: "application/octet-stream"
                val output = File(dir, newId())
                created.add(output)
                resolver.openInputStream(uri)!!.buffered().use { input ->
                    output.outputStream().buffered().use { dest ->
                        val buffer = ByteArray(64 * 1024)
                        var count = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            count += read
                            require(count <= 100L * 1024 * 1024)
                            dest.write(buffer, 0, read)
                        }
                    }
                }
                val ratio = if (type.startsWith("image/")) {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(output.path, options)
                    if (options.outWidth > 0 && options.outHeight > 0) {
                        options.outWidth.toFloat() / options.outHeight
                    } else null
                } else null
                Attachment(output.name, name, type, output.length(), imageRatio = ratio)
            }
        } catch (e: Exception) {
            created.forEach { it.delete() }
            throw e
        }
    }

    // Only the app's private copies are eligible. Never delete a source URI.
    fun prune(removed: Set<String>) {
        for (key in removed) {
            if (key.matches(Regex("[0-9a-f-]{36}"))) File(dir, key).delete()
        }
    }

    fun privateCopies() = dir.list().orEmpty().toSet()

    fun bitmap(item: Attachment, max: Int): Bitmap {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(path(item))) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > max) {
                decoder.setTargetSize((info.size.width * max / longest).coerceAtLeast(1), (info.size.height * max / longest).coerceAtLeast(1))
            }
        }
    }

    fun export(uri: Uri, version: Int, file: Attachment?) {
        resolver.openOutputStream(uri, "wt")!!.use { out ->
            if (file != null) path(file).inputStream().use { it.copyTo(out) }
            else out.write(guideHtml(version).toByteArray())
        }
    }

    private fun guideHtml(version: Int): String {
        val image = context.resources.openRawResource(R.raw.lighthouse).use { Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) }
        val content = Guide.stops(version).joinToString("") {
            "<h2><time>${it.time}</time> ${it.title}</h2><p>${it.text}</p>"
        }
        return """<!doctype html><html lang="zh-CN"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>${Guide.title} · V$version</title>
            <style>body{max-width:640px;margin:32px auto;padding:0 20px;font:17px/1.8 sans-serif;color:#222825}
            h1{margin:0}h2{font-size:20px;margin:1.5em 0 0}p{margin:.4em 0 1em}time{color:#216d60;margin-right:12px}
            img{border-radius:18px;width:100%}small{color:#626D68}</style>
            <small>WT-Bot · 本地示例路线 · 第 ${version} 版</small><h1>${Guide.title}</h1><p>${Guide.subtitle(version)}</p>
            <img src="data:image/webp;base64,$image" alt="海边的白色灯塔">$content</html>"""
    }
}
