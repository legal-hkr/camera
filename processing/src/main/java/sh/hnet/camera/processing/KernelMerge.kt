package sh.hnet.camera.processing

import android.opengl.GLES30
import kotlin.math.sqrt

/**
 * The Wronski merge: every output pixel gathered straight from the Bayer samples of all frames, each frame moved by its sub-pixel flow
 * ([Merge.refine]), each sample weighted by a kernel shaped by the reference's structure ([precision]) and by how well the moved frame agrees with the
 * reference there ([robustness]), as the computer prototype `wronski.py` does.
 *
 * Credits:
 * - Method: Bartlomiej Wronski, Ignacio Garcia-Dorado, Manfred Ernst, Damien Kelly, Michael Krainin, Chia-Kai Liang, Marc Levoy and Peyman Milanfar,
 *   "Handheld Multi-Frame Super-Resolution", ACM Transactions on Graphics 38 (4), SIGGRAPH 2019.
 * - Parameters and details (the square-root guide and structure, the noise's Wiener shrinkage, the kernels' knots by SNR, the rejection's boost):
 *   Jamy Lafenetre's implementation, https://github.com/Jamy-L/Handheld-Multi-Frame-Super-Resolution (MIT License), and its description, Jamy
 *   Lafenetre, Gabriele Facciolo and Thomas Eboli, "Implementing Handheld Burst Super-Resolution", Image Processing On Line 13 (2023). Written
 *   anew for GLSL ES from them; no code is copied.
 */
internal class KernelMerge(private val gpu: Gpu, private val frames: List<FrameMeta>, width: Int, height: Int, private val mark: (String) -> Unit) {
    /** The kernels' parameters, which follow the reference's SNR ([bySnr]). */
    class Params(val sigma: Float, val denoise: Float, val flatBelow: Float, val flatSpan: Float, val stretch: Float, val shrink: Float) {
        companion object {
            /** Lafenetre's knots by the reference's SNR (each held beyond its first and last), the flat places' kernel [DENOISE_MULT] times wider. */
            fun bySnr(snr: Double) = Params(
                sigma = at(SIGMA, snr),
                denoise = at(DENOISE, snr) * DENOISE_MULT,
                flatBelow = at(FLAT_BELOW, snr),
                flatSpan = at(FLAT_SPAN, snr),
                stretch = at(STRETCH, snr),
                shrink = at(SHRINK, snr),
            )

            /** NumPy's `interp`: linear between the knots, the end values beyond them. */
            private fun at(knots: List<Pair<Double, Double>>, x: Double): Float {
                // Not above the first (NaN included: a frame without a noise profile)
                if (!(x > knots.first().first)) return knots.first().second.toFloat()
                if (x >= knots.last().first) return knots.last().second.toFloat()
                val i = knots.indexOfFirst { it.first > x }
                val (x0, y0) = knots[i - 1]
                val (x1, y1) = knots[i]
                return (y0 + (y1 - y0) * (x - x0) / (x1 - x0)).toFloat()
            }

            private val SIGMA = listOf(8.0 to 0.33, 16.0 to 0.25)
            private val DENOISE = listOf(6.0 to 5.0, 12.0 to 4.0, 30.0 to 3.0)
            private val FLAT_BELOW = listOf(1.0 to 0.01, 4.0 to 0.002, 14.0 to 0.001, 30.0 to 0.001)
            private val FLAT_SPAN = listOf(1.0 to 0.02, 3.0 to 0.015, 12.0 to 0.009, 30.0 to 0.006)
            private val STRETCH = listOf(16.0 to 4.0)
            private val SHRINK = listOf(16.0 to 2.2)

            /** The flat places' kernel this much wider than Lafenetre's (the owner's pick on the prototype's crops, 30 Nov 2026). */
            const val DENOISE_MULT = 3f
        }
    }

    private val quadWidth = width / 2
    private val quadHeight = height / 2

