package sh.hnet.camera.media

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.Location
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.util.Log
import android.util.Size
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import sh.hnet.camera.camera.MotionClip
import sh.hnet.camera.camera.Raw50Shot
import sh.hnet.camera.camera.RawShot
import sh.hnet.camera.camera.VideoTarget
import sh.hnet.camera.capabilities.model.PixelSize

/** File names of the camera's shots: the local time to the millisecond, as bursts and quick shots fall in the same second. */
object FileNames {
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmssSSS")

    fun photo(takenAt: Long, zone: ZoneId = ZoneId.systemDefault()) = "IMG_${stamp.format(Instant.ofEpochMilli(takenAt).atZone(zone))}.jpg"

    /** A photo's DNG: the photo's own name with the raw format's extension. */
    fun raw(takenAt: Long, zone: ZoneId = ZoneId.systemDefault()) = "IMG_${stamp.format(Instant.ofEpochMilli(takenAt).atZone(zone))}.dng"

    fun video(startedAt: Long, zone: ZoneId = ZoneId.systemDefault()) = "VID_${stamp.format(Instant.ofEpochMilli(startedAt).atZone(zone))}.mp4"

    /** A burst's frame as Google's camera names it (D12): all named by the burst's start, `…_BURST000_COVER.jpg` the cover, `…_BURST001.jpg` on. */
    fun burst(startedAt: Long, index: Int, zone: ZoneId = ZoneId.systemDefault()) =
        "IMG_${stamp.format(Instant.ofEpochMilli(startedAt).atZone(zone))}_BURST${index.toString().padStart(3, '0')}${if (index == 0) "_COVER" else ""}.jpg"

    /** A burst frame's name: the burst's own prefix (`IMG_<stamp>_BURST`), or null for any other file. */
    fun burstPrefix(name: String): String? = burstName.matchEntire(name)?.groupValues?.get(1)

    private val burstName = Regex("(IMG_\\d{8}_\\d{9}_BURST)\\d{3}(_COVER)?\\.jpg")
}

/** One burst being saved: its start (the names), its id (the XMP), and where its frames are cut or mirrored. */
class BurstFiles(val startedAt: Long, val id: String, val crop: PixelSize?, val mirror: Boolean)

/** The newest shot the app has taken: what the thumbnail shows and the gallery opens; [burst]: the frames of the burst it is the cover of (0: a single shot). */
data class LastShot(val uri: Uri, val mimeType: String, val thumbnail: Bitmap?, val burst: Int = 0)

/**
 * The shots in the phone's media storage (LOGIKA §6.1, §7): written to `DCIM/Camera` as pending entries until complete. Without media permissions the app sees only
 * its own entries, which is what the thumbnail wants.
 */
class MediaFiles(private val context: Context) {
    private val resolver: ContentResolver get() = context.contentResolver
    private val _last = MutableStateFlow<LastShot?>(null)
    val last: StateFlow<LastShot?> = _last.asStateFlow()

    /** Writes a finished JPEG (Ultra HDR or plain), cut to [crop] first when the camera had no size of the shot's aspect, and publishes it; null when the storage refused it. */
    suspend fun savePhoto(bytes: ByteArray, takenAt: Long, crop: PixelSize? = null, mirror: Boolean = false, exposureNs: Long? = null): Uri? =
        writePhoto(bytes, takenAt, FileNames.photo(takenAt), crop, mirror, exposureNs, mark = null)?.also { show(it, "image/jpeg", takenAt = takenAt) }

    /** A photo of the app's own development (LOGIKA §38), already framed and encoded: written with its EXIF [tags] (and the place, where known). */
    suspend fun saveProcessed(bytes: ByteArray, takenAt: Long, tags: Map<String, String>, location: Location?): Uri? =
        writePhoto(bytes, takenAt, FileNames.photo(takenAt), crop = null, mirror = false, mark = null, tags = tags, location = location)?.also { show(it, "image/jpeg", takenAt = takenAt) }

