package sh.hnet.camera.media

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Gainmap
import android.graphics.Matrix
import android.location.Location
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import sh.hnet.camera.camera.MotionClip
import sh.hnet.camera.camera.SeriesSink
import sh.hnet.camera.camera.SeriesTaken
import sh.hnet.camera.capabilities.model.PixelSize
import sh.hnet.camera.processing.Developed
import sh.hnet.camera.processing.Developer
import sh.hnet.camera.processing.FrameMeta
import sh.hnet.camera.processing.GuideGain
import sh.hnet.camera.processing.GuideImage
import sh.hnet.camera.processing.Look

/**
 * Photo's own processing (LOGIKA §38, D50, D56): a series' raw frames go to the GPU as the camera takes them, or – once the GPU holds [GPU_SERIES]
 * series, or while the phone is warm or its battery low – to the app's storage ([SeriesStore]); the camera's own photo of the moment is saved at once
 * ([MediaFiles.saveProxy]), and one worker develops the series in the order they were taken, replaces each camera's photo with its own development
 * ([MediaFiles.replaceProcessed]) and adds the motion video and a place found late. The queue has no limit but the storage's room: a series on the
 * storage survives the process' end and the phone's restart and is developed when the app starts again ([resume]). The GPU's contexts and compiled
 * programs stay for the process' life. While anything is queued a foreground service of the media processing kind keeps the process alive (D31), on
 * Android 15+ where that kind exists.
 */
