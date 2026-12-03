package sh.hnet.camera.processing

import android.opengl.GLES30

/**
 * A series aligned for the Wronski merge ([KernelMerge]): the sharpest of the first three frames is the reference (HDR+, Hasinoff et al. 2016, as
 * the computer prototype's `align.py`), every other frame is aligned to it tile by tile from the coarsest pyramid level to the finest, then each
 * finest tile's whole-pixel shift is refined to sub-pixel precision ([refine]).
 */
internal class Merge(private val gpu: Gpu, private val frames: List<FrameMeta>, private val width: Int, private val height: Int, private val mark: (String) -> Unit) {
    /**
     * The aligned series: the reference's index, each other frame's whole-pixel shifts (for the report), the finest tiles' grid, the first frames'
     * sharpness, every other frame's [flows] ([refine]; the caller closes them) and the reference gray's mean level ([meanLevel]).
     */
    class Aligned(
        val reference: Int, val others: List<Int>, val shifts: List<IntArray>, val tiles: Pair<Int, Int>, val sharpness: List<Double>, val flows: Texture,
        val meanLevel: Double,
    )

    private class Level(val factor: Int, val tile: Int, val stride: Int, val radius: Int, val l2: Boolean)

    private val planeWidth = width / 2
    private val planeHeight = height / 2
    private val paddedWidth = padded(planeWidth)
    private val paddedHeight = padded(planeHeight)

    /**
     * [chosen] hears the reference as soon as it is known (a failure after it develops that frame alone). [made]: each frame's pyramid already built as
     * it came ([pyramid] on the upload's context); the alignment closes them.
     */
    fun run(raws: Texture, made: List<List<Texture>>? = null, chosen: (Int) -> Unit = {}): Aligned {
        mark("merge: pyramids")
        val pyramids = made?.takeIf { it.size == frames.size } ?: frames.indices.map { pyramid(gpu, raws, it, frames[it], width, height, mark) }
        try {
            mark("merge: reference")
            val sharpness = (0 until minOf(3, frames.size)).map { sharpness(pyramids[it][0]) }
            val reference = sharpness.indices.maxBy { sharpness[it] }
            chosen(reference)
            val others = frames.indices.filter { it != reference }
            mark("merge: alignment")
            val (tilesX, tilesY) = grid(paddedWidth, paddedHeight, TILE, STRIDE)
            // Every other frame's finest shifts written straight into one texture (frame a's rows from a × tilesY), which the refinement reads
            gpu.texture(tilesX, maxOf(tilesY * others.size, 1), GLES30.GL_RGBA32F).use { shifts ->
                others.forEachIndexed { a, other -> align(pyramids[reference], pyramids[other], shifts, a * tilesY) }
                val grays = pyramids.map { it[0] }
                val flows = refine(grays, shifts, reference, others, tilesX, tilesY)
                try {
                    val level = meanLevel(grays[reference])
                    mark("merge: shifts read")
                    val values = gpu.read(shifts, 2)
                    val per = tilesX * tilesY * 2
                    val read = others.indices.map { a -> IntArray(per) { values[a * per + it].toInt() } }
                    return Aligned(reference, others, read, tilesX to tilesY, sharpness, flows, level)
                } catch (e: Throwable) {
                    flows.close()
                    throw e
                }
            }
        } finally {
            pyramids.flatten().forEach { it.close() }
        }
    }

    /** The mean squared Sobel gradient of the frame's (unpadded) gray: HDR+ takes the sharpest of the first frames as the reference. */
    private fun sharpness(gray: Texture): Double {
        val energy = gpu.texture(planeWidth, planeHeight, GLES30.GL_R32F)
        val rows = gpu.texture(1, planeHeight, GLES30.GL_R32F)
        try {
            gpu.run(Shaders.SOBEL, planeWidth, planeHeight, samplers = listOf(gray), images = listOf(energy)) {
                int("pad", PAD)
                ints("size", planeWidth, planeHeight)
            }
            gpu.runLines(Shaders.ROW_SUM, planeHeight, samplers = listOf(energy), images = listOf(rows)) {
                ints("size", planeWidth, planeHeight)
                ints("origin", 0, 0)
            }
            return gpu.read(rows, 1).sumOf { it.toDouble() } / (planeWidth.toDouble() * planeHeight)
        } finally {
            energy.close()
            rows.close()
        }
    }

