package com.clip.lite

import android.content.ClipData
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.text.Html
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs

data class Clip(
    val id: String = UUID.randomUUID().toString(),
    val text: String = "",
    val html: String? = null,
    val image: String? = null,
    val pinned: Boolean = false
)

/** Power-of-2 downsampling so the longest side is at most [max]. */
fun decodeSampled(max: Int, open: () -> InputStream?): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open()?.use { BitmapFactory.decodeStream(it, null, options) }
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    var sample = 1
    while (maxOf(options.outWidth, options.outHeight) / sample > max) sample *= 2
    options.inJustDecodeBounds = false
    options.inSampleSize = sample
    options.inPreferredConfig = Bitmap.Config.RGB_565
    return open()?.use { BitmapFactory.decodeStream(it, null, options) }
}

/** Call only from a background thread. */
class ClipStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("clips", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "clips")

    init {
        synchronized(lock) {
            dir.mkdirs()
            val boot = System.currentTimeMillis() - SystemClock.elapsedRealtime()
            val saved = prefs.getLong("boot", 0L)
            if (saved != 0L && abs(boot - saved) > 120_000) write(read().filter { it.pinned })
            prefs.edit().putLong("boot", boot).commit()
        }
    }

    fun all(): List<Clip> = synchronized(lock) { read() }

    private fun read(): List<Clip> {
        val result = mutableListOf<Clip>()
        try {
            val array = JSONArray(prefs.getString(KEY, "[]"))
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val image = o.optString("image").ifEmpty { null }
                if (image != null && !File(dir, image).isFile) continue
                result.add(
                    Clip(
                        o.optString("id"), o.optString("text"),
                        o.optString("html").ifEmpty { null }, image, o.optBoolean("pinned")
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return result
    }

    private fun write(clips: List<Clip>) {
        var unpinned = 0
        val kept = clips.filter { it.pinned || ++unpinned <= 25 }.sortedByDescending { it.pinned }
        val array = JSONArray()
        kept.forEach {
            array.put(
                JSONObject().put("id", it.id).put("text", it.text).putOpt("html", it.html)
                    .putOpt("image", it.image).put("pinned", it.pinned)
            )
        }
        if (!prefs.edit().putString(KEY, array.toString()).commit()) return
        val used = kept.mapNotNull { it.image }.toSet()
        dir.listFiles()?.forEach { if (it.name !in used) it.delete() }
    }

    private fun add(clip: Clip) {
        val clips = read()
        val old = clips.find {
            it.image == clip.image && it.text == clip.text && it.html == clip.html
        }
        val merged = if (old == null) clip else clip.copy(id = old.id, pinned = old.pinned)
        write(listOf(merged) + clips.filter { it.id != old?.id })
    }

    /** [key] identifies one copy event, so a deleted clip is not captured again. */
    fun capture(data: ClipData, key: String) = synchronized(lock) {
        if (key == prefs.getString("seen", null) || data.itemCount == 0) return@synchronized
        val item = data.getItemAt(0)
        val uri = item.uri
        if (uri != null && uri.authority == AUTHORITY) return@synchronized
        if (uri != null && isImage(data, uri)) {
            val name = saveImage(uri) ?: return@synchronized
            add(Clip(image = name))
        } else {
            val html = item.htmlText?.takeIf { it.length <= 100_000 }
            var text = item.coerceToText(context)?.toString().orEmpty()
            if (text.isBlank() && html != null) {
                text = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT).toString()
            }
            if (text.isBlank()) return@synchronized
            add(Clip(text = text.take(50_000), html = html))
        }
        markSeen(key)
    }

    private fun isImage(data: ClipData, uri: Uri): Boolean {
        val type = try { context.contentResolver.getType(uri) } catch (_: Throwable) { null }
        return type?.startsWith("image/") ?: data.description.hasMimeType("image/*")
    }

    private fun saveImage(uri: Uri): String? {
        return try {
            val bitmap = decodeSampled(1080) { context.contentResolver.openInputStream(uri) }
                ?: return null
            val bytes = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
            bitmap.recycle()
            if (!ok) return null
            val png = bytes.toByteArray()
            val hash = MessageDigest.getInstance("MD5").digest(png)
                .joinToString("") { "%02x".format(it) }
            File(dir, "$hash.png").writeBytes(png)
            "$hash.png"
        } catch (_: Throwable) {
            null
        }
    }

    fun markSeen(key: String?) = synchronized(lock) {
        prefs.edit().putString("seen", key).commit()
    }

    fun addText(value: String, pinned: Boolean) = synchronized(lock) {
        val text = value.take(50_000)
        val clips = read()
        val old = clips.find { it.image == null && it.html == null && it.text == text }
        val clip = Clip(text = text, pinned = pinned || old?.pinned == true)
        write(listOf(clip) + clips.filter { it.id != old?.id })
    }

    fun moveToTop(id: String) = synchronized(lock) {
        val clips = read()
        write(clips.filter { it.id == id } + clips.filter { it.id != id })
    }

    fun togglePin(id: String) = synchronized(lock) {
        val clips = read()
        val target = clips.find { it.id == id } ?: return@synchronized
        write(listOf(target.copy(pinned = !target.pinned)) + clips.filter { it.id != id })
    }

    fun delete(id: String) = synchronized(lock) { write(read().filter { it.id != id }) }

    fun clearUnpinned() = synchronized(lock) {
        write(read().filter { it.pinned })
        markSeen(null)
    }

    companion object {
        const val AUTHORITY = "com.clip.overlay.provider"
        private const val KEY = "clips_json_v2"
        private val lock = Any()
    }
}
