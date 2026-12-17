package sh.hnet.camera.processing

/**
 * D58 A (17 Dec 2026): the phone's detail matched place by place (the prototype's `detail_d58.py`; the GPU's [Shaders.D58_COLLAPSE] and its passes).
 * Our lightness (L*) and the phone photo's, placed on our grid at full size, as Laplacian pyramids; octaves 0–2 each split into their bright and dark
 * side (a branch's dark edge and the sky's bright one beside it are matched apart); each side's gain the root of the phone's local energy over ours
 * (the energies averaged over [ENERGY_BLOCK]-pixel blocks, blurred σ [ENERGY_SIGMA] there – about 24 octave pixels –, stretched back), at most
 * [CAP_LOW] where our own side is faint (mostly the sensor's noise; the phone's is its sharpening's texture), within [LOW]–[HIGH]; where the two
 * pictures differ at a coarse scale (people who moved between the phone's photo and our series) the octave's median gain. The global tables before it
 * (D45, a gain by lightness and amplitude per octave) left bricks, grass and bark at 0.64–0.75 of the phone's detail and bright pockets of sky between
 * branches (+5.9 L*); this keeps them at 0.88–0.94 and the pockets at +3 L*. The octave from 3 on stays ours: matching it made the pockets worse.
 */
internal object LocalDetail {
    /** The octaves matched (0–2); the pyramid has one level more, the base. */
    const val LEVELS = 3

    const val LOW = 0.5f
    const val HIGH = 3f

    /** Our side's least energy (L*²), so a flat place of ours isn't divided by nothing. */
    const val ENERGY_FLOOR = 0.03f

    /** The faint side's ceiling: ×[CAP_LOW] under an amplitude of [CAP_FROM] L*, the full range from [CAP_FULL]; the amplitude's blur σ. */
    const val CAP_LOW = 1.2f
    const val CAP_FROM = 0.5f
    const val CAP_FULL = 1.5f
    const val AMPLITUDE_SIGMA = 2.0

    const val ENERGY_BLOCK = 8
    const val ENERGY_SIGMA = 3.0

    /** Moved: the quarter-size levels blurred σ [MOVED_SIGMA], over [MOVED_L] L* apart, that blurred σ [MOVED_SPREAD] (twice it, within 0..1). */
    const val MOVED_LEVEL = 2
    const val MOVED_SIGMA = 2.0
    const val MOVED_L = 8f
    const val MOVED_SPREAD = 1.5

    /**
     * Samples a side of each of our pixels when the photo is placed on ours ([Shaders.D58_PHONE_LIGHTNESS]): the photo's decoded pixels per ours
     * ([density]) rounded, 1–4 – one at 1× (1.15 on the Pixel, as the prototype), two between the lenses' stops (1.7 at 1.5×).
     */
    fun samples(density: Double): Int = Math.round(density).toInt().coerceIn(1, 4)

    /** The medians are of the gains' [MEDIAN_BLOCK]-pixel blocks' means inside the photo's frame. */
    const val MEDIAN_BLOCK = 4

    /**
     * The median of one channel ([channel] of [channels]) of an octave's block means ([bw] × [bh] blocks of [MEDIAN_BLOCK] pixels; the octave [scale]
     * times smaller than the picture) over the blocks wholly inside [frame] (x0, y0, x1, y1 in the picture's pixels; null: all) – NumPy's median (the
     * two middle values' mean for an even count); 1 without any block.
     */
    fun median(blocks: FloatArray, bw: Int, bh: Int, channels: Int, channel: Int, scale: Int, frame: IntArray?): Float {
        val step = scale * MEDIAN_BLOCK
        val x0 = if (frame == null) 0 else (frame[0] + step - 1) / step
        val y0 = if (frame == null) 0 else (frame[1] + step - 1) / step
        val x1 = if (frame == null) bw else minOf(frame[2] / scale / MEDIAN_BLOCK, bw)
        val y1 = if (frame == null) bh else minOf(frame[3] / scale / MEDIAN_BLOCK, bh)
        if (x1 <= x0 || y1 <= y0) return 1f
        val values = FloatArray((x1 - x0) * (y1 - y0))
        var n = 0
        for (y in y0 until y1) for (x in x0 until x1) values[n++] = blocks[(y * bw + x) * channels + channel]
        values.sort()
        val mid = values.size / 2
        return if (values.size % 2 == 1) values[mid] else (values[mid - 1] + values[mid]) / 2
    }
}
