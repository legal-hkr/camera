package sh.hnet.camera.media

import android.content.Context
import android.location.Location
import android.os.StatFs
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import sh.hnet.camera.camera.MotionClip
import sh.hnet.camera.processing.FrameMeta
import sh.hnet.camera.processing.ShadingMap
import sh.hnet.camera.processing.Warp

/**
 * D56: photo series waiting on the app's own storage for their development, once the GPU holds as many as it may – each in a folder of its own under
 * `noBackupFilesDir/series`: the raw frames as the camera gave them (`fNN.raw`, written straight from its buffer) with their metadata (`fNN.meta`), the
 * camera's own photo of the moment (`guide.jpg`), what the photo needs besides them (`job.json`) and, once it came, the motion photo's video (`clip.mp4`).
 * A series is written into `<id>.part` and becomes `<id>` only when whole and forced to the storage: what the process' end leaves half-written is
 * deleted when the app starts again; a whole one survives it, and the app's restart, and is developed then.
 */
internal class SeriesStore(context: Context) {
    private val root = File(context.noBackupFilesDir, DIR)

    /** Room for a series of [frames] raw frames of [width] × [height]: what it takes, and [KEEP_FREE] left over. */
    fun fits(frames: Int, width: Int, height: Int): Boolean = runCatching {
        StatFs(root.parentFile!!.path).availableBytes >= KEEP_FREE + frames.toLong() * width * height * 2 + EXTRA
    }.getOrDefault(false)

    /** A new series' folder, not yet whole. */
    fun start(): Writer {
        root.mkdirs()
        var id = System.currentTimeMillis()
        while (File(root, "$id").exists() || File(root, "$id$PART").exists()) id++
        return Writer(File(root, "$id$PART").apply { mkdirs() }, File(root, "$id"))
    }

    /**
     * The series left whole by an earlier process, oldest first; the half-written ones deleted (the camera's photo saved for them stays the photo), as
     * every folder whose job can't be read. [harmless]: whether the process an attempt was made in (its pid, the attempt's time) is known to have ended
     * for a reason that isn't the series' (stopped by hand, updated): that attempt doesn't count then; an end not known (a restart) or any other counts.
     */
    fun pending(harmless: (pid: Int, since: Long) -> Boolean): List<Stored> {
        root.mkdirs()
        val folders = root.listFiles().orEmpty()
        folders.filter { it.name.endsWith(PART) }.forEach { it.deleteRecursively() }
        return folders.filter { !it.name.endsWith(PART) && it.isDirectory }.sortedBy { it.name.toLongOrNull() ?: Long.MAX_VALUE }.mapNotNull { dir ->
            runCatching {
                Stored(dir, json.decodeFromString(Job.serializer(), File(dir, JOB).readText())).takeUnless { stored ->
                    // Saved already: only its folder is left
                    stored.job.saved.also { saved -> if (saved) stored.delete() }
                }?.also { stored ->
                    // Only a stored series in development has an attempt counted and is still here: the one the process ended in
                    val pid = stored.job.attemptPid
                    val at = stored.job.attemptAt
                    if (stored.job.attempts > 0 && pid != null && at != null && harmless(pid, at)) stored.uncount()
                }
            }
                .onFailure {
                    Log.w(TAG, "Series not readable, deleted: ${it.javaClass.simpleName}")
                    dir.deleteRecursively()
                }
                .getOrNull()
        }
    }

