package sh.hnet.camera.processing

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Wronski merge's CPU side against the computer prototype (`wronski.by_snr`, `quad_planes`). */
class KernelMergeTest {
    @Test
    fun parametersFollowTheSnrAsThePrototype() {
        // (SNR, sigma, denoise, flat below, flat span, stretch, shrink) from wronski.by_snr
        val expected = listOf(
            doubleArrayOf(0.5, 0.33, 15.0, 0.01, 0.02, 4.0, 2.2),
            doubleArrayOf(3.0, 0.33, 15.0, 0.0046667, 0.015, 4.0, 2.2),
            doubleArrayOf(9.5, 0.315, 13.25, 0.00145, 0.0106667, 4.0, 2.2),
            doubleArrayOf(11.8, 0.292, 12.1, 0.00122, 0.0091333, 4.0, 2.2),
            doubleArrayOf(20.0, 0.25, 10.6666667, 0.001, 0.0076667, 4.0, 2.2),
            doubleArrayOf(40.0, 0.25, 9.0, 0.001, 0.006, 4.0, 2.2),
        )
        for (row in expected) {
            val p = KernelMerge.Params.bySnr(row[0])
            val got = floatArrayOf(p.sigma, p.denoise, p.flatBelow, p.flatSpan, p.stretch, p.shrink)
            assertArrayEquals("SNR ${row[0]}", FloatArray(6) { row[it + 1].toFloat() }, got, 1e-5f)
        }
    }

    @Test
    fun quadOrderIsRedGreensBlue() {
        // GBRG (the Pixel 9 Pro's), RGGB and BGGR
        assertArrayEquals(intArrayOf(2, 0, 3, 1), KernelMerge.order(intArrayOf(Cfa.GREEN, Cfa.BLUE, Cfa.RED, Cfa.GREEN)))
        assertArrayEquals(intArrayOf(0, 1, 2, 3), KernelMerge.order(intArrayOf(Cfa.RED, Cfa.GREEN, Cfa.GREEN, Cfa.BLUE)))
        assertArrayEquals(intArrayOf(3, 1, 2, 0), KernelMerge.order(intArrayOf(Cfa.BLUE, Cfa.GREEN, Cfa.GREEN, Cfa.RED)))
    }

    @Test
    fun snrFromTheNoiseModel() {
        val meta = FrameMeta.synthetic()
        assertEquals(0.04 / kotlin.math.sqrt(2.4e-4 * 0.04 + 1.8e-6), KernelMerge.snr(0.04, meta), 1e-9)
    }
}