    /** The mean of a frame's (unpadded) gray read inside its padded one: the Wronski merge's parameters follow the reference's SNR. */
    private fun meanLevel(gray: Texture): Double {
        val rows = gpu.texture(1, planeHeight, GLES30.GL_R32F)
        try {
            gpu.runLines(Shaders.ROW_SUM, planeHeight, samplers = listOf(gray), images = listOf(rows)) {
                ints("size", planeWidth, planeHeight)
                ints("origin", PAD, PAD)
            }
            return gpu.read(rows, 1).sumOf { it.toDouble() } / (planeWidth.toDouble() * planeHeight)
        } finally {
            rows.close()
        }
    }

    /** The alternate's shift for every finest tile, coarse to fine, written into [shifts] from row [row] on (shift y, shift x). */
    private fun align(reference: List<Texture>, alternate: List<Texture>, shifts: Texture, row: Int) {
        var coarse: Texture? = null
        var coarseGrid = 0 to 0
        for (index in LEVELS.indices.reversed()) {
            mark("merge: align level $index")
            val level = LEVELS[index]
            val factorUp = if (index + 1 < LEVELS.size) LEVELS[index + 1].factor else 1
            val r = reference[index]
            val (tilesX, tilesY) = grid(r.width, r.height, level.tile, level.stride)
            val out = if (index == 0) shifts else gpu.texture(tilesX, tilesY, GLES30.GL_RGBA32F)
            val prior = coarse ?: gpu.texture(1, 1, GLES30.GL_RGBA32F)
            try {
                gpu.runGroups(Shaders.ALIGN, tilesX, tilesY, samplers = listOf(r, alternate[index], prior), images = listOf(out)) {
                    ints("levelSize", r.width, r.height)
                    ints("tiles", tilesX, tilesY)
                    int("tile", level.tile)
                    int("stride", level.stride)
                    int("radius", level.radius)
                    int("l2", if (level.l2) 1 else 0)
                    int("subpixel", if (level.l2 && index > 0) 1 else 0)
                    int("hasPrior", if (coarse == null) 0 else 1)
                    ints("coarseTiles", coarseGrid.first, coarseGrid.second)
                    int("coarseTile", if (index + 1 < LEVELS.size) LEVELS[index + 1].tile else 1)
                    int("coarseStride", if (index + 1 < LEVELS.size) LEVELS[index + 1].stride else 1)
                    int("factorUp", factorUp)
                    int("outRow", if (index == 0) row else 0)
                }
            } finally {
                prior.close()
            }
            coarse = out.takeIf { index > 0 }
            coarseGrid = tilesX to tilesY
        }
    }

    /**
     * Every alternate's flow at sub-pixel precision for the Wronski merge ([Shaders.FLOW_REFINE] from [shifts], [ALIGN]'s whole-pixel ones) and how much
     * it varies around each tile ([Shaders.FLOW_SPAN]): [grays] are the frames' padded grays (their pyramids' finest levels). The result holds
     * [others]' tiles one frame under another, as [shifts] does: (flow y, flow x, variation, 0) in half-size pixels.
     */
    private fun refine(grays: List<Texture>, shifts: Texture, reference: Int, others: List<Int>, tilesX: Int, tilesY: Int): Texture {
        mark("merge: flow refinement")
        val refined = gpu.texture(tilesX, maxOf(tilesY * others.size, 1), GLES30.GL_RGBA32F)
        try {
            blur(gpu, grays[reference], FLOW_BLUR).use { blurredReference ->
                others.forEachIndexed { a, other ->
                    blur(gpu, grays[other], FLOW_BLUR).use { blurred ->
                        gpu.runGroups(Shaders.FLOW_REFINE, tilesX, tilesY, samplers = listOf(blurredReference, blurred, shifts), images = listOf(refined)) {
                            ints("tiles", tilesX, tilesY)
                            int("stride", STRIDE)
                            int("pad", PAD)
                            ints("planeSize", planeWidth, planeHeight)
                            int("row", a * tilesY)
                            float("noiseS", frames[reference].noiseS.toFloat())
                            float("noiseO", frames[reference].noiseO.toFloat())
                            float("damping", FLOW_DAMPING)
                        }
                    }
                }
            }
            val flows = gpu.texture(tilesX, refined.height, GLES30.GL_RGBA32F)
            try {
                gpu.run(Shaders.FLOW_SPAN, tilesX, refined.height, samplers = listOf(refined), images = listOf(flows)) {
                    ints("tiles", tilesX, tilesY)
                    int("frames", others.size)
                }
            } catch (e: Throwable) {
                flows.close()
                throw e
            }
            return flows
        } finally {
            refined.close()
        }
    }

    private fun grid(w: Int, h: Int, tile: Int, stride: Int) = ((w - tile) / stride + 1) to ((h - tile) / stride + 1)