    /**
     * D50: the camera's own photo of a series' moment saved at once, to be seen and opened while the app develops its own, which then replaces it in place
     * ([replaceProcessed]). Its pixels lie as the sensor's: turned by its EXIF ([orientation] degrees clockwise, as the JPEG's), cut to the shot's
     * [aspect] (the long side over the short), mirrored where asked.
     */
    suspend fun saveProxy(bytes: ByteArray, takenAt: Long, orientation: Int, aspect: Double, mirror: Boolean, location: Location?): Uri? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val long = maxOf(bounds.outWidth, bounds.outHeight)
        val short = minOf(bounds.outWidth, bounds.outHeight)
        // The sensor's way round (StillCrop turns it for a camera that turned its pixels); none when the photo has the shot's shape already
        val crop = when {
            abs(long.toDouble() / short - aspect) < 0.01 -> null
            aspect > long.toDouble() / short -> PixelSize(long, (long / aspect).roundToInt())
            else -> PixelSize((short * aspect).roundToInt(), short)
        }
        val tags = buildMap {
            val turn = when (orientation) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
            put(ExifInterface.TAG_ORIENTATION, turn.toString())
        }
        return writePhoto(bytes, takenAt, FileNames.photo(takenAt), crop, mirror, mark = null, tags = tags, location = location, turn = orientation)
            ?.also { show(it, "image/jpeg", takenAt = takenAt) }
    }

    /** What became of the camera's photo when the development came ([replaceProcessed]). */
    enum class Replaced { REPLACED, KEPT, BROKEN, CHANGED }

    /** A saved photo's content as it is now (its SHA-256), to tell later whether anything else changed it; null when it can't be read. */
    suspend fun digest(uri: Uri): String? = withContext(Dispatchers.IO) { runCatching { resolver.openInputStream(uri)?.use { digestOf(it.readBytes()) } }.getOrNull() }

    /**
     * D50: the camera's photo saved by [saveProxy] replaced by the app's own development, already framed and encoded – the same entry, name and address –
     * with its EXIF [tags] (and the place, where known); the thumbnail follows. [Replaced.KEPT]: it couldn't be, the camera's photo stays as it was (or
     * stays deleted, when it was deleted meanwhile); [Replaced.BROKEN]: neither could be written back – the cut entry stays with the camera's photo kept
     * aside until ours is saved ([dropBroken]), else for [restoreInterrupted]; [Replaced.CHANGED]: the photo isn't the one saved any more ([expected],
     * its [digest] as the app left it: edited in a gallery meanwhile) and stays as it is. [replacing] gets the new content's digest before it is written.
     */
    suspend fun replaceProcessed(
        proxy: Uri, bytes: ByteArray, tags: Map<String, String>, location: Location?, expected: String?, replacing: (String) -> Unit = {},
    ): Replaced = withContext(Dispatchers.IO) {
        // The new file made whole first (its EXIF written into a copy in the cache), then written over the photo, whose bytes are put back if that fails
        var temp: File? = null
        val whole = try {
            temp = File.createTempFile("processed", ".jpg", context.cacheDir).also { it.writeBytes(bytes) }
            // Without its EXIF ours would lie on its side (the pixels lie as the sensor does) and lose its time: the camera's photo stays then
            val tagged = runCatching { ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_WRITE).use { StillCrop.setTags(it, tags, location) } }
                .onFailure { Log.w(TAG, "EXIF not written: ${it.javaClass.simpleName}") }
            if (tagged.isFailure) return@withContext Replaced.KEPT
            temp.readBytes()
        } catch (e: Exception) {
            Log.w(TAG, "Photo not prepared: ${e.javaClass.simpleName}")
            return@withContext Replaced.KEPT
        } finally {
            temp?.delete()
        }
        val before = runCatching { resolver.openInputStream(proxy)?.use { it.readBytes() } }.getOrNull() ?: return@withContext Replaced.KEPT
        // Someone's edit isn't written over (decision of 9 Dec 2026: ours is saved next to it)
        if (expected != null && digestOf(before) != expected) return@withContext Replaced.CHANGED
        // The camera's photo kept aside while the file is rewritten: a process that dies in between leaves it to [restoreInterrupted], not a cut file
        val journal = runCatching { journal(proxy, before, whole) }.onFailure { Log.w(TAG, "Photo not kept aside: ${it.javaClass.simpleName}") }.getOrNull()
            ?: return@withContext Replaced.KEPT
        replacing(digestOf(whole))
        when (rewrite(proxy, whole, before, journal)) {
            Rewrite.WRITTEN -> {
                refreshThumbnail(proxy, whole)
                Replaced.REPLACED
            }
            Rewrite.PUT_BACK -> Replaced.KEPT
            Rewrite.CUT -> Replaced.BROKEN
        }
    }

    private enum class Rewrite { WRITTEN, PUT_BACK, CUT }

    /**
     * A photo's file rewritten with [next], its [before] kept aside in [journal]: on a failed write (the storage full) [before] is put back. The journal
     * goes once the file is whole either way; a file neither could be written into keeps it (the photo's only copy).
     */
    private fun rewrite(uri: Uri, next: ByteArray, before: ByteArray, journal: List<File>): Rewrite {
        val written = runCatching { resolver.openOutputStream(uri, "wt")!!.use { it.write(next) } }
        val result = when {
            written.isSuccess -> Rewrite.WRITTEN
            runCatching { resolver.openOutputStream(uri, "wt")!!.use { it.write(before) } }.isSuccess -> Rewrite.PUT_BACK
            else -> Rewrite.CUT
        }
        if (result != Rewrite.WRITTEN) Log.w(TAG, "Photo not rewritten: ${written.exceptionOrNull()?.javaClass?.simpleName}")
        if (result != Rewrite.CUT) journal.forEach { it.delete() }
        return result
    }

    /** A photo [replaceProcessed] left cut ([Replaced.BROKEN]) removed, with what was kept aside for it, once ours is saved as a photo of its own. */
    suspend fun dropBroken(uri: Uri) = withContext(Dispatchers.IO) {
        val _ = runCatching { resolver.delete(uri, null, null) }
        val name = uri.lastPathSegment ?: uri.hashCode().toString()
        val dir = File(context.noBackupFilesDir, REPLACING_DIR)
        listOf(JOURNAL_ADDRESS, JOURNAL_NEXT, JOURNAL_PHOTO).forEach { File(dir, "$name$it").delete() }
    }

    /**
     * A photo's file at [uri] kept aside in the app's files while it is rewritten: its [bytes], the [next] content's digest and, last, its address – each
     * forced to the storage, so that [restoreInterrupted] finds either a whole note or none.
     */
    private fun journal(uri: Uri, bytes: ByteArray, next: ByteArray): List<File> {
        val dir = File(context.noBackupFilesDir, REPLACING_DIR).apply { mkdirs() }
        val name = uri.lastPathSegment ?: uri.hashCode().toString()
        val photo = File(dir, "$name$JOURNAL_PHOTO").also { durable(it, bytes) }
        val digest = File(dir, "$name$JOURNAL_NEXT").also { durable(it, digestOf(next).toByteArray()) }
        val address = File(dir, "$name$JOURNAL_ADDRESS").also { durable(it, uri.toString().toByteArray()) }
        syncFolder(dir)
        return listOf(address, digest, photo)
    }

    /**
     * A rewrite cut short by the process' end ([replaceProcessed], [addMotion]): when the app starts, the photo's file is put back as it was, unless the
     * new content was written whole by then. A note that can't be dealt with now (the storage not ready) stays for the next start.
     */
    suspend fun restoreInterrupted() = withContext(Dispatchers.IO) {
        val dir = File(context.noBackupFilesDir, REPLACING_DIR)
        // Only what an earlier process left (this one's rewrites may start meanwhile)
        val found = dir.listFiles().orEmpty().toList()
        val addresses = found.filter { it.name.endsWith(JOURNAL_ADDRESS) }
        for (address in addresses) {
            val base = address.name.removeSuffix(JOURNAL_ADDRESS)
            val photo = File(dir, "$base$JOURNAL_PHOTO")
            val next = File(dir, "$base$JOURNAL_NEXT")
            val dealt = runCatching {
                val uri = address.readText().toUri()
                val current = try {
                    resolver.openInputStream(uri)?.use { it.readBytes() }
                } catch (_: FileNotFoundException) {
                    // Deleted meanwhile: nothing to put back
                    return@runCatching
                }
                val whole = current != null && next.exists() && digestOf(current) == next.readText()
                if (!whole) resolver.openOutputStream(uri, "wt")!!.use { it.write(photo.readBytes()) }
            }.onFailure { Log.w(TAG, "Photo not restored: ${it.javaClass.simpleName}") }.isSuccess
            if (dealt) listOf(address, photo, next).forEach { it.delete() }
        }
        // What a note's writing left without its address (the process ended before it): nothing was rewritten yet
        val kept = addresses.filter { it.exists() }.map { it.name.removeSuffix(JOURNAL_ADDRESS) }.toSet()
        found.filter { f -> f.exists() && kept.none { f.name == it + JOURNAL_PHOTO || f.name == it + JOURNAL_NEXT || f.name == it + JOURNAL_ADDRESS } }.forEach { it.delete() }
    }

    /**
     * A burst's frame [index] (0 the cover), written as it comes (LOGIKA §18): named and marked as Google's camera does (D12), cut and mirrored as a photo is.
     * The cover is shown in the thumbnail, the others only counted there.
     */
    suspend fun saveBurstFrame(bytes: ByteArray, takenAt: Long, burst: BurstFiles, index: Int, show: Boolean): Uri? {
        val uri = writePhoto(bytes, takenAt, FileNames.burst(burst.startedAt, index), burst.crop, burst.mirror, mark = { MotionPhotoWriter.markBurst(it, burst.id, primary = index == 0) ?: it })
            ?: return null
        if (show) show(uri, "image/jpeg", burst = 1, takenAt = takenAt) else counted(uri, "image/jpeg", takenAt)
        return uri
    }

    /** The burst whose cover the thumbnail shows has [frames] saved. */
    fun burstSaved(cover: Uri, frames: Int) = _last.update { if (it != null && sameEntry(it.uri, cover)) it.copy(burst = frames) else it }

    /** [exposureNs]: a time the camera's EXIF couldn't hold, written over its own. */
    private suspend fun writePhoto(
        bytes: ByteArray, takenAt: Long, name: String, crop: PixelSize?, mirror: Boolean, exposureNs: Long? = null, mark: ((ByteArray) -> ByteArray)?,
        tags: Map<String, String>? = null, location: Location? = null, turn: Int? = null,
    ): Uri? = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, CAMERA_DIR)
            put(MediaStore.MediaColumns.DATE_TAKEN, takenAt)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) }.getOrNull() ?: return@withContext null
        try {
            // Cut to its aspect and mirrored where asked, encoded again; else the camera's own file
            val edited = if (crop != null || mirror) StillCrop.edit(bytes, crop, mirror, turn) else null
            val written = (edited?.bytes ?: bytes).let { mark?.invoke(it) ?: it }
            resolver.openOutputStream(uri)!!.use { it.write(written) }
            if (edited != null) {
                // The photo is kept even if its EXIF can't be carried over
                runCatching { resolver.openFileDescriptor(uri, "rw")!!.use { StillCrop.copyExif(bytes, it, edited.size) } }.onFailure { Log.w(TAG, "EXIF not copied: ${it.javaClass.simpleName}") }
            }
            exposureNs?.let { ns ->
                runCatching { resolver.openFileDescriptor(uri, "rw")!!.use { StillCrop.setExposure(it, ns) } }.onFailure { Log.w(TAG, "Exposure not written: ${it.javaClass.simpleName}") }
            }
            tags?.let { values ->
                runCatching { resolver.openFileDescriptor(uri, "rw")!!.use { StillCrop.setTags(it, values, location) } }.onFailure { Log.w(TAG, "EXIF not written: ${it.javaClass.simpleName}") }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: CancellationException) {
            val _ = runCatching { resolver.delete(uri, null, null) }
            throw e
        } catch (e: Throwable) {
            // An error too (memory for the cut's decoding): no pending entry left behind
            Log.w(TAG, "Photo not saved: ${e.javaClass.simpleName}")
            val _ = runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /**
     * A photo's DNG next to it (LOGIKA §28), named as the photo; the writer is let go either way. Not in the thumbnail nor in the lock screen's review (the
     * photo stands for the shot there); null when the storage refused it.
     */
    suspend fun saveRaw(raw: RawShot, takenAt: Long): Uri? = withContext(Dispatchers.IO) {
        raw.use {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, FileNames.raw(takenAt))
                put(MediaStore.MediaColumns.MIME_TYPE, DNG_MIME)
                put(MediaStore.MediaColumns.RELATIVE_PATH, CAMERA_DIR)
                put(MediaStore.MediaColumns.DATE_TAKEN, takenAt)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = runCatching { resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) }.getOrNull() ?: return@withContext null
            try {
                resolver.openOutputStream(uri)!!.use { out -> it.write(out) }
                // The photo's framing as the DNG's default crop; without it the whole sensor shows (the DNG is kept either way)
                val cropped = runCatching { resolver.openFileDescriptor(uri, "rw")!!.use { file -> DngCrop.apply(FileAccess(file), it.zoom, it.aspect, it.cropShare) } }
                    .onFailure { e -> Log.w(TAG, "DNG crop not written: ${e.javaClass.simpleName}") }.getOrDefault(false)
                if (!cropped) Log.w(TAG, "DNG keeps the whole sensor's crop")
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                uri
            } catch (e: CancellationException) {
                val _ = runCatching { resolver.delete(uri, null, null) }
                throw e
            } catch (e: Throwable) {
                // Out of memory too: the DNG goes, the app and the photos still being saved stay
                Log.w(TAG, "DNG not saved: ${e.javaClass.simpleName}")
                val _ = runCatching { resolver.delete(uri, null, null) }
                null
            }
        }
    }

    /** Pro's 50 MP shot: its DNG alone (LOGIKA §30.6), named as a photo; null when it couldn't be written. [shown] puts it in the thumbnail after. */
    suspend fun saveRaw50(shot: Raw50Shot, takenAt: Long): Uri? = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, FileNames.raw(takenAt))
            put(MediaStore.MediaColumns.MIME_TYPE, DNG_MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, CAMERA_DIR)
            put(MediaStore.MediaColumns.DATE_TAKEN, takenAt)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) }.getOrNull() ?: return@withContext null
        try {
            resolver.openOutputStream(uri)!!.use { DngWriter.write(it, shot, takenAt) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: CancellationException) {
            val _ = runCatching { resolver.delete(uri, null, null) }
            throw e
        } catch (e: Throwable) {
            // Out of memory too: the shot goes, the app stays
            Log.w(TAG, "50 MP DNG not saved: ${e.javaClass.simpleName}")
            val _ = runCatching { resolver.delete(uri, null, null) }
            return@withContext null
        }
        uri
    }

    /** A 50 MP DNG saved put in the thumbnail (its thumbnail made then, which takes a while). */
    suspend fun showRaw50(uri: Uri, takenAt: Long) = show(uri, DNG_MIME, takenAt = takenAt)

    /** A file's bytes read and written in place (the DNG's crop). */
    private class FileAccess(private val file: ParcelFileDescriptor) : DngCrop.Access {
        override fun read(position: Long, length: Int): ByteArray {
            val bytes = ByteArray(length)
            var done = 0
            while (done < length) {
                val n = Os.pread(file.fileDescriptor, bytes, done, length - done, position + done)
                if (n <= 0) throw EOFException()
                done += n
            }
            return bytes
        }

        override fun write(position: Long, bytes: ByteArray) {
            var done = 0
            while (done < bytes.size) {
                val n = Os.pwrite(file.fileDescriptor, bytes, done, bytes.size - done, position + done)
                if (n <= 0) throw EOFException()
                done += n
            }
        }
    }

    /**
     * A saved photo made a motion photo (LOGIKA §3.3): its video appended and named in its XMP, the file rewritten whole. A photo that can't take it stays as it
     * was.
     */
    suspend fun addMotion(uri: Uri, clip: MotionClip) = withContext(Dispatchers.IO) {
        runCatching {
            val photo = resolver.openInputStream(uri)!!.use { it.readBytes() }
            val whole = MotionPhotoWriter.write(photo, clip.bytes, clip.presentationUs) ?: return@runCatching
            // Kept aside while rewritten, as a replacement (a process ending mid-write, or a write failing, would leave a cut photo)
            val journal = journal(uri, photo, whole)
            check(rewrite(uri, whole, photo, journal) == Rewrite.WRITTEN) { "not written" }
        }.onFailure { Log.w(TAG, "Motion video not added: ${it.javaClass.simpleName}") }
    }

    /** The place found shortly after a photo without one (SPEC §7.8). */
    suspend fun addLocation(uri: Uri, location: Location) = withContext(Dispatchers.IO) {
        runCatching { resolver.openFileDescriptor(uri, "rw")?.use { StillCrop.addLocation(it, location) } }.onFailure { Log.w(TAG, "Place not added: ${it.javaClass.simpleName}") }
    }

    /** A new video in `DCIM/Camera`, pending until the recording ends; null when the storage refused it. */
    suspend fun newVideo(startedAt: Long): VideoTarget? = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, FileNames.video(startedAt))
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, CAMERA_DIR)
            put(MediaStore.MediaColumns.DATE_TAKEN, startedAt)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) }.getOrNull() ?: return@withContext null
        val file = runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()
        if (file == null) {
            val _ = runCatching { resolver.delete(uri, null, null) }
            return@withContext null
        }
        VideoTarget(file) { saved ->
            withContext(Dispatchers.IO) {
                if (saved) runCatching { resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) }
                else runCatching { resolver.delete(uri, null, null) }
            }
            // Shown as of its end: the newest shot (a photo taken while it recorded is older)
            if (saved) show(uri, "video/mp4", takenAt = System.currentTimeMillis()) else refreshLast()
        }
    }

    /** The shot this process saved last: the thumbnail shows it as long as it exists (a video's entry is older than a photo taken while it recorded). */
    @Volatile
    private var latest: Pair<Uri, String>? = null

    /** A shot this process saved, and when (the lock screen's session shows only its own, SPEC §15.2). */
    data class Saved(val uri: Uri, val mimeType: String, val at: Long)

    private val _saved = MutableStateFlow<List<Saved>>(emptyList())
    val saved: StateFlow<List<Saved>> = _saved.asStateFlow()

    /** When the shot in the thumbnail was taken: a burst's cover saved late doesn't replace a newer shot. */
    @Volatile
    private var latestTaken = 0L

    /** One shot at a time decides the thumbnail (a burst's saving, a photo and a video may finish together). */
    private val showing = Mutex()

    /** Shows a shot just saved in the thumbnail, unless a newer one is there. */
    private suspend fun show(uri: Uri, mime: String, burst: Int = 0, takenAt: Long) = withContext(Dispatchers.IO) {
        counted(uri, mime, takenAt)
        val thumbnail = runCatching { resolver.loadThumbnail(uri, Size(THUMBNAIL_PX, THUMBNAIL_PX), null) }.getOrNull()
        showing.withLock {
            if (takenAt < latestTaken) return@withLock
            latestTaken = takenAt
            latest = uri to mime
            _last.value = LastShot(uri, mime, thumbnail, burst)
        }
    }

    /**
     * The thumbnail made again when it shows [uri], from the [bytes] just written into it: the media storage's rescan comes later, and its thumbnail
     * would still be the one before.
     */
    private suspend fun refreshThumbnail(uri: Uri, bytes: ByteArray) {
        val thumbnail = runCatching { thumbnailOf(bytes) }.getOrNull() ?: return
        showing.withLock { _last.update { if (it != null && sameEntry(it.uri, uri)) it.copy(thumbnail = thumbnail) else it } }
    }

    /** A JPEG's thumbnail about [THUMBNAIL_PX] (decoded at a power-of-two subsample), turned as its EXIF says. */
    private fun thumbnailOf(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= THUMBNAIL_PX) sample *= 2
        val small = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val degrees = runCatching { ExifInterface(bytes.inputStream()).rotationDegrees }.getOrDefault(0)
        if (degrees == 0) return small
        return Bitmap.createBitmap(small, 0, 0, small.width, small.height, Matrix().apply { postRotate(degrees.toFloat()) }, true).also { if (it !== small) small.recycle() }
    }

    /**
     * A shot of this session (the lock screen's review has it) not shown in the thumbnail: a burst's frame after the cover. [takenAt] decides the session: a
     * burst taken before the phone was locked and saved after stays out of the lock screen's.
     */
    private fun counted(uri: Uri, mime: String, takenAt: Long) = _saved.update { (it + Saved(uri, mime, takenAt)).takeLast(SAVED_KEPT) }

    /**
     * Before a burst's frame put aside by an ended process is saved: whether it is in the gallery already (saved, its file not yet deleted when the process
     * ended), and its pending entry from a write cut off removed (the name would be taken).
     */
    /**
     * D56: the app's own photo named [name] in `DCIM/Camera` (not pending), if there is one: the camera's photo saved for a stored series whose address
     * the process didn't keep before it ended.
     */
    suspend fun ownPhoto(name: String): Uri? = withContext(Dispatchers.IO) {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        runCatching {
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$CAMERA_DIR/", name))
            }
            resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { c -> if (c.moveToFirst()) ContentUris.withAppendedId(collection, c.getLong(0)) else null }
        }.getOrNull()
    }

    suspend fun burstFrameSaved(name: String): Boolean = withContext(Dispatchers.IO) {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        fun ids(pending: Boolean): List<Long> = runCatching {
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME} = ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(name))
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, if (pending) MediaStore.MATCH_ONLY else MediaStore.MATCH_EXCLUDE)
            }
            resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
        }.getOrDefault(emptyList())
        ids(pending = true).forEach { val _ = runCatching { resolver.delete(ContentUris.withAppendedId(collection, it), null, null) } }
        ids(pending = false).isNotEmpty()
    }

    /**
     * Reads the newest own shot again (when the viewfinder comes back): the one saved last by this process while it still exists (a gallery may have deleted it),
     * else the newest by the time it was taken.
     */
    suspend fun refreshLast() = withContext(Dispatchers.IO) {
        latest?.let { (uri, mime) ->
            // Asked through the collection, whose default leaves out what is in the trash or pending (a gallery's delete is usually a move to the trash)
            val collection = if (mime.startsWith("video/")) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns._ID} = ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(ContentUris.parseId(uri).toString()))
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
            }
            val exists = runCatching { resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { it.count > 0 } }.getOrNull() == true
            if (exists) {
                // A burst's count again too: frames may have been deleted in a gallery
                val current = _last.value
                if (current == null || !sameEntry(current.uri, uri) || current.thumbnail == null || current.burst > 0) {
                    val burst = burstOf(uri)
                    _last.value = LastShot(burst?.first ?: uri, mime, current?.takeIf { sameEntry(it.uri, uri) }?.thumbnail ?: thumbnail(uri), burst?.second ?: 0)
                }
                return@withContext
            }
            latest = null
        }
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?)")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(), MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()))
            // The SQL order: MediaStore ignored QUERY_ARG_SORT_DIRECTION and gave the oldest shot
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.MediaColumns.DATE_TAKEN} DESC, ${MediaStore.MediaColumns._ID} DESC")
            // Two: a DNG with its photo beside it (the same name) gives way to the photo (it stands for the shot, and is quick to show); a DNG alone (Pro's
            // 50 MP) is the shot
            putInt(ContentResolver.QUERY_ARG_LIMIT, 2)
        }
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DISPLAY_NAME)
        val found = runCatching {
            resolver.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), projection, args, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                if (c.getString(2) == DNG_MIME) {
                    // Its photo is the one of its own name (IMG_<stamp>.jpg beside IMG_<stamp>.dng)
                    val stem = c.getString(4)?.substringBeforeLast('.')
                    val photoBeside = c.moveToNext() && c.getString(2) != DNG_MIME && stem != null && c.getString(4)?.substringBeforeLast('.') == stem
                    if (!photoBeside) c.moveToFirst()
                }
                val id = c.getLong(0)
                val video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val collection = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                // A shot saved later by this process (a burst's frames saved from an ended process's) mustn't replace a newer one found here
                latestTaken = maxOf(latestTaken, c.getLong(3))
                ContentUris.withAppendedId(collection, id) to (c.getString(2) ?: if (video) "video/mp4" else "image/jpeg")
            }
        }.getOrNull()
        if (found == null) {
            _last.value = null
            return@withContext
        }
        // The newest of a burst is its last frame: the thumbnail shows its cover, with the count
        val mime = found.second
        val burst = if (mime.startsWith("image/")) burstOf(found.first) else null
        val uri = burst?.first ?: found.first
        if (sameEntry(_last.value?.uri, uri) && _last.value?.thumbnail != null && _last.value?.burst == (burst?.second ?: 0)) return@withContext
        _last.value = LastShot(uri, mime, thumbnail(uri), burst?.second ?: 0)
    }

    private fun thumbnail(uri: Uri): Bitmap? = runCatching { resolver.loadThumbnail(uri, Size(THUMBNAIL_PX, THUMBNAIL_PX), null) }.getOrNull()

    /** For a burst's frame: its cover (the frame itself when the cover is gone) and how many of its frames are left; null for any other photo. */
    private fun burstOf(uri: Uri): Pair<Uri, Int>? = runCatching {
        val name = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: return@runCatching null
        val prefix = FileNames.burstPrefix(name) ?: return@runCatching null
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val args = Bundle().apply {
            // In the camera's folder only: the table may be large
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$CAMERA_DIR/", "$prefix%"))
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
        }
        resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME), args, null)?.use { c ->
            var cover: Uri? = null
            var count = 0
            while (c.moveToNext()) {
                // Only this burst's frames: LIKE takes "_" for any character
                if (FileNames.burstPrefix(c.getString(1)) != prefix) continue
                count++
                if (c.getString(1).endsWith("_COVER.jpg")) cover = ContentUris.withAppendedId(collection, c.getLong(0))
            }
            (cover ?: uri) to count
        }
    }.getOrNull()

    /** Calls [onChange] (a moment after the last of a burst of changes) when anything in the media storage changes: a gallery deleting the last shot, say. */
    fun watch(onChange: () -> Unit): () -> Unit {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        resolver.registerContentObserver(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), true, observer)
        return { resolver.unregisterContentObserver(observer) }
    }

    /** Own entries left pending by a process that died while writing (older than an hour) are removed when the app starts. */
    suspend fun removeAbandoned() = withContext(Dispatchers.IO) {
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DATE_ADDED} < ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf((System.currentTimeMillis() / 1000 - ABANDONED_AFTER_S).toString()))
        }
        runCatching {
            resolver.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { c ->
                while (c.moveToNext()) resolver.delete(ContentUris.withAppendedId(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), c.getLong(0)), null, null)
            }
        }
    }

    private companion object {
        /** The shots of a lock-screen session: far more than one takes before unlocking. */
        const val SAVED_KEPT = 1000
        const val TAG = "MediaFiles"
        const val CAMERA_DIR = "DCIM/Camera"

        /** The camera's photos kept aside while being replaced by ours (in the app's files, not backed up). */
        const val REPLACING_DIR = "replacing"
        const val JOURNAL_PHOTO = ".jpg"

        /**
         * Whether two addresses are the same media entry: one written through the primary volume's collection and the same one found through the
         * external volume's differ as text, never in their id.
         */
        fun sameEntry(a: Uri?, b: Uri?): Boolean {
            if (a == null || b == null) return false
            if (a == b) return true
            val ia = runCatching { ContentUris.parseId(a) }.getOrDefault(-1L)
            return ia >= 0 && ia == runCatching { ContentUris.parseId(b) }.getOrDefault(-2L) && a.authority == b.authority
        }
        const val JOURNAL_NEXT = ".next"
        const val JOURNAL_ADDRESS = ".uri"

        fun digestOf(bytes: ByteArray): String = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))

        /** A file written and forced to the storage. */
        fun durable(file: File, bytes: ByteArray) = java.io.FileOutputStream(file).use { out ->
            out.write(bytes)
            out.fd.sync()
        }

        /** A folder's entries made durable, where the system allows it. */
        fun syncFolder(folder: File) {
            val _ = runCatching {
                val fd = android.system.Os.open(folder.path, android.system.OsConstants.O_RDONLY, 0)
                try {
                    android.system.Os.fsync(fd)
                } finally {
                    android.system.Os.close(fd)
                }
            }
        }
        const val DNG_MIME = "image/x-adobe-dng"
        /** The thumbnail is 52 dp; this covers it at up to 3.7× density. */
        const val THUMBNAIL_PX = 192
        const val ABANDONED_AFTER_S = 3600L
    }
}
