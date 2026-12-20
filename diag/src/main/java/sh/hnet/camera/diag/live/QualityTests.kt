package sh.hnet.camera.diag.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Gainmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.Image
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import sh.hnet.camera.capabilities.Names
import sh.hnet.camera.capabilities.area
import sh.hnet.camera.capabilities.jsonOf
import sh.hnet.camera.capabilities.probe
import sh.hnet.camera.capabilities.sizeText
import sh.hnet.camera.diag.R
import sh.hnet.camera.processing.Developed
import sh.hnet.camera.processing.Developer
import sh.hnet.camera.processing.FrameMeta
import sh.hnet.camera.processing.GuideGain
import sh.hnet.camera.processing.GuideImage
import sh.hnet.camera.processing.from

/** A lens behind a logical camera (or the camera itself when it has none) and the logical camera's zoom ratio at which it shows its own field of view. */
class Lens(val id: String, val physical: Boolean, val zoom: Float, val chars: CameraCharacteristics)

/**
 * Captures for the quality decisions: which lens and sensor mode the camera uses at each zoom stop, the 50 MP sensors' raw layout, and comparison scenes (the
 * camera's own single Ultra HDR photo next to RAW bursts for the multi-frame pipeline to be tried on a computer). Files go to Download/CameraDiag/<test>_<stamp>_cam<id>/.
 */
class QualityTests(context: Context, private val preview: PreviewHost) {

    // Where the series-to-disk test writes its frames (the app's own series would wait there, D56)
    private val seriesDir = File(context.noBackupFilesDir, "series_test")

    // What a run the app didn't finish left (about 600 MB) goes when the tests are made again; the test itself waits for it
    private val leftovers = Thread { seriesDir.deleteRecursively() }.apply { if (seriesDir.exists()) start() }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val resolver = context.contentResolver
    // The GPU development's last step, kept across a crash: a run that killed the app is reported by the next one
    private val processSteps = context.getSharedPreferences("process_steps", Context.MODE_PRIVATE)

    val all = listOf(
        LiveTest("zoom_sources", R.string.title_test_zoom_sources) { zoomSources(it) },
        LiveTest("raw_50mp", R.string.title_test_raw_50mp) { raw50(it) },
        LiveTest("compare", R.string.title_test_compare, inRunAll = false) { compare(it) },
        LiveTest("process", R.string.title_test_process, inRunAll = false) { process(it) },
        LiveTest("macro", R.string.title_test_macro, inRunAll = false) { macro(it) },
        LiveTest("series_disk", R.string.title_test_series_disk, inRunAll = false) { seriesDisk(it) },
    )