class PhotoProcessor(private val context: Context, private val media: MediaFiles, private val scope: CoroutineScope) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val store = SeriesStore(context)

    private val made = Mutex()
    private var developer: Developer? = null

    /** The GPU can't be used here (no OpenGL ES 3.1, a context refused): photos stay the camera's own for the process' life. */
    @Volatile
    private var unusable = false

    private val _queued = MutableStateFlow(0)

    /** Photos taken as series and not yet developed and saved: the number at the thumbnail; the service runs while it isn't empty. */
    val queued: StateFlow<Int> = _queued.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 16)

    /** What the viewfinder says or follows: a photo lost, one saved (the storage's room changed). */
    val events: SharedFlow<Event> = _events.asSharedFlow()

    enum class Event {
        /** A photo just taken couldn't be saved at all. */
        LOST,
        SAVED,
    }

    private val _earlierLost = MutableStateFlow(0)

    /**
     * Photos of an earlier start (their series stored) that couldn't be saved at all, until said ([earlierLostSaid]): kept as a state, as they are
     * usually decided before any viewfinder listens.
     */
    val earlierLost: StateFlow<Int> = _earlierLost.asStateFlow()

    fun earlierLostSaid() = _earlierLost.update { 0 }

    /** The series the GPU holds (being developed, waiting next): a series beyond takes the storage. */
    private val gpuSeries = Semaphore(GPU_SERIES)

    /**
     * Series on the storage not yet developed: while any is, a new series goes there too – the worker takes them in order, and one that waits for the
     * GPU's place must never be behind series holding both places.
     */
    private val onStorage = AtomicInteger()

    /**
     * The queue in the order the photos were taken: each photo's place taken as it is handed over ([Shot.submit]), its work filled in once its camera's
     * photo is saved (null when there is nothing to develop). The worker takes them strictly in this order – the order the GPU's places were given in.
     */
    private val tickets = Channel<CompletableDeferred<Work?>>(Channel.UNLIMITED)

    private val _paused = MutableStateFlow(false)

    /** The queue waits for the phone (heat, a low battery) with nothing on the GPU: the service may go, the series on the storage wait safely. */
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    /**
     * The series an earlier process left whole on the storage, found once – before any new series is decided (the half-written ones deleted then, never
     * this process' own) – and placed first in the queue; their work is filled in by [resume].
     */
    private val restored = ArrayList<Pair<CompletableDeferred<Work?>, SeriesStore.Stored>>()
    private val scanned = scope.async(Dispatchers.IO) {
        val found = runCatching { store.pending(::endedHarmlessly) }.getOrDefault(emptyList())
        for (stored in found) {
            onStorage.incrementAndGet()
            counted()
            val ticket = CompletableDeferred<Work?>()
            restored += ticket to stored
            tickets.trySend(ticket)
        }
    }

    init {
        // One worker for the process: the photos developed one at a time, in the order they were taken
        scope.launch(Dispatchers.IO) {
            for (ticket in tickets) {
                val item = ticket.await() ?: continue
                runCatching { develop(item) }.onFailure { Log.w(TAG, "Photo not developed: ${it.javaClass.simpleName}") }
            }
        }
    }

    /**
     * Why the next photo can't be a series (logged); null when it can. Only a GPU that failed or a storage without room for a
     * series (when the GPU holds as many as it may) keeps it the camera's own; a warm phone or a low battery only puts the series on the storage.
     */
    fun unavailable(): String? {
        if (unusable) return "no gpu"
        if (gpuSeries.availablePermits == 0 || onStorage.get() > 0 || constrained() != null) {
            if (!store.fits(TYPICAL_FRAMES, TYPICAL_WIDTH, TYPICAL_HEIGHT)) return "storage"
        }
        return null
    }

    /**
     * Whether process [pid] of this app, running since [since], ended for a reason that isn't a photo's development's fault: stopped or killed by hand,
     * the app updated or its permissions changed. A crash, a freeze, the system ending it for memory or resources, a signal, an unknown end or none
     * known (the phone restarted) aren't.
     */
    private fun endedHarmlessly(pid: Int, since: Long): Boolean = runCatching {
        val end = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, pid, 1).firstOrNull { it.timestamp >= since }
            ?: return false
        end.reason in setOf(
            ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED, ApplicationExitInfo.REASON_PACKAGE_UPDATED,
            ApplicationExitInfo.REASON_PERMISSION_CHANGE, ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
        )
    }.getOrDefault(false)

    /** The phone too warm or its battery too low for the GPU's work now (its reason), else null. */
    private fun constrained(): String? {
        val heat = power.currentThermalStatus
        if (heat >= PowerManager.THERMAL_STATUS_MODERATE) return "heat $heat"
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (!battery.isCharging && level in 0..LOW_BATTERY) return "battery $level"
        return null
    }

    /** One photo's way through: the camera's [SeriesSink] while it takes the frames, then [Shot.submit]; [Shot.close] if the photo turned out the camera's own. */
    fun shot(): Shot = Shot()

    inner class Shot internal constructor() : SeriesSink, AutoCloseable {
        private var series: Developer.Series? = null
        private var writer: SeriesStore.Writer? = null
        private var slot = false
        private var counted = false
        private var width = 0
        private var height = 0

        override suspend fun begin(frames: Int, width: Int, height: Int): Boolean = withContext(Dispatchers.IO) {
            this@Shot.width = width
            this@Shot.height = height
            // What an earlier process left counts first (it is ahead in the queue)
            scanned.await()
            // Frames this GPU can't develop at all (a sensor far larger than 12 Mpx): the camera's own photo, nothing stored for later
            if (developer()?.accepts(width, height) != true) return@withContext false
            reserve()
            // The GPU when it has room and nothing waits on the storage before it, and the phone allows the work now; else the storage, where it has room
            if (onStorage.get() == 0 && constrained() == null && gpuSeries.tryAcquire()) {
                slot = true
                val gpu = developer()
                series = gpu?.let { runCatching { it.series(frames, width, height) }.onFailure { e -> Log.w(TAG, "Series not started: ${e.javaClass.simpleName}") }.getOrNull() }
                if (series == null) {
                    slot = false
                    gpuSeries.release()
                }
            }
            if (series == null && !unusable && store.fits(frames, width, height)) {
                writer = runCatching { store.start() }.onFailure { Log.w(TAG, "Series not stored: ${it.javaClass.simpleName}") }.getOrNull()
                if (writer != null) onStorage.incrementAndGet()
            }
            val taken = series != null || writer != null
            if (!taken) close()
            taken
        }

        @Volatile
        override var refusal: String? = null
            private set

        override suspend fun add(samples: ByteBuffer, rowStride: Int, meta: FrameMeta): Boolean {
            refusal = null
            return withContext(Dispatchers.IO) {
                runCatching {
                    series?.let { return@runCatching it.add(samples, rowStride, meta) }
                    // On the storage: straight from the camera's buffer (written before it goes back)
                    writer?.let { it.frame(samples, rowStride, meta); return@runCatching true }
                    refusal = "no series"
                    false
                }
                    .onFailure {
                        Log.w(TAG, "Frame not taken: ${it.javaClass.simpleName}: ${it.message}")
                        refusal = "${it.javaClass.simpleName}: ${it.message}"
                    }
                    .getOrDefault(false)
                    .also { taken -> if (!taken && refusal == null) refusal = "series full or closed" }
            }
        }

        /**
         * The photo handed over once its frames are in: its place in the queue taken now (the order it was taken in), the camera's own photo of the
         * moment saved at once (D50), the series developed in the queue's turn and saved in its place. [motion]: the motion photo's video to add (null,
         * or completing with null, for none); [latePlace]: a place found after the photo, when it had none.
         */
        fun submit(taken: SeriesTaken, orientation: Int, takenAt: Long, mirror: Boolean, place: Location?, motion: Deferred<MotionClip?>?, latePlace: Deferred<Location?>?) {
            val gpu = series
            val disk = writer
            series = null
            writer = null
            val heldSlot = slot
            slot = false
            val wasCounted = counted
            counted = false
            if (!wasCounted || (gpu == null && disk == null)) {
                gpu?.close()
                if (heldSlot) gpuSeries.release()
                disk?.let { it.abandon(); onStorage.decrementAndGet() }
                if (wasCounted) done()
                return
            }
            val ticket = CompletableDeferred<Work?>()
            tickets.trySend(ticket)
            scope.launch {
                // Every in-place write to this photo's file one at a time (a late place, the replacement, the motion video)
                val edits = Mutex()
                val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                var stored: SeriesStore.Stored? = null
                try {
                    val guide = taken.guide?.let { pending -> withTimeoutOrNull(PROXY_WAIT_MS) { pending.await() } }
                    if (disk != null) {
                        // Stored whole first (a process that ends while the camera's photo is saved keeps the series), its photo's address added after
                        val job = SeriesStore.Job(
                            width = width, height = height, ultraHdr = taken.ultraHdr, zoom = taken.zoom, aspect = taken.aspect, cropShare = taken.cropShare?.toList(),
                            exposureNs = taken.exposureNs, iso = taken.iso, aperture = taken.aperture, focalLength = taken.focalLength, focalLength35 = taken.focalLength35,
                            orientation = orientation, takenAt = takenAt, mirror = mirror, place = place?.let { SeriesStore.Place.of(it) }, proxyPending = guide != null,
                            proxyName = FileNames.photo(takenAt),
                        )
                        stored = withContext(Dispatchers.IO) { disk.finish(job, guide) }
                    }
                    val kept = stored
                    // The camera's photo in the gallery at once; whatever goes wrong with it (memory for the cut), the development goes on
                    val proxy = guide?.let { bytes ->
                        runCatching { media.saveProxy(bytes, takenAt, orientation, taken.aspect, mirror, place) }
                            .onFailure { Log.w(TAG, "Camera's photo not saved first: ${it.javaClass.simpleName}") }
                            .getOrNull()
                    }?.let { Proxy(it, media.digest(it)) }
                    if (proxy != null && kept != null) edits.withLock { withContext(Dispatchers.IO) { kept.keepProxy(proxy.uri.toString(), proxy.digest) } }
                    // A place found late goes into the camera's photo at once (unless ours is saved by then: the worker puts it there); the photo's content
                    // as the app leaves it follows
                    if (latePlace != null && proxy != null) launch {
                        latePlace.await()?.let { fix ->
                            edits.withLock {
                                if (finished.get()) return@withLock
                                media.addLocation(proxy.uri, fix)
                                proxy.digest = media.digest(proxy.uri)
                                kept?.let { withContext(Dispatchers.IO) { it.keepProxy(proxy.uri.toString(), proxy.digest) } }
                            }
                        }
                    }
                    if (disk != null) {
                        if (kept == null) {
                            // Not stored: the camera's photo stays the photo, with its motion video
                            Log.w(TAG, "Series not stored: the camera's photo stays")
                            if (proxy == null) _events.tryEmit(Event.LOST)
                            else motion?.let { launch { settled(it)?.let { clip -> edits.withLock { media.addMotion(proxy.uri, clip) } } } }
                            return@launch
                        }
                        // Kept with the series as they come (the development may come after this process)
                        motion?.let { launch { it.await()?.let { clip -> withContext(Dispatchers.IO) { kept.keepClip(clip) } } } }
                        latePlace?.let { launch { it.await()?.let { fix -> withContext(Dispatchers.IO) { kept.keepPlace(fix) } } } }
                        ticket.complete(Work.Stored(kept, restored = false, motion, latePlace, proxy, edits, finished))
                    } else {
                        ticket.complete(Work.Gpu(gpu!!, taken, guide, orientation, takenAt, mirror, place, proxy, motion, latePlace, edits, finished))
                    }
                } finally {
                    // Nothing to develop after all (not stored, or this failed): its place in the queue and what it held go
                    if (ticket.complete(null)) {
                        if (gpu != null) {
                            gpu.close()
                            gpuSeries.release()
                        }
                        if (disk != null) {
                            stored?.delete() ?: disk.abandon()
                            onStorage.decrementAndGet()
                        }
                        done()
                    }
                }
            }
        }

        override fun close() {
            series?.close()
            series = null
            if (slot) {
                slot = false
                gpuSeries.release()
            }
            writer?.let {
                it.abandon()
                onStorage.decrementAndGet()
            }
            writer = null
            if (counted) {
                counted = false
                done()
            }
        }

        private fun reserve() {
            if (counted) return
            counted = true
            counted()
        }
    }

    /** A photo in the queue: the service started with the first. */
    private fun counted() {
        _queued.update { it + 1 }
        startService()
    }

    /**
     * The service started again while photos wait (the viewfinder shown: the system allows it now), in case it went – refused while the app was in the
     * background, or stopped with the queue held back by heat or a low battery.
     */
    fun keepGoing() {
        if (_queued.value > 0) startService()
    }

    /** The service started (or none exists before Android 15); false when the system refused it now (the app in the background). */
    private fun startService(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return true
        return runCatching { context.startForegroundService(Intent(context, ProcessingService::class.java)) }
            .onFailure { Log.w(TAG, "Service not started: ${it.javaClass.simpleName}") }
            .isSuccess
    }

    private fun done() = _queued.update { (it - 1).coerceAtLeast(0) }

    /** The camera's photo saved for a series (D50) and its content's digest as the app last left it (null: not known, not checked). */
    private class Proxy(val uri: Uri, @Volatile var digest: String?)

    /** A series waiting for the worker: on the GPU (with everything its photo needs) or on the storage; [edits] and [finished] guard its photo's file. */
    private sealed class Work(val edits: Mutex, val finished: java.util.concurrent.atomic.AtomicBoolean) {
        class Gpu(
            val series: Developer.Series, val taken: SeriesTaken, val guide: ByteArray?, val orientation: Int, val takenAt: Long, val mirror: Boolean,
            val place: Location?, val proxy: Proxy?, val motion: Deferred<MotionClip?>?, val latePlace: Deferred<Location?>?,
            edits: Mutex, finished: java.util.concurrent.atomic.AtomicBoolean,
        ) : Work(edits, finished)

        /**
         * [restored]: left by an earlier process. [motion], [latePlace] and [proxy] only when stored by this process (a restored series has them in its
         * job; this process' own proxy object follows the late place's edit).
         */
        class Stored(
            val stored: SeriesStore.Stored, val restored: Boolean, val motion: Deferred<MotionClip?>?, val latePlace: Deferred<Location?>?, val proxy: Proxy? = null,
            edits: Mutex = Mutex(), finished: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        ) : Work(edits, finished)
    }

    /**
     * The series left on the storage by an earlier process developed in their turn (called when the app starts, after the replacements cut short are
     * undone), each replacing its camera's photo.
     */
    suspend fun resume() {
        scanned.await()
        for ((ticket, stored) in restored) ticket.complete(Work.Stored(stored, restored = true, null, null))
        restored.clear()
    }

    /** One photo of the queue: developed (the GPU allowing), saved in place of its camera's photo, its motion video and place added. */
    private suspend fun develop(item: Work) {
        // The phone warm or its battery low: a series on the storage waits (it is safe there), with nothing on the GPU the service may go meanwhile. One
        // the GPU holds already is developed: waiting would keep its memory and the service, and the work is the same later
        if (item is Work.Stored && constrained() != null) {
            if (gpuSeries.availablePermits == GPU_SERIES) _paused.value = true
            while (constrained() != null) delay(CONSTRAINED_POLL_MS)
            if (_paused.value) {
                _paused.value = false
                // Without the service the system may end the process mid-development (an attempt lost): the work goes on once it can run again –
                // the app back in front lets it start
                while (!startService()) delay(CONSTRAINED_POLL_MS)
            }
        }
        var saved = false
        when (item) {
            is Work.Gpu -> try {
                val processed = developSeries(item.series, item.taken, item.guide, item.orientation, item.takenAt, item.mirror, "")
                val place = item.place ?: item.latePlace?.let { settled(it) }
                val clip = item.motion?.let { settled(it) }
                // Nothing in the gallery yet (the camera's photo couldn't be saved first) and nothing developed: the camera's photo then, if it can be
                val fallback = item.guide?.let { g -> suspend { media.saveProxy(g, item.takenAt, item.orientation, item.taken.aspect, item.mirror, place) } }
                saved = item.edits.withLock { save(processed, item.proxy, item.takenAt, place, clip, fallback, { _events.tryEmit(Event.LOST) }).also { item.finished.set(true) } } != null
            } finally {
                gpuSeries.release()
                done()
            }
            is Work.Stored -> {
                // Kept for a later start when the GPU can't take it now (a context refused, no memory for its frames) – unless tried too often already
                var keep = false
                val lost: () -> Unit = if (item.restored) ({ _earlierLost.update { it + 1 } }) else ({ _events.tryEmit(Event.LOST) })
                try {
                    val job = item.stored.job
                    // Its camera's photo: as this process saved it, as kept, else (the process ended while it was saved) found by the photo's name
                    val proxy = item.proxy ?: job.proxy?.let { Proxy(it.toUri(), job.proxyDigest) }
                        ?: if (job.proxyPending) media.ownPhoto(job.proxyName ?: FileNames.photo(job.takenAt))?.let { Proxy(it, null) } else null
                    // The camera's photo kept with the series, saved when there is none in the gallery (read only then)
                    val guide: suspend () -> Uri? = {
                        item.stored.guide()?.let { g -> media.saveProxy(g, job.takenAt, job.orientation, job.aspect, job.mirror, job.place?.location()) }
                    }
                    // Ours written over the camera's photo already when the process ended (only the folder was left): nothing to do again
                    if (proxy != null && job.replacedDigest != null && media.digest(proxy.uri) == job.replacedDigest) {
                        Log.i(TAG, "Stored series saved already")
                        // Its folder goes (finally below): the room left follows
                        _events.tryEmit(Event.SAVED)
                        return
                    }
                    if (job.attempts >= MAX_ATTEMPTS) {
                        Log.w(TAG, "Stored series given up after ${job.attempts} attempts")
                        // The camera's photo stays the photo, with the motion video; without one in the gallery, the camera's photo kept with the series
                        val clip = item.motion?.let { settled(it) } ?: item.stored.clip()
                        val photo = proxy?.uri ?: guide()
                        if (photo == null) {
                            lost()
                        } else {
                            clip?.let { item.edits.withLock { media.addMotion(photo, it) } }
                            _events.tryEmit(Event.SAVED)
                        }
                        return
                    }
                    val processed = gpuSeries.withPermit {
                        // Kept for a later start only when there is no GPU at all now; anything else counts as an attempt
                        val gpu = developer() ?: return@withPermit null.also { keep = true }
                        // Counted before the GPU's work starts: a series this process ends in (or the GPU refuses) is tried again only a few times
                        item.stored.attempt()
                        val series = runCatching { gpu.series(job.frames, job.width, job.height) }.onFailure { Log.w(TAG, "Series not started: ${it.javaClass.simpleName}") }.getOrNull()
                            ?: return@withPermit null
                        val read = runCatching { item.stored.frames { samples, rowStride, meta -> series.add(samples, rowStride, meta) } }.getOrDefault(0)
                        if (read == 0) {
                            series.close()
                            return@withPermit null
                        }
                        val taken = SeriesTaken(
                            read, job.ultraHdr, job.zoom, job.aspect, job.cropShare?.toDoubleArray(), job.exposureNs, job.iso, job.aperture, job.focalLength, job.focalLength35,
                        )
                        developSeries(series, taken, item.stored.guide(), job.orientation, job.takenAt, job.mirror, " (stored)")
                    }
                    if (keep) return
                    // The place and the video as this process heard them, else as the series kept them
                    val place = job.place?.location() ?: item.latePlace?.let { settled(it) } ?: item.stored.job.place?.location()
                    val clip = item.motion?.let { settled(it) } ?: item.stored.clip()
                    val photo = item.edits.withLock { save(processed, proxy, job.takenAt, place, clip, guide, lost, { item.stored.keepReplacing(it) }) { withContext(Dispatchers.IO) { item.stored.markSaved() } }.also { item.finished.set(true) } }
                    saved = photo != null
                } finally {
                    if (!keep) item.stored.delete()
                    onStorage.decrementAndGet()
                    done()
                }
            }
        }
        // Once its files are gone: the room the viewfinder shows follows
        if (saved) _events.tryEmit(Event.SAVED)
    }

    /** A deferred value that is due by now (a few seconds after the photo at most), not waited for long. */
    private suspend fun <T> settled(value: Deferred<T?>): T? = withTimeoutOrNull(SETTLE_MS) { value.await() }

    /**
     * The developed photo saved: in place of the camera's photo when there is one (and nobody changed it since: else next to it), else as a photo of its
     * own; the camera's photo stays when the development failed, or – none in the gallery – is saved now by [fallback]. Returns the photo's address;
     * null (and [lost] said) when there is none.
     */
    private suspend fun save(
        processed: Processed?, proxy: Proxy?, takenAt: Long, place: Location?, clip: MotionClip?, fallback: (suspend () -> Uri?)?, lost: () -> Unit,
        replacing: (String) -> Unit = {}, onSaved: suspend () -> Unit = {},
    ): Uri? {
        val saved: Uri? = when {
            processed == null && proxy == null -> fallback?.invoke()?.also { Log.w(TAG, "Not developed: the camera's photo saved") }
            processed == null -> proxy?.uri?.also { Log.w(TAG, "Not developed: the camera's photo stays") }
            proxy == null -> media.saveProcessed(processed.bytes, takenAt, processed.exif, place)
            else -> when (media.replaceProcessed(proxy.uri, processed.bytes, processed.exif, place, proxy.digest, replacing)) {
                MediaFiles.Replaced.REPLACED -> proxy.uri
                MediaFiles.Replaced.KEPT -> proxy.uri.also { Log.w(TAG, "Not written over the camera's photo, which stays") }
                // Edited since it was saved: that edit stays, ours is saved next to it (decision of 9 Dec 2026)
                MediaFiles.Replaced.CHANGED -> media.saveProcessed(processed.bytes, takenAt, processed.exif, place).also { Log.i(TAG, "Camera's photo changed since: ours saved next to it") }
                // Neither could be written back: ours as a photo of its own, then the cut one goes (kept, with its copy, if ours can't be saved either)
                MediaFiles.Replaced.BROKEN -> media.saveProcessed(processed.bytes, takenAt, processed.exif, place)?.also { media.dropBroken(proxy.uri) }
            }
        }
        if (saved == null) {
            lost()
            return null
        }
        // Before the motion video (seconds of writing): a process ending now doesn't develop the photo again
        onSaved()
        clip?.let { media.addMotion(saved, it) }
        return saved
    }

    /**
     * A series developed and encoded: the JPEG (Ultra HDR, the photo's framing, [mirror]ed where asked) with its EXIF's values; null when it failed.
     * [guide]: the camera's own photo of the moment (its JPEG), whose tones, colors and detail the picture takes (D45). The series is closed by it.
     */
    private suspend fun developSeries(
        series: Developer.Series, taken: SeriesTaken, guide: ByteArray?, orientation: Int, takenAt: Long, mirror: Boolean, where: String,
    ): Processed? = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        // The photo's full-size copy (D58) let go as soon as the development is over, 48 MB outside the Java heap; a decoding that ends after it
        // (the development didn't wait or failed first) lets its own go
        val fullLock = Any()
        var over = false
        var full: Bitmap? = null
        try {
            val gpu = developer() ?: return@withContext null
            // The camera's own photo (D45) decoded meanwhile, waited for only once the exposure is known
            val photo = guide?.let { bytes ->
                async(Dispatchers.Default) {
                    guideOf(bytes, taken.zoom)?.also { image -> synchronized(fullLock) { if (over) image.full?.recycle() else full = image.full } }
                }
            }
            var photoCame = false
            val guideImage = photo?.let { { runBlocking { withTimeoutOrNull(GUIDE_DECODE_MS) { it.await() } }.also { image -> photoCame = image != null } } }
            val developed = gpu.develop(series, Look(), { _, _ -> }, guideImage)
            if (developed.fallback) Log.w(TAG, "Series developed from its reference frame alone")
            val colors = when {
                developed.guided -> "phone's tones"
                photo == null -> "no phone photo"
                photoCame -> "phone photo not matched"
                else -> "phone photo missing"
            }
            val encodeStart = System.nanoTime()
            val (bytes, size) = encode(developed, taken, orientation, mirror)
            val encodeMs = (System.nanoTime() - encodeStart) / 1e6
            // Where the time went, for the log: from the shot to the development's start (the series and the queue), each step, the encoding, the total
            val steps = developed.timesMs.entries.filter { it.value >= 50 }.joinToString(" ") { "${it.key.removeSuffix("Ms")} ${seconds(it.value)}" }
            Log.i(
                TAG,
                "Developed ${series.frames}/${series.capacity}$where" + (if (developed.fallback) ", reference only" else "") + ", $colors, ${seconds(developed.timesMs.values.sum())} s" +
                    " (wait ${seconds((started - takenAt).toDouble())}; $steps; encode ${seconds(encodeMs)}; total ${seconds((System.currentTimeMillis() - takenAt).toDouble())})",
            )
            Processed(bytes, size, exif(taken, orientation, takenAt, size))
        } catch (e: Throwable) {
            Log.w(TAG, "Series not developed: ${e.javaClass.simpleName}")
            null
        } finally {
            series.close()
            synchronized(fullLock) {
                over = true
                full?.recycle()
                full = null
            }
        }
    }

    /** A developed photo: the JPEG, its size and the EXIF tags to write into its file. */
    class Processed(val bytes: ByteArray, val size: PixelSize, val exif: Map<String, String>)

    /** Whether the GPU's programs were made ready ([warmUp]) in this process. */
    @Volatile
    private var warmed = false

    /**
     * Gets the GPU ready before the first photo (once a Photo session with the raw stream is there): its contexts made and every program compiled or
     * loaded from the cache, on a synthetic series developed and thrown away.
     */
    suspend fun warmUp() = withContext(Dispatchers.IO) {
        if (warmed) return@withContext
        warmed = true
        val gpu = developer() ?: return@withContext
        runCatching { gpu.warmUp() }.onFailure { Log.w(TAG, "GPU not warmed up: ${it.javaClass.simpleName}") }
    }

    private suspend fun developer(): Developer? = made.withLock {
        if (unusable) return null
        // The programs' binaries kept across processes (cache: the system may clear it, they are compiled again then)
        developer ?: runCatching { Developer(File(context.cacheDir, "gpu-programs")) }.onFailure {
            unusable = true
            Log.w(TAG, "No GPU processing: ${it.javaClass.simpleName}")
        }.getOrNull()?.also { developer = it }
    }

    /**
     * The camera's own JPEG as the development's [GuideImage]: half its size (the decoder's own subsampling), converted to sRGB by the decoder,
     * lying as stored (the camera was asked for no turn); with it the photo at full size for the detail (D58), decoded again (half the size lost the
     * phone's finest detail; a full-size copy on the Java heap would be 48 MB) – without it the picture keeps its own detail.
     */
    private fun guideOf(jpeg: ByteArray, zoom: Double): GuideImage? = runCatching {
        // In sRGB as our picture is: the camera's photo is Display P3, and its values read as sRGB gave a gray sky
        val options = BitmapFactory.Options().apply {
            inSampleSize = GUIDE_SUBSAMPLE
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
        try {
            // Four bytes a pixel, rows without padding, as read below (another config would be read as garbage)
            if (bitmap.config != Bitmap.Config.ARGB_8888 || bitmap.rowBytes != bitmap.width * 4) return null
            val w = bitmap.width
            val h = bitmap.height
            val bytes = ByteBuffer.allocate(bitmap.byteCount).also { bitmap.copyPixelsToBuffer(it) }.array()
            // D58: the photo at full size too, for the detail matched place by place (a picture of another config isn't what the GPU takes)
            val full = runCatching {
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                    inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                })
            }.getOrNull()?.let { if (it.config == Bitmap.Config.ARGB_8888) it else null.also { _ -> it.recycle() } }
            try {
                // D46: its gain map too (the decoder reads it with the photo), the scene's boost our map follows; one that can't be read leaves the photo
                GuideImage.fromRgba(bytes, w, h, zoom, GUIDE_SUBSAMPLE, bitmap.gainmap?.let { runCatching { GuideGain.from(it) }.getOrNull() }, full)
            } catch (e: Throwable) {
                full?.recycle()
                throw e
            }
        } finally {
            bitmap.recycle()
        }
    }.onFailure { Log.w(TAG, "Camera's photo not decoded: ${it.javaClass.simpleName}") }.getOrNull()

    /**
     * The developed picture cut to the photo's framing – the phone photo's frame where it guided the picture (D61 A: its own pixels, no upscaling; the
     * phone frames a little narrower than our frames), else the lens' crop or the zoom; then the aspect, as the DNG's crop is ([DngCrop.framing]) – and mirrored
     * where asked (left to right as the photo is seen: across the stored rows when the EXIF turns it a quarter), its gain map with it, as a JPEG. The
     * pixels stay as the sensor lies; the EXIF turns them, as the camera's own photos.
     */
    private fun encode(developed: Developed, taken: SeriesTaken, orientation: Int, mirror: Boolean): Pair<ByteArray, PixelSize> {
        val w = developed.width
        val h = developed.height
        val base = createBitmap(w, h, Bitmap.Config.ARGB_8888)
        base.copyPixelsFromBuffer(developed.rgba.position(0))
        val frame = developed.frame
        val framing = if (frame != null) {
            DngCrop.framing(frame[0].toDouble(), frame[1].toDouble(), (frame[2] - frame[0]).toDouble(), (frame[3] - frame[1]).toDouble(), 1.0, taken.aspect)
        } else {
            DngCrop.framing(0.0, 0.0, w.toDouble(), h.toDouble(), taken.zoom, taken.aspect, taken.cropShare)
        }
        val (fx0, fy0, fw0, fh0) = framing.map { it.toInt() }
        // With a gain map the cut lies on its blocks (4 × 4 pixels): cut between them the map came out 1–3 pixels off the picture (fringes on HDR screens)
        val block = (w / developed.gainMap.width.coerceAtLeast(1)).coerceAtLeast(1)
        val (fx, fy, fw, fh) = if (taken.ultraHdr) BlockCrop.inward(fx0, fy0, fw0, fh0, block).toList() else listOf(fx0, fy0, fw0, fh0)
        val x = fx.coerceIn(0, w - 1)
        val y = fy.coerceIn(0, h - 1)
        val cw = fw.coerceIn(1, w - x)
        val ch = fh.coerceIn(1, h - y)
        val flip = if (mirror) Matrix().apply { if (orientation % 180 != 0) setScale(1f, -1f) else setScale(-1f, 1f) } else null
        if (taken.ultraHdr) base.gainmap = gainmap(developed)
        val photo = if (x == 0 && y == 0 && cw == w && ch == h && flip == null) base else Bitmap.createBitmap(base, x, y, cw, ch, flip, false).also { cut ->
            base.gainmap?.let { cut.gainmap = StillCrop.editGainmap(it, base, x, y, cw, ch, flip) }
        }
        val out = ByteArrayOutputStream()
        check(photo.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) { "JPEG not encoded" }
        if (photo !== base) photo.recycle()
        base.recycle()
        return out.toByteArray() to PixelSize(cw, ch)
    }

    /** The development's gain map as Android's: one channel, the boost's log2 over its maximum, as the Pixel's camera writes its own (D32). */
    private fun gainmap(developed: Developed): Gainmap {
        val map = developed.gainMap
        val contents = createBitmap(map.width, map.height, Bitmap.Config.ALPHA_8)
        val rows = ByteBuffer.allocate(contents.rowBytes * map.height)
        for (y in 0 until map.height) {
            rows.position(y * contents.rowBytes)
            rows.put(map.values, y * map.width, map.width)
        }
        contents.copyPixelsFromBuffer(rows.position(0))
        val ratio = 2f.pow(map.maxStops)
        return Gainmap(contents).apply {
            setRatioMin(1f, 1f, 1f)
            setRatioMax(ratio, ratio, ratio)
            setGamma(1f, 1f, 1f)
            setEpsilonSdr(EPSILON, EPSILON, EPSILON)
            setEpsilonHdr(EPSILON, EPSILON, EPSILON)
            minDisplayRatioForHdrTransition = 1f
            displayRatioForFullHdr = ratio
        }
    }

    /** Milliseconds as seconds with one decimal, for the note. */
    private fun seconds(ms: Double) = String.format(Locale.ROOT, "%.1f", ms / 1000)

    /** What the camera's own EXIF would say of the photo: the phone, when, the exposure, the lens, the orientation, its size; no flash. */
    private fun exif(taken: SeriesTaken, orientation: Int, takenAt: Long, size: PixelSize): Map<String, String> = buildMap {
        val zoned = Instant.ofEpochMilli(takenAt).atZone(ZoneId.systemDefault())
        val time = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.ROOT).format(zoned)
        // EXIF wants "+00:00", never "Z"
        val offset = DateTimeFormatter.ofPattern("xxx", Locale.ROOT).format(zoned)
        val subsec = String.format(Locale.ROOT, "%03d", takenAt % 1000)
        put(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        put(ExifInterface.TAG_MODEL, Build.MODEL)
        put(ExifInterface.TAG_SOFTWARE, software)
        for (tag in listOf(ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED)) put(tag, time)
        for (tag in listOf(ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED)) put(tag, offset)
        for (tag in listOf(ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED)) put(tag, subsec)
        put(ExifInterface.TAG_ORIENTATION, exifOrientation(orientation).toString())
        put(ExifInterface.TAG_PIXEL_X_DIMENSION, size.width.toString())
        put(ExifInterface.TAG_PIXEL_Y_DIMENSION, size.height.toString())
        taken.exposureNs?.let { put(ExifInterface.TAG_EXPOSURE_TIME, "${it / 1000}/1000000") }
        taken.iso?.let { put(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
        taken.aperture?.let { put(ExifInterface.TAG_F_NUMBER, "${(it * 100).toInt()}/100") }
        taken.focalLength?.let { put(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 1000).toInt()}/1000") }
        taken.focalLength35?.let { put(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, it.toString()) }
        put(ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.EXPOSURE_PROGRAM_NORMAL.toString())
        put(ExifInterface.TAG_EXPOSURE_MODE, ExifInterface.EXPOSURE_MODE_AUTO.toString())
        put(ExifInterface.TAG_WHITE_BALANCE, ExifInterface.WHITE_BALANCE_AUTO.toString())
        // The flash didn't fire (a series is never taken with it)
        put(ExifInterface.TAG_FLASH, "0")
    }

    /** The app and its version, as the EXIF's software: which photos are the app's own development. */
    private val software: String by lazy {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        listOfNotNull(context.packageName, version).joinToString(" ")
    }

    private fun exifOrientation(degrees: Int) = when (degrees) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private companion object {
        const val TAG = "PhotoProcessor"
        const val QUALITY = 95

        /** Series the GPU holds at once (D56): the one being developed and the next; each takes about 200 MB of it. */
        const val GPU_SERIES = 2

        /** Developments of a stored series started before it is given up (each one the process ended in counts). */
        const val MAX_ATTEMPTS = 2

        /** A series' usual size, for whether the storage has room before its size is known. */
        const val TYPICAL_FRAMES = 8
        const val TYPICAL_WIDTH = 4080
        const val TYPICAL_HEIGHT = 3072

        /** The camera's own photo for the tones, colors and detail (D45) at half its size, and how long its decoding may still be waited for. */
        const val GUIDE_SUBSAMPLE = 2
        const val GUIDE_DECODE_MS = 3_000L

        /** How long the camera's photo of the moment is waited for, to be saved at once. */
        const val PROXY_WAIT_MS = 4_000L

        /** How long a motion video or a late place still due is waited for when the photo is saved (they come within seconds of the shot). */
        const val SETTLE_MS = 10_000L

        /** How often a queue held back by heat or a low battery looks again. */
        const val CONSTRAINED_POLL_MS = 5_000L

        /** The battery's level at or below which the queue waits (unless charging). */
        const val LOW_BATTERY = 10
        const val EPSILON = 1f / 2048
    }
}
