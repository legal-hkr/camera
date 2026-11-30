package sh.hnet.camera.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.hnet.camera.CameraSettings
import sh.hnet.camera.Grid
import sh.hnet.camera.MotionPhoto
import sh.hnet.camera.RawMode
import sh.hnet.camera.VolumeKeys
import sh.hnet.camera.capabilities.model.Aspect

class BackupTest {
    private val changed = CameraSettings(
        aspect = Aspect.SQUARE, ultraHdr = false, hdrVideo = false, location = true, grid = Grid.QUARTERS, level = true, videoUhd = false, videoFps = 60,
        timerFlash = true, volumeKeys = VolumeKeys.ZOOM, qrCodes = false, ownProcessing = true, motionPhoto = MotionPhoto.ON, mirror = true, shutterSound = false, videoHevc = false, nightSuggestion = false,
        proIso = 400, proShutterNs = 8_000_000_000L, proEvThirds = -2, proFocusDiopters = 2.0, proKelvin = 5600, proHistogram = false, proPeaking = false, rawMode = RawMode.MP50,
    )

    private fun file(settings: BackupSettings) = BackupFile(appVersion = "0.1.0", appVersionCode = 1, createdAt = "2026-11-24T10:00:00Z", settings = settings)

    @Test fun roundTrip() {
        val text = Backup.encode(file(BackupSettings.of(changed)))
        val check = Backup.check(text) as BackupCheck.Valid
        assertEquals(changed, check.backup.settings.applyTo(CameraSettings()))
    }

    @Test fun missingAndUnknownValuesKeepTheCurrent() {
        val text = """{"format":"sh.hnet.camera.backup","formatVersion":1,"appVersion":"0.1.0","appVersionCode":1,"createdAt":"x","settings":{"grid":"HEXAGONS","videoFps":45,"level":true,"later":1}}"""
        val check = Backup.check(text) as BackupCheck.Valid
        val restored = check.backup.settings.applyTo(changed)
        assertEquals(Grid.QUARTERS, restored.grid)
        assertEquals(60, restored.videoFps)
        assertTrue(restored.level)
        assertEquals(changed.copy(level = true), restored)
    }

    @Test fun proAutomaticInTheFileClearsManualValues() {
        // 0 in the file is automatic: a hand-set value goes; a value missing from the file stays
        val restored = BackupSettings(proIso = 0, proShutterNs = 0L, proFocusDiopters = -1.0, proKelvin = 0).applyTo(changed)
        assertEquals(null, restored.proIso)
        assertEquals(null, restored.proShutterNs)
        assertEquals(null, restored.proFocusDiopters)
        assertEquals(null, restored.proKelvin)
        assertEquals(-2, restored.proEvThirds)
        // Infinity is a focus set by hand, not automatic
        assertEquals(0.0, BackupSettings(proFocusDiopters = 0.0).applyTo(changed).proFocusDiopters)
    }

    @Test fun locationOnlyWithAccess() {
        assertFalse(BackupSettings(location = true).applyTo(CameraSettings(), locationAllowed = false).location)
        assertTrue(BackupSettings(location = true).applyTo(CameraSettings(), locationAllowed = true).location)
    }

    @Test fun otherFiles() {
        assertTrue(Backup.check("nope") is BackupCheck.NotOurs)
        assertTrue(Backup.check("""{"format":"sh.hnet.gallery.backup","formatVersion":1}""") is BackupCheck.NotOurs)
        assertEquals(BackupCheck.Newer(2), Backup.check("""{"format":"sh.hnet.camera.backup","formatVersion":2}"""))
        assertTrue(Backup.check("""{"format":"sh.hnet.camera.backup","formatVersion":{}}""") is BackupCheck.NotOurs)
    }
}
