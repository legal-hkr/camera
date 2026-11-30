package sh.hnet.camera.media

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.provider.MediaStore
import android.util.Half
import androidx.core.graphics.createBitmap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import sh.hnet.camera.processing.PhonePair
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * D48 (30 Nov 2026): each photo developed with the camera's own photo leaves its pair in Download/CameraPairs, for learning the camera's look offline (the
 * owner copies the folder to the computer). Three files a photo, a few hundred KB, nothing leaves the phone: `<name>.json` (the scene's numbers and every
 * fit), `<name>.f16` (our linear picture at a sixteenth of its size, RGB half floats, little endian, row by row) and `<name>.png` (the camera's photo on
 * the same grid, its alpha 0 where it doesn't cover ours).
 */
internal object PairStore {
    private const val DIR = "Download/CameraPairs"

    // The half floats' bits are written as they are, into a file (lint takes the short for a widened number)
    @SuppressLint("HalfFloat")
    fun save(context: Context, pair: PhonePair, name: String) {
        val resolver = context.contentResolver
        write(resolver, "$name.json", "application/json") { out ->
            val numbers = JsonObject(mapOf("width" to JsonPrimitive(pair.width), "height" to JsonPrimitive(pair.height)) + pair.numbers.mapValues { json(it.value) })
            out.write(Json.encodeToString(JsonObject.serializer(), numbers).toByteArray())
        }
        write(resolver, "$name.f16", "application/octet-stream") { out ->
            val bytes = ByteBuffer.allocate(pair.linear.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (v in pair.linear) bytes.putShort(Half.toHalf(v))
            out.write(bytes.array())
        }
        write(resolver, "$name.png", "image/png") { out ->
            val bitmap = createBitmap(pair.width, pair.height, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(pair.width * pair.height) { i ->
                val channel = { c: Int -> (pair.photo[i * 3 + c].coerceIn(0f, 1f) * 255 + 0.5f).toInt() }
                ((if (pair.inside[i]) 255 else 0) shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
            }
            bitmap.setPixels(pixels, 0, pair.width, 0, 0, pair.width, pair.height)
            try {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG not written" }
            } finally {
                bitmap.recycle()
            }
        }
    }

    /** A value of the pair's numbers as JSON: numbers, texts, lists and maps of them. */
    private fun json(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to json(it.value) })
        is Iterable<*> -> JsonArray(value.map { json(it) })
        else -> JsonPrimitive(value.toString())
    }

    private fun write(resolver: android.content.ContentResolver, name: String, mime: String, body: (OutputStream) -> Unit) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, DIR)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: error("MediaStore refused $name")
        try {
            resolver.openOutputStream(uri)!!.use(body)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }
}