    /** A series being written: its frames as they come ([frame]), the rest once the photo was taken ([finish]). */
    inner class Writer internal constructor(private val dir: File, private val whole: File) {
        @Volatile
        var frames = 0
            private set

        /** One frame from the camera's buffer (its samples from the start, [rowStride] bytes a row) and its metadata. */
        fun frame(samples: ByteBuffer, rowStride: Int, meta: FrameMeta) {
            val index = frames
            val data = samples.duplicate().apply { position(0) }
            FileOutputStream(File(dir, name(index, RAW))).use { out -> while (data.hasRemaining()) out.channel.write(data) }
            DataOutputStream(File(dir, name(index, META)).outputStream().buffered()).use { writeMeta(it, rowStride, meta) }
            frames = index + 1
        }

        /**
         * The series made whole: the camera's photo of the moment ([guide], the development's tones and colors), the [job], everything forced to the
         * storage, then the folder renamed – from now on it is in the queue on the storage. Null when it couldn't be (deleted then).
         */
        fun finish(job: Job, guide: ByteArray?): Stored? = runCatching {
            guide?.let { File(dir, GUIDE).writeBytes(it) }
            File(dir, JOB).writeText(json.encodeToString(Job.serializer(), job.copy(frames = frames)))
            dir.listFiles().orEmpty().forEach { f -> RandomAccessFile(f, "rw").use { it.channel.force(true) } }
            syncFolder(dir)
            check(dir.renameTo(whole)) { "not renamed" }
            // The rename itself made durable (the folder's entry in its parent)
            syncFolder(root)
            Stored(whole, job.copy(frames = frames))
        }.onFailure {
            Log.w(TAG, "Series not stored: ${it.javaClass.simpleName}")
            abandon()
        }.getOrNull()

        /** Given up (the photo is the camera's own): its files go. */
        fun abandon() {
            dir.deleteRecursively()
        }
    }

    /**
     * A whole series on the storage and what its photo needs. Its job changes ([keepClip], [keepPlace], [keepProxy], [attempt]) and its deletion are
     * one at a time; once deleted, nothing writes into its folder again.
     */
    inner class Stored internal constructor(private val dir: File, @Volatile var job: Job) {
        private var deleted = false

        /** The camera's photo of the moment, if it was there. */
        fun guide(): ByteArray? = File(dir, GUIDE).takeIf { it.exists() }?.readBytes()

        /**
         * Each frame (in order) handed to [take] as its samples mapped from the file (outside the Java heap, read by the GPU's upload), its row stride and
         * metadata; a frame that can't be read is left out. Returns how many were handed.
         */
        fun frames(take: (ByteBuffer, Int, FrameMeta) -> Boolean): Int {
            var taken = 0
            for (index in 0 until job.frames) {
                val ok = runCatching {
                    val (rowStride, meta) = DataInputStream(File(dir, name(index, META)).inputStream().buffered()).use { readMeta(it) }
                    RandomAccessFile(File(dir, name(index, RAW)), "r").use { file ->
                        val mapped = file.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
                        take(mapped, rowStride, meta)
                    }
                }.onFailure { Log.w(TAG, "Frame not read: ${it.javaClass.simpleName}") }.getOrDefault(false)
                if (ok) taken++
            }
            return taken
        }

        /** The motion photo's video, kept with the series (it came after the photo, the development may come much later). */
        @Synchronized
        fun keepClip(clip: MotionClip) {
            if (deleted) return
            runCatching {
                val temp = File(dir, CLIP_TEMP)
                FileOutputStream(temp).use { out ->
                    out.write(clip.bytes)
                    out.channel.force(true)
                }
                check(temp.renameTo(File(dir, CLIP))) { "video not renamed" }
                syncFolder(dir)
                update(job.copy(clipPresentationUs = clip.presentationUs))
            }.onFailure { Log.w(TAG, "Motion video not kept: ${it.javaClass.simpleName}") }
        }

        fun clip(): MotionClip? = job.clipPresentationUs?.let { us -> File(dir, CLIP).takeIf { it.exists() }?.let { MotionClip(it.readBytes(), us) } }

        /** The place found after the photo, kept for the developed one. */
        @Synchronized
        fun keepPlace(location: Location) {
            if (deleted) return
            runCatching { update(job.copy(place = Place.of(location))) }.onFailure { Log.w(TAG, "Place not kept: ${it.javaClass.simpleName}") }
        }

        /**
         * The camera's photo saved for it (after the series was stored: a series isn't lost when the process ends while that photo is saved), with its
         * content's digest as the app left it (the development doesn't write over a photo edited since).
         */
        @Synchronized
        fun keepProxy(uri: String, digest: String?) {
            if (deleted) return
            runCatching { update(job.copy(proxy = uri, proxyDigest = digest)) }.onFailure { Log.w(TAG, "Photo's address not kept: ${it.javaClass.simpleName}") }
        }

        /** Ours is about to be written over the camera's photo: its content's digest, which tells after a process' end that it was (no second copy). */
        @Synchronized
        fun keepReplacing(digest: String) {
            if (deleted) return
            runCatching { update(job.copy(replacedDigest = digest)) }.onFailure { Log.w(TAG, "Replacement not kept: ${it.javaClass.simpleName}") }
        }

        /** Its photo is in the gallery: a process that ends before the folder goes doesn't develop it again. */
        @Synchronized
        fun markSaved() {
            if (deleted) return
            runCatching { update(job.copy(saved = true)) }.onFailure { Log.w(TAG, "Saved state not kept: ${it.javaClass.simpleName}") }
        }

        /** The attempt an ended process was in not counted (it didn't end by the series' fault). */
        @Synchronized
        internal fun uncount() {
            if (deleted) return
            val _ = runCatching { update(job.copy(attempts = job.attempts - 1, attemptPid = null, attemptAt = null)) }
        }

        /** One more attempt at its development counted before it starts (a series that ends the process each time is given up). */
        @Synchronized
        fun attempt(): Boolean {
            if (deleted) return false
            return runCatching { update(job.copy(attempts = job.attempts + 1, attemptPid = android.os.Process.myPid(), attemptAt = System.currentTimeMillis())) }.isSuccess
        }

        /** Developed and saved (or given up): its files go. */
        @Synchronized
        fun delete() {
            deleted = true
            dir.deleteRecursively()
        }

        private fun update(next: Job) {
            val temp = File(dir, "$JOB.tmp")
            temp.writeText(json.encodeToString(Job.serializer(), next))
            RandomAccessFile(temp, "rw").use { it.channel.force(true) }
            check(temp.renameTo(File(dir, JOB))) { "job not renamed" }
            syncFolder(dir)
            job = next
        }
    }