    companion object {
        /** The frame's padded half-size gray and three coarser levels (Gaussian blur of σ = factor / 2, then the mean of factor × factor blocks). */
        fun pyramid(gpu: Gpu, raws: Texture, layer: Int, meta: FrameMeta, width: Int, height: Int, mark: (String) -> Unit = {}): List<Texture> {
            val planeWidth = width / 2
            val planeHeight = height / 2
            val paddedWidth = padded(planeWidth)
            val paddedHeight = padded(planeHeight)
            mark("merge: gray")
            val gray = gpu.texture(paddedWidth, paddedHeight, GLES30.GL_R32F)
            gpu.run(Shaders.GRAY_PAD, paddedWidth, paddedHeight, samplers = listOf(raws), images = listOf(gray)) {
                int("layer", layer)
                vec("black", *meta.black)
                float("range", meta.white - meta.black.average().toFloat())
                int("pad", PAD)
                ints("planeSize", planeWidth, planeHeight)
                ints("outSize", paddedWidth, paddedHeight)
            }
            val levels = mutableListOf(gray)
            mark("merge: pyramid levels")
            try {
                for (level in LEVELS.drop(1)) {
                    val below = levels.last()
                    val blurred = blur(gpu, below, 0.5 * level.factor)
                    val out = gpu.texture(below.width / level.factor, below.height / level.factor, GLES30.GL_R32F)
                    levels += out
                    blurred.use {
                        gpu.run(Shaders.DOWN_MEAN_SINGLE, out.width, out.height, samplers = listOf(it), images = listOf(out)) {
                            int("factor", level.factor)
                            int("luminance", 0)
                            ints("outSize", out.width, out.height)
                        }
                    }
                }
            } catch (e: Throwable) {
                // On the upload's context nothing else would close them
                levels.forEach { it.close() }
                throw e
            }
            return levels
        }

        private fun blur(gpu: Gpu, src: Texture, sigma: Double): Texture {
            val kernel = Stats.gaussianKernel(sigma)
            // The shaders' line holds 33 taps (as Developer.gauss checks)
            require(kernel.size <= 33) { "blur of σ $sigma too wide" }
            val across = gpu.texture(src.width, src.height, GLES30.GL_R32F)
            val out = across.use {
                gpu.runGroups(Shaders.gaussRows("r32f"), (src.width + 63) / 64, (src.height + 3) / 4, samplers = listOf(src), images = listOf(it)) {
                    ints("size", src.width, src.height)
                    int("taps", kernel.size)
                    floats("kernel", kernel.copyOf(33))
                }
                gpu.texture(src.width, src.height, GLES30.GL_R32F).also { out ->
                    try {
                        gpu.runGroups(Shaders.gaussColumns("r32f"), (src.width + 3) / 4, (src.height + 63) / 64, samplers = listOf(it), images = listOf(out)) {
                            ints("size", src.width, src.height)
                            int("taps", kernel.size)
                            floats("kernel", kernel.copyOf(33))
                        }
                    } catch (e: Throwable) {
                        out.close()
                        throw e
                    }
                }
            }
            return out
        }

        /** A plane padded by [PAD] on every side and further to a whole number of strides. */
        fun padded(plane: Int) = plane + 2 * PAD + Math.floorMod(-(plane + 2 * PAD), STRIDE)

        const val TILE = 16
        const val STRIDE = 8
        const val PAD = 8

        /** The grays' blur before the flow's sub-pixel steps (Lafenetre's implementation). */
        private const val FLOW_BLUR = 1.0

        /**
         * What the sensor's noise adds to each diagonal of a tile's Hessian in [Shaders.FLOW_REFINE] per unit of a sample's variance: the tile's
         * pixels times the blurred central difference's gain on white noise (its kernel's squared sum, the blur's row times the derivative's), a
         * quarter for the gray (the mean of four samples).
         */
        private val FLOW_DAMPING: Float = Stats.gaussianKernel(FLOW_BLUR).let { k ->
            val derivative = DoubleArray(k.size + 2) { 0.5 * k.getOrElse(it) { 0f } - 0.5 * k.getOrElse(it - 2) { 0f } }
            (TILE * TILE * derivative.sumOf { it * it } * k.sumOf { it.toDouble() * it } / 4).toFloat()
        }

        /** Coarse to fine as the prototype: (factor from the level below, tile, stride, search radius, distance); level 0 is the merge's grid. */
        private val LEVELS = listOf(Level(1, TILE, STRIDE, 1, false), Level(2, 16, 16, 4, true), Level(4, 16, 16, 4, true), Level(4, 8, 8, 4, true))
    }
}