    /**
     * Every alternate's robustness per Bayer quad ([Shaders.WRONSKI_GUIDE], [Shaders.WRONSKI_ROBUSTNESS], [Shaders.WRONSKI_ERODE]), [others]' frames
     * one under another (frame a's quads from row a × the quads' height), from [flows] as [Merge.refine] gives them. R32F; the caller closes it.
     */
    fun robustness(raws: Texture, flows: Texture, reference: Int, others: List<Int>, tilesX: Int, tilesY: Int): Texture {
        mark("kernel merge: robustness")
        val stacked = maxOf(quadHeight * others.size, 1)
        require(stacked <= gpu.maxTextureSize) {
            "${others.size} frames' robustness won't fit one texture ($stacked rows, at most ${gpu.maxTextureSize})"
        }
        val weights = gpu.texture(quadWidth, stacked, GLES30.GL_R32F)
        try {
            guide(raws, reference).use { referenceGuide ->
                gpu.texture(quadWidth, quadHeight, GLES30.GL_RGBA32F).use { alternateGuide ->
                    gpu.texture(quadWidth, quadHeight, GLES30.GL_R32F).use { raw ->
                        others.forEachIndexed { a, other ->
                            guide(raws, other, alternateGuide)
                            gpu.run(Shaders.WRONSKI_ROBUSTNESS, quadWidth, quadHeight, samplers = listOf(referenceGuide, alternateGuide, flows), images = listOf(raw)) {
                                ints("quadSize", quadWidth, quadHeight)
                                ints("tiles", tilesX, tilesY)
                                int("row", a * tilesY)
                                int("stride", Merge.STRIDE)
                                noise(reference)
                                float("rejectScale", REJECT_SCALE)
                                float("rejectOffset", REJECT_OFFSET)
                                float("boost", BOOST)
                                float("structure", STRUCTURE)
                                float("minVariation", MIN_VARIATION)
                            }
                            gpu.run(Shaders.WRONSKI_ERODE, quadWidth, quadHeight, samplers = listOf(raw), images = listOf(weights)) {
                                ints("size", quadWidth, quadHeight)
                                int("row", a * quadHeight)
                            }
                        }
                    }
                }
            }
            return weights
        } catch (e: Throwable) {
            weights.close()
            throw e
        }
    }

    /** The reference's kernel per Bayer quad ([Shaders.WRONSKI_PRECISION]): (xx, yy, xy, 0) in full-size pixels. RGBA16F; the caller closes it. */
    fun precision(raws: Texture, reference: Int, params: Params): Texture {
        mark("kernel merge: precision")
        val out = gpu.texture(quadWidth, quadHeight, GLES30.GL_RGBA16F)
        try {
            gpu.run(Shaders.WRONSKI_PRECISION, quadWidth, quadHeight, samplers = listOf(raws), images = listOf(out)) {
                samples(reference)
                noise(reference)
                float("sigma", params.sigma)
                float("denoise", params.denoise)
                float("flatBelow", params.flatBelow)
                float("flatSpan", params.flatSpan)
                float("stretch", params.stretch)
                float("shrink", params.shrink)
            }
            return out
        } catch (e: Throwable) {
            out.close()
            throw e
        }
    }

    /**
     * Every frame's mosaic as the gathering takes it ([Shaders.WRONSKI_PREPARE]: lens shading from [shading] – a 1 × 1 texture when the frames have
     * none –, [balance] per color, clipped to white near saturated samples), the frames one under another by their index. RGBA16F; the caller closes
     * it.
     */
    fun prepare(raws: Texture, shading: Texture, hasShading: Boolean, balance: DoubleArray): Texture {
        mark("kernel merge: prepare")
        val stacked = quadHeight * frames.size
        require(stacked <= gpu.maxTextureSize) { "${frames.size} frames won't fit one texture ($stacked rows, at most ${gpu.maxTextureSize})" }
        val out = gpu.texture(quadWidth, stacked, GLES30.GL_RGBA16F)
        try {
            frames.forEachIndexed { layer, meta ->
                gpu.run(Shaders.WRONSKI_PREPARE, quadWidth, quadHeight, samplers = listOf(raws, shading), images = listOf(out)) {
                    int("layer", layer)
                    vec("black", *meta.black)
                    float("range", meta.white - meta.black.average().toFloat())
                    ints("cfa", *meta.cfa)
                    vec("balance", balance[0].toFloat(), balance[1].toFloat(), balance[2].toFloat())
                    int("hasShading", if (hasShading) 1 else 0)
                    ints("mapSize", shading.width, shading.height)
                    ints("size", quadWidth * 2, quadHeight * 2)
                    int("row", layer * quadHeight)
                }
            }
            return out
        } catch (e: Throwable) {
            out.close()
            throw e
        }
    }

