package sh.hnet.camera.processing

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * D54 (6 Dec 2026): the phone's photo placed onto ours locally. One scale and shift left it 4–30 px off ours over the picture (the hand turns the phone by
 * 0.1–2° and changes the perspective between the photo and the series), so the detail's tables paired our edges with the photo's flat places (soft edges,
 * texture lifted too much) and the curve's pairs mixed letters with paper. From the scale and shift ([Guided.place]) each tile's shift is measured by
 * phase correlation of the two pictures' structure – log gray minus its blur, over its local spread, alike in both renderings – coarse to fine at 1/8,
 * 1/4 and 1/2 of the full size; unsure tiles (flat, partly outside the photo, a weak peak) take their sure neighbors' median, and so do single wrong ones;
 * the shifts are smoothed and spread over the pixels bilinearly. The prototype's `phoneplace.field`, followed step by step.
 *
 * Coordinates: our full-size picture's X, Y (pixel i covers [i, i + 1)); the map gives the photo's full-size coordinates (its pixel j decoded at half
 * size covers [2j, 2j + 2)).
 */
internal object PhonePlace {
    /** A level: its [factor] from the full size, the correlation's [tile] (a power of two) and the tiles' [step]. */
    class Level(val factor: Int, val tile: Int, val step: Int)

    /** Coarse to fine; 1/2 without overlap (a quarter of the correlations, 0.1–0.6 px worse in the prototype). */
    val LEVELS = listOf(Level(8, 64, 32), Level(4, 64, 32), Level(2, 64, 64))

    /** The correlation's response (OpenCV's: the 5 × 5 sum around the peak of the normalized correlation) a tile's shift needs. */
    private const val MIN_RESPONSE = 0.15

    /** A tile's mean structure (log units, before the spread) under this is flat – sky, a wall: its shift is noise. */
    private const val MIN_ENERGY = 0.02f

    /** The share of a tile that must lie inside the photo. */
    private const val MIN_INSIDE = 0.95

    /** The spread's floor (log units): flat places' noise stays small instead of being blown up to texture. */
    private const val SPREAD_FLOOR = 0.05f

    /** A tile further than this (pixels of its level) from its 5 × 5 neighbors' median takes the median. */
    private const val OUTLIER = 1.5f

    /** A shift over this share of the tile isn't trusted. */
    private const val MAX_SHIFT = 0.25

    /** The structure's blur and the spread's: three box passes of these radii (σ about 4.5 and 8.5). */
    private const val BLUR_RADIUS = 4
    private const val SPREAD_RADIUS = 8

    /** A single-channel picture. */
    class Gray(val width: Int, val height: Int, val values: FloatArray)

    /**
     * The map from our full-size coordinates to the photo's: [x], [y] at the pixel centers of a [width] × [height] grid at 1/[factor] of our size;
     * [sure] of [tiles] measured at the finest level.
     */
    class Field(val width: Int, val height: Int, val factor: Int, val x: FloatArray, val y: FloatArray, val sure: Int, val tiles: Int) {
        /** The photo's full-size X at our full-size (X, Y), bilinear between the grid's centers, the edges held. */
        fun photoX(ourX: Double, ourY: Double): Double = sample(x, ourX, ourY)

        /** As [photoX], down. */
        fun photoY(ourX: Double, ourY: Double): Double = sample(y, ourX, ourY)

        private fun sample(values: FloatArray, ourX: Double, ourY: Double): Double =
            bilinear(values, width, height, ourX / factor - 0.5, ourY / factor - 0.5)

        /** Half the grid's resolution (each value the mean of 2 × 2: the map is smooth over a tile, 128 px at the finest level). */
        fun halved(): Field {
            if (width < 2 || height < 2) return this
            val w = width / 2
            val h = height / 2
            val hx = FloatArray(w * h)
            val hy = FloatArray(w * h)
            for (v in 0 until h) for (u in 0 until w) {
                val i = (2 * v) * width + 2 * u
                hx[v * w + u] = (x[i] + x[i + 1] + x[i + width] + x[i + width + 1]) / 4
                hy[v * w + u] = (y[i] + y[i + 1] + y[i + width] + y[i + width + 1]) / 4
            }
            return Field(w, h, factor * 2, hx, hy, sure, tiles)
        }
    }