    /** What a stored series' photo needs besides its frames (the shot's [sh.hnet.camera.camera.SeriesTaken] without the camera's photo, and where it goes). */
    @Serializable
    data class Job(
        val frames: Int = 0,
        val width: Int,
        val height: Int,
        val ultraHdr: Boolean,
        val zoom: Double,
        val aspect: Double,
        val cropShare: List<Double>? = null,
        val exposureNs: Long? = null,
        val iso: Int? = null,
        val aperture: Float? = null,
        val focalLength: Float? = null,
        val focalLength35: Int? = null,
        val orientation: Int,
        val takenAt: Long,
        val mirror: Boolean,
        val place: Place? = null,
        /** The camera's photo saved for it (D50), which the development replaces; null when it couldn't be saved. */
        val proxy: String? = null,
        /** The motion photo's video (`clip.mp4`) is there, with this presentation time. */
        val clipPresentationUs: Long? = null,
        /** Developments started (each counted before it starts): one the process ended in is tried again only a few times. */
        val attempts: Int = 0,
        /** The camera's photo was being saved when the series was stored: without [proxy], it may still be there under [proxyName]. */
        val proxyPending: Boolean = false,
        /** The camera's photo's content as the app left it ([MediaFiles.digest]). */
        val proxyDigest: String? = null,
        /** The process and time of the last attempt counted ([attempts]): how it ended decides whether it counts. */
        val attemptPid: Int? = null,
        val attemptAt: Long? = null,
        /** The content ours had when it was being written over the camera's photo: the photo with it is ours, saved already. */
        val replacedDigest: String? = null,
        /** Its photo is in the gallery already (only its folder was left to delete). */
        val saved: Boolean = false,
        /** The name the camera's photo was to have (the time zone when it was taken: it may be another when the series is developed). */
        val proxyName: String? = null,
    )

    /** A place as EXIF takes it ([Location] isn't serializable). */
    @Serializable
    data class Place(
        val provider: String? = null,
        val latitude: Double,
        val longitude: Double,
        val altitude: Double? = null,
        val speed: Float? = null,
        val accuracy: Float? = null,
        val time: Long,
    ) {
        fun location(): Location = Location(provider ?: "stored").also {
            it.latitude = latitude
            it.longitude = longitude
            altitude?.let { a -> it.altitude = a }
            speed?.let { s -> it.speed = s }
            accuracy?.let { a -> it.accuracy = a }
            it.time = time
        }

        companion object {
            fun of(location: Location) = Place(
                location.provider, location.latitude, location.longitude, location.altitude.takeIf { location.hasAltitude() },
                location.speed.takeIf { location.hasSpeed() }, location.accuracy.takeIf { location.hasAccuracy() }, location.time,
            )
        }
    }