    /**
     * D56: can a photo's series of 8 RAW frames go to the app's private storage as it is taken (about 200 MB in about 0.3 s), without frames lost or the
     * camera slowed? Three series one right after another (photos in quick succession) with each frame written straight from the camera's buffer on another
     * thread, against one series without writing; the frames' intervals, buffers lost, write and read speeds, the time to make it durable, free space.
     * The files are deleted at the end.
     */
    private suspend fun seriesDisk(id: String): JsonObject {
        val chars = chars(id)
        val lens = lenses(id).minBy { abs(ln(it.zoom)) }
        val size = largest(lens.chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP), ImageFormat.RAW_SENSOR) ?: return buildJsonObject { put("skipped", "no RAW_SENSOR") }
        val frames = 8
        val surface = preview.surface(previewSize(map(chars)))
        withContext(Dispatchers.IO) { leftovers.join() }
        seriesDir.deleteRecursively()
        seriesDir.mkdirs()
        val freeBefore = StatFs(seriesDir.path).availableBytes
        // Three series and the room the app itself always leaves (D56): the test doesn't fill the phone
        val needed = 3L * frames * size.width * size.height * 2 + 2_000_000_000L
        if (freeBefore < needed) return buildJsonObject { put("skipped", "not enough free space (${freeBefore / 1_000_000} MB, needs ${needed / 1_000_000} MB)") }
        return try {
            manager.withCamera(id) { device, thread ->
                ImageQueue(imageReader(size.width, size.height, ImageFormat.RAW_SENSOR, frames + 2), thread).use { queue ->
                    val raw = OutputConfiguration(queue.reader.surface).apply { if (lens.physical) setPhysicalCameraId(lens.id) }
                    val outputs = listOf(OutputConfiguration(surface), raw)
                    if (supported(device.id, outputs) != true) return@withCamera buildJsonObject { put("skipped", "session not confirmed") }
                    val session = device.session(outputs, thread)
                    try {
                        val watch = ResultWatch()
                        device.repeating(session, thread, listOf(surface), callback = watch) { set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f) }
                        delay(2000)
                        val metered = watch.result ?: error("no preview result to meter from")
                        val exposure = metered.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: error("no exposure time in the preview result")
                        val iso = metered.get(CaptureResult.SENSOR_SENSITIVITY) ?: error("no sensitivity in the preview result")
                        buildJsonObject {
                            put("lens", lens.id)
                            put("size", sizeText(size))
                            put("exposureMs", exposure / 1e6)
                            put("iso", iso)
                            put("freeBeforeMB", freeBefore / 1e6)
                            put("withoutWriting", seriesToDisk(device, session, thread, surface, queue, frames, exposure, iso, write = null))
                            val written = ArrayList<File>()
                            put("series", buildJsonArray {
                                for (n in 1..3) add(seriesToDisk(device, session, thread, surface, queue, frames, exposure, iso, write = File(seriesDir, "s$n").also { it.mkdirs(); written += it }))
                            })
                            put("freeAfterMB", StatFs(seriesDir.path).availableBytes / 1e6)
                            // Reading a series back as its development would (into one direct buffer per frame)
                            put("readBack", buildJsonArray {
                                for (dir in written) add(withContext(Dispatchers.IO) {
                                    val files = dir.listFiles()!!.sortedBy { it.name }
                                    val start = SystemClock.elapsedRealtimeNanos()
                                    var bytes = 0L
                                    for (f in files) {
                                        RandomAccessFile(f, "r").use { r ->
                                            val buffer = ByteBuffer.allocateDirect(r.length().toInt())
                                            while (buffer.hasRemaining()) if (r.channel.read(buffer) < 0) break
                                            bytes += buffer.position()
                                        }
                                    }
                                    val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                                    buildJsonObject { put("frames", files.size); put("MB", bytes / 1e6); put("ms", ms); put("MBps", bytes / 1e3 / ms) }
                                })
                            })
                        }
                    } finally {
                        session.close()
                    }
                }
            }
        } finally {
            seriesDir.deleteRecursively()
        }
    }

    /** One series of [frames] RAW frames; each frame written to [write] (a folder) as it comes, on another thread, or only closed (null). */
    private suspend fun seriesToDisk(
        device: CameraDevice, session: CameraCaptureSession, thread: CameraThread, surface: Surface, queue: ImageQueue, frames: Int, exposure: Long, iso: Int, write: File?,
    ): JsonObject = coroutineScope {
        queue.drain().forEach { it.close() }
        val lost = AtomicInteger()
        val requests = List(frames) {
            device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(surface)
                addTarget(queue.reader.surface)
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposure, 33_333_333L))
            }.build()
        }
        // The writer: a frame's bytes straight from the camera's buffer to its file, the image closed once written
        val pending = Channel<Image>(Channel.UNLIMITED)
        val writes = ArrayList<JsonObject>()
        var syncMs = 0.0
        val writer = launch(Dispatchers.IO) {
            var index = 0
            for (image in pending) {
                image.use {
                    index++
                    val start = SystemClock.elapsedRealtimeNanos()
                    val buffer = it.planes[0].buffer
                    val bytes = buffer.remaining()
                    if (write != null) FileOutputStream(File(write, String.format(Locale.ROOT, "f%02d.raw", index))).use { out ->
                        while (buffer.hasRemaining()) out.channel.write(buffer)
                    }
                    writes += buildJsonObject {
                        put("timestampNs", it.timestamp)
                        put("writeMs", (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
                        put("MB", bytes / 1e6)
                    }
                }
            }
            if (write != null) {
                // Durable: every frame's file forced to the storage (what a series surviving a crash needs)
                val start = SystemClock.elapsedRealtimeNanos()
                write.listFiles()?.forEach { f -> RandomAccessFile(f, "rw").use { r -> r.channel.force(true) } }
                syncMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
            }
        }
        val arrivals = ArrayList<Long>()
        val begin = SystemClock.elapsedRealtimeNanos()
        session.captureBurstRequests(requests, thread.executor, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
                if (target == queue.reader.surface) lost.incrementAndGet()
            }
        })
        // A frame that doesn't come ends the waiting: the rest of the burst won't come either (not 10 s for each)
        for (n in 0 until frames) {
            val image = withTimeoutOrNull(10_000) { queue.next(11_000) } ?: break
            arrivals += SystemClock.elapsedRealtimeNanos()
            pending.send(image)
        }
        val captured = SystemClock.elapsedRealtimeNanos()
        pending.close()
        writer.join()
        val done = SystemClock.elapsedRealtimeNanos()
        val stamps = writes.map { (it["timestampNs"] as JsonPrimitive).content.toLong() }
        val intervals = stamps.zipWithNext { a, b -> (b - a) / 1e6 }
        val totalMB = writes.sumOf { (it["MB"] as JsonPrimitive).content.toDouble() }
        buildJsonObject {
            put("frames", writes.size)
            put("buffersLost", lost.get())
            put("frameIntervalsMs", buildJsonArray { intervals.forEach { add(JsonPrimitive(Math.round(it * 10) / 10.0)) } })
            put("firstFrameAfterMs", ((arrivals.firstOrNull() ?: begin) - begin) / 1e6)
            put("allFramesAfterMs", (captured - begin) / 1e6)
            put("allWrittenAfterMs", (done - begin) / 1e6)
            if (write != null) {
                put("MB", totalMB)
                put("writeMBps", totalMB * 1e3 / writes.sumOf { (it["writeMs"] as JsonPrimitive).content.toDouble() }.coerceAtLeast(1e-3))
                put("syncMs", syncMs)
                put("writes", buildJsonArray { writes.forEach { add(it) } })
            }
        }
    }

    /**
     * Macro (D8): does the logical camera switch to the ultrawide by itself when the subject is too close for the main lens at 1×? The phone is held about 5 cm
     * from something with detail; for 8 s with continuous AF, then 4 s after an AF trigger in the middle, every frame's active lens, focus distance and AF state
     * are counted.
     */
    private suspend fun macro(id: String): JsonObject {
        val chars = chars(id)
        if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) return buildJsonObject { put("skipped", "back camera only") }
        val surface = preview.surface(previewSize(map(chars)))
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        return manager.withCamera(id) { device, thread ->
            val session = device.session(listOf(OutputConfiguration(surface)), thread)
            try {
                buildJsonObject {
                    put("minimumFocusCm", jsonOf(minFocus?.takeIf { it > 0 }?.let { 100 / it }))
                    // Centimetres mean something only when the focus distance is calibrated
                    put("focusCalibration", jsonOf(chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)?.let { listOf("uncalibrated", "approximate", "calibrated").getOrElse(it) { "$it" } }))
                    put("continuous", macroPhase(device, session, thread, surface, trigger = false, ms = 8_000))
                    put("afterTrigger", macroPhase(device, session, thread, surface, trigger = true, ms = 4_000))
                }
            } finally {
                session.close()
            }
        }
    }

    private fun afStateName(state: Int?) = when (state) {
        CameraMetadata.CONTROL_AF_STATE_INACTIVE -> "inactive"
        CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN -> "passive scan"
        CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "passive focused"
        CameraMetadata.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "passive unfocused"
        CameraMetadata.CONTROL_AF_STATE_ACTIVE_SCAN -> "active scan"
        CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED -> "focused locked"
        CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "not focused locked"
        null -> "none"
        else -> state.toString()
    }

    private suspend fun macroPhase(device: CameraDevice, session: CameraCaptureSession, thread: CameraThread, surface: Surface, trigger: Boolean, ms: Long): JsonObject {
        // Written by the camera thread's callbacks, read here once they have stopped (counted under one lock)
        val lock = Any()
        val lenses = mutableMapOf<String, Int>()
        val states = mutableMapOf<String, Int>()
        var nearestCm: Float? = null
        var frames = 0
        val watch = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult): Unit = synchronized(lock) {
                frames++
                val lens = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: "logical"
                lenses[lens] = (lenses[lens] ?: 0) + 1
                val state = afStateName(result.get(CaptureResult.CONTROL_AF_STATE))
                states[state] = (states[state] ?: 0) + 1
                result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.takeIf { it > 0 }?.let { diopters ->
                    val cm = 100 / diopters
                    val nearest = nearestCm
                    if (nearest == null || cm < nearest) nearestCm = cm
                }
            }
        }
        val mode = if (trigger) CameraMetadata.CONTROL_AF_MODE_AUTO else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        device.repeating(session, thread, listOf(surface), callback = watch) {
            set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
            set(CaptureRequest.CONTROL_AF_MODE, mode)
        }
        if (trigger) {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
                set(CaptureRequest.CONTROL_AF_MODE, mode)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            }
            session.capture(request.build(), null, thread.handler)
        }
        delay(ms)
        session.stopRepeating()
        // Results already on their way still arrive for a moment
        delay(300)
        return synchronized(lock) { buildJsonObject {
            put("frames", frames)
            put("activeLenses", buildJsonObject { lenses.forEach { (k, v) -> put(k, v) } })
            put("afStates", buildJsonObject { states.forEach { (k, v) -> put(k, v) } })
            put("nearestFocusCm", jsonOf(nearestCm))
        } }
    }

    private fun chars(id: String) = manager.getCameraCharacteristics(id)

    /** The camera's own answer whether a session of [outputs] can run (Android 15+; nothing is configured). Null when it can't be asked. */
    private fun supported(id: String, outputs: List<OutputConfiguration>): Boolean? = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM || !manager.isCameraDeviceSetupSupported(id)) return null
        manager.getCameraDeviceSetup(id).isSessionConfigurationSupported(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs))
    }.getOrNull()
    private fun map(chars: CameraCharacteristics): StreamConfigurationMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
    private fun zoomRange(chars: CameraCharacteristics): Range<Float> = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)
    private fun previewSize(map: StreamConfigurationMap) = Size(1920, 1080).takeIf { map.getOutputSizes(SurfaceTexture::class.java).contains(it) } ?: Size(1280, 720)

    /** Every size of a format, the high-resolution ones (slower than 20 fps) included: the tele's and ultrawide's 50 MP modes are listed only there. */
    private fun largest(map: StreamConfigurationMap?, format: Int): Size? =
        map?.let { m -> (m.getOutputSizes(format)?.toList().orEmpty() + m.getHighResolutionOutputSizes(format)?.toList().orEmpty()).maxByOrNull { area(it) } }

    /** Focal length over sensor width: proportional to the zoom ratio at which a lens shows its whole field of view. */
    private fun reach(chars: CameraCharacteristics): Float? {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val width = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return null
        return focal / width
    }

    private fun lenses(id: String): List<Lens> {
        val logical = chars(id)
        val ids = logical.physicalCameraIds
        if (ids.isEmpty()) return listOf(Lens(id, false, 1f, logical))
        val reference = reach(logical)
        return ids.map { physicalId ->
            val chars = chars(physicalId)
            val zoom = reference?.let { r -> reach(chars)?.div(r) } ?: 1f
            Lens(physicalId, true, zoom, chars)
        }.sortedBy { it.zoom }
    }

    /** The zoom stop a lens stands for: its own ratio rounded to the stops cameras name (a 4.5× tele is the 5× stop), kept within the camera's range. */
    private fun stop(zoom: Float, range: Range<Float>): Float =
        listOf(0.5f, 1f, 2f, 3f, 5f, 10f).minBy { abs(ln(it / zoom)) }.coerceIn(range.lower, range.upper)

    private fun zoomText(zoom: Float) = String.format(Locale.ROOT, "%.1f", zoom)

    private fun own(result: TotalCaptureResult, lens: Lens): CaptureResult = if (lens.physical) result.physicalCameraTotalResults[lens.id] ?: result else result

    private fun lensJson(lens: Lens): JsonObject = buildJsonObject {
        val c = lens.chars
        put("id", lens.id)
        put("zoom", lens.zoom)
        put("focalMm", jsonOf(c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)))
        put("sensorMm", jsonOf(c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)))
        put("pixelArray", jsonOf(c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)))
        put("pixelArrayMaximumResolution", jsonOf(c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)))
        put("binningFactor", jsonOf(c.get(CameraCharacteristics.SENSOR_INFO_BINNING_FACTOR)))
        put("colorFilterArrangement", jsonOf(c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)))
        put("raw", jsonOf(largest(c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP), ImageFormat.RAW_SENSOR)))
        val max = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        put("rawMaximumResolution", buildJsonObject {
            for (format in listOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW10)) largest(max, format)?.let { put(Names.format(format), sizeText(it)) }
        })
    }

    /** What the camera did for one capture: the lens it used, the crop on that lens's sensor, exposure. */
    private fun resultJson(result: TotalCaptureResult): JsonObject = buildJsonObject {
        val active = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        put("activePhysicalId", active)
        val physical = active?.let { result.physicalCameraTotalResults[it] } ?: result
        put("cropRegion", jsonOf(physical.get(CaptureResult.SCALER_CROP_REGION)))
        put("zoomRatio", jsonOf(result.get(CaptureResult.CONTROL_ZOOM_RATIO)))
        put("exposureMs", jsonOf(result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(1e6)))
        put("iso", jsonOf(result.get(CaptureResult.SENSOR_SENSITIVITY)))
    }

    private suspend fun writeDng(folder: String, name: String, chars: CameraCharacteristics, result: CaptureResult, image: Image) = withContext(Dispatchers.IO) {
        Media.writeDownload(resolver, folder, name, "image/x-adobe-dng") { out ->
            DngCreator(chars, result).use { dng ->
                dng.setOrientation(exifOrientation(chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0))
                dng.writeImage(out, image)
            }
        }
    }

    private fun CaptureRequest.Builder.lensShading(chars: CameraCharacteristics) {
        if (chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true) {
            set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
    }

    // The camera's own photo (Ultra HDR where offered) at a zoom ratio, with the lens it chose
    /**
     * The camera's own photo at [zoom], saved as [name]. [zsl]: taken as the app takes its development's reference – from the camera's buffer of frames –
     * not as a fresh still (both at JPEG quality 95, as the app's since it saves that reference as the photo until its own replaces it).
     */
    private suspend fun photo(
        device: CameraDevice, thread: CameraThread, surface: Surface, chars: CameraCharacteristics, zoom: Float, folder: String, name: String, zsl: Boolean = false,
        keep: ((ByteArray) -> Unit)? = null,
    ): JsonObject {
        val map = map(chars)
        val format = if (largest(map, ImageFormat.JPEG_R) != null) ImageFormat.JPEG_R else ImageFormat.JPEG
        val size = largest(map, format)!!
        ImageQueue(imageReader(size.width, size.height, format, 2), thread).use { queue ->
            val outputs = listOf(OutputConfiguration(surface), OutputConfiguration(queue.reader.surface))
            if (supported(device.id, outputs) != true) return buildJsonObject { put("skipped", "session not confirmed") }
            val session = device.session(outputs, thread)
            try {
                device.repeating(session, thread, listOf(surface)) { set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom) }
                delay(1500)
                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(surface)
                    addTarget(queue.reader.surface)
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                    set(CaptureRequest.JPEG_ORIENTATION, chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    if (zsl) set(CaptureRequest.CONTROL_ENABLE_ZSL, true)
                }
                val result = session.captureOnce(request.build(), thread)
                val bytes = queue.next().use { it.compressedBytes() }
                keep?.invoke(bytes)
                withContext(Dispatchers.IO) { Media.writeDownload(resolver, folder, name, "image/jpeg") { it.write(bytes) } }
                return buildJsonObject {
                    put("file", name)
                    put("format", Names.format(format))
                    put("size", sizeText(size))
                    resultJson(result).forEach { (k, v) -> put(k, v) }
                }
            } finally {
                session.close()
            }
        }
    }

    // Zoom stops: the camera's photo at each stop (which lens, which crop), then one RAW frame from every lens through its own stream at the lens's stop
    private suspend fun zoomSources(id: String): JsonObject {
        val chars = chars(id)
        val range = zoomRange(chars)
        val lenses = lenses(id)
        val stops = (lenses.map { stop(it.zoom, range) } + 1f).distinct().sorted()
        val folder = "zoom_${Media.stamp()}_cam$id"
        val surface = preview.surface(previewSize(map(chars)))
        return manager.withCamera(id) { device, thread ->
            buildJsonObject {
                put("folder", "${Media.REPORT_DIR}/$folder")
                put("zoomRange", jsonOf(range))
                put("lenses", buildJsonArray { lenses.forEach { add(lensJson(it)) } })
                put("photos", buildJsonObject {
                    for (zoom in stops) put("${zoomText(zoom)}x", probe { photo(device, thread, surface, chars, zoom, folder, "photo_${zoomText(zoom)}x.jpg") })
                })
                put("lensRaw", buildJsonObject {
                    for (lens in lenses) put(lens.id, probe { lensRaw(device, thread, surface, lens, stop(lens.zoom, range), folder) })
                })
            }
        }
    }

    private suspend fun lensRaw(device: CameraDevice, thread: CameraThread, surface: Surface, lens: Lens, zoom: Float, folder: String): JsonObject {
        val size = largest(lens.chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP), ImageFormat.RAW_SENSOR) ?: return buildJsonObject { put("skipped", "no RAW_SENSOR") }
        ImageQueue(imageReader(size.width, size.height, ImageFormat.RAW_SENSOR, 2), thread).use { queue ->
            val raw = OutputConfiguration(queue.reader.surface).apply { if (lens.physical) setPhysicalCameraId(lens.id) }
            val session = device.session(listOf(OutputConfiguration(surface), raw), thread)
            try {
                device.repeating(session, thread, listOf(surface)) { set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom) }
                delay(1500)
                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(surface)
                    addTarget(queue.reader.surface)
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                    lensShading(lens.chars)
                }
                val result = session.captureOnce(request.build(), thread)
                // A lens the camera isn't streaming at this zoom returns no buffer
                val image = withTimeoutOrNull(5000) { queue.next(6000) } ?: return buildJsonObject {
                    put("delivered", false)
                    put("zoom", zoom)
                    resultJson(result).forEach { (k, v) -> put(k, v) }
                }
                image.use {
                    val name = "lens${lens.id}_${zoomText(zoom)}x.dng"
                    val physical = own(result, lens)
                    writeDng(folder, name, lens.chars, physical, it)
                    return buildJsonObject {
                        put("delivered", true)
                        put("zoom", zoom)
                        put("size", "${it.width}x${it.height}")
                        put("file", name)
                        put("lensCropRegion", jsonOf(physical.get(CaptureResult.SCALER_CROP_REGION)))
                        resultJson(result).forEach { (k, v) -> put(k, v) }
                    }
                }
            } finally {
                session.close()
            }
        }
    }

    // 50 MP: every lens with a maximum-resolution RAW mode, through its own stream at its zoom stop; the raw buffer is saved as is and its colour layout measured
    private suspend fun raw50(id: String): JsonObject {
        val chars = chars(id)
        val range = zoomRange(chars)
        val lenses = lenses(id).filter { maximumRaw(it) != null }
        if (lenses.isEmpty()) return buildJsonObject { put("skipped", "no maximum-resolution RAW") }
        val folder = "raw50_${Media.stamp()}_cam$id"
        val surface = preview.surface(previewSize(map(chars)))
        // Each lens in its own opening of the camera: on Pixel 9 Pro configuring the tele's 50 MP mode restarts the camera service, which then lists no camera for seconds
        return buildJsonObject {
            put("folder", "${Media.REPORT_DIR}/$folder")
            for (lens in lenses) {
                val zoom = stop(lens.zoom, range)
                put("${lens.id} waitedMs", waitForCamera(id))
                val attempt = probe { manager.withCamera(id) { device, thread -> maximumResolutionRaw(device, thread, surface, lens, zoom, folder, withPreview = true) } }
                put(lens.id, attempt)
                // Some lenses offer 50 MP only as a slow high-resolution mode, which may refuse to share the session with a preview
                if ((attempt as? JsonObject)?.containsKey("error") == true) {
                    put("${lens.id} without preview waitedMs", waitForCamera(id))
                    put("${lens.id} without preview", probe { manager.withCamera(id) { device, thread -> maximumResolutionRaw(device, thread, surface, lens, zoom, folder, withPreview = false) } })
                }
            }
            put("end waitedMs", waitForCamera(id))
        }
    }

    /** Waits (up to 20 s) until the camera is listed and readable again after a failure restarted the camera service; returns how long that took. */
    private suspend fun waitForCamera(id: String): Long {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < 20_000) {
            if (runCatching { id in manager.cameraIdList && manager.getCameraCharacteristics(id).keys.isNotEmpty() }.getOrDefault(false)) break
            delay(250)
        }
        delay(500)
        return SystemClock.elapsedRealtime() - start
    }

    private fun maximumRaw(lens: Lens): Pair<Int, Size>? {
        val map = lens.chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) ?: return null
        for (format in listOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW10)) largest(map, format)?.let { return format to it }
        return null
    }

    /**
     * The lens' maximum-resolution RAW frame next to its preview, saved as a DNG in the sensor's own layout (quad Bayer: its 4 × 4 colour pattern; the
     * computer rearranges it) – only in a session the camera confirms (a refused maximum-resolution mode may restart the camera service).
     */
    private suspend fun fullResolutionFrame(device: CameraDevice, thread: CameraThread, surface: Surface, lens: Lens, folder: String): JsonObject {
        val (format, size) = maximumRaw(lens) ?: return buildJsonObject { put("skipped", "no maximum-resolution RAW") }
        ImageQueue(imageReader(size.width, size.height, format, 2), thread).use { queue ->
            val raw = OutputConfiguration(queue.reader.surface).apply {
                if (lens.physical) setPhysicalCameraId(lens.id)
                addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }
            val outputs = listOf(OutputConfiguration(surface), raw)
            if (supported(device.id, outputs) != true) return buildJsonObject { put("skipped", "session not confirmed") }
            val session = device.session(outputs, thread)
            try {
                device.repeating(session, thread, listOf(surface)) { set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f) }
                delay(1500)
                val builder = if (lens.physical) device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE, setOf(lens.id)) else device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                val request = builder.apply {
                    addTarget(queue.reader.surface)
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
                    set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                    if (lens.physical) setPhysicalCameraKey(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION, lens.id)
                }
                val result = session.captureOnce(request.build(), thread)
                val image = withTimeoutOrNull(5000) { queue.next(6000) } ?: return buildJsonObject {
                    put("delivered", false)
                    resultJson(result).forEach { (k, v) -> put(k, v) }
                }
                return image.use {
                    val physical = own(result, lens)
                    val cfa = lens.chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG
                    val binning = physical.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED)
                    val pixels = withContext(Dispatchers.Default) { TinyDng.unpack(it, rearranged = false) }
                    val name = "z1.0_full_${it.width}x${it.height}.dng"
                    val orientation = exifOrientation(lens.chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
                    withContext(Dispatchers.IO) {
                        Media.writeDownload(resolver, folder, name, "image/x-adobe-dng") { out -> TinyDng.write(out, it.width, it.height, pixels, TinyDng.quad(cfa), lens.chars, physical, orientation) }
                    }
                    buildJsonObject {
                        put("delivered", true)
                        put("file", name)
                        put("format", Names.format(format))
                        put("size", "${it.width}x${it.height}")
                        put("cfa", cfa)
                        put("pixelMode", jsonOf(physical.get(CaptureResult.SENSOR_PIXEL_MODE)))
                        put("rawBinningFactorUsed", jsonOf(binning))
                        resultJson(result).forEach { (k, v) -> put(k, v) }
                    }
                }
            } finally {
                session.close()
            }
        }
    }

    private suspend fun maximumResolutionRaw(device: CameraDevice, thread: CameraThread, surface: Surface, lens: Lens, zoom: Float, folder: String, withPreview: Boolean): JsonObject {
        val (format, size) = maximumRaw(lens)!!
        ImageQueue(imageReader(size.width, size.height, format, 2), thread).use { queue ->
            val raw = OutputConfiguration(queue.reader.surface).apply {
                if (lens.physical) setPhysicalCameraId(lens.id)
                addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }
            val session = device.session(if (withPreview) listOf(OutputConfiguration(surface), raw) else listOf(raw), thread)
            try {
                if (withPreview) {
                    device.repeating(session, thread, listOf(surface)) { set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom) }
                    delay(1500)
                }
                val builder = if (lens.physical) device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE, setOf(lens.id)) else device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                val request = builder.apply {
                    addTarget(queue.reader.surface)
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                    set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                    if (lens.physical) setPhysicalCameraKey(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION, lens.id)
                }
                // Without a preview the automatic exposure has only these frames to settle on: a few are taken and dropped first
                if (!withPreview) repeat(7) {
                    session.captureOnce(request.build(), thread)
                    withTimeoutOrNull(5000) { queue.next(6000) }?.close()
                }
                val start = SystemClock.elapsedRealtime()
                val result = session.captureOnce(request.build(), thread)
                val image = withTimeoutOrNull(5000) { queue.next(6000) } ?: return buildJsonObject {
                    put("delivered", false)
                    put("withPreview", withPreview)
                    put("zoom", zoom)
                    resultJson(result).forEach { (k, v) -> put(k, v) }
                }
                image.use {
                    val latency = SystemClock.elapsedRealtime() - start
                    val plane = it.planes[0]
                    val physical = own(result, lens)
                    val name = "lens${lens.id}_${it.width}x${it.height}_stride${plane.rowStride}${if (withPreview) "" else "_alone"}.${if (format == ImageFormat.RAW10) "raw10" else "raw16"}"
                    val layout = withContext(Dispatchers.Default) { probe { layout(it, format) } }
                    withContext(Dispatchers.IO) {
                        Media.writeDownload(resolver, folder, name, "application/octet-stream") { out -> Channels.newChannel(out).write(plane.buffer.duplicate().apply { rewind() }) }
                    }
                    return buildJsonObject {
                        put("delivered", true)
                        put("withPreview", withPreview)
                        put("zoom", zoom)
                        put("format", Names.format(format))
                        put("size", "${it.width}x${it.height}")
                        put("rowStride", plane.rowStride)
                        put("latencyMs", latency)
                        put("file", name)
                        put("pixelMode", jsonOf(physical.get(CaptureResult.SENSOR_PIXEL_MODE)))
                        put("rawBinningFactorUsed", jsonOf(physical.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED)))
                        put("lensCropRegion", jsonOf(physical.get(CaptureResult.SCALER_CROP_REGION)))
                        resultJson(result).forEach { (k, v) -> put(k, v) }
                        put("layout", layout)
                        put("metadata", rawMetadata(lens.chars, physical))
                    }
                }
            } finally {
                session.close()
            }
        }
    }

    /** What a raw converter needs besides the pixels: levels, colour filter, colour matrices, white balance at capture. */
    private fun rawMetadata(chars: CameraCharacteristics, result: CaptureResult): JsonObject = buildJsonObject {
        put("colorFilterArrangement", jsonOf(chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)))
        put("blackLevelPattern", jsonOf(chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)))
        put("whiteLevel", jsonOf(chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)))
        put("dynamicBlackLevel", jsonOf(result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)))
        put("dynamicWhiteLevel", jsonOf(result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)))
        put("neutralColorPoint", jsonOf(result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)))
        put("referenceIlluminant1", jsonOf(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)))
        put("referenceIlluminant2", jsonOf(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)))
        put("colorTransform1", jsonOf(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)))
        put("colorTransform2", jsonOf(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)))
        put("forwardMatrix1", jsonOf(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)))
        put("forwardMatrix2", jsonOf(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)))
        put("calibrationTransform1", jsonOf(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)))
        put("calibrationTransform2", jsonOf(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)))
        put("exposureMs", jsonOf(result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(1e6)))
        put("iso", jsonOf(result.get(CaptureResult.SENSOR_SENSITIVITY)))
        put("sensorOrientation", jsonOf(chars.get(CameraCharacteristics.SENSOR_ORIENTATION)))
    }

    /**
     * The colour layout of a raw frame, from its centre: a Bayer sensor changes colour at every pixel, a quad-Bayer one (2×2 blocks of one colour, not rearranged)
     * only at every second; so the step between neighbours inside a pair (even x) against the step across pairs (odd x) tells them apart.
     */
    private fun layout(image: Image, format: Int): JsonObject {
        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val stride = plane.rowStride
        fun pixel(x: Int, y: Int): Int = if (format == ImageFormat.RAW10) {
            val base = y * stride + (x / 4) * 5
            val high = buffer.get(base + x % 4).toInt() and 0xff
            val low = (buffer.get(base + 4).toInt() shr (2 * (x % 4))) and 3
            (high shl 2) or low
        } else {
            buffer.getShort(y * stride + x * 2).toInt() and 0xffff
        }
        val n = 1024
        val x0 = (image.width / 2 - n / 2) and 3.inv()
        val y0 = (image.height / 2 - n / 2) and 3.inv()
        val tile = Array(4) { DoubleArray(4) }
        val steps = DoubleArray(4) // horizontal even, horizontal odd, vertical even, vertical odd
        val counts = IntArray(4)
        for (y in y0 until y0 + n) for (x in x0 until x0 + n) {
            val p = pixel(x, y)
            tile[y % 4][x % 4] += p.toDouble()
            val h = if (x % 2 == 0) 0 else 1
            steps[h] += abs(p - pixel(x + 1, y)).toDouble()
            counts[h]++
            val v = if (y % 2 == 0) 2 else 3
            steps[v] += abs(p - pixel(x, y + 1)).toDouble()
            counts[v]++
        }
        val perTile = (n / 4.0) * (n / 4.0)
        val step = DoubleArray(4) { steps[it] / counts[it] }
        val quad = step[0] < 0.6 * step[1] && step[2] < 0.6 * step[3]
        return buildJsonObject {
            put("region", "${n}x$n at $x0,$y0")
            put("tileMeans4x4", buildJsonArray { tile.forEach { row -> add(buildJsonArray { row.forEach { add(String.format(Locale.ROOT, "%.1f", it / perTile).toDouble()) } }) } })
            put("stepHorizontalInsidePair", step[0])
            put("stepHorizontalAcrossPairs", step[1])
            put("stepVerticalInsidePair", step[2])
            put("stepVerticalAcrossPairs", step[3])
            put("guess", if (quad) "quad Bayer (2x2 blocks of one colour)" else "Bayer")
        }
    }

    // Comparison scene: at every native stop from 1× up, the camera's own photo and then RAW bursts at locked exposure (at 1× also one stop under, as HDR+ shoots)
    private suspend fun compare(id: String): JsonObject {
        val chars = chars(id)
        val range = zoomRange(chars)
        val lenses = lenses(id)
        val stops = (lenses.map { stop(it.zoom, range) } + 1f).filter { it >= 1f }.distinct().sorted()
        val folder = "compare_${Media.stamp()}_cam$id"
        val surface = preview.surface(previewSize(map(chars)))
        return manager.withCamera(id) { device, thread ->
            buildJsonObject {
                put("folder", "${Media.REPORT_DIR}/$folder")
                put("timestampSource", jsonOf(chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)?.let { if (it == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) "REALTIME" else "UNKNOWN" }))
                for (zoom in stops) put("${zoomText(zoom)}x", probe {
                    val tag = "z${zoomText(zoom)}"
                    val reference = photo(device, thread, surface, chars, zoom, folder, "${tag}_camera.jpg")
                    val active = reference["activePhysicalId"]?.let { (it as? JsonPrimitive)?.content }
                    val lens = lenses.firstOrNull { it.id == active } ?: lenses.minBy { abs(ln(it.zoom / zoom)) }
                    val first = zoom == 1f
                    buildJsonObject {
                        put("camera", reference)
                        put("raw", probe { rawBursts(device, thread, surface, lens, zoom, if (first) 8 else 6, if (first) listOf(0, -1) else listOf(0), folder, tag) })
                    }
                })
            }
        }
    }

    /**
     * The app's own development on the GPU against the computer prototype (LOGIKA §38.2), and the data to tune it: at 1× the camera's photo (the
     * reference to compare with), a series of 8 RAW frames at the metered exposure saved as DNGs, each frame also uploaded to the GPU straight from the
     * camera's buffer as the app does, and the series merged and developed by `:processing` (the camera app's code) – its picture as a lossless PNG and as
     * Ultra HDR, the numbers it measured, each step's time and the metadata it read from Camera2. On a computer the prototype develops the same DNGs and
     * the pictures are compared pixel by pixel. A frame the development can't describe says why (a camera whose photos stay the camera's own).
     */
    private suspend fun process(id: String): JsonObject {
        // The previous run ended the app during the GPU development: this run only says where (the report is written when a test returns)
        processSteps.getString("step", null)?.let { step ->
            processSteps.edit(commit = true) { clear() }
            return buildJsonObject {
                put("previousRunStoppedAt", step)
                put("note", "the app closed during this step of the GPU development; run the test again for a new attempt")
            }
        }
        val chars = chars(id)
        val lenses = lenses(id)
        val folder = "process_${Media.stamp()}_cam$id"
        val surface = preview.surface(previewSize(map(chars)))
        processSteps.edit(commit = true) { putString("step", "GPU context") }
        var made: Developer? = null
        val developer = try {
            withContext(Dispatchers.Default) { Developer().also { made = it } }
        } catch (e: CancellationException) {
            // Canceled while being made: the contexts and threads made go
            made?.let { withContext(NonCancellable + Dispatchers.Default) { it.close() } }
            processSteps.edit(commit = true) { clear() }
            throw e
        } catch (e: Throwable) {
            processSteps.edit(commit = true) { clear() }
            return buildJsonObject { put("gpu", buildJsonObject { put("error", "${e.javaClass.simpleName}: ${e.message}") }) }
        }
        try {
            var series: Developer.Series? = null
            // Each uploaded frame's DNG number (a frame without its capture result has no DNG and isn't uploaded)
            val numbers = ArrayList<Int>()
            var first: FrameMeta? = null
            var metadata: JsonObject? = null
            val refused = ArrayList<String>()
            var cameraJpeg: ByteArray? = null
            val captured = manager.withCamera(id) { device, thread ->
                buildJsonObject {
                    put("folder", "${Media.REPORT_DIR}/$folder")
                    val reference = photo(device, thread, surface, chars, 1f, folder, "z1.0_camera.jpg") { cameraJpeg = it }
                    put("camera", reference)
                    // The same moment as the app takes its reference (D45 in the app came out blurred where the diagnostics' did not)
                    put("cameraZsl", runCatching { photo(device, thread, surface, chars, 1f, folder, "z1.0_camera_zsl.jpg", zsl = true) }.getOrElse { buildJsonObject { put("error", it.toString()) } })
                    val active = reference["activePhysicalId"]?.let { (it as? JsonPrimitive)?.content }
                    val lens = lenses.firstOrNull { it.id == active } ?: lenses.minBy { abs(ln(it.zoom)) }
                    put("lens", lens.id)
                    put("raw", probe {
                        // A second series at half the time (D41 A, 28 Nov 2026): whether shorter, less shaken frames let the merge average at sharp edges
                        // (text on a screen kept a single frame's noise around it); only the first series goes to the GPU
                        // A third: 4 frames of up to 4× the time at as much less ISO (D42): what a still phone gains from fewer, longer frames
                        // Shorter series of 3 frames each (the app's since D59): how much of the colored lights' color comes back at −1, −2 and −3 EV (D60,
                        // 17 Dec 2026: Christmas lights saturated in every channel at the metered exposure and at −1 EV)
                        rawBursts(device, thread, surface, lens, 1f, 8, listOf(0, -1, -2, -3), folder, "z1.0", longFrames = 4, otherFrames = 3) { index, image, result ->
                            if (index == 1) metadata = camera2Metadata(lens.chars, result)
                            val orientation = exifOrientation(lens.chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
                            val meta = FrameMeta.from(lens.chars, result, image.width, image.height, orientation)
                            if (meta == null) {
                                refused += whyNoMeta(lens.chars, result, image.width, image.height)
                                return@rawBursts
                            }
                            processSteps.edit(commit = true) { putString("step", "uploading frame $index") }
                            val into = series ?: developer.series(8, image.width, image.height).also { series = it }
                            val plane = image.planes[0]
                            if (into.add(plane.buffer, plane.rowStride, meta)) {
                                numbers += index
                                if (first == null) first = meta
                            }
                            // The GPU has the frame: the app closing now is the camera's remaining series', not the GPU's
                            processSteps.edit(commit = true) { putString("step", "camera: the rest of the series") }
                        }
                    })
                    if (refused.isNotEmpty()) put("framesNotDescribed", jsonOf(refused.distinct()))
                    // One frame of the series' lens at its full resolution (20 Dec 2026): whether the 50 MP sensor unbinned gives the phone's fine detail,
                    // which a binned frame lacks (the bridge's sign plate: half the phone's finest octave)
                    put("fullResolution", probe { fullResolutionFrame(device, thread, surface, lens, folder) })
                }
            }
            // The camera is closed: the phone may be lowered while the series is developed
            preview.captured()
            val into = series
            val meta = first
            if (into == null || meta == null) {
                processSteps.edit(commit = true) { clear() }
                return buildJsonObject {
                    captured.forEach { (k, v) -> put(k, v) }
                    put("gpu", buildJsonObject { put("skipped", "no RAW frame the development can describe") })
                }
            }
            val guide = cameraJpeg?.let { jpeg -> withContext(Dispatchers.Default) { guideOf(jpeg, chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) } }
            val gpu = try {
                gpuDevelopment(developer, into, numbers, folder, meta, metadata, guide)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Out of memory is an Error, which probe would let through and close the app with
                processSteps.edit(commit = true) { clear() }
                buildJsonObject { put("error", "${e.javaClass.simpleName}: ${e.message}") }
            } finally {
                guide?.full?.recycle()
            }
            val result = buildJsonObject {
                captured.forEach { (k, v) -> put(k, v) }
                put("gpu", gpu)
            }
            // Next to the scene's files too: the app's report keeps only a test's last run, and a walk has many scenes
            val _ = runCatching {
                withContext(Dispatchers.IO) {
                    Media.writeDownload(resolver, folder, "report.json", "application/json") { it.write(Json.encodeToString(JsonObject.serializer(), result).toByteArray()) }
                }
            }
            return result
        } finally {
            // A run that ended by an error or a cancel isn't the app closing mid-step: the marker goes (a process that dies never gets here)
            processSteps.edit(commit = true) { clear() }
            // Also when the test is canceled (its screen closed): the GPU contexts and the series' frames go
            withContext(NonCancellable + Dispatchers.Default) { developer.close() }
        }
    }

    /**
     * The camera's photo as the development's guide (D45): half its size, lying as the sensor does – the photo was asked for upright, so a camera
     * that turned its pixels (EXIF says normal) is turned back; one that only wrote the turn into the EXIF is as the sensor already.
     */
    private fun guideOf(jpeg: ByteArray, sensorOrientation: Int): GuideImage? = runCatching {
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 2; inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB) }) ?: return null
        val exif = ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        val turned = exif == ExifInterface.ORIENTATION_NORMAL || exif == ExifInterface.ORIENTATION_UNDEFINED
        // D46: the photo's gain map, turned as the photo is about to be (read before: the decoded bitmap goes once turned)
        val gain = decoded.gainmap?.let { runCatching { GuideGain.from(it, quarterTurns = if (turned) sensorOrientation / 90 else 0) }.getOrNull() }
        fun lying(picture: Bitmap) = if (turned && sensorOrientation % 360 != 0) {
            Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, Matrix().apply { postRotate(-sensorOrientation.toFloat()) }, false).also { if (it !== picture) picture.recycle() }
        } else {
            picture
        }
        val bitmap = lying(decoded)
        // D58: the photo at full size too, for the detail matched place by place (as the app decodes it)
        val full = runCatching {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB) })?.let { lying(it) }
        }.getOrNull()?.let { if (it.config == Bitmap.Config.ARGB_8888) it else null.also { _ -> it.recycle() } }
        // The bytes as decoded, in sRGB (the camera's photo is Display P3: read as sRGB its colors lost saturation)
        val bytes = ByteBuffer.allocate(bitmap.byteCount).also { bitmap.copyPixelsToBuffer(it) }.array()
        try {
            GuideImage.fromRgba(bytes, bitmap.width, bitmap.height, subsample = 2, gain = gain, full = full).also { bitmap.recycle() }
        } catch (e: Throwable) {
            full?.recycle()
            throw e
        }
    }.getOrNull()

    /** Why a RAW frame can't be described for the development (what [FrameMeta.from] needs): the size, the color filter, the neutral point. */
    private fun whyNoMeta(chars: CameraCharacteristics, result: CaptureResult, width: Int, height: Int): String {
        val pre = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val pixel = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        return "image ${width}x$height, pre-correction ${pre?.width()}x${pre?.height()}, pixel array ${pixel?.width}x${pixel?.height}, cfa $cfa, neutral ${neutral != null}, " +
            "white ${chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)}, black pattern ${chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN) != null}, " +
            "color matrix ${chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) != null}, noise profile ${result.get(CaptureResult.SENSOR_NOISE_PROFILE)?.isNotEmpty() == true}"
    }

    /**
     * The series merged and developed: its PNG, numbers and times, the merge's reference and tile shifts (a binary file: int16 y, x per tile, frame after
     * frame); errors (out of memory too) go to the report.
     */
    private suspend fun gpuDevelopment(
        developer: Developer, series: Developer.Series, numbers: List<Int>, folder: String, meta: FrameMeta, metadata: JsonObject?, guide: GuideImage?,
    ): JsonObject {
        val frames = series.frames
        val (developed, renderer) = withContext(Dispatchers.Default) {
            developer.develop(series, progress = { step, bytes ->
                processSteps.edit(commit = true) { putString("step", "$frames frames: $step (GPU memory held: ${bytes / 1_000_000} MB)") }
            }, guide = guide?.let { { it } }, keepUnguided = true) to developer.renderer
        }
        // Our own development as the prototype's develop.py makes it (gpucheck compares the two), and with the camera's tones and colors (D45) next to it
        val own = developed.unguided?.takeIf { developed.guided }
        if (own != null) savePng(own, developed.width, developed.height, folder, "z1.0_ev0_merged_gpu.png")
        // With the camera's tones and colors but before its detail (which step blurs or sharpens)
        developed.beforeDetail?.takeIf { developed.guided }?.let { savePng(it, developed.width, developed.height, folder, "z1.0_ev0_colors_gpu.png") }
        val merged = saveDeveloped(developed, folder, if (developed.guided) "z1.0_ev0_guided_gpu.png" else "z1.0_ev0_merged_gpu.png", numbers, meta.orientation)
        processSteps.edit(commit = true) { clear() }
        return buildJsonObject {
            put("renderer", renderer)
            put("frames", frames)
            put("fallback", developed.fallback)
            put("guide", if (guide == null) "no camera photo" else if (developed.guided) "guided" else "not matched")
            // D61: the phone photo's frame the app cuts its photo to (x0, y0, x1, y1 as the sensor lies; the PNGs keep the whole picture)
            developed.frame?.let { f -> put("frame", buildJsonArray { f.forEach { add(it) } }) }
            put("merged", merged)
            put("meta", metaJson(meta))
            metadata?.let { put("camera2", it) }
        }
    }

    /** A picture's 8-bit RGBA bytes ([width] × [height]) saved as a PNG. */
    private suspend fun savePng(rgba: ByteBuffer, width: Int, height: Int, folder: String, name: String) {
        processSteps.edit(commit = true) { putString("step", "saving $name") }
        val bitmap = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(rgba.position(0))
        withContext(Dispatchers.IO) {
            Media.writeDownload(resolver, folder, name, "image/png") { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "PNG not written" } }
        }
        bitmap.recycle()
    }

    /** A developed picture saved as a PNG (and a series' tile shifts as a binary file); its numbers for the report. */
    private suspend fun saveDeveloped(developed: Developed, folder: String, name: String, numbers: List<Int>, orientation: Int): JsonObject {
        processSteps.edit(commit = true) { putString("step", "saving $name") }
        val bitmap = createBitmap(developed.width, developed.height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(developed.rgba.position(0))
        withContext(Dispatchers.IO) {
            Media.writeDownload(resolver, folder, name, "image/png") { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "PNG not written" } }
        }
        bitmap.recycle()
        val gainName = name.replace("_gpu.png", "_gainmap.pgm")
        val ultraName = name.replace("_gpu.png", "_ultrahdr.jpg")
        processSteps.edit(commit = true) { putString("step", "saving $ultraName") }
        withContext(Dispatchers.IO) {
            val map = developed.gainMap
            // The gain map as a plain gray PGM (Android's PNG encoder takes no ALPHA_8 bitmap: it returns false and writes nothing)
            Media.writeDownload(resolver, folder, gainName, "image/x-portable-graymap") { out ->
                out.write("P5\n${map.width} ${map.height}\n255\n".toByteArray())
                out.write(map.values)
            }
            val upright = ultraHdr(developed, orientation)
            Media.writeDownload(resolver, folder, ultraName, "image/jpeg") { check(upright.compress(Bitmap.CompressFormat.JPEG, 95, it)) { "JPEG not written" } }
            upright.recycle()
        }
        return buildJsonObject {
            put("file", name)
            put("gainMap", gainName)
            put("ultraHdr", ultraName)
            put("size", "${developed.width}x${developed.height}")
            put("timesMs", buildJsonObject { developed.timesMs.forEach { (k, v) -> put(k, v) } })
            put("totalMs", developed.timesMs.values.sum())
            put("profileMs", buildJsonObject { developed.profileMs.forEach { (k, v) -> put(k, v) } })
            put("stats", buildJsonObject { developed.stats.forEach { (k, v) -> put(k, v) } })
            developed.merge?.let { merge ->
                val shiftsFile = "z1.0_ev0_shifts_gpu.bin"
                withContext(Dispatchers.IO) {
                    Media.writeDownload(resolver, folder, shiftsFile, "application/octet-stream") { out ->
                        val bytes = ByteBuffer.allocate(merge.shifts.sumOf { it.size } * 2).order(ByteOrder.LITTLE_ENDIAN)
                        merge.shifts.forEach { frame -> frame.forEach { bytes.putShort(it.toShort()) } }
                        out.write(bytes.array())
                    }
                }
                put("reference", merge.reference)
                put("referenceFile", String.format(Locale.ROOT, "z1.0_ev0_%02d.dng", numbers[merge.reference]))
                put("otherFramesUsed", merge.used)
                put("sharpness", jsonOf(merge.sharpness))
                put("tiles", "${merge.tilesX}x${merge.tilesY}")
                put("shiftsFile", shiftsFile)
            }
        }
    }

    /** One byte per pixel laid out with a bitmap's row length. */
    private fun rows(values: ByteArray, width: Int, height: Int, rowBytes: Int): ByteBuffer {
        val out = ByteBuffer.allocate(rowBytes * height)
        for (y in 0 until height) {
            out.position(y * rowBytes)
            out.put(values, y * width, width)
        }
        out.position(0)
        return out
    }

    /**
     * The developed picture as Ultra HDR, turned upright by its EXIF [orientation] (6: a quarter clockwise, 3: half, 8: a quarter counter-clockwise),
     * its gain map turned with it: the base and the map as Android writes them (`Bitmap` + `Gainmap`), to look at in a gallery next to the camera's.
     * Row by row with plain index math (no per-pixel objects: 12 Mpx).
     */
    private fun ultraHdr(developed: Developed, orientation: Int): Bitmap {
        val turn = when (orientation) {
            6 -> 1
            3 -> 2
            8 -> 3
            else -> 0
        }
        val w = developed.width
        val h = developed.height
        val rgba = developed.rgba
        val (ow, oh) = if (turn % 2 == 1) h to w else w to h
        val base = createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val row = IntArray(ow)
        for (y in 0 until oh) {
            for (x in 0 until ow) {
                val i = (sourceIndex(turn, x, y, w, h)) * 4
                row[x] = (0xFF shl 24) or ((rgba.get(i).toInt() and 0xFF) shl 16) or ((rgba.get(i + 1).toInt() and 0xFF) shl 8) or (rgba.get(i + 2).toInt() and 0xFF)
            }
            base.setPixels(row, 0, ow, 0, y, ow, 1)
        }
        val map = developed.gainMap
        val (mw, mh) = if (turn % 2 == 1) map.height to map.width else map.width to map.height
        val values = ByteArray(mw * mh)
        for (y in 0 until mh) for (x in 0 until mw) values[y * mw + x] = map.values[sourceIndex(turn, x, y, map.width, map.height)]
        val gain = createBitmap(mw, mh, Bitmap.Config.ALPHA_8)
        gain.copyPixelsFromBuffer(rows(values, mw, mh, gain.rowBytes))
        val ratio = 2f.pow(map.maxStops)
        base.gainmap = Gainmap(gain).apply {
            setRatioMin(1f, 1f, 1f)
            setRatioMax(ratio, ratio, ratio)
            setGamma(1f, 1f, 1f)
            setEpsilonSdr(1f / 2048, 1f / 2048, 1f / 2048)
            setEpsilonHdr(1f / 2048, 1f / 2048, 1f / 2048)
            minDisplayRatioForHdrTransition = 1f
            displayRatioForFullHdr = ratio
        }
        return base
    }

    /** The index (row by row) in a [width] × [height] picture of the pixel shown at (x, y) once it is turned [turn] quarters clockwise. */
    private fun sourceIndex(turn: Int, x: Int, y: Int, width: Int, height: Int): Int = when (turn) {
        1 -> (height - 1 - x) * width + y
        2 -> (height - 1 - y) * width + (width - 1 - x)
        3 -> x * width + (width - 1 - y)
        else -> y * width + x
    }

    /** What `:processing` read, for the comparison with the DNG's tags. */
    private fun metaJson(meta: FrameMeta) = buildJsonObject {
        put("cfa", jsonOf(meta.cfa.toList()))
        put("black", jsonOf(meta.black.toList()))
        put("white", meta.white)
        put("neutral", jsonOf(meta.neutral.toList()))
        put("noiseS", meta.noiseS)
        put("noiseO", meta.noiseO)
        put("illuminantK", jsonOf(meta.illuminantK.toList()))
        meta.shading?.let { put("shading", "${it.columns}x${it.rows}") }
        meta.warp?.let { w ->
            put("warp", buildJsonObject {
                put("radial", jsonOf(w.radial.toList()))
                put("tangential", jsonOf(w.tangential.toList()))
                put("center", jsonOf(listOf(w.centerX, w.centerY)))
            })
        }
        put("crop", jsonOf(meta.crop.toList()))
        put("orientation", meta.orientation)
        put("exposureNs", meta.exposureNs)
        put("iso", meta.iso)
    }

    /** Camera2's own values behind the conversions (distortion, intrinsics, the arrays, the noise profile), to check them against DngCreator's. */
    private fun camera2Metadata(chars: CameraCharacteristics, result: CaptureResult) = buildJsonObject {
        // From the capture result, as DngCreator reads them
        put("lensDistortion", jsonOf(result.get(CaptureResult.LENS_DISTORTION)?.toList()))
        put("lensIntrinsics", jsonOf(result.get(CaptureResult.LENS_INTRINSIC_CALIBRATION)?.toList()))
        put("preCorrectionArray", jsonOf(chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)))
        put("activeArray", jsonOf(chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)))
        put("noiseProfile", jsonOf(result.get(CaptureResult.SENSOR_NOISE_PROFILE)?.flatMap { listOf(it.first, it.second) }))
    }

    private suspend fun rawBursts(
        device: CameraDevice, thread: CameraThread, surface: Surface, lens: Lens, zoom: Float, frames: Int, evs: List<Int>, folder: String, tag: String,
        /** Frames of a further series at up to 4× the time and as much less ISO (the same brightness), 0 for none (D42). */
        longFrames: Int = 0,
        /** Frames of each series after the first (the shorter ones), as many as the first's when not given. */
        otherFrames: Int = frames,
        keep: ((Int, Image, CaptureResult) -> Unit)? = null,
    ): JsonObject {
        val size = largest(lens.chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP), ImageFormat.RAW_SENSOR) ?: return buildJsonObject { put("skipped", "no RAW_SENSOR") }
        // Room for a whole burst: the frames wait in the reader while the DNGs are written, and a reader that is full drops what the camera sends
        ImageQueue(imageReader(size.width, size.height, ImageFormat.RAW_SENSOR, frames + 2), thread).use { queue ->
            val raw = OutputConfiguration(queue.reader.surface).apply { if (lens.physical) setPhysicalCameraId(lens.id) }
            val outputs = listOf(OutputConfiguration(surface), raw)
            if (supported(device.id, outputs) != true) return buildJsonObject { put("skipped", "session not confirmed") }
            val session = device.session(outputs, thread)
            try {
                val watch = ResultWatch()
                device.repeating(session, thread, listOf(surface), callback = watch) { set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom) }
                delay(2000)
                val metered = watch.result ?: error("no preview result to meter from")
                val exposure = metered.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: error("no exposure time in the preview result")
                val iso = metered.get(CaptureResult.SENSOR_SENSITIVITY) ?: error("no sensitivity in the preview result")
                val focus = metered.get(CaptureResult.LENS_FOCUS_DISTANCE)
                return buildJsonObject {
                    put("lens", lens.id)
                    put("size", sizeText(size))
                    put("metered", buildJsonObject {
                        put("exposureMs", exposure / 1e6)
                        put("iso", iso)
                        put("focusDiopters", jsonOf(focus))
                    })
                    for (ev in evs) {
                        val time = (exposure * 2.0.pow(ev)).toLong()
                        val count = if (ev == evs.first()) frames else otherFrames
                        put("ev$ev", probe { burst(device, session, thread, surface, queue, lens, zoom, count, time, iso, focus, folder, "${tag}_ev$ev", keep.takeIf { ev == evs.first() }) })
                    }
                    if (longFrames > 0) {
                        // Fewer, longer frames at the same brightness (D42, 28 Nov 2026): the ISO down to a quarter where the sensor allows, the time up as much
                        val lowest = lens.chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.lower ?: iso
                        val longIso = maxOf(lowest, iso / 4)
                        val longTime = exposure * iso / longIso
                        put("long", probe { burst(device, session, thread, surface, queue, lens, zoom, longFrames, longTime, longIso, focus, folder, "${tag}_long", null) })
                    }
                }
            } finally {
                session.close()
            }
        }
    }

    private suspend fun burst(
        device: CameraDevice, session: CameraCaptureSession, thread: CameraThread, surface: Surface, queue: ImageQueue, lens: Lens, zoom: Float, frames: Int,
        exposure: Long, iso: Int, focus: Float?, folder: String, name: String, keep: ((Int, Image, CaptureResult) -> Unit)? = null,
    ): JsonObject {
        val results = ConcurrentLinkedQueue<TotalCaptureResult>()
        val lost = AtomicInteger()
        val requests = List(frames) {
            device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(surface)
                addTarget(queue.reader.surface)
                set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposure, 33_333_333L))
                if (focus != null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
                }
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                lensShading(lens.chars)
            }.build()
        }
        val gyro = GyroLog(sensors).also { it.start(thread) }
        // A frame the hand-on refused (the GPU's upload) is noted and the DNGs go on without handing on more
        var keeping = keep
        var keepError: String? = null
        val written = try {
            session.captureBurstRequests(requests, thread.executor, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    results += result
                }

                override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
                    if (target == queue.reader.surface) lost.incrementAndGet()
                }
            })
            buildJsonArray {
                for (i in 1..frames) {
                    val image = withTimeoutOrNull(10_000) { queue.next(11_000) } ?: break
                    image.use {
                        val result = resultFor(results, it.timestamp, lens)
                        val file = "${name}_${String.format(Locale.ROOT, "%02d", i)}.dng"
                        if (result == null) {
                            add(buildJsonObject { put("timestampNs", it.timestamp); put("error", "no capture result with this timestamp") })
                        } else {
                            writeDng(folder, file, lens.chars, result, it)
                            // Each frame handed on while its buffer is still there (the GPU development in "process")
                            keeping?.let { hand ->
                                runCatching { hand(i, it, result) }.onFailure { e ->
                                    if (e is CancellationException) throw e
                                    keepError = "${e.javaClass.simpleName}: ${e.message}"
                                    keeping = null
                                    // The GPU is out of it: the app closing now is the camera's remaining series'
                                    processSteps.edit(commit = true) { putString("step", "camera: the rest of the series") }
                                }
                            }
                            add(buildJsonObject {
                                put("file", file)
                                put("timestampNs", it.timestamp)
                                put("exposureMs", jsonOf(result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(1e6)))
                                put("iso", jsonOf(result.get(CaptureResult.SENSOR_SENSITIVITY)))
                                put("cropRegion", jsonOf(result.get(CaptureResult.SCALER_CROP_REGION)))
                                put("rollingShutterSkewMs", jsonOf(result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.div(1e6)))
                            })
                        }
                    }
                }
            }.also { delay(300) }
        } finally {
            gyro.stop()
        }
        val gyroFile = "${name}_gyro.json"
        val samples = gyro.size
        withContext(Dispatchers.IO) { Media.writeDownload(resolver, folder, gyroFile, "application/json") { it.write(Json.encodeToString(JsonObject.serializer(), gyro.json()).toByteArray()) } }
        return buildJsonObject {
            put("exposureMs", exposure / 1e6)
            put("iso", iso)
            put("frames", written)
            put("buffersLost", lost.get())
            keepError?.let { put("handOnError", it) }
            put("gyroFile", gyroFile)
            put("gyroSamples", samples)
        }
    }

    /** The capture result of the lens's frame with this sensor timestamp; results may come a little after their images. */
    private suspend fun resultFor(results: Collection<TotalCaptureResult>, timestamp: Long, lens: Lens): CaptureResult? {
        repeat(200) {
            results.firstNotNullOfOrNull { r -> own(r, lens).takeIf { it.get(CaptureResult.SENSOR_TIMESTAMP) == timestamp } }?.let { return it }
            delay(10)
        }
        // A lens whose result carries a slightly different clock: the nearest within a millisecond
        return results.map { own(it, lens) }.minByOrNull { abs((it.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) - timestamp) }
            ?.takeIf { abs((it.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) - timestamp) < 1_000_000L }
    }
}

/** Gyroscope samples (sensor clock in ns; rad/s around x, y, z) taken while a burst runs, for alignment and sharp-frame experiments; 200 Hz needs no permission. */
private class GyroLog(private val sensors: SensorManager) : SensorEventListener {
    private val samples = ConcurrentLinkedQueue<Pair<Long, FloatArray>>()
    val size get() = samples.size

    fun start(thread: CameraThread) {
        sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sensors.registerListener(this, it, 5000, thread.handler) }
    }

    fun stop() = sensors.unregisterListener(this)

    override fun onSensorChanged(event: SensorEvent) {
        samples += event.timestamp to event.values.copyOf(3)
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    fun json(): JsonObject = buildJsonObject {
        put("columns", "timestampNs, x, y, z (rad/s)")
        put("samples", buildJsonArray {
            samples.forEach { (t, v) -> add(buildJsonArray { add(t); v.forEach { add(it) } }) }
        })
    }
}