    /**
     * The map, starting from photo X = [scale] · our X + [tx] (and Y with [ty]). [ours]: our gray at half size (0..255, sRGB-encoded); [photo]: the
     * photo's gray as decoded at half size (0..255). Null when the pictures are too small for a tile at any level.
     */
    fun field(ours: Gray, photo: Gray, scale: Double, tx: Double, ty: Double): Field? {
        var mx = FloatArray(0)
        var my = FloatArray(0)
        var mw = 0
        var mh = 0
        var previous = 0
        var sure = 0
        var tiles = 0
        for (level in LEVELS) {
            val f = level.factor
            val tile = level.tile
            val step = level.step
            val oursS = structure(reduce(ours, f / 2))
            val w = oursS.width
            val h = oursS.height
            // Too small for one tile at this level: the map stays the coarser level's (Kotlin's division truncates, so test before counting)
            if (h < tile || w < tile) continue
            val rows = (h - tile) / step + 1
            val cols = (w - tile) / step + 1
            // Each tile's mean structure before the spread (the energy picture goes before the photo's structure is made: the finest level is
            // 3 million pixels a picture)
            val tileEnergy = DoubleArray(rows * cols)
            oursS.energy!!.let { energy ->
                Stats.parallel(rows * cols) { t ->
                    val y0 = (t / cols) * step
                    val x0 = (t % cols) * step
                    var sum = 0.0
                    for (b in 0 until tile) for (a in 0 until tile) sum += energy[(y0 + b) * w + x0 + a]
                    tileEnergy[t] = sum / (tile * tile)
                }
            }
            oursS.energy = null
            val photoS = structure(reduce(photo, f / 2), energy = false)
            // The coarser level's map at this level's pixel centers (the first level: the start)
            val nx = FloatArray(w * h)
            val ny = FloatArray(w * h)
            if (previous == 0) {
                Stats.parallel(h) { v ->
                    for (u in 0 until w) {
                        nx[v * w + u] = (scale * ((u + 0.5) * f) + tx).toFloat()
                        ny[v * w + u] = (scale * ((v + 0.5) * f) + ty).toFloat()
                    }
                }
            } else {
                val pf = previous
                val px = mx
                val py = my
                val pw = mw
                val ph = mh
                Stats.parallel(h) { v ->
                    val sv = (v + 0.5) * f / pf - 0.5
                    for (u in 0 until w) {
                        val su = (u + 0.5) * f / pf - 0.5
                        nx[v * w + u] = bilinear(px, pw, ph, su, sv).toFloat()
                        ny[v * w + u] = bilinear(py, pw, ph, su, sv).toFloat()
                    }
                }
            }
            mx = nx
            my = ny
            mw = w
            mh = h
            // The photo's structure where the map says, and whether that is inside it (its level pixel j covers [j·f, (j + 1)·f))
            val warped = FloatArray(w * h)
            val inside = BooleanArray(w * h)
            Stats.parallel(h) { v ->
                for (u in 0 until w) {
                    val i = v * w + u
                    val px = nx[i] / f - 0.5f
                    val py = ny[i] / f - 0.5f
                    if (px >= 0 && px <= photoS.width - 1 && py >= 0 && py <= photoS.height - 1) {
                        inside[i] = true
                        warped[i] = bilinear(photoS.values, photoS.width, photoS.height, px.toDouble(), py.toDouble()).toFloat()
                    }
                }
            }
            val dx = FloatArray(rows * cols)
            val dy = FloatArray(rows * cols)
            val ok = BooleanArray(rows * cols)
            val window = hann(tile)
            Stats.parallel(rows * cols) { t ->
                val y0 = (t / cols) * step
                val x0 = (t % cols) * step
                var insideCount = 0
                for (b in 0 until tile) for (a in 0 until tile) if (inside[(y0 + b) * w + x0 + a]) insideCount++
                if (insideCount.toDouble() / (tile * tile) < MIN_INSIDE || tileEnergy[t] < MIN_ENERGY) return@parallel
                val shift = correlate(oursS.values, warped, w, x0, y0, tile, window)
                if (shift[2] >= MIN_RESPONSE && abs(shift[0]) < tile * MAX_SHIFT && abs(shift[1]) < tile * MAX_SHIFT) {
                    dx[t] = shift[0].toFloat()
                    dy[t] = shift[1].toFloat()
                    ok[t] = true
                }
            }
            sure = ok.count { it }
            tiles = ok.size
            fillUnsure(dx, dy, ok, cols, rows)
            val mdx = median(dx, cols, rows, 5)
            val mdy = median(dy, cols, rows, 5)
            for (t in dx.indices) {
                if (hypot(dx[t] - mdx[t], dy[t] - mdy[t]) > OUTLIER) {
                    dx[t] = mdx[t]
                    dy[t] = mdy[t]
                }
            }
            val sdx = smooth(median(dx, cols, rows, 3), cols, rows)
            val sdy = smooth(median(dy, cols, rows, 3), cols, rows)
            // Tile (i, j)'s center lies at level pixel index y0 + tile/2 − 0.5; each pixel's correction bilinear between the tiles' (the ends held).
            // The photo's structure seen d level pixels further on lies on ours: its point moves by d level pixels of the photo's, f · scale full ones
            Stats.parallel(h) { v ->
                val tv = ((v + 0.5 - tile / 2.0) / step).coerceIn(0.0, (rows - 1).toDouble())
                for (u in 0 until w) {
                    val tu = ((u + 0.5 - tile / 2.0) / step).coerceIn(0.0, (cols - 1).toDouble())
                    val i = v * w + u
                    nx[i] = (nx[i] + bilinear(sdx, cols, rows, tu, tv) * f * scale).toFloat()
                    ny[i] = (ny[i] + bilinear(sdy, cols, rows, tu, tv) * f * scale).toFloat()
                }
            }
            previous = f
        }
        // Too small for any level's tile: no map
        if (previous == 0) return null
        return Field(mw, mh, previous, mx, my, sure, tiles)
    }

