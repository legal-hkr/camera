package sh.hnet.camera

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import sh.hnet.camera.backup.BackupManager
import sh.hnet.camera.camera.CameraEngine
import sh.hnet.camera.media.BurstSaver
import sh.hnet.camera.media.CaptureOutput
import sh.hnet.camera.media.MediaFiles
import sh.hnet.camera.media.PhotoProcessor

class CameraApplication : Application() {
    /** Work that outlives a screen; lives as long as the process. */
    val appScope = CoroutineScope(SupervisorJob())

    val preferences: Preferences by lazy { Preferences(this) }

    /** The one camera of the process: one device and one session at a time, whichever screen shows the viewfinder. */
    val camera: CameraEngine by lazy { CameraEngine(this) }

    val media: MediaFiles by lazy { MediaFiles(this) }

    val captures: CaptureOutput by lazy { CaptureOutput(this) }

    /** Photo's own processing on the GPU (LOGIKA §38): one queue for the process, whichever screen took the photos (D56: also those of earlier processes). */
    val processor: PhotoProcessor by lazy { PhotoProcessor(this, media, appScope) }
    val bursts: BurstSaver by lazy { BurstSaver(this, media, appScope) }

    /** The Night suggestion closed: hidden until the app starts again (SPEC §9.1). */
    @Volatile
    var nightSuggestionClosed = false

    val backup: BackupManager by lazy { BackupManager(this, getSharedPreferences("stamps", MODE_PRIVATE)) }

    override fun onCreate() {
        super.onCreate()
        // Only when the process starts: no recording of this process can be pending then
        appScope.launch {
            try {
                media.restoreInterrupted()
                media.removeAbandoned()
            } finally {
                // D56: the series an earlier process left on the storage, developed in place of their camera's photos (after any replacement cut short is
                // undone)
                processor.resume()
            }
        }
        appScope.launch { bursts.resume() }
    }
}