    private companion object {
        const val TAG = "SeriesStore"
        const val DIR = "series"
        const val PART = ".part"
        const val JOB = "job.json"
        const val GUIDE = "guide.jpg"
        const val CLIP = "clip.mp4"
        const val CLIP_TEMP = "clip.tmp"
        const val RAW = "raw"
        const val META = "meta"

        /** Left free on the storage whatever the queue (D56). */
        const val KEEP_FREE = 2_000_000_000L

        /** A series' other files (the camera's photo, the job, a motion video). */
        const val EXTRA = 20_000_000L

        val json = Json { ignoreUnknownKeys = true }

        /** A folder's entries made durable (a rename in it), where the system allows it. */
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

        fun name(index: Int, kind: String) = String.format(java.util.Locale.ROOT, "f%02d.%s", index, kind)

        /** [FrameMeta] and the frame's row stride, field by field (version first: a stored series of another version is not read). */
        fun writeMeta(out: DataOutputStream, rowStride: Int, m: FrameMeta) {
            out.writeInt(VERSION)
            out.writeInt(rowStride)
            ints(out, m.cfa)
            out.writeInt(m.black.size)
            m.black.forEach { out.writeFloat(it) }
            out.writeFloat(m.white)
            doubles(out, m.neutral)
            listOf(m.colorMatrix, m.calibration, m.forwardMatrix).forEach { list ->
                out.writeInt(list.size)
                list.forEach { d -> out.writeBoolean(d != null); d?.let { doubles(out, it) } }
            }
            doubles(out, m.illuminantK)
            out.writeDouble(m.noiseS)
            out.writeDouble(m.noiseO)
            out.writeBoolean(m.shading != null)
            m.shading?.let { s ->
                out.writeInt(s.rows)
                out.writeInt(s.columns)
                out.writeInt(s.gains.size)
                s.gains.forEach { g -> out.writeInt(g.size); g.forEach { out.writeFloat(it) } }
            }
            out.writeBoolean(m.warp != null)
            m.warp?.let { w ->
                doubles(out, w.radial)
                doubles(out, w.tangential)
                out.writeDouble(w.centerX)
                out.writeDouble(w.centerY)
            }
            ints(out, m.crop)
            out.writeInt(m.orientation)
            out.writeLong(m.exposureNs)
            out.writeInt(m.iso)
        }

        fun readMeta(input: DataInputStream): Pair<Int, FrameMeta> {
            check(input.readInt() == VERSION) { "another version" }
            val rowStride = input.readInt()
            val cfa = ints(input)
            val black = FloatArray(input.readInt()) { input.readFloat() }
            val white = input.readFloat()
            val neutral = doubles(input)
            val (color, calibration, forward) = List(3) { List(input.readInt()) { if (input.readBoolean()) doubles(input) else null } }
            val illuminant = doubles(input)
            val noiseS = input.readDouble()
            val noiseO = input.readDouble()
            val shading = if (input.readBoolean()) {
                val rows = input.readInt()
                val columns = input.readInt()
                ShadingMap(rows, columns, List(input.readInt()) { FloatArray(input.readInt()) { input.readFloat() } })
            } else null
            val warp = if (input.readBoolean()) Warp(doubles(input), doubles(input), input.readDouble(), input.readDouble()) else null
            val crop = ints(input)
            val meta = FrameMeta(
                cfa = cfa, black = black, white = white, neutral = neutral, colorMatrix = color, calibration = calibration, forwardMatrix = forward,
                illuminantK = illuminant, noiseS = noiseS, noiseO = noiseO, shading = shading, warp = warp, crop = crop, orientation = input.readInt(),
                exposureNs = input.readLong(), iso = input.readInt(),
            )
            return rowStride to meta
        }

        const val VERSION = 1

        fun ints(out: DataOutputStream, a: IntArray) {
            out.writeInt(a.size)
            a.forEach { out.writeInt(it) }
        }

        fun doubles(out: DataOutputStream, a: DoubleArray) {
            out.writeInt(a.size)
            a.forEach { out.writeDouble(it) }
        }

        fun ints(input: DataInputStream) = IntArray(input.readInt()) { input.readInt() }

        fun doubles(input: DataInputStream) = DoubleArray(input.readInt()) { input.readDouble() }
    }
}