    /** Box mean over [k] × [k] blocks (the size floored). */
    fun reduce(image: Gray, k: Int): Gray {
        if (k == 1) return image
        val w = image.width / k
        val h = image.height / k
        val out = FloatArray(w * h)
        Stats.parallel(h) { v ->
            for (u in 0 until w) {
                var sum = 0.0
                for (b in 0 until k) for (a in 0 until k) sum += image.values[(v * k + b) * image.width + u * k + a]
                out[v * w + u] = (sum / (k * k)).toFloat()
            }
        }
        return Gray(w, h, out)
    }

    /** A picture's structure ([values]) and its energy (|log − blur| before the spread; null when not asked for or let go). */
    class Structure(val width: Int, val height: Int, val values: FloatArray, var energy: FloatArray?)

    /**
     * Log gray minus its blur, over its local spread; and the plain |log − blur| (the energy) when [energy]. Three pictures' worth of memory at a time
     * (the finest level is 3 million pixels).
     */
    fun structure(gray: Gray, energy: Boolean = true): Structure {
        val n = gray.values.size
        val w = gray.width
        val h = gray.height
        val tmp = FloatArray(n)
        // d = log − blur(log), kept in [d]; the log itself only until then
        val d = FloatArray(n)
        Stats.parallel(h) { y -> for (i in y * w until (y + 1) * w) d[i] = ln(max(gray.values[i], 1f)) }
        val blurred = d.copyOf()
        box3(blurred, tmp, w, h, BLUR_RADIUS)
        Stats.parallel(h) { y ->
            for (i in y * w until (y + 1) * w) {
                d[i] -= blurred[i]
                // The spread: blur(d²) in the same array
                blurred[i] = d[i] * d[i]
            }
        }
        box3(blurred, tmp, w, h, SPREAD_RADIUS)
        Stats.parallel(h) { y ->
            for (i in y * w until (y + 1) * w) {
                blurred[i] = d[i] / (sqrt(max(blurred[i], 0f)) + SPREAD_FLOOR)
                d[i] = abs(d[i])
            }
        }
        return Structure(w, h, blurred, if (energy) d else null)
    }

