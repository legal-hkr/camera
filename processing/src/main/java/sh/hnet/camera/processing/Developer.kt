package sh.hnet.camera.processing

import android.graphics.Bitmap
import android.opengl.GLES30
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * A developed picture: [rgba] (8 bits per channel, row by row, not yet turned by the frame's orientation), its Ultra HDR [gainMap], the numbers the
 * development measured and how long each step took. For a series also its [merge]: the reference frame, the share of the other frames used, each other
 * frame's tile shifts.
 */
class Developed(
    val width: Int,
    val height: Int,
    val rgba: ByteBuffer,
    val gainMap: GainMap,
    val stats: Map<String, Double>,
    val timesMs: Map<String, Double>,
    val merge: MergeReport?,
    /** Each finer step's time (the GPU finished at every mark), for finding where the time goes. */
    val profileMs: Map<String, Double> = emptyMap(),
) {
    /** The series' merge failed: this is its reference frame developed alone. */
    var fallback: Boolean = false
        internal set

    /** The phone's own photo gave the tones, the colors and the detail (D45); false when there was none or it couldn't be matched to ours. */
    var guided: Boolean = false
        internal set

    /**
     * D61 A: the phone photo's frame on the picture (x0, y0, x1, y1, x1 and y1 past the last pixel) when it guided it – the photo is cut to it, as
     * outside it nothing of the phone's matched ours; null: the whole picture.
     */
    var frame: IntArray? = null
        internal set

    /** Our own development before the phone's colors (8 bits, as [rgba]), when it was asked for (the diagnostics' comparison). */
    var unguided: ByteBuffer? = null
        internal set

    /** With the phone's tones and colors but before its detail (8 bits, as [rgba]), when our own development was asked for too. */
    var beforeDetail: ByteBuffer? = null
        internal set
}

/**
 * An Ultra HDR gain map (ISO 21496-1 / Android's `Gainmap`): [values] one byte per pixel, [width] × [height] (a quarter of the picture), encoded as
 * log2 boost / [maxStops] – gain map min 0 stops, max [maxStops], gamma 1, offsets 1/2048 for SDR and HDR, HDR capacity 0 to [maxStops].
 */
class GainMap(val width: Int, val height: Int, val values: ByteArray, val maxStops: Float)

/**
 * How a series was merged: [reference] (index in the series), [used] (0..1), [shifts] per other frame (in the series' order, the reference left out):
 * each finest tile's (y, x) shift in half-size pixels, [tilesX] × [tilesY] tiles row by row; [sharpness] of the first frames.
 */
class MergeReport(val reference: Int, val used: Double, val shifts: List<IntArray>, val tilesX: Int, val tilesY: Int, val sharpness: List<Double>)

/**
 * Develops RAW frames on the GPU (OpenGL ES 3.1 compute) the way the computer prototype does (`develop.py`, the owner's accepted look). Two GPU contexts
 * sharing their textures, each on a thread of its own: one takes a series' frames as they come ([series], [Series.add]), the other develops ([develop]) –
 * so a new series' frames go to the GPU while an earlier one is still being developed. Its programs stay compiled while it lives; close it to free both.
 */
class Developer(private val cache: File? = null) : AutoCloseable {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "processing-gpu") }
    private val uploader: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "processing-upload") }
    private val gpu: Gpu
    private val uploads: Gpu

    init {
        // Binaries a killed process left half-written
        cache?.listFiles { file -> file.name.endsWith(".part") }?.forEach { it.delete() }
        val made = try {
            executor.submit(Callable { Gpu(cache = cache) }).get()
        } catch (e: ExecutionException) {
            executor.shutdown()
            uploader.shutdown()
            throw e.cause ?: e
        }
        gpu = made
        uploads = try {
            uploader.submit(Callable { Gpu(share = made, cache = cache) }).get()
        } catch (e: ExecutionException) {
            val _ = runCatching { executor.submit { made.close() }.get() }
            executor.shutdown()
            uploader.shutdown()
            throw e.cause ?: e
        }
    }

    /** The GPU's name, for reports. */
    val renderer: String get() = executor.submit(Callable { gpu.renderer }).get()

    /** The GPU's largest texture side (asked once). */
    private val maxTextureSize: Int by lazy { executor.submit(Callable { gpu.maxTextureSize }).get() }

    /**
     * A series of up to [count] frames of [width] × [height] (one is developed alone, more are merged), its frames added as they come. Close it if it is
     * never developed.
     */
    fun series(count: Int, width: Int, height: Int): Series {
        require(count in 1..8) { "1 to 8 frames" }
        require(accepts(width, height)) { "frames of $width × $height not developed here" }
        // The merge stacks the frames' quads (and the robustness of all but one) in one texture: on a GPU whose textures can't be that tall the series
        // holds as many frames as fit (the rest are refused by [Series.add])
        val fits = count.coerceAtMost((maxTextureSize / maxOf(height / 2, 1)).coerceAtLeast(1))
        // Its pyramids built as the frames come only when nothing else waits or develops: a queued series would hold them (130 MB) until its turn,
        // and the GPU's time goes to the development then
        val alone = waiting.getAndIncrement() == 0
        return try {
            Series(fits, width, height, pyramidsNow = alone && fits > 1)
        } catch (e: Throwable) {
            waiting.decrementAndGet()
            throw e
        }
    }

    /**
     * Whether frames of [width] × [height] can be developed here: at most [MAX_PIXELS] (the development holds about 50 bytes a pixel on the GPU – 600 MB
     * at 12 Mpx; a 50 Mpx sensor's would take gigabytes and end the process rather than fail cleanly) and within the GPU's texture size.
     */
    fun accepts(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && width.toLong() * height <= MAX_PIXELS && width <= maxTextureSize && height <= maxTextureSize

    /** Series made and not yet developed or closed (each counted once). */
    private val waiting = java.util.concurrent.atomic.AtomicInteger()

    /**
     * A series on its way to the GPU: [add] uploads a frame (blocking until the GPU has its copy: the caller's buffer may go back right after), [develop]
     * takes the frames added so far.
     */
    inner class Series internal constructor(val capacity: Int, val width: Int, val height: Int, private val pyramidsNow: Boolean) : AutoCloseable {
        private val done = java.util.concurrent.atomic.AtomicBoolean(false)

        /** No longer waiting (developed or closed), once. */
        internal fun finished() {
            if (done.compareAndSet(false, true)) waiting.decrementAndGet()
        }

        internal val raws: Texture = onUploader {
            uploads.textureArray(width, height, capacity, GLES30.GL_R16UI).also { made ->
                // Out of memory shows only as the GL's error
                uploads.error().takeIf { it != GLES30.GL_NO_ERROR }?.let { error ->
                    made.close()
                    error("frames not allocated (GL 0x${Integer.toHexString(error)})")
                }
            }
        }
        internal val metas = ArrayList<FrameMeta>()

        /** Each frame's alignment pyramid, built as the frame came (the merge's first step, done while the series is still being taken). */
        internal val pyramids = ArrayList<List<Texture>>()

        /** Frames added so far. */
        val frames: Int get() = synchronized(metas) { metas.size }

        /** A frame's 16-bit samples ([rowStride] bytes from one row's start to the next) with its metadata; false once the series is full or closed. */
        fun add(samples: ByteBuffer, rowStride: Int, meta: FrameMeta): Boolean {
            val layer = synchronized(metas) { if (metas.size >= capacity || raws.closed) return false else metas.size }
            require(rowStride >= width * 2 && rowStride % 2 == 0) { "row stride $rowStride" }
            // The upload reads the whole frame from the buffer: one too short would read past its end (a crash no catch can stop)
            require(samples.capacity() >= rowStride.toLong() * (height - 1) + width * 2) { "samples ${samples.capacity()} for $width × $height" }
            val uploaded = onUploader {
                // Closed meanwhile ([close] deletes it on this thread): its name may already be another texture's
                if (raws.closed) return@onUploader false
                try {
                    // An error left by an earlier step of this context isn't this frame's (cleared, not blamed on it)
                    uploads.error()
                    uploads.uploadLayer(raws, layer, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, samples, alignment = 2, rowLength = rowStride / 2)
                    // A series is merged: its frame's pyramid now, while the next frame is still on its way
                    if (pyramidsNow) {
                        val pyramid = Merge.pyramid(uploads, raws, layer, meta, width, height)
                        synchronized(metas) { pyramids += pyramid }
                    }
                } finally {
                    // Nothing of the series stays bound here (the developing context deletes it), whatever happened above
                    uploads.unbind()
                }
                // Finished before the developing context reads it
                uploads.finish()
                uploads.error().takeIf { it != GLES30.GL_NO_ERROR }?.let { error("frame not uploaded (GL 0x${Integer.toHexString(it)})") }
                true
            }
            if (!uploaded) return false
            synchronized(metas) { metas += meta }
            return true
        }

        /** The pyramids handed over (the merge closes them), or closed when none will be. */
        internal fun takePyramids(): List<List<Texture>> = synchronized(metas) { pyramids.toList().also { pyramids.clear() } }

        override fun close() {
            finished()
            val left = takePyramids()
            if (!raws.closed || left.isNotEmpty()) {
                val _ = runCatching {
                    onUploader {
                        raws.close()
                        left.flatten().forEach { it.close() }
                    }
                }
            }
        }
    }

    /**
     * [series] (one frame, or a series of the same size and exposure) developed with [look]: a series is merged first (the sharpest of its first three the
     * reference, whose metadata the development takes). [progress] hears each step's name and the GPU memory the development holds as it starts (on the
     * GPU's thread). A series whose merge fails is developed again from its reference frame alone ([Developed.fallback]). The series is closed by it.
     * [guide]: the phone's own photo of the moment, whose tones, colors and detail the picture takes (D45), asked for (on the GPU's thread, which may
     * wait for it) only once the exposure is known; [keepUnguided] develops our own picture too.
     */
    fun develop(
        series: Series, look: Look = Look(), progress: (step: String, gpuBytes: Long) -> Unit = { _, _ -> }, guide: (() -> GuideImage?)? = null, keepUnguided: Boolean = false,
    ): Developed = try {
        executor.submit(Callable {
            val metas = synchronized(series.metas) { series.metas.toList() }
            // Every frame's pyramid, or none (the merge builds them itself then)
            val taken = series.takePyramids()
            val pyramids = taken.takeIf { it.size == metas.size && it.isNotEmpty() }
            if (pyramids == null) taken.flatten().forEach { it.close() }
            try {
                require(metas.isNotEmpty()) { "no frames" }
                val pass = Pass(gpu, series.raws, metas, series.width, series.height, look, progress, pyramids = pyramids, otherBytes = { uploads.liveBytes }, guide = guide, keepUnguided = keepUnguided)
                try {
                    // A GL error (out of memory most likely) leaves a broken picture without an exception: a failure as any other
                    pass.run().also { check(it.stats["glError"] == 0.0) { "GL error 0x${Integer.toHexString(it.stats["glError"]?.toInt() ?: 0)}" } }
                } catch (e: Throwable) {
                    // Whatever the failed step left on the GPU goes now, not with the context, and so does its error (the reference's pass mustn't fail
                    // on it)
                    gpu.closeAll()
                    gpu.error()
                    // The merge failed while the frames are still there: the reference alone (it was the sharpest of the first three, else the first)
                    if (metas.size == 1 || series.raws.closed || e is NothingToDevelop) throw e
                    val layer = pass.reference ?: 0
                    try {
                        Pass(gpu, series.raws, listOf(metas[layer]), series.width, series.height, look, progress, layer = layer, guide = guide, keepUnguided = keepUnguided).run().also {
                            check(it.stats["glError"] == 0.0) { "GL error 0x${Integer.toHexString(it.stats["glError"]?.toInt() ?: 0)}" }
                            it.fallback = true
                        }
                    } catch (again: Throwable) {
                        gpu.closeAll()
                        again.addSuppressed(e)
                        throw again
                    }
                }
            } finally {
                series.finished()
                series.raws.close()
                // Whatever the merge didn't take (a single frame's, a failure before it)
                pyramids?.flatten()?.forEach { it.close() }
                series.takePyramids().flatten().forEach { it.close() }
            }
        }).get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    /**
     * Compiles (or loads from the cache) every program a development uses, by developing a small synthetic series of two frames and throwing it away:
     * the first photo then doesn't wait for it.
     */
    fun warmUp() {
        val width = WARM_WIDTH
        val height = WARM_HEIGHT
        val samples = ByteBuffer.allocateDirect(width * height * 2).order(ByteOrder.nativeOrder())
        // A gentle gradient (a flat picture would leave every percentile equal)
        val shorts = samples.asShortBuffer()
        for (y in 0 until height) for (x in 0 until width) shorts.put((80 + (x + y) % 600).toShort())
        // A series (the merge, the pyramids on the upload's context) and a single frame (its own normalization)
        for (frames in listOf(2, 1)) {
            val series = series(frames, width, height)
            try {
                repeat(frames) { series.add(samples, width * 2, FrameMeta.synthetic()) }
            } catch (e: Throwable) {
                series.close()
                throw e
            }
            develop(series)
        }
        // The phone's look's programs too: the warm-up has no photo of the phone (a program the driver refuses only fails that step, later)
        executor.submit {
            gpu.prepare(Shaders.PHONE_PROGRAMS)
            gpu.error()
        }.get()
    }

    /** [frames] (one, or a series of the same size) uploaded and developed: the computer comparison's way in (packed rows). */
    fun develop(
        frames: List<RawFrame>, look: Look = Look(), progress: (step: String, gpuBytes: Long) -> Unit = { _, _ -> }, guide: (() -> GuideImage?)? = null, keepUnguided: Boolean = false,
    ): Developed {
        require(frames.isNotEmpty() && frames.size <= 8) { "1 to 8 frames" }
        require(frames.all { it.width == frames[0].width && it.height == frames[0].height }) { "frames of different sizes" }
        val series = series(frames.size, frames[0].width, frames[0].height)
        try {
            for (frame in frames) {
                val bytes = ByteBuffer.allocateDirect(frame.samples.capacity() * 2).order(ByteOrder.nativeOrder())
                bytes.asShortBuffer().put(frame.samples.duplicate().position(0) as java.nio.ShortBuffer)
                series.add(bytes, frame.width * 2, frame.meta)
            }
        } catch (e: Throwable) {
            series.close()
            throw e
        }
        return develop(series, look, progress, guide, keepUnguided)
    }

    private fun <T> onUploader(block: () -> T): T = try {
        uploader.submit(Callable(block)).get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    private companion object {
        /** The warm-up's frames: big enough for every pyramid level and filter radius to be the real ones' kind. */
        const val WARM_WIDTH = 1024
        const val WARM_HEIGHT = 768

        /** The largest frames developed here (a 12 Mpx sensor's with room; 16:9 and other lenses' sizes included). */
        const val MAX_PIXELS = 20_000_000L
    }

    override fun close() {
        val _ = runCatching { uploader.submit { uploads.close() }.get() }
        val _ = runCatching { executor.submit { gpu.close() }.get() }
        uploader.shutdown()
        executor.shutdown()
    }
}

/** Light off its 5 × 5 median by under this many noise deviations is flat: its colors take the wide median fully ([Shaders.WIDE_COLOR]). */
private const val FLAT_LOW_DEVIATIONS = 2f

/** From this many deviations up the light has a step there and the pixel keeps its own colors. */
private const val FLAT_HIGH_DEVIATIONS = 4f

/**
 * The finishing's middle color level: the color averaged edge-aware over this many half-size pixels, against the wide one at the pixel's noise divided
 * by [CHROMA_MIDDLE_SHARE] (the averaging, conservatively: the merged and demosaiced noise isn't independent) times [CHROMA_MIDDLE_DEVIATIONS], and at
 * least [CHROMA_MIDDLE_LEAST] apart (a bright lamp's globe, its noise tiny, turned bluish from a slight tint the wide color had hidden).
 */
private const val CHROMA_MIDDLE_RADIUS = 4
private const val CHROMA_MIDDLE_DEVIATIONS = 3f
private const val CHROMA_MIDDLE_SHARE = 5f
private const val CHROMA_MIDDLE_LEAST = 0.05f

/**
 * [Shaders.FINISH] keeps a pixel's own color (each channel's ratio to the luma) where it differs from the half-size one by more than this plus
 * [OWN_COLOR_BY_NOISE] times its noise, fully [OWN_COLOR_SPAN] further: a neon's red beside its white core took the core's white at its own low luma.
 */
private const val OWN_COLOR_FROM = 0.3f
private const val OWN_COLOR_SPAN = 0.3f

/** A dark noisy pixel's own ratio is mostly noise: without this the color noise in a night scene's shadows grew by half. */
private const val OWN_COLOR_BY_NOISE = 15f

/**
 * Both sharpenings ([Shaders.FINISH], [Shaders.DETAIL_FINISH]) darken a saturated color at most to this times its saturation² of its own luma: a neon's
 * red (luma about 0.2, its red channel at the top) beside its white core took an undershoot larger than its whole luma and went black.
 */
private const val SATURATED_KEEP = 0.8f

/** Whether an RGBA8 picture has any light at all (sampled; its alpha left out). */
private fun anyLight(rgba: ByteBuffer): Boolean {
    var i = 0
    while (i < rgba.capacity()) {
        if (i % 4 != 3 && rgba.get(i).toInt() != 0) return true
        i += 997
    }
    return false
}

/** The largest gain the highlights may take: beyond it the frames are black (a covered lens), and the picture would be its noise. */
private const val MAX_GAIN = 4096.0

/** Frames with nothing to develop (black, or values that aren't numbers): the reference alone wouldn't have more, so no fallback is tried. */
private class NothingToDevelop(message: String) : IllegalStateException(message)

/**
 * One development, step by step; every texture is closed as soon as the next step has what it needs. [raws] holds the frames as 16-bit layers (closed once
 * merged); a single frame is its [layer].
 */
private class Pass(
    private val gpu: Gpu,
    private val raws: Texture,
    private val series: List<FrameMeta>,
    private val width: Int,
    private val height: Int,
    private val look: Look,
    private val progress: (String, Long) -> Unit,
    private val layer: Int = 0,
    private val pyramids: List<List<Texture>>? = null,
    /** The GPU memory the upload's context holds meanwhile (the next series' frames and pyramids), for the peak. */
    private val otherBytes: () -> Long = { 0L },
    private val guide: (() -> GuideImage?)? = null,
    private val keepUnguided: Boolean = false,
) {
    private val times = LinkedHashMap<String, Double>()

    /** The phone's photo whose color grid's side is prepared on another thread ([startGridPhoto]). */
    private var started: Phone? = null

    private var beforeDetail: ByteBuffer? = null
    private val stats = LinkedHashMap<String, Double>()

    /** The frame whose metadata the development takes: the series' reference once it is known. */
    private var meta = series[0]
    private val frames = series.size

    /** The series' reference once the merge chose it. */
    var reference: Int? = null
        private set

    private var peakBytes = 0L
    private var report: MergeReport? = null

    private inline fun <T> timed(name: String, block: () -> T): T {
        mark(name.removeSuffix("Ms"))
        val start = System.nanoTime()
        val result = block()
        gpu.finish()
        times[name] = (times[name] ?: 0.0) + (System.nanoTime() - start) / 1e6
        return result
    }

    fun run(): Developed {
        // Every allocation counts for the peak, not only those just before a mark
        gpu.onAllocate = ::trackPeak
        try {
            return develop()
        } catch (e: Throwable) {
            // The photo's side prepared on other threads isn't waited for any more: its results not held (the fallback's pass may follow at once)
            started?.let {
                it.gridPhoto?.cancel(false)
                it.gridPhoto = null
            }
            throw e
        } finally {
            gpu.onAllocate = null
        }
    }

    private fun develop(): Developed {
        // A series aligned (the reference's flows to every other frame) and merged by Wronski's kernels straight to RGB, a single frame demosaiced
        val aligned = if (frames == 1) null else timed("alignMs") { Merge(gpu, series, width, height, ::mark).run(raws, pyramids) { reference = it } }
        val (rgbFull, cells, neutral) = try {
            aligned?.let { a ->
                meta = series[a.reference]
                report = MergeReport(a.reference, 0.0, a.shifts, a.tiles.first, a.tiles.second, a.sharpness)
                stats["reference"] = a.reference.toDouble()
            }
            developRgb(aligned)
        } finally {
            aligned?.flows?.close()
        }
        val (cx, cy, cw, ch) = meta.crop.toList()
        val rgb = timed("warpMs") { rgbFull.use { warp(it, cx, cy, cw, ch) } }

        // The scene's brightness: a dimmer scene keeps a darker key and a deeper black
        val ev = Stats.sceneEv(cells, meta)
        val dim = if (ev == null) 0.0 else (look.keyEv - ev).coerceIn(0.0, 1.0)
        val key = look.key + (look.keyDark - look.key) * dim
        val blackPercentile = look.blackPercentile + (look.blackDark - look.blackPercentile) * dim
        ev?.let { stats["sceneEv"] = it }
        val (short, ratio) = timed("exposureMs") {
            val small = downMean(rgb, 8, luminance = true)
            val values = small.use { gpu.read(it, 1) }
            // The darker part's own key only in bright daylight (snow, white walls): at dusk the phone keeps the shadows dark (28 Nov 2026)
            val bright = ev?.let { ((it - look.shadowEvFrom) / maxOf(look.shadowEvFull - look.shadowEvFrom, 1e-3f)).coerceIn(0.0, 1.0) } ?: 1.0
            Stats.exposure(values, cw / 8, ch / 8, look.copy(shadowKey = (look.shadowKey * bright).toFloat()), key)
        }
        stats["short"] = short
        stats["ratio"] = ratio
        // A picture with nothing in it (the lens covered, broken metadata: NaN) isn't developed: the camera's own photo stays
        if (!(short.isFinite() && ratio.isFinite() && short <= MAX_GAIN)) throw NothingToDevelop("no picture to develop (gain $short, ratio $ratio)")

        // D45 A: with the phone's photo of the moment the tones are its (a curve fitted to it); our own tone mapping only without one
        // A photo that can't be had (its decoding failed) is as none
        val photo = guide?.let { timed("guideWaitMs") { runCatching { it() }.getOrNull() } }
        // Placed as an optional step: a GL error in it (out of memory) leaves our own tones, not a failed development
        val phone = photo?.let { p -> timed("placeMs") { optional({ listOfNotNull(placePhone(rgb, short, p)) })?.firstOrNull() } }
        var unguided: ByteBuffer? = null
        if (phone != null && keepUnguided) {
            // The diagnostics' comparison: our own development as well
            unguided = timed("ownMs") {
                val own = fuse(rgb, short, ratio).use { curve(it, blackPercentile) }
                val (display, noise) = own.use { tone(rgb, short, it) }
                finish(display, noise).use { toBytes(it) }
            }
        }
        // The phone's curve can be done without too: when it fails, our own tone mapping and nothing else of the phone's
        val phoneTones = phone?.let { p -> timed("curveMs") { extra { phoneCurve(rgb, short, p.curve) } } }
        val tonedBy = phone?.takeIf { phoneTones != null }?.also { startGridPhoto(it, rgb.width, rgb.height) }
        val curve = phoneTones ?: run {
            val fused = timed("fusionMs") { fuse(rgb, short, ratio) }
            timed("curveMs") { fused.use { curve(it, blackPercentile) } }
        }
        // D46: the scene's linear luminance of each 4 × 4 block kept for the gain map, read through the photo's gain curve at the end
        val scene = tonedBy?.gain?.let { curve -> downMean(rgb, 4, luminance = true, format = GLES30.GL_R32F) to curve }
        val (display, noise) = timed("toneMs") { rgb.use { curve.use { c -> tone(it, short, c) } } }
        val developed = timed("finishMs") { finish(display, noise) }
        val finished = if (tonedBy == null) developed else timed("guideMs") { phoneLook(developed, tonedBy) }
        val (bytes, gainMap) = timed("outputMs") {
            finished.use { f ->
                val out = gpu.texture(cw, ch, GLES30.GL_RGBA8)
                val rgba = out.use {
                    gpu.run(Shaders.TO_BYTES, cw, ch, samplers = listOf(f), images = listOf(it)) { ints("size", cw, ch) }
                    gpu.readRgba8(it)
                }
                // The gain map from the scene (D46) where it can be made, else our own picture's
                val fromScene = scene?.let { (blocks, curve) -> blocks.use { b -> optional({ sceneGainMap(b, short, curve) }) } }
                // A picture with nothing in it (a GPU that lost its context reads back zeros) isn't a photo: the camera's own stays
                if (!anyLight(rgba)) throw NothingToDevelop("nothing developed")
                rgba to (fromScene ?: gainMap(f))
            }
        }
        mark("end")
        stats["glError"] = gpu.error().toDouble()
        stats["gpuPeakMB"] = peakBytes / 1e6
        return Developed(cw, ch, bytes, gainMap, stats, times, report, profile).also {
            it.guided = tonedBy != null
            it.frame = tonedBy?.frame
            it.unguided = unguided
            it.beforeDetail = beforeDetail
        }
    }

    /**
     * The picture at the frames' full size (linear, sRGB primaries; the Wronski merge's averaged frames in alpha) with the scene's cells and the
     * neutral it was balanced to – both from the frame alone (the series' reference). A series is merged by [KernelMerge] from [aligned] (the frames
     * let go once gathered), a single frame demosaiced by RCD.
     */
    private fun developRgb(aligned: Merge.Aligned?): Triple<Texture, FloatArray, DoubleArray> {
        val normalized = timed("normalizeMs") { normalize(raws, aligned?.reference ?: layer) }
        val cells = try {
            timed("cellsMs") { cells(normalized) }
        } catch (e: Throwable) {
            normalized.close()
            throw e
        }
        val neutral = timed("neutralMs") { neutral(cells.first, cells.second, cells.third) }
        val balance = DoubleArray(3) { 1 / neutral[it] }.also { it[1] *= look.green.toDouble() }
        val matrix = ColorMath.cameraToSrgb(meta, neutral, look)
        if (aligned == null) return Triple(timed("demosaicMs") { shadeAlpha(normalized.use { demosaic(it, balance, matrix) }) }, cells.first, neutral)
        normalized.close()
        val merge = KernelMerge(gpu, series, width, height, ::mark)
        val (tilesX, tilesY) = aligned.tiles
        val weights = timed("robustnessMs") { merge.robustness(raws, aligned.flows, aligned.reference, aligned.others, tilesX, tilesY) }
        val gathered = try {
            val used = merge.meanWeight(weights)
            stats["otherFramesUsed"] = used
            report = report?.let { MergeReport(it.reference, used, it.shifts, it.tilesX, it.tilesY, it.sharpness) }
            val precision = timed("precisionMs") {
                merge.precision(raws, aligned.reference, KernelMerge.Params.bySnr(KernelMerge.snr(aligned.meanLevel, meta)))
            }
            precision.use {
                val prepared = timed("prepareMs") { shadingTexture().use { shading -> merge.prepare(raws, shading, meta.shading != null, balance) } }
                // Every frame gathered from here on: the raw frames go – once the gathering's program is sure to compile, so a driver's refusal
                // still leaves them for the reference alone
                trackPeak()
                try {
                    gpu.compile(Shaders.WRONSKI_ACCUMULATE)
                    for (program in listOf(Shaders.FALSE_COLOR, Shaders.FLAT_OFF, Shaders.WIDE_COLOR_FIRST, Shaders.WIDE_COLOR)) gpu.compile(program)
                    // Out of memory at the merge's peak shows only as the GL's error: failed here, the frames are still there for the reference alone
                    gpu.error().takeIf { it != GLES30.GL_NO_ERROR }?.let { error("GL 0x${Integer.toHexString(it)} before the gathering") }
                } catch (e: Throwable) {
                    prepared.close()
                    throw e
                }
                raws.close()
                prepared.use { timed("gatherMs") { merge.accumulate(it, weights, aligned.flows, precision, aligned.reference, tilesX, tilesY, matrix) } }
            }
        } finally {
            weights.close()
        }
        trackPeak()
        // After the merge's weights and kernels went (two full-size pictures less at the suppression's peak)
        val rgb = timed("falseColorMs") { falseColor(gathered) }
        return Triple(rgb, cells.first, neutral)
    }

    /**
     * The merge's false color at fine edges suppressed ([Shaders.FALSE_COLOR] twice), then its chroma noise's blobs where the light is flat
     * ([Shaders.FLAT_OFF], [Shaders.WIDE_COLOR_FIRST], [Shaders.WIDE_COLOR]; the noise with the lens shading's gain, which also scales the frames
     * averaged in alpha for [Shaders.TONE_OUT]): a new texture; [rgb] is closed after the first pass. At most two full-size pictures and two
     * single-channel ones at a time.
     */
    private fun falseColor(rgb: Texture): Texture {
        val w = rgb.width
        val h = rgb.height
        // A pass of [program] from [src] (closed after it) into a new texture of [format]
        fun pass(src: Texture, format: Int, program: String): Texture =
            src.use {
                gpu.texture(w, h, format).also { out ->
                    try {
                        gpu.run(program, w, h, samplers = listOf(it), images = listOf(out)) { ints("size", w, h) }
                    } catch (e: Throwable) {
                        out.close()
                        throw e
                    }
                }
            }
        // [rgb] is this function's from the start: a progress report that throws (a cancel) mustn't leave it open
        try {
            mark("false color")
        } catch (e: Throwable) {
            rgb.close()
            throw e
        }
        val twice = pass(pass(rgb, GLES30.GL_RGBA16F, Shaders.FALSE_COLOR), GLES30.GL_RGBA16F, Shaders.FALSE_COLOR)
        val map = meta.shading
        // The lens shading map and the noise profile, as both programs read them
        val shadeUniforms: Uniforms.() -> Unit = {
            int("hasShading", if (map == null) 0 else 1)
            ints("mapSize", map?.columns ?: 1, map?.rows ?: 1)
            ints("size", w, h)
            float("noiseS", meta.noiseS.toFloat())
            float("noiseO", meta.noiseO.toFloat())
        }
        try {
            val off = gpu.texture(w, h, GLES30.GL_R32F)
            val shading = try {
                shadingTexture()
            } catch (e: Throwable) {
                off.close()
                throw e
            }
            return shading.use { shade ->
                off.use {
                    gpu.run(Shaders.FLAT_OFF, w, h, samplers = listOf(twice, shade), images = listOf(it), uniforms = shadeUniforms)
                    val wide = gpu.texture(w, h, GLES30.GL_R32UI)
                    wide.use { first ->
                        gpu.run(Shaders.WIDE_COLOR_FIRST, w, h, samplers = listOf(twice), images = listOf(first)) { ints("size", w, h) }
                        gpu.texture(w, h, GLES30.GL_RGBA16F).also { out ->
                            try {
                                gpu.run(Shaders.WIDE_COLOR, w, h, samplers = listOf(first, shade, twice, off), images = listOf(out)) {
                                    shadeUniforms()
                                    float("flatLow", FLAT_LOW_DEVIATIONS)
                                    float("flatHigh", FLAT_HIGH_DEVIATIONS)
                                }
                            } catch (e: Throwable) {
                                out.close()
                                throw e
                            }
                        }
                    }
                }
            }
        } finally {
            twice.close()
        }
    }

    /** A single frame's picture with its alpha for the noise ([Shaders.SHADE_ALPHA]): a new texture, [rgb] closed. */
    private fun shadeAlpha(rgb: Texture): Texture = rgb.use { src ->
        val w = src.width
        val h = src.height
        val map = meta.shading
        shadingTexture().use { shade ->
            gpu.texture(w, h, GLES30.GL_RGBA16F).also { out ->
                try {
                    gpu.run(Shaders.SHADE_ALPHA, w, h, samplers = listOf(src, shade), images = listOf(out)) {
                        int("hasShading", if (map == null) 0 else 1)
                        ints("mapSize", map?.columns ?: 1, map?.rows ?: 1)
                        ints("size", w, h)
                        float("noiseS", meta.noiseS.toFloat())
                        float("noiseO", meta.noiseO.toFloat())
                        float("frames", frames.toFloat())
                    }
                } catch (e: Throwable) {
                    out.close()
                    throw e
                }
            }
        }
    }

    /** A finished picture as 8 bits per channel (the diagnostics' copy). */
    private fun toBytes(f: Texture): ByteBuffer {
        val out = gpu.texture(f.width, f.height, GLES30.GL_RGBA8)
        return out.use {
            gpu.run(Shaders.TO_BYTES, f.width, f.height, samplers = listOf(f), images = listOf(it)) { ints("size", f.width, f.height) }
            gpu.readRgba8(it)
        }
    }

    /**
     * The tone mapped picture and each pixel's relative noise ([Shaders.TONE_OUT]): [rgb] at the highlights' gain [short], its luminance to [curve]'s
     * value. [rgb] stays open.
     */
    private fun tone(rgb: Texture, short: Double, curve: Texture): Pair<Texture, Texture> {
        val w = rgb.width
        val h = rgb.height
        val d = gpu.texture(w, h, GLES30.GL_RGBA16F)
        val n = gpu.texture(w, h, GLES30.GL_R32F)
        gpu.run(Shaders.TONE_OUT, w, h, samplers = listOf(rgb, curve), images = listOf(d, n)) {
            float("gain", short.toFloat())
            float("noiseS", meta.noiseS.toFloat())
            float("noiseO", meta.noiseO.toFloat())
            float("frames", frames.toFloat())
            // Every picture carries its frames in alpha now (the merge's, or a single frame's with the shading: SHADE_ALPHA)
            int("fromAlpha", 1)
            ints("size", w, h)
        }
        return d to n
    }

    /** The phone's photo placed on ours ([placement]), sampled on the small copy's grid ([small]), and the tone curve fitted to it. */
    private class Phone(val placement: Guided.Placement, val small: Guided.Sampled, val curve: Guided.Curve, val gain: Guided.Curve?) {
        /** The color fit, once made: its fade toward the photo's frame edge weighs the color grid too. */
        var colorFit: Guided.Fit? = null

        /** D61: the photo's frame on ours (x0, y0, x1, y1), what the photo is cut to; null when it couldn't be found (the whole picture stays). */
        val frame: IntArray? = placement.frame()

        /** The photo sampled on the color grid's quarter-size grid, also prepared on another thread meanwhile. */
        var gridPhoto: CompletableFuture<Guided.Sampled>? = null
    }

    /**
     * D45 A: where the phone's photo lies on our picture (found on a provisional rendering of our linear small copy) and the tone curve from our linear
     * luminance at the highlights' gain [short] to the photo's; null when the photo can't be matched to ours.
     */
    private fun placePhone(rgb: Texture, short: Double, photo: GuideImage): Phone? {
        mark("place: registration")
        val small = downMean(rgb, Guided.SMALL, luminance = false)
        val sw = small.width
        val sh = small.height
        val linear = small.use { gpu.read(it, 3) }.also { v -> for (i in v.indices) v[i] *= short.toFloat() }
        val found = Guided.place(Guided.provisional(linear), sw, sh, rgb.width, rgb.height, photo) ?: return null
        stats["guideScale"] = found.scale
        stats["guideScore"] = found.score
        stats["guideTx"] = found.tx
        stats["guideTy"] = found.ty
        // D54: each place's own correction, measured on our gray at half size (the luminance lifted and encoded as the registration's copy)
        mark("place: tiles")
        val lift = Guided.provisionalGain(linear)
        val half = downMean(rgb, 2, luminance = true, format = GLES30.GL_R32F).use { t ->
            val w = t.width
            PhonePlace.Gray(w, t.height, gpu.read(t, 1).also { v ->
                Stats.parallel(t.height) { y -> for (i in y * w until (y + 1) * w) v[i] = Guided.provisionalGray(v[i] * short.toFloat(), lift) }
            })
        }
        val placement = found.refined(half)
        placement.field?.let {
            stats["guideTilesSure"] = it.sure.toDouble()
            stats["guideTiles"] = it.tiles.toDouble()
        }
        mark("place: curve")
        val sampled = placement.sample(sw, sh)
        val curve = Guided.fitCurve(linear, sampled, flatness(rgb, short, sw, sh)) ?: return null
        stats["toneKnots"] = curve.x.size.toDouble()
        // D46: the gain map's curve from the photo's own map, where it has one
        val gain = placement.gain(sw, sh)?.let { Guided.fitGain(linear, it, look.gainMaxStops) }
        gain?.let { stats["gainKnots"] = it.x.size.toDouble() }
        return Phone(placement, sampled, curve, gain)
    }

    /** D49: the photo on the color grid's quarter-size grid doesn't depend on our picture – prepared on another thread while the GPU tones and finishes it. */
    private fun startGridPhoto(phone: Phone, width: Int, height: Int) {
        started = phone
        phone.gridPhoto = CompletableFuture.supplyAsync { phone.placement.sample(width / 4, height / 4) }
    }

    /**
     * D53: each small pixel's spread of log2 luminance (at the highlights' gain) over its [Guided.SMALL]² block of [rgb] – how flat our picture is there, which
     * weighs the tone curve's pairs ([Shaders.FLATNESS]; [sw] × [sh] the small copy's grid, as [downMean] makes it).
     */
    private fun flatness(rgb: Texture, short: Double, sw: Int, sh: Int): FloatArray =
        gpu.texture(sw, sh, GLES30.GL_R32F).use { out ->
            gpu.run(Shaders.FLATNESS, sw, sh, samplers = listOf(rgb), images = listOf(out)) {
                float("gain", short.toFloat())
                float("floorLevel", Guided.FLOOR)
                int("factor", Guided.SMALL)
                ints("outSize", sw, sh)
            }
            gpu.read(out, 1)
        }

    /**
     * D53: the log luminance's median over 15 pixels along x, then y, at least the luminance's own 3 × 3 mean ([Shaders.PHONE_MEDIAN]), the tone
     * curve base's guide. [logs] stays its caller's.
     */
    private fun median(logs: Texture): Texture {
        var at = logs
        for (axis in 0..1) {
            val next = gpu.texture(at.width, at.height, GLES30.GL_R32F)
            gpu.run(Shaders.PHONE_MEDIAN, at.width, at.height, samplers = listOf(at, logs), images = listOf(next)) {
                int("axis", axis)
                int("keepBright", axis)
                ints("size", at.width, at.height)
            }
            if (at !== logs) at.close()
            at = next
        }
        return at
    }

    /**
     * Our linear picture at the highlights' gain through the phone's tone curve ([Shaders.PHONE_LIFT], [Shaders.PHONE_CURVE]), as our own curve's value:
     * the curve on the edge-aware base of the log luminance (D53: the log luminance held at least at its [median], guided filter by the median, radius [Guided.BASE_RADIUS]), its lift over
     * the base evened out by a guided filter by the log luminance (radius [Guided.LIFT_RADIUS]) and added to the log luminance, so the finer detail
     * stays; one channel per texture.
     */
    private fun phoneCurve(rgb: Texture, short: Double, curve: Guided.Curve): Texture {
        val w = rgb.width
        val h = rgb.height
        val logs = gpu.texture(w, h, GLES30.GL_R32F)
        gpu.run(Shaders.PHONE_LOG, w, h, samplers = listOf(rgb), images = listOf(logs)) {
            float("gain", short.toFloat())
            float("floorLevel", Guided.FLOOR)
            ints("size", w, h)
        }
        val lift = median(logs).use { guide ->
            // The log luminance held at least at the guide: where the median took thin dark letters away the log luminance made linear in the
            // guide took the window's mean, darker than the paper, and the paper beside text got a light rim; the guide alone dimmed thin bright
            // frames, which the larger of the two keeps
            val (slopes, offsets) = gpu.texture(w, h, GLES30.GL_R32F).use { above ->
                gpu.run(Shaders.PHONE_ABOVE, w, h, samplers = listOf(logs, guide), images = listOf(above)) { ints("size", w, h) }
                guidedCoefficients(guide, above, Guided.BASE_RADIUS, Guided.BASE_EPS)
            }
            val out = gpu.texture(w, h, GLES30.GL_R32F)
            slopes.use { a ->
                offsets.use { b ->
                    gpu.run(Shaders.PHONE_LIFT, w, h, samplers = listOf(a, b, guide), images = listOf(out)) {
                        floats("knotX", curve.x.copyOf(Guided.CURVE_BINS))
                        floats("knotY", curve.y.copyOf(Guided.CURVE_BINS))
                        int("knots", curve.x.size)
                        float("lowSlope", curve.lowSlope)
                        float("highSlope", curve.highSlope)
                        ints("size", w, h)
                    }
                }
            }
            out
        }
        // The lift evened out over places of like lightness: guided by the log luminance
        val (slopes, offsets) = lift.use { lifted -> logs.use { guidedCoefficients(guide = it, picture = lifted, radius = Guided.LIFT_RADIUS, eps = Guided.LIFT_EPS) } }
        val out = gpu.texture(w, h, GLES30.GL_R32F)
        slopes.use { a ->
            offsets.use { b ->
                gpu.run(Shaders.PHONE_CURVE, w, h, samplers = listOf(rgb, a, b), images = listOf(out)) {
                    float("gain", short.toFloat())
                    float("floorLevel", Guided.FLOOR)
                    ints("size", w, h)
                }
            }
        }
        return out
    }

    /**
     * D53: a guided filter's box-averaged coefficients (a, b) of [picture] by [guide] ([Shaders.PHONE_PRODUCTS], box means of radius [radius],
     * [Shaders.PHONE_CROSS], their box means again): a · guide + b is the filtered picture. Both stay their caller's.
     */
    private fun guidedCoefficients(guide: Texture, picture: Texture, radius: Int, eps: Float): Pair<Texture, Texture> {
        val w = guide.width
        val h = guide.height
        val r32 = GLES30.GL_R32F
        val products = gpu.texture(w, h, r32)
        val squares = gpu.texture(w, h, r32)
        gpu.run(Shaders.PHONE_PRODUCTS, w, h, samplers = listOf(guide, picture), images = listOf(products, squares)) { ints("size", w, h) }
        val guideMeans = box(guide, radius, r32)
        val pictureMeans = box(picture, radius, r32)
        val productMeans = products.use { box(it, radius, r32) }
        val squareMeans = squares.use { box(it, radius, r32) }
        val slope = gpu.texture(w, h, r32)
        val offset = gpu.texture(w, h, r32)
        guideMeans.use { g ->
            pictureMeans.use { m ->
                productMeans.use { c ->
                    squareMeans.use { q ->
                        gpu.run(Shaders.PHONE_CROSS, w, h, samplers = listOf(g, m, c, q), images = listOf(slope, offset)) {
                            float("eps", eps)
                            ints("size", w, h)
                        }
                    }
                }
            }
        }
        return slope.use { box(it, radius, r32) } to offset.use { box(it, radius, r32) }
    }

    /**
     * D45 A, after our denoising and sharpening: the phone's colors and leftover light, then its detail per octave. Each is an extra: when it fails the
     * picture stays as it was before it (the phone's tones with our own colors, or without the phone's detail). Takes [finished] over.
     */
    private fun phoneLook(finished: Texture, phone: Phone): Texture {
        val tabled = extra { colors(finished, phone) } ?: return finished
        finished.close()
        val gridded = extra { colorGrid(tabled, phone) }
        val colored = gridded?.also { tabled.close() } ?: tabled
        if (keepUnguided) beforeDetail = runCatching { toBytes(colored) }.getOrNull()
        // Without the photo at full size (its decoding failed) or its frame on ours the picture keeps its own detail: outside the photo the phone's
        // energy is none, and its gain there would halve ours (the frame cuts that part off)
        val full = phone.placement.full ?: return colored.also { stats["detailNoPhoto"] = 1.0 }
        if (phone.frame == null) return colored.also { stats["detailNoFrame"] = 1.0 }
        val detailed = extra { detail(colored, phone, full) } ?: return colored
        colored.close()
        return detailed
    }

    /**
     * A step that can be done without: null when it throws (what it made is closed) or the GL reports an error of its own (an error from before it stays
     * the development's).
     */
    private fun extra(step: () -> Texture): Texture? = optional(step) { it.close() }

    /**
     * A step that may fail without failing the development: its exception or its GL error (out of memory, a program refused) gives null, what it made
     * on the GPU is closed, and an error left from before it stays for the development's own check.
     */
    private fun <T : Any> optional(step: () -> T, discard: (T) -> Unit = {}): T? {
        val earlier = gpu.error()
        val before = gpu.open()
        val made = runCatching(step).onFailure {
            stats["guideFailed"] = 1.0
            (gpu.open() - before).forEach { it.close() }
        }.getOrNull()
        val own = gpu.error()
        if (earlier != GLES30.GL_NO_ERROR) gpu.restoreError(earlier)
        if (made != null && own != GLES30.GL_NO_ERROR) {
            stats["guideGlError"] = own.toDouble()
            discard(made)
            (gpu.open() - before).forEach { it.close() }
            return null
        }
        return made
    }

    /** The phone's colors and leftover light: [Guided.fitColor] on the small copies, [Shaders.PHONE_APPLY] at full size. */
    private fun colors(finished: Texture, phone: Phone): Texture {
        val w = finished.width
        val h = finished.height
        mark("guide: color fit")
        val small = downMean(finished, 8, luminance = false)
        val sw = small.width
        val sh = small.height
        val fit = Guided.fitColor(small.use { gpu.read(it, 3) }, phone.small, sw, sh)
        phone.colorFit = fit
        mark("guide: colors")
        val lutTexture = gpu.texture(Guided.LUT * Guided.LUT, Guided.LUT, GLES30.GL_RGBA32F).also { t ->
            val data = ByteBuffer.allocateDirect(fit.lut.size / 3 * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in 0 until fit.lut.size / 3) data.put(fit.lut[i * 3]).put(fit.lut[i * 3 + 1]).put(fit.lut[i * 3 + 2]).put(0f)
            gpu.upload(t, GLES30.GL_RGBA, GLES30.GL_FLOAT, data)
        }
        val lightTexture = gpu.texture(fit.gx * Guided.BINS, fit.gy, GLES30.GL_RGBA32F).also { t ->
            val data = ByteBuffer.allocateDirect(fit.light.size / 2 * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in 0 until fit.light.size / 2) data.put(fit.light[i * 2]).put(fit.light[i * 2 + 1]).put(0f).put(0f)
            gpu.upload(t, GLES30.GL_RGBA, GLES30.GL_FLOAT, data)
        }
        val fadeTexture = gpu.texture(fit.width, fit.height, GLES30.GL_R32F).also { t ->
            gpu.upload(t, GLES30.GL_RED, GLES30.GL_FLOAT, ByteBuffer.allocateDirect(fit.fade.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(fit.fade))
        }
        // Full floats as the finishing's last step: half floats moved bright values by an 8-bit level against the prototype
        val colored = gpu.texture(w, h, GLES30.GL_RGBA32F)
        lutTexture.use { l ->
            lightTexture.use { g ->
                fadeTexture.use { f ->
                    gpu.run(Shaders.PHONE_APPLY, w, h, samplers = listOf(finished, l, g, f), images = listOf(colored)) {
                        ints("size", w, h)
                        ints("fadeSize", fit.width, fit.height)
                        ints("grid", fit.gy, fit.gx, Guided.BINS)
                        int("lutSize", Guided.LUT)
                        float("stops", Guided.STOPS)
                    }
                }
            }
        }
        return colored
    }

    /**
     * The phone's colors place by place: [ColorGrid] fitted on quarter-size copies of [colored] and the photo, [Shaders.COLOR_GRID] at full size,
     * faded toward the photo's frame edge as the leftover light.
     */
    private fun colorGrid(colored: Texture, phone: Phone): Texture {
        val fit = phone.colorFit ?: error("no color fit")
        val w = colored.width
        val h = colored.height
        mark("guide: color grid fit")
        val small = downMean(colored, 4, luminance = false)
        val sw = small.width
        val sh = small.height
        val photo = runCatching { phone.gridPhoto?.get() }.getOrNull()?.takeIf { it.width == sw && it.height == sh } ?: phone.placement.sample(sw, sh)
        // Not held for the rest of the development (the Java heap is shared with the detail's fit)
        phone.gridPhoto = null
        val grid = Guided.fitColorGrid(small.use { gpu.read(it, 3) }, photo, sw, sh)
        mark("guide: color grid")
        val bins = ColorGrid.L_BINS * (ColorGrid.HUES + 1)
        val gridTexture = gpu.texture(bins * 3, grid.gy * grid.gx, GLES30.GL_RGBA32F).also { t ->
            // Each cell's three channels, each as its 4 coefficients ([L a b 1] · column)
            val data = ByteBuffer.allocateDirect(grid.coefficients.size / 12 * 3 * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (cell in 0 until grid.coefficients.size / 12) for (c in 0 until 3) for (k in 0 until 4) data.put(grid.coefficients[cell * 12 + k * 3 + c])
            gpu.upload(t, GLES30.GL_RGBA, GLES30.GL_FLOAT, data)
        }
        val fadeTexture = gpu.texture(fit.width, fit.height, GLES30.GL_R32F).also { t ->
            gpu.upload(t, GLES30.GL_RED, GLES30.GL_FLOAT, ByteBuffer.allocateDirect(fit.fade.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(fit.fade))
        }
        val out = gpu.texture(w, h, GLES30.GL_RGBA32F)
        gridTexture.use { g ->
            fadeTexture.use { f ->
                gpu.run(Shaders.COLOR_GRID, w, h, samplers = listOf(colored, g, f), images = listOf(out)) {
                    ints("size", w, h)
                    ints("fadeSize", fit.width, fit.height)
                    ints("cells", grid.gy, grid.gx)
                    float("neutral", ColorGrid.NEUTRAL_CHROMA)
                    float("cap", ColorGrid.CAP)
                }
            }
        }
        return out
    }

    /**
     * D58: the phone's detail matched place by place ([LocalDetail]) – the photo at full size uploaded, placed on our grid as its L*
     * ([Shaders.D58_PHONE_LIGHTNESS]); both lightnesses as Laplacian pyramids; where the two differ at a coarse scale; then octave by octave from the
     * coarsest the energies' blocks, our sides' amplitudes, the gains' medians inside the photo's frame (read back) and the collapse; the colors follow
     * the luminance's change ([Shaders.DETAIL_FINISH]). [full]: the photo at its full size.
     */
    private fun detail(display: Texture, phone: Phone, full: Bitmap): Texture {
        val w = display.width
        val h = display.height
        val placement = phone.placement
        mark("guide: detail photo")
        val ours = ArrayList<Texture>()
        val theirs = ArrayList<Texture>()
        val held = ArrayList<Texture>()
        var collapsed: Texture? = null
        try {
            theirs += gpu.texture(w, h, GLES30.GL_R32F).also { out ->
                gpu.texture(full.width, full.height, GLES30.GL_RGBA8).use { photo ->
                    gpu.upload(photo, full)
                    val field = placement.field
                    fieldTexture(field).use { f ->
                        gpu.run(Shaders.D58_PHONE_LIGHTNESS, w, h, samplers = listOf(photo, f), images = listOf(out)) {
                            ints("size", w, h)
                            ints("photoSize", full.width, full.height)
                            int("useField", if (field != null) 1 else 0)
                            ints("fieldSize", field?.width ?: 1, field?.height ?: 1)
                            float("fieldFactor", (field?.factor ?: 1).toFloat())
                            float("scale", placement.scale.toFloat())
                            vec("offset", placement.offsetX.toFloat(), placement.offsetY.toFloat())
                            // The decoded photo's pixels per the placement's full-size ones (1 unless the decoder rounded a size)
                            vec("photoScale", full.width.toFloat() / placement.photoWidth, full.height.toFloat() / placement.photoHeight)
                            // Between the lenses' stops the photo is denser than ours (1.7 of its pixels per ours at 1.5×): k × k samples a pixel, no aliasing
                            int("samples", LocalDetail.samples(placement.scale * full.width / placement.photoWidth))
                        }
                    }
                }
            }
            mark("guide: detail")
            ours += gpu.texture(w, h, GLES30.GL_R32F).also { gpu.run(Shaders.DETAIL_LIGHTNESS, w, h, samplers = listOf(display), images = listOf(it)) { ints("size", w, h) } }
            for (l in 1..LocalDetail.LEVELS) {
                ours += pyrDown(ours[l - 1], GLES30.GL_R32F)
                theirs += pyrDown(theirs[l - 1], GLES30.GL_R32F)
            }
            // Where the two differ at a coarse scale (people who moved between the photo and the series): the octaves' medians there
            val q = ours[LocalDetail.MOVED_LEVEL]
            val moved = gauss(q, LocalDetail.MOVED_SIGMA).use { o ->
                gauss(theirs[LocalDetail.MOVED_LEVEL], LocalDetail.MOVED_SIGMA).use { t ->
                    gpu.texture(q.width, q.height, GLES30.GL_R32F).use { m ->
                        gpu.run(Shaders.D58_MOVED, q.width, q.height, samplers = listOf(o, t), images = listOf(m)) {
                            ints("size", q.width, q.height)
                            float("limit", LocalDetail.MOVED_L)
                        }
                        gauss(m, LocalDetail.MOVED_SPREAD)
                    }
                }
            }
            held += moved
            for (j in LocalDetail.LEVELS - 1 downTo 0) {
                val level = ours[j]
                val coarser = ours[j + 1]
                val lw = level.width
                val lh = level.height
                // The energies' blocks, blurred
                val ew = (lw + LocalDetail.ENERGY_BLOCK - 1) / LocalDetail.ENERGY_BLOCK
                val eh = (lh + LocalDetail.ENERGY_BLOCK - 1) / LocalDetail.ENERGY_BLOCK
                val energy = gpu.texture(ew, eh, GLES30.GL_RGBA32F).use { e ->
                    gpu.run(Shaders.D58_ENERGY, ew, eh, samplers = listOf(level, coarser, theirs[j], theirs[j + 1]), images = listOf(e)) {
                        ints("size", lw, lh)
                        ints("coarserSize", coarser.width, coarser.height)
                        ints("outSize", ew, eh)
                        int("factor", LocalDetail.ENERGY_BLOCK)
                    }
                    gauss(e, LocalDetail.ENERGY_SIGMA, GLES30.GL_RGBA32F)
                }
                // The photo's levels this octave needed aren't needed any more (the next one takes the level above)
                theirs[j + 1].close()
                if (j == 0) theirs[0].close()
                val sides = listOf(1f, -1f).map { direction ->
                    gpu.texture(lw, lh, GLES30.GL_R32F).use { square ->
                        gpu.run(Shaders.D58_SIDE_SQUARE, lw, lh, samplers = listOf(level, coarser), images = listOf(square)) {
                            ints("size", lw, lh)
                            ints("coarserSize", coarser.width, coarser.height)
                            float("direction", direction)
                        }
                        gauss(square, LocalDetail.AMPLITUDE_SIGMA)
                    }
                }
                val next = try {
                    // The gains' medians over the photo's frame, for where the pictures differ
                    val bw = (lw + LocalDetail.MEDIAN_BLOCK - 1) / LocalDetail.MEDIAN_BLOCK
                    val bh = (lh + LocalDetail.MEDIAN_BLOCK - 1) / LocalDetail.MEDIAN_BLOCK
                    val blocks = gpu.texture(bw, bh, GLES30.GL_RGBA32F).use { b ->
                        gpu.run(Shaders.D58_GAIN_BLOCKS, bw, bh, samplers = listOf(energy, sides[0], sides[1]), images = listOf(b)) {
                            gains(ew, eh)
                            ints("size", lw, lh)
                            ints("outSize", bw, bh)
                            int("factor", LocalDetail.MEDIAN_BLOCK)
                        }
                        gpu.read(b, 2)
                    }
                    val medians = FloatArray(2) { LocalDetail.median(blocks, bw, bh, 2, it, 1 shl j, phone.frame) }
                    stats["detailMedian$j+"] = medians[0].toDouble()
                    stats["detailMedian$j-"] = medians[1].toDouble()
                    gpu.texture(lw, lh, GLES30.GL_R32F).also { out ->
                        gpu.run(Shaders.D58_COLLAPSE, lw, lh, samplers = listOf(energy, sides[0], sides[1], level, coarser, collapsed ?: coarser, moved), images = listOf(out)) {
                            gains(ew, eh)
                            ints("size", lw, lh)
                            ints("coarserSize", coarser.width, coarser.height)
                            ints("movedSize", moved.width, moved.height)
                            vec("medians", medians[0], medians[1])
                        }
                    }
                } finally {
                    energy.close()
                    sides.forEach { it.close() }
                }
                collapsed?.close()
                collapsed = next
                coarser.close()
            }
            ours[0].close()
            val out = gpu.texture(w, h, GLES30.GL_RGBA32F)
            gpu.run(Shaders.DETAIL_FINISH, w, h, samplers = listOf(display, collapsed!!), images = listOf(out)) {
                ints("size", w, h)
                float("keep", SATURATED_KEEP)
            }
            return out
        } finally {
            // Closing twice does nothing: whatever is left after a failure goes
            ours.forEach { it.close() }
            theirs.forEach { it.close() }
            held.forEach { it.close() }
            collapsed?.close()
        }
    }

    /** D58: the gains' uniforms ([Shaders.D58_COLLAPSE], [Shaders.D58_GAIN_BLOCKS]); [ew] × [eh] the energies' blocks. */
    private fun Uniforms.gains(ew: Int, eh: Int) {
        ints("energySize", ew, eh)
        int("energyFactor", LocalDetail.ENERGY_BLOCK)
        float("low", LocalDetail.LOW)
        float("high", LocalDetail.HIGH)
        float("energyFloor", LocalDetail.ENERGY_FLOOR)
        float("capLow", LocalDetail.CAP_LOW)
        float("capFrom", LocalDetail.CAP_FROM)
        float("capFull", LocalDetail.CAP_FULL)
    }

    /** D54's field (the photo's full-size X and Y on a coarse grid over ours) as a texture of two channels; a texel of nothing without one. */
    private fun fieldTexture(field: PhonePlace.Field?): Texture {
        val fw = field?.width ?: 1
        val fh = field?.height ?: 1
        val t = gpu.texture(fw, fh, GLES30.GL_RG32F)
        val data = ByteBuffer.allocateDirect(fw * fh * 8).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until fw * fh) {
            data.put(field?.x?.get(i) ?: 0f)
            data.put(field?.y?.get(i) ?: 0f)
        }
        gpu.upload(t, GLES30.GL_RG, GLES30.GL_FLOAT, data.position(0))
        return t
    }

    /**
     * D46: the Ultra HDR gain map from the scene, as the phone makes its own – each 4 × 4 block's linear luminance at the highlights' gain [short]
     * ([scene]) through the curve fitted to the phone's map ([Shaders.GAIN_FROM_SCENE]): what is bright in the scene is boosted, not what the tones
     * made bright in the SDR.
     */
    private fun sceneGainMap(scene: Texture, short: Double, curve: Guided.Curve): GainMap {
        val w = scene.width
        val h = scene.height
        val out = gpu.texture(w, h, GLES30.GL_RGBA8)
        return out.use {
            gpu.run(Shaders.GAIN_FROM_SCENE, w, h, samplers = listOf(scene), images = listOf(it)) {
                ints("outSize", w, h)
                float("gain", short.toFloat())
                floats("knotX", curve.x.copyOf(Guided.CURVE_BINS))
                floats("knotY", curve.y.copyOf(Guided.CURVE_BINS))
                int("knots", curve.x.size)
                float("floorLevel", Guided.FLOOR)
            }
            val rgba = gpu.readRgba8(it)
            GainMap(w, h, ByteArray(w * h) { i -> rgba.get(i * 4) }, look.gainMaxStops)
        }
    }

    /** The Ultra HDR gain map of the finished SDR picture (a quarter of its size, one byte per pixel). */
    private fun gainMap(finished: Texture): GainMap {
        val w = finished.width / 4
        val h = finished.height / 4
        val out = gpu.texture(w, h, GLES30.GL_RGBA8)
        return out.use {
            gpu.run(Shaders.GAIN_MAP, w, h, samplers = listOf(finished), images = listOf(it)) {
                ints("outSize", w, h)
                float("a", look.gainLinear)
                float("b", look.gainQuadratic)
                float("maxStops", look.gainMaxStops)
            }
            val rgba = gpu.readRgba8(it)
            GainMap(w, h, ByteArray(w * h) { i -> rgba.get(i * 4) }, look.gainMaxStops)
        }
    }

    /**
     * The neutral the picture is balanced to (green 1): the camera's, moved part of the way toward the picture's own where the two clearly disagree (a
     * lamp's warmth the camera keeps: from 4 % apart, fully from 8 %).
     */
    private fun neutral(cells: FloatArray, cellsX: Int, cellsY: Int): DoubleArray {
        val shot = DoubleArray(3) { meta.neutral[it] / meta.neutral[1] }
        if (look.neutralize <= 0f) return shot
        val own = Stats.sceneNeutral(cells, cellsX, cellsY, meta) { position, x, y -> shading(position, x, y) } ?: return shot
        val apart = (0 until 3).maxOf { abs(ln(own[it] / shot[it])) }
        val weight = look.neutralize * ((apart - 0.04) / 0.04).coerceIn(0.0, 1.0)
        stats["neutralWeight"] = weight
        return DoubleArray(3) { shot[it] * (own[it] / shot[it]).pow(weight) }
    }

    /** Frame [layer]'s normalized mosaic (black off, 0..1). */
    private fun normalize(raws: Texture, layer: Int): Texture {
        val out = gpu.texture(width, height, GLES30.GL_R32F)
        gpu.run(Shaders.NORMALIZE, width, height, samplers = listOf(raws), images = listOf(out)) {
            int("layer", layer)
            vec("black", *meta.black)
            float("range", meta.white - meta.black.average().toFloat())
            ints("size", width, height)
        }
        return out
    }

    /** Every fourth cell of each position's plane, read back for the scene's statistics: (values, cells across, cells down). */
    private fun cells(normalized: Texture): Triple<FloatArray, Int, Int> {
        val cellsX = (width / 2 + 3) / 4
        val cellsY = (height / 2 + 3) / 4
        val out = gpu.texture(cellsX, cellsY, GLES30.GL_RGBA32F)
        return out.use {
            gpu.run(Shaders.SUBSAMPLE, cellsX, cellsY, samplers = listOf(normalized), images = listOf(it)) { ints("outSize", cellsX, cellsY) }
            Triple(gpu.read(it, 4), cellsX, cellsY)
        }
    }

    /** The lens shading gain of a 2 × 2 position's pixel, as the GPU's PREPARE takes it. */
    private fun shading(position: Int, x: Int, y: Int): Float {
        val map = meta.shading ?: return 1f
        val dy = y and 1
        val dx = x and 1
        val gv = ((y - dy).toFloat() / (height - dy) * (map.rows - 1)).coerceIn(0f, (map.rows - 1).toFloat())
        val gu = ((x - dx).toFloat() / (width - dx) * (map.columns - 1)).coerceIn(0f, (map.columns - 1).toFloat())
        val v0 = gv.toInt()
        val u0 = gu.toInt()
        val v1 = minOf(v0 + 1, map.rows - 1)
        val u1 = minOf(u0 + 1, map.columns - 1)
        val g = map.gains[position]
        fun at(u: Int, v: Int) = g[v * map.columns + u]
        val a = at(u0, v0) + (at(u1, v0) - at(u0, v0)) * (gu - u0)
        val b = at(u0, v1) + (at(u1, v1) - at(u0, v1)) * (gu - u0)
        return a + (b - a) * (gv - v0)
    }

    /** The lens shading gains of the 2 × 2 positions in a texture's four channels, as the DNG GainMap's grid; 1 × 1 when the frame has none. */
    private fun shadingTexture(): Texture {
        val map = meta.shading ?: return gpu.texture(1, 1, GLES30.GL_RGBA32F)
        return gpu.texture(map.columns, map.rows, GLES30.GL_RGBA32F).also { t ->
            val data = ByteBuffer.allocateDirect(map.rows * map.columns * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in 0 until map.rows * map.columns) for (p in 0 until 4) data.put(map.gains[p][i])
            gpu.upload(t, GLES30.GL_RGBA, GLES30.GL_FLOAT, data)
        }
    }

    private fun demosaic(normalized: Texture, balance: DoubleArray, matrix: DoubleArray): Texture {
        val mosaic = gpu.texture(width, height, GLES30.GL_R32F)
        val map = meta.shading
        shadingTexture().use {
            gpu.run(Shaders.PREPARE, width, height, samplers = listOf(normalized, it), images = listOf(mosaic)) {
                ints("cfa", *meta.cfa)
                vec("balance", balance[0].toFloat(), balance[1].toFloat(), balance[2].toFloat())
                int("hasShading", if (map == null) 0 else 1)
                ints("mapSize", map?.columns ?: 1, map?.rows ?: 1)
                ints("size", width, height)
            }
        }
        // RCD (D40 A): directions, green, red and blue at each other's pixels, then at the green ones with the color matrix. Half floats for the
        // result: a relative step of 1/2048 at every level (down to 6e-8 absolute), far finer than the sensor's noise
        val rgb = gpu.texture(width, height, GLES30.GL_RGBA16F)
        mosaic.use { m ->
            val stats = gpu.texture(width, height, GLES30.GL_RGBA32F)
            val lowPass = gpu.texture(width, height, GLES30.GL_R32F)
            gpu.run(Shaders.RCD_STATS, width, height, samplers = listOf(m), images = listOf(stats, lowPass)) { ints("size", width, height) }
            val verticalHorizontal = gpu.texture(width, height, GLES30.GL_R32F)
            val diagonal = gpu.texture(width, height, GLES30.GL_R32F)
            stats.use { gpu.run(Shaders.RCD_DIRECTIONS, width, height, samplers = listOf(it), images = listOf(verticalHorizontal, diagonal)) { ints("size", width, height) } }
            verticalHorizontal.use { vh ->
                val green = gpu.texture(width, height, GLES30.GL_R32F)
                lowPass.use {
                    gpu.run(Shaders.RCD_GREEN, width, height, samplers = listOf(m, it, vh), images = listOf(green)) {
                        ints("cfa", *meta.cfa)
                        ints("size", width, height)
                    }
                }
                green.use { g ->
                    val red = gpu.texture(width, height, GLES30.GL_R32F)
                    val blue = gpu.texture(width, height, GLES30.GL_R32F)
                    diagonal.use { d ->
                        gpu.run(Shaders.RCD_RED_BLUE, width, height, samplers = listOf(m, g, d), images = listOf(red, blue)) {
                            ints("cfa", *meta.cfa)
                            ints("size", width, height)
                        }
                    }
                    red.use { r ->
                        blue.use { b ->
                            gpu.run(Shaders.RCD_FINISH, width, height, samplers = listOf(m, g, r, b, vh), images = listOf(rgb)) {
                                ints("cfa", *meta.cfa)
                                mat3("matrix", FloatArray(9) { i -> matrix[i].toFloat() })
                                ints("size", width, height)
                            }
                        }
                    }
                }
            }
        }
        return rgb
    }

    private fun warp(full: Texture, x: Int, y: Int, w: Int, h: Int): Texture {
        val out = gpu.texture(w, h, GLES30.GL_RGBA16F)
        val warp = meta.warp
        val x0 = (warp?.centerX ?: 0.5) * (full.width - 1)
        val y0 = (warp?.centerY ?: 0.5) * (full.height - 1)
        val corner = listOf(0.0 to 0.0, full.width - 1.0 to 0.0, 0.0 to full.height - 1.0, full.width - 1.0 to full.height - 1.0).maxOf { (cx, cy) -> hypot(cx - x0, cy - y0) }
        gpu.run(Shaders.WARP, w, h, samplers = listOf(full), images = listOf(out)) {
            ints("size", full.width, full.height)
            ints("outSize", w, h)
            ints("origin", x, y)
            int("hasWarp", if (warp == null) 0 else 1)
            if (warp != null) {
                vec("radial", *FloatArray(4) { warp.radial[it].toFloat() })
                vec("tangential", warp.tangential[0].toFloat(), warp.tangential[1].toFloat())
                vec("center", warp.centerX.toFloat(), warp.centerY.toFloat())
                float("corner", corner.toFloat())
            }
        }
        warp?.let { stats["warpK0"] = it.radial[0] }
        return out
    }

    /** The mean of each [factor] × [factor] block: of the luminance of RGB, or of the first channel. */
    private fun downMean(src: Texture, factor: Int, luminance: Boolean, format: Int = GLES30.GL_RGBA32F): Texture {
        val out = gpu.texture(src.width / factor, src.height / factor, format)
        gpu.run(if (format == GLES30.GL_R32F) Shaders.DOWN_MEAN_SINGLE else Shaders.DOWN_MEAN, out.width, out.height, samplers = listOf(src), images = listOf(out)) {
            int("factor", factor)
            int("luminance", if (luminance) 1 else 0)
            ints("outSize", out.width, out.height)
        }
        return out
    }

    /**
     * Exposures of the luminance from the highlights' gain up to the shadows' fused through Laplacian pyramids of 7 levels (Mertens et al.), each part
     * taking the brightest exposure that still shows it; one exposure when the shadows need no lift. Returns the fused 0..1 picture (first channel).
     */
    private fun fuse(rgb: Texture, short: Double, ratio: Double): Texture {
        val w = rgb.width
        val h = rgb.height
        val count = if (ratio > 1.05) 3 else 1
        val images = gpu.texture(w, h, GLES30.GL_RGBA16F)
        val weights = gpu.texture(w, h, GLES30.GL_RGBA16F)
        gpu.run(Shaders.FUSE_INPUT, w, h, samplers = listOf(rgb), images = listOf(images, weights)) {
            float("gain", short.toFloat())
            vec("exposures", 1f, sqrt(ratio).toFloat(), ratio.toFloat())
            int("count", count)
            float("bias", look.fuseBias)
            float("high", look.fuseHigh)
            float("soft", look.fuseSoft)
            ints("size", w, h)
        }
        if (count == 1) {
            weights.close()
            return images.use { downMean(it, 1, luminance = false) }
        }
        val levels = 7
        val gi = mutableListOf(images)
        val gw = mutableListOf(weights)
        try {
            for (l in 1..levels) {
                gi += pyrDown(gi[l - 1])
                gw += pyrDown(gw[l - 1])
            }
            mark("fusion: blend")
            val blends = (0..levels).map { l ->
                val out = gpu.texture(gi[l].width, gi[l].height, GLES30.GL_R32F)
                val coarser = if (l < levels) gi[l + 1] else gi[l]
                gpu.run(Shaders.LAPLACE_BLEND, out.width, out.height, samplers = listOf(gi[l], coarser, gw[l]), images = listOf(out)) {
                    ints("size", out.width, out.height)
                    ints("coarserSize", coarser.width, coarser.height)
                    int("top", if (l == levels) 1 else 0)
                }
                out
            }
            gi.forEach { it.close() }
            gw.forEach { it.close() }
            gi.clear()
            gw.clear()
            mark("fusion: collapse")
            var out = blends[levels]
            for (l in levels - 1 downTo 0) {
                val next = gpu.texture(blends[l].width, blends[l].height, GLES30.GL_R32F)
                gpu.run(Shaders.COLLAPSE, next.width, next.height, samplers = listOf(blends[l], out), images = listOf(next)) {
                    ints("size", next.width, next.height)
                    ints("coarserSize", out.width, out.height)
                    int("finest", if (l == 0) 1 else 0)
                }
                out.close()
                blends[l].close()
                out = next
            }
            return out
        } finally {
            gi.forEach { it.close() }
            gw.forEach { it.close() }
        }
    }

    private fun pyrDown(src: Texture, format: Int = GLES30.GL_RGBA16F): Texture {
        val out = gpu.texture((src.width + 1) / 2, (src.height + 1) / 2, format)
        gpu.run(Shaders.pyrDown(imageFormat(format)), out.width, out.height, samplers = listOf(src), images = listOf(out)) {
            ints("srcSize", src.width, src.height)
            ints("outSize", out.width, out.height)
        }
        return out
    }

    /** The global curve (black point from [blackPercentile], white stretch, S curve, mid-tones) and the local contrast in the bright parts. */
    private fun curve(fused: Texture, blackPercentile: Double): Texture {
        val w = fused.width
        val h = fused.height
        val small = downMean(fused, 8, luminance = false)
        val values = small.use { gpu.read(it, 1) }
        val black = Stats.percentile(values, blackPercentile)
        val top = Stats.percentile(values, look.stretchPercentile.toDouble())
        // With a soft black point the top keeps most of its level: the stretch from what is left of it
        val lowered = if (look.blackSoft > 0f) top - black * ((1 - top) / maxOf(1 - black, 1e-3)).coerceIn(0.0, 1.0).pow(look.blackSoft.toDouble()) else top - black
        val scale = (look.stretchWhite / maxOf(lowered, 1e-3)).coerceIn(1.0, look.maxStretch.toDouble())
        stats["black"] = black
        stats["top"] = top
        stats["stretch"] = scale
        val curve = gpu.texture(w, h, GLES30.GL_R32F)
        // The moments only for the local contrast (a full-size texture of four floats otherwise made for nothing)
        val clarity = look.clarity != 0f
        val moments = if (clarity) gpu.texture(w, h, GLES30.GL_RGBA32F) else gpu.texture(1, 1, GLES30.GL_RGBA32F)
        gpu.run(Shaders.CURVE, w, h, samplers = listOf(fused), images = listOf(curve, moments)) {
            int("withMoments", if (clarity) 1 else 0)
            float("black", black.toFloat())
            float("blackSoft", look.blackSoft)
            float("scale", scale.toFloat())
            float("contrast", look.contrast)
            float("midtones", look.midtones)
            ints("size", w, h)
        }
        if (!clarity) {
            moments.close()
            return curve
        }
        // Python's round: half to even (81.28 → 81 here)
        mark("curve: local contrast")
        val radius = Math.rint(look.clarityRadius * maxOf(w, h) / 1000.0).toInt()
        val means = moments.use { box(it, radius, GLES30.GL_RGBA32F) }
        val coefficients = gpu.texture(w, h, GLES30.GL_RGBA16F)
        means.use {
            gpu.run(Shaders.GUIDED_SELF, w, h, samplers = listOf(it), images = listOf(coefficients)) {
                float("eps", look.clarityEdge)
                ints("size", w, h)
            }
        }
        val boxed = coefficients.use { box(it, radius, GLES30.GL_RGBA16F) }
        val out = gpu.texture(w, h, GLES30.GL_R32F)
        curve.use { c ->
            boxed.use { b ->
                gpu.run(Shaders.CLARITY, w, h, samplers = listOf(c, b), images = listOf(out)) {
                    float("clarity", look.clarity)
                    float("low", look.clarityLow)
                    ints("size", w, h)
                }
            }
        }
        return out
    }

    /**
     * A normalized box filter of radius [radius] (rows, then columns), four channels, stored as [format]: full floats for moments (a variance is a
     * difference of two of them), half floats for coefficients within 0..1.
     */
    private fun box(src: Texture, radius: Int, format: Int): Texture {
        val name = imageFormat(format)
        val across = gpu.texture(src.width, src.height, format)
        val out = gpu.texture(src.width, src.height, format)
        if (radius <= 8) {
            // A few taps: summed directly, every pixel at once
            gpu.run(Shaders.boxDirect(name), src.width, src.height, samplers = listOf(src), images = listOf(across)) {
                ints("size", src.width, src.height)
                int("radius", radius)
                int("axis", 0)
            }
            across.use {
                gpu.run(Shaders.boxDirect(name), src.width, src.height, samplers = listOf(it), images = listOf(out)) {
                    ints("size", src.width, src.height)
                    int("radius", radius)
                    int("axis", 1)
                }
            }
        } else {
            // Wide: running sums along pieces of rows, then of columns
            val segment = Shaders.SEGMENT
            gpu.run(Shaders.boxRows(name), (src.width + segment - 1) / segment, src.height, samplers = listOf(src), images = listOf(across)) {
                ints("size", src.width, src.height)
                int("radius", radius)
                int("segment", segment)
            }
            across.use {
                gpu.run(Shaders.boxColumns(name), src.width, (src.height + segment - 1) / segment, samplers = listOf(it), images = listOf(out)) {
                    ints("size", src.width, src.height)
                    int("radius", radius)
                    int("segment", segment)
                }
            }
        }
        trackPeak()
        return out
    }

    /**
     * A Gaussian blur (OpenCV's kernel for floats: 8σ + 1 taps), rows then columns, each work group reading its piece into shared memory once; stored as
     * [format] (single-channel by default).
     */
    private fun gauss(src: Texture, sigma: Double, format: Int = GLES30.GL_R32F): Texture {
        val kernel = Stats.gaussianKernel(sigma)
        check(kernel.size <= 33) { "blur too wide" }
        val name = imageFormat(format)
        val across = gpu.texture(src.width, src.height, format)
        gpu.runGroups(Shaders.gaussRows(name), (src.width + 63) / 64, (src.height + 3) / 4, samplers = listOf(src), images = listOf(across)) {
            ints("size", src.width, src.height)
            int("taps", kernel.size)
            floats("kernel", kernel.copyOf(33))
        }
        val out = gpu.texture(src.width, src.height, format)
        across.use {
            gpu.runGroups(Shaders.gaussColumns(name), (src.width + 3) / 4, (src.height + 63) / 64, samplers = listOf(it), images = listOf(out)) {
                ints("size", src.width, src.height)
                int("taps", kernel.size)
                floats("kernel", kernel.copyOf(33))
            }
        }
        trackPeak()
        return out
    }

    private fun imageFormat(format: Int) = when (format) {
        GLES30.GL_R32F -> "r32f"
        GLES30.GL_RGBA16F -> "rgba16f"
        else -> "rgba32f"
    }

    private fun trackPeak() {
        peakBytes = maxOf(peakBytes, gpu.liveBytes + otherBytes())
    }

    /**
     * A finer step inside a timed one: for the progress (where a failure stopped) and the profile – the GPU finishes what was asked, and the time since
     * the previous mark goes to the previous mark's name (names repeat: their times add up).
     */
    private fun mark(name: String) {
        trackPeak()
        gpu.finish()
        val now = System.nanoTime()
        segment?.let { profile[it] = (profile[it] ?: 0.0) + (now - segmentStart) / 1e6 }
        segment = name
        segmentStart = now
        progress(name, gpu.liveBytes + otherBytes())
    }

    private val profile = LinkedHashMap<String, Double>()
    private var segment: String? = null
    private var segmentStart = 0L

    /**
     * Chroma denoising, saturation, luma denoising, sharpening and the hue curve, as the prototype's `finish` and `hue_curve`: the color as each
     * channel's ratio to the luma, wide (guided by the luma) unless the local color differs from it by more than the noise. Takes [display] and
     * [noise] over and closes them as soon as they are read for the last time (the memory's peak is here).
     */
    private fun finish(display: Texture, noise: Texture): Texture {
        val w = display.width
        val h = display.height
        val hw = w / 2
        val hh = h / 2
        val inputA = gpu.texture(hw, hh, GLES30.GL_RGBA32F)
        val inputB = gpu.texture(hw, hh, GLES30.GL_RGBA32F)
        gpu.run(Shaders.CHROMA_INPUT, hw, hh, samplers = listOf(display), images = listOf(inputA, inputB)) { ints("size", hw, hh) }
        // A guided filter of the color by the luma over [radius] half-size pixels, from the inputs' boxes: the color it gives at each pixel
        fun guidedColor(radius: Int, closeB: Boolean): Texture {
            val meanA = box(inputA, radius, GLES30.GL_RGBA32F)
            val meanB = if (closeB) inputB.use { box(it, radius, GLES30.GL_RGBA32F) } else box(inputB, radius, GLES30.GL_RGBA32F)
            val coefficientsA = gpu.texture(hw, hh, GLES30.GL_RGBA32F)
            val coefficientsB = gpu.texture(hw, hh, GLES30.GL_RGBA32F)
            meanA.use { a ->
                meanB.use { b ->
                    gpu.run(Shaders.CHROMA_COEFFICIENTS, hw, hh, samplers = listOf(a, b), images = listOf(coefficientsA, coefficientsB)) {
                        float("eps", look.chromaEdge * look.chromaEdge)
                        ints("size", hw, hh)
                    }
                }
            }
            val boxedA = coefficientsA.use { box(it, radius, GLES30.GL_RGBA32F) }
            val boxedB = coefficientsB.use { box(it, radius, GLES30.GL_RGBA32F) }
            val color = gpu.texture(hw, hh, GLES30.GL_RGBA32F)
            boxedA.use { a -> boxedB.use { b -> gpu.run(Shaders.CHROMA_WIDE, hw, hh, samplers = listOf(a, b, inputA), images = listOf(color)) { ints("size", hw, hh) } } }
            return color
        }
        mark("finish: color boxes")
        // The middle level first (the inputs are still needed for the wide one): a knit's pattern of 8–32 px differs from the wide color by less than a
        // single pixel's noise, which took it with the noise
        val middle = guidedColor(CHROMA_MIDDLE_RADIUS, closeB = false)
        val wideOnly = guidedColor(look.chromaRadius, closeB = true)
        inputA.close()
        mark("finish: blurs")
        val noise2 = gauss(noise, 2.0)
        mark("finish: color middle")
        val middleApart = gpu.texture(hw, hh, GLES30.GL_R32F)
        gpu.run(Shaders.CHROMA_APART, hw, hh, samplers = listOf(middle, wideOnly), images = listOf(middleApart)) { ints("size", hw, hh) }
        val wide = gpu.texture(hw, hh, GLES30.GL_RGBA32F)
        middleApart.use { gauss(it, 1.0) }.use { ap ->
            wideOnly.use { wd ->
                middle.use { md ->
                    gpu.run(Shaders.CHROMA_KEEP, hw, hh, samplers = listOf(wd, md, ap, noise2), images = listOf(wide)) {
                        float("keep", CHROMA_MIDDLE_DEVIATIONS)
                        float("share", CHROMA_MIDDLE_SHARE)
                        float("least", CHROMA_MIDDLE_LEAST)
                        ints("size", hw, hh)
                    }
                }
            }
        }
        mark("finish: color mix")
        // The pixels' own ratios only now (the filters' inputs are gone): one half-size picture less at the color boxes' peak
        val ratios = gpu.texture(hw, hh, GLES30.GL_RGBA32F)
        gpu.run(Shaders.CHROMA_RATIOS, hw, hh, samplers = listOf(display), images = listOf(ratios)) { ints("size", hw, hh) }
        val local = gpu.texture(hw, hh, GLES30.GL_RGBA32F)
        val apart = gpu.texture(hw, hh, GLES30.GL_R32F)
        ratios.use { r -> gpu.run(Shaders.CHROMA_MIX, hw, hh, samplers = listOf(wide, r), images = listOf(local, apart)) { ints("size", hw, hh) } }
        val apartBlurred = apart.use { gauss(it, 1.0) }
        mark("finish: color keep")
        val ratioHalf = gpu.texture(hw, hh, GLES30.GL_RGBA32F)
        wide.use { wd ->
            local.use { lc ->
                apartBlurred.use { ap ->
                    noise2.use { n2 ->
                        gpu.run(Shaders.CHROMA_KEEP, hw, hh, samplers = listOf(wd, lc, ap, n2), images = listOf(ratioHalf)) {
                            float("keep", look.chromaKeep)
                            float("share", 1f)
                            float("least", 0f)
                            ints("size", hw, hh)
                        }
                    }
                }
            }
        }

        mark("finish: own color")
        // Each pixel's own color at full size, for where the half-size one is a whole hue off (read in the last pass, after the picture is closed;
        // red and blue packed in 32 bits)
        val own = gpu.texture(w, h, GLES30.GL_R32UI)
        gpu.run(Shaders.OWN_COLOR, w, h, samplers = listOf(display), images = listOf(own)) { ints("size", w, h) }

        mark("finish: luma")
        val noise4 = noise.use { gauss(it, 4.0) }
        // D49: the luma's guided filter in two passes with their 5 × 5 boxes in shared memory (the moments and the boxes as full-size textures took
        // six passes over 200 MB pictures)
        mark("finish: luma boxes")
        val groups = { n: Int -> (n + 15) / 16 }
        val coefficients = gpu.texture(w, h, GLES30.GL_RGBA16F)
        gpu.runGroups(Shaders.LUMA_GUIDED_COEFFICIENTS, groups(w), groups(h), samplers = listOf(display, noise4), images = listOf(coefficients)) {
            float("edge", look.lumaEdge)
            float("noisyAt", look.lumaNoise)
            ints("size", w, h)
        }
        val luma = gpu.texture(w, h, GLES30.GL_R32F)
        display.use { d ->
            coefficients.use { c ->
                gpu.runGroups(Shaders.LUMA_GUIDED_DENOISE, groups(w), groups(h), samplers = listOf(d, c, noise4), images = listOf(luma)) {
                    float("noisyAt", look.lumaNoise)
                    float("strength", look.lumaDenoise)
                    ints("size", w, h)
                }
            }
        }
        mark("finish: sharpening and hues")
        val blurred = gauss(luma, look.sharpenRadius.toDouble())
        // Full floats before the 8 bits: half floats would move values near white across a step
        mark("finish: last pass")
        val out = gpu.texture(w, h, GLES30.GL_RGBA32F)
        val hues = look.hues ?: FloatArray(0)
        ratioHalf.use { r ->
            luma.use { l ->
                blurred.use { b ->
                    noise4.use { n4 ->
                        own.use { o ->
                            gpu.run(Shaders.FINISH, w, h, samplers = listOf(r, l, b, n4, o), images = listOf(out)) {
                                ints("size", w, h)
                                ints("halfSize", hw, hh)
                                float("saturation", look.saturation)
                                float("sharpen", look.sharpen)
                                float("ownFrom", OWN_COLOR_FROM)
                                float("ownSpan", OWN_COLOR_SPAN)
                                float("ownByNoise", OWN_COLOR_BY_NOISE)
                                float("keep", SATURATED_KEEP)
                                int("hueCount", hues.size / 2)
                                floats("hueAt", FloatArray(16) { if (it < hues.size / 2) hues[it * 2] else 0f })
                                floats("hueTurn", FloatArray(16) { if (it < hues.size / 2) hues[it * 2 + 1] else 0f })
                            }
                        }
                    }
                }
            }
        }
        return out
    }
}
