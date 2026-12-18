package sh.hnet.camera.diag

import android.app.Application
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.view.Display
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import sh.hnet.camera.capabilities.CapabilityReport
import sh.hnet.camera.diag.live.LiveTest
import sh.hnet.camera.diag.live.Media
import sh.hnet.camera.diag.live.PreviewHost
import sh.hnet.camera.diag.live.idlePreview

data class CameraChoice(val id: String, val facing: Int?)

/** The name of a lens facing for the camera chips and the summary. */
@StringRes
fun facingLabel(facing: Int?): Int = when (facing) {
    CameraCharacteristics.LENS_FACING_BACK -> R.string.label_facing_back
    CameraCharacteristics.LENS_FACING_FRONT -> R.string.label_facing_front
    CameraCharacteristics.LENS_FACING_EXTERNAL -> R.string.label_facing_external
    else -> R.string.label_unknown
}

data class DiagState(
    val cameras: List<CameraChoice> = emptyList(),
    val selected: String? = null,
    val busy: String? = null,
    val probeSummary: List<String> = emptyList(),
    /** Test key + camera id → a short result line. */
    val results: Map<String, String> = emptyMap(),
    val reportName: String? = null,
    /** The running test's pictures are taken: it develops them now, the phone needn't be aimed. */
    val captured: Boolean = false,
)

/** Runs the probes and the live tests one at a time and keeps one report file per app run, rewritten after every step. */
class DiagViewModel(application: Application) : AndroidViewModel(application) {

    private val manager = application.getSystemService(CameraManager::class.java)
    private val resolver = application.contentResolver
    private val json = Json { prettyPrint = true }
    private val sections = linkedMapOf<String, JsonElement>()
    private val live = linkedMapOf<String, JsonObject>()
    private var reportUri: Uri? = null
    private val reportName = "camera-diag_${Media.stamp()}.json"

    private val _state = MutableStateFlow(DiagState())
    val state: StateFlow<DiagState> = _state.asStateFlow()

    /** The screen's preview while it is shown (null in the background): the camera's picture between tests, to aim the phone. */
    private var shown: PreviewHost? = null
    private var idle: Job? = null