    /** Three passes of a (2r + 1)² box mean (down the columns, then along the rows, each pass) of [values] in place ([tmp] its size), the edges held. */
    fun box3(values: FloatArray, tmp: FloatArray, width: Int, height: Int, radius: Int) {
        val blocks = (width + COLUMN_BLOCK - 1) / COLUMN_BLOCK
        repeat(3) {
            Stats.parallel(blocks) { b -> columns(values, tmp, width, height, radius, b * COLUMN_BLOCK, min((b + 1) * COLUMN_BLOCK, width)) }
            Stats.parallel(height) { y -> row(tmp, values, y * width, width, radius) }
        }
    }

    /** Columns per running-sum block of [box3]'s vertical pass (walked row by row: memory in order). */
    private const val COLUMN_BLOCK = 64

    /** The box mean down columns [x0] until [x1]: running sums carried row by row, the ends held. */
    private fun columns(src: FloatArray, dst: FloatArray, width: Int, height: Int, r: Int, x0: Int, x1: Int) {
        val n = x1 - x0
        val sum = DoubleArray(n)
        for (k in -r..r) {
            val o = k.coerceIn(0, height - 1) * width + x0
            for (c in 0 until n) sum[c] += src[o + c]
        }
        val norm = 1.0 / (2 * r + 1)
        for (y in 0 until height) {
            val o = y * width + x0
            for (c in 0 until n) dst[o + c] = (sum[c] * norm).toFloat()
            val add = (y + r + 1).coerceIn(0, height - 1) * width + x0
            val sub = (y - r).coerceIn(0, height - 1) * width + x0
            for (c in 0 until n) sum[c] += src[add + c] - src[sub + c]
        }
    }

    /** The box mean along a row of [n] values from [start], the ends held. */
    private fun row(src: FloatArray, dst: FloatArray, start: Int, n: Int, r: Int) {
        var sum = 0.0
        for (k in -r..r) sum += src[start + k.coerceIn(0, n - 1)]
        val norm = 1.0 / (2 * r + 1)
        for (i in 0 until n) {
            dst[start + i] = (sum * norm).toFloat()
            sum += src[start + (i + r + 1).coerceIn(0, n - 1)] - src[start + (i - r).coerceIn(0, n - 1)]
        }
    }

    /** Samples at index coordinates (x, y), the edges held (the prototype's `bilinear`). */
    fun bilinear(values: FloatArray, width: Int, height: Int, x: Double, y: Double): Double {
        val cx = x.coerceIn(0.0, (width - 1).toDouble())
        val cy = y.coerceIn(0.0, (height - 1).toDouble())
        val x0 = if (width > 1) min(floor(cx).toInt(), width - 2) else 0
        val y0 = if (height > 1) min(floor(cy).toInt(), height - 2) else 0
        val fx = (cx - x0).toFloat()
        val fy = (cy - y0).toFloat()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        return ((values[y0 * width + x0] * (1 - fx) + values[y0 * width + x1] * fx) * (1 - fy) +
            (values[y1 * width + x0] * (1 - fx) + values[y1 * width + x1] * fx) * fy).toDouble()
    }

    /** OpenCV's Hanning window along one side. */
    private fun hann(n: Int): DoubleArray = DoubleArray(n) { 0.5 * (1 - cos(2 * PI * it / (n - 1))) }