    /**
     * The merged picture ([Shaders.WRONSKI_ACCUMULATE]): linear RGB in sRGB primaries by [matrix] (camera to sRGB, row by row), the frames' worth
     * each pixel averaged in alpha. RGBA16F at the frames' full size; the caller closes it.
     */
    fun accumulate(prepared: Texture, weights: Texture, flows: Texture, precision: Texture, reference: Int, tilesX: Int, tilesY: Int, matrix: DoubleArray): Texture {
        mark("kernel merge: gathering")
        require(frames.size <= MAX_FRAMES) { "${frames.size} frames, the gathering takes at most $MAX_FRAMES" }
        val out = gpu.texture(quadWidth * 2, quadHeight * 2, GLES30.GL_RGBA16F)
        try {
            gpu.run(Shaders.WRONSKI_ACCUMULATE, out.width, out.height, samplers = listOf(prepared, weights, flows, precision), images = listOf(out)) {
                ints("size", out.width, out.height)
                ints("tiles", tilesX, tilesY)
                int("stride", Merge.STRIDE)
                int("frames", frames.size)
                int("reference", reference)
                ints("cfa", *frames[reference].cfa)
                mat3("matrix", FloatArray(9) { matrix[it].toFloat() })
                float("frameT", FRAME_T)
                float("fallback", FALLBACK)
            }
            return out
        } catch (e: Throwable) {
            out.close()
            throw e
        }
    }

    /** The alternates' mean robustness ([weights] as [robustness] gives them): how much of the other frames the merge used. */
    fun meanWeight(weights: Texture): Double {
        val rows = gpu.texture(1, weights.height, GLES30.GL_R32F)
        try {
            gpu.runLines(Shaders.ROW_SUM, weights.height, samplers = listOf(weights), images = listOf(rows)) {
                ints("size", weights.width, weights.height)
                ints("origin", 0, 0)
            }
            return gpu.read(rows, 1).sumOf { it.toDouble() } / (weights.width.toDouble() * weights.height)
        } finally {
            rows.close()
        }
    }

    /** Frame [layer]'s guide ([Shaders.WRONSKI_GUIDE]) into [into], else into a new texture the caller closes. */
    private fun guide(raws: Texture, layer: Int, into: Texture? = null): Texture {
        val out = into ?: gpu.texture(quadWidth, quadHeight, GLES30.GL_RGBA32F)
        try {
            gpu.run(Shaders.WRONSKI_GUIDE, quadWidth, quadHeight, samplers = listOf(raws), images = listOf(out)) {
                samples(layer)
                float("greenDiff", GREEN_DIFF)
            }
            return out
        } catch (e: Throwable) {
            if (into == null) out.close()
            throw e
        }
    }

    /** The uniforms of [Shaders]' quad samples for frame [layer]. */
    private fun Uniforms.samples(layer: Int) {
        val meta = frames[layer]
        int("layer", layer)
        vec("black", *meta.black)
        float("range", meta.white - meta.black.average().toFloat())
        ints("order", *order(meta.cfa))
        ints("quadSize", quadWidth, quadHeight)
    }

    private fun Uniforms.noise(layer: Int) {
        float("noiseS", frames[layer].noiseS.toFloat())
        float("noiseO", frames[layer].noiseO.toFloat())
    }

    companion object {
        /** The reference's SNR at its mean level ([Merge.meanLevel]), from the sensor's noise model. */
        fun snr(meanLevel: Double, meta: FrameMeta) = meanLevel / sqrt(meta.noiseS * maxOf(meanLevel, 0.0) + meta.noiseO)

        /** Each color's 2 × 2 position (row by row): red, the two greens in position order, blue. */
        fun order(cfa: IntArray): IntArray {
            val greens = cfa.indices.filter { cfa[it] == Cfa.GREEN }
            return intArrayOf(cfa.indexOf(Cfa.RED), greens[0], greens[1], cfa.indexOf(Cfa.BLUE))
        }

        /** Lafenetre's robustness: the greens' disagreement's weight in the guide, the rejection's scale and offset, its boost and where it applies. */
        private const val GREEN_DIFF = 2f
        private const val REJECT_SCALE = 1f
        private const val REJECT_OFFSET = 0f
        private const val BOOST = 6f
        private const val STRUCTURE = 5f
        private const val MIN_VARIATION = 1e-4f

        /** Lafenetre's fallback: where the frames together averaged less than [FRAME_T], the reference's kernel [FALLBACK] times wider. */
        private const val FRAME_T = 4f
        private const val FALLBACK = 2f

        /** The gathering's frames at most (its per-pixel robustness array). */
        const val MAX_FRAMES = 16
    }
}