    init {
        val cameras = manager.cameraIdList.map { id ->
            CameraChoice(id, manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING))
        }
        _state.update { it.copy(cameras = cameras, selected = cameras.firstOrNull()?.id) }
    }

    fun select(id: String) {
        _state.update { it.copy(selected = id) }
        restartPreview()
    }

    /** The screen is shown ([preview]) or gone (null): the picture between tests follows it. */
    fun previewShown(preview: PreviewHost?) {
        shown = preview
        restartPreview()
    }

    /** A test's pictures are taken ([PreviewHost.captured]). */
    fun captured() = _state.update { it.copy(captured = true) }

    /** The selected camera's picture while the screen is shown and nothing runs; a camera taken by another app or a failure leaves it dark until the next start. */
    private fun restartPreview() {
        val previous = idle
        idle = viewModelScope.launch {
            previous?.cancelAndJoin()
            val preview = shown ?: return@launch
            val camera = _state.value.selected ?: return@launch
            if (_state.value.busy != null) return@launch
            try {
                idlePreview(manager, camera, preview)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Taken by another app or refused: dark until the next start or test
            }
        }
    }

    fun runProbes(display: Display?) = exclusive("probes") {
        val report = withContext(Dispatchers.Default) { CapabilityReport(getApplication()).run(display) }
        report.forEach { (k, v) -> sections[k] = v }
        sections["cameraX"] = withContext(Dispatchers.Default) { runCatching { CameraXProbe(getApplication()).run() }.getOrElse { error(it) } }
        _state.update { it.copy(probeSummary = summarize()) }
    }

    fun runTest(test: LiveTest, preview: PreviewHost) {
        val camera = _state.value.selected ?: return
        exclusive(test.key) { runOne(test, camera, preview) }
    }

    fun runAll(tests: List<LiveTest>, preview: PreviewHost) {
        val camera = _state.value.selected ?: return
        exclusive("all") { tests.filter { it.inRunAll }.forEach { runOne(it, camera, preview) } }
    }

    private suspend fun runOne(test: LiveTest, camera: String, preview: PreviewHost) {
        _state.update { it.copy(busy = test.key, captured = false) }
        val result = runCatching { test.run(camera) }.getOrElse { error(it) }
        live["${test.key} (camera $camera)"] = result
        _state.update { it.copy(results = it.results + ("${test.key}/$camera" to line(result))) }
        save()
    }

    private fun exclusive(name: String, block: suspend () -> Unit) {
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = name, captured = false) }
        val previewing = idle
        idle = null
        viewModelScope.launch {
            try {
                // The picture between tests closes its camera first: a test opens it itself
                previewing?.cancelAndJoin()
                block()
                save()
            } finally {
                _state.update { it.copy(busy = null, captured = false) }
                restartPreview()
            }
        }
    }

    private fun text(@StringRes id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    private fun error(e: Throwable) = buildJsonObject { put("error", "${e.javaClass.simpleName}: ${e.message}") }

    /** One line per result: the error or skip reason, else the compact JSON cut short (the file has all of it). */
    private fun line(result: JsonObject): String {
        (result["error"] ?: result["skipped"])?.let { return (it as? JsonPrimitive)?.content ?: it.toString() }
        val text = result.toString()
        return if (text.length > 600) text.take(600) + "…" else text
    }

    private fun summarize(): List<String> = buildList {
        val cameras = (sections["cameras"] as? JsonObject)?.get("cameras") as? JsonObject
        val sessions = sections["sessions"] as? JsonObject
        val extensions = sections["extensions"] as? JsonObject
        for (choice in _state.value.cameras) {
            val summary = (cameras?.get(choice.id) as? JsonObject)?.get("summary") as? JsonObject
            val outputs = summary?.get("largestOutputs") as? JsonObject
            val combos = (sessions?.get(choice.id) as? JsonObject)?.values?.mapNotNull { (it as? JsonObject)?.get("supported") as? JsonPrimitive }
            val ext = (extensions?.get(choice.id) as? JsonObject)?.get("supported")
            add(text(R.string.msg_summary_camera, text(R.string.label_camera, choice.id, text(facingLabel(choice.facing)))))
            add("  " + text(R.string.msg_summary_jpeg_r, outputs?.get("JPEG_R")?.toString() ?: text(R.string.label_no)))
            add("  " + text(R.string.msg_summary_dynamic_ranges, (summary?.get("dynamicRangeProfiles") as? JsonObject)?.keys?.toString() ?: "?"))
            add("  " + text(R.string.msg_summary_sessions, combos?.count { it.content == "true" }?.toString() ?: "?", combos?.size?.toString() ?: "?"))
            add("  " + text(R.string.msg_summary_camera2_extensions, ext?.let { runCatching { it.jsonArray.joinToString { e -> (e as JsonPrimitive).content } }.getOrDefault(it.toString()) } ?: "?"))
        }
        (sections["cameraX"] as? JsonObject)?.forEach { (id, camera) ->
            val ext = (camera as? JsonObject)?.get("extensions")?.jsonObject?.filterValues { it is JsonObject }?.keys
            add(text(R.string.msg_summary_camerax_extensions, id, ext?.toString() ?: "?"))
        }
    }

    private suspend fun save() = withContext(Dispatchers.IO) {
        val report = buildJsonObject {
            sections.forEach { (k, v) -> put(k, v) }
            put("live", JsonObject(live))
        }
        val uri = reportUri ?: Media.newReport(resolver, reportName).also { reportUri = it }
        resolver.openOutputStream(uri, "wt")!!.use { it.write(json.encodeToString(JsonObject.serializer(), report).toByteArray()) }
        Media.publish(resolver, uri)
        _state.update { it.copy(reportName = "${Media.REPORT_DIR}/$reportName") }
    }
}