    /**
     * OpenCV's phaseCorrelate of our tile against the warped photo's (both [tile]² at ([x0], [y0]) of [width]-wide pictures): the shift (x, y) and the
     * response – the normalized cross-power spectrum back, OpenCV's 5 × 5 weighted centroid around its peak.
     */
    private fun correlate(a: FloatArray, b: FloatArray, width: Int, x0: Int, y0: Int, tile: Int, window: DoubleArray): DoubleArray {
        val n = tile
        val ar = DoubleArray(n * n)
        val ai = DoubleArray(n * n)
        val br = DoubleArray(n * n)
        val bi = DoubleArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            val wgt = window[y] * window[x]
            ar[y * n + x] = a[(y0 + y) * width + x0 + x] * wgt
            br[y * n + x] = b[(y0 + y) * width + x0 + x] * wgt
        }
        Guided.Fft.transform2d(ar, ai, n, inverse = false)
        Guided.Fft.transform2d(br, bi, n, inverse = false)
        for (i in 0 until n * n) {
            // a · conj(b), normalized
            val cr = ar[i] * br[i] + ai[i] * bi[i]
            val ci = ai[i] * br[i] - ar[i] * bi[i]
            val mag = sqrt(cr * cr + ci * ci) + 1e-12
            ar[i] = cr / mag
            ai[i] = ci / mag
        }
        Guided.Fft.transform2d(ar, ai, n, inverse = true)
        var peak = 0
        for (i in 1 until n * n) if (ar[i] > ar[peak]) peak = i
        // In the quadrant-shifted square: the peak at q, the 5 × 5 around it within the square
        val half = n / 2
        val qy = (peak / n + half) % n
        val qx = (peak % n + half) % n
        var total = 0.0
        var sy = 0.0
        var sx = 0.0
        for (y in max(qy - 2, 0) until min(qy + 3, n)) for (x in max(qx - 2, 0) until min(qx + 3, n)) {
            val c = ar[((y + half) % n) * n + (x + half) % n]
            total += c
            sy += y * c
            sx += x * c
        }
        val cy = if (total != 0.0) sy / total else qy.toDouble()
        val cx = if (total != 0.0) sx / total else qx.toDouble()
        return doubleArrayOf(half - cx, half - cy, total)
    }

    /** Unsure tiles take the median of their sure 3 × 3 neighbors, repeatedly until every tile has one (none sure: zero). */
    private fun fillUnsure(dx: FloatArray, dy: FloatArray, ok: BooleanArray, w: Int, h: Int) {
        if (ok.none { it }) {
            dx.fill(0f)
            dy.fill(0f)
            return
        }
        val sure = ok.copyOf()
        while (!sure.all { it }) {
            val nx = dx.copyOf()
            val ny = dy.copyOf()
            val next = sure.copyOf()
            for (i in 0 until h) for (j in 0 until w) {
                if (sure[i * w + j]) continue
                val xs = ArrayList<Float>()
                val ys = ArrayList<Float>()
                for (a in max(i - 1, 0)..min(i + 1, h - 1)) for (b in max(j - 1, 0)..min(j + 1, w - 1)) {
                    if (sure[a * w + b]) {
                        xs += dx[a * w + b]
                        ys += dy[a * w + b]
                    }
                }
                if (xs.isNotEmpty()) {
                    nx[i * w + j] = medianOf(xs.toFloatArray())
                    ny[i * w + j] = medianOf(ys.toFloatArray())
                    next[i * w + j] = true
                }
            }
            nx.copyInto(dx)
            ny.copyInto(dy)
            next.copyInto(sure)
        }
    }

    /** The median over [size] × [size] neighbors, the edges held. */
    private fun median(v: FloatArray, w: Int, h: Int, size: Int): FloatArray {
        val r = size / 2
        val out = FloatArray(v.size)
        val window = FloatArray(size * size)
        for (i in 0 until h) for (j in 0 until w) {
            var k = 0
            for (a in i - r..i + r) for (b in j - r..j + r) window[k++] = v[a.coerceIn(0, h - 1) * w + b.coerceIn(0, w - 1)]
            out[i * w + j] = medianOf(window)
        }
        return out
    }

    /** NumPy's median: the middle value, or the mean of the two middle ones. */
    private fun medianOf(values: FloatArray): Float {
        val s = values.sortedArray()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else ((s[n / 2 - 1].toDouble() + s[n / 2]) / 2).toFloat()
    }

    /** A 3 × 3 Gaussian (σ 0.8), down the columns then along the rows, the edges held. */
    private fun smooth(v: FloatArray, w: Int, h: Int): FloatArray {
        val g = DoubleArray(3) { exp(-0.5 * ((it - 1) / 0.8) * ((it - 1) / 0.8)) }.let { k -> DoubleArray(3) { k[it] / k.sum() } }
        val down = DoubleArray(v.size)
        for (i in 0 until h) for (j in 0 until w) {
            var s = 0.0
            for (k in -1..1) s += g[k + 1] * v[(i + k).coerceIn(0, h - 1) * w + j]
            down[i * w + j] = s
        }
        val out = FloatArray(v.size)
        for (i in 0 until h) for (j in 0 until w) {
            var s = 0.0
            for (k in -1..1) s += g[k + 1] * down[i * w + (j + k).coerceIn(0, w - 1)]
            out[i * w + j] = s.toFloat()
        }
        return out
    }
}
