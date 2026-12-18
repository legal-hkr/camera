package sh.hnet.camera.diag.live

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.util.Size
import kotlinx.coroutines.awaitCancellation

/**
 * The camera's picture while no test runs, to aim the phone: one preview stream (a mandatory combination on every camera) at the largest 16:9 size up
 * to 1920 × 1080, until canceled. Its camera is closed when it ends, so a test can open it next.
 */
suspend fun idlePreview(manager: CameraManager, id: String, preview: PreviewHost) {
    val map = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
    val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
    val size = sizes.filter { it.width * 9 == it.height * 16 && it.width <= 1920 }.maxByOrNull { it.width }
        ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height }
        ?: Size(1280, 720)
    manager.withCamera(id) { device, thread ->
        val surface = preview.surface(size)
        val session = device.session(listOf(OutputConfiguration(surface)), thread)
        device.repeating(session, thread, listOf(surface))
        awaitCancellation()
    }
}
