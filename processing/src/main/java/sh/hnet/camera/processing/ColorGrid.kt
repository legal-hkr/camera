package sh.hnet.camera.processing

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The phone's colors place by place: a grid of affine color corrections over (row, column, lightness, hue) fitted per photo, in Oklab, from our colored
 * picture (after the global table and the leftover light) to the phone's photo placed on it, both at a quarter of the size; applied by
 * [Shaders.COLOR_GRID]. The global table gives one output color per input color, while the phone renders the same color differently in different places
 * (a clock's colors came out dull). A grid steered by lightness alone once took a red book's transform from its surroundings: a hue dimension (6
 * sectors and a near-gray bin, soft by angle and chroma) keeps colors of one lightness in one place apart.
 *
 * Robust to misplacing and motion: each sample weighs by how surely the two pictures show the same structure (in either of them), nothing from
 * clipped places, little on strong edges, Cauchy-reweighted twice; each cell shrinks toward no change by how few samples it has, is smoothed with its
 * neighbors by their samples, and trusts the result by its own samples; the correction applied is capped and fades toward the photo's frame edge.
 *
 * The prototype's `colorgrid.py`. Oklab: Björn Ottosson (2020), public domain / MIT.
 */
internal object ColorGrid {
    const val CELLS = 32
    const val L_BINS = 4
    const val HUES = 6
    const val NEUTRAL_CHROMA = 0.04f
    const val CAP = 0.08f
    private const val PRIOR = 40.0
    private const val SMOOTH = 1.0
    /**
     * A cell trusts its correction by its own samples, own / (own + this): one with none (a passer-by right before the lens, whose places disagree with
     * the phone's pavement) stays as it is instead of taking its neighbors' (which lightened him toward the pavement as a cell-shaped patch).
     */
    private const val OWN_TRUST = 20.0
    private const val CAUCHY = 0.03
    private const val ITERATIONS = 2
    private const val EDGE = 0.04
    private const val BINS = HUES + 1

    /** [coefficients]: per cell (row [gy], column [gx], lightness bin, hue bin) the 4 × 3 transform [L a b 1] → [L a b], row by row. */
    class Grid(val gy: Int, val gx: Int, val coefficients: FloatArray)

    private val M1 = arrayOf(
        doubleArrayOf(0.4122214708, 0.5363325363, 0.0514459929),
        doubleArrayOf(0.2119034982, 0.6806995451, 0.1073969566),
        doubleArrayOf(0.0883024619, 0.2817188376, 0.6299787005),
    )
    private val M2 = arrayOf(
        doubleArrayOf(0.2104542553, 0.7936177850, -0.0040720468),
        doubleArrayOf(1.9779984951, -2.4285922050, 0.4505937099),
        doubleArrayOf(0.0259040371, 0.7827717662, -0.8086757660),
    )

    /** At least 2 cells along each side (a picture of an extreme shape would give 1, and no cell to blend with). */
    fun shape(w: Int, h: Int): Pair<Int, Int> = (CELLS * h / max(h, w) + 1).coerceAtLeast(2) to (CELLS * w / max(h, w) + 1).coerceAtLeast(2)

    /** Display sRGB (three values a pixel) to Oklab (in single precision: two of them for a quarter-size picture are 19 MB, not 38). */
    fun oklab(rgb: FloatArray): FloatArray {
        val n = rgb.size / 3
        val out = FloatArray(n * 3)
        Stats.parallel((n + 4095) / 4096) { block ->
            val lin = DoubleArray(3)
            val lms = DoubleArray(3)
            for (i in block * 4096 until min(n, (block + 1) * 4096)) {
                for (c in 0 until 3) lin[c] = linear(rgb[i * 3 + c].coerceIn(0f, 1f).toDouble())
                for (r in 0 until 3) lms[r] = cbrt(max(M1[r][0] * lin[0] + M1[r][1] * lin[1] + M1[r][2] * lin[2], 0.0))
                for (r in 0 until 3) out[i * 3 + r] = (M2[r][0] * lms[0] + M2[r][1] * lms[1] + M2[r][2] * lms[2]).toFloat()
            }
        }
        return out
    }

    private fun linear(e: Double): Double = if (e <= 0.04045) e / 12.92 else ((e + 0.055) / 1.055).pow(2.4)

    /**
     * The grid from [ours] to [phone] (display sRGB, [w] × [h], three values a pixel) with each sample's [weight] (the frame and the structure's
     * agreement).
     */
    fun fit(ours: FloatArray, phone: FloatArray, weight: FloatArray, w: Int, h: Int): Grid {
        val (gy, gx) = shape(w, h)
        val cells = gy * gx * L_BINS * BINS
        val lo = oklab(ours)
        val lp = oklab(phone)
        // Samples: nothing where either picture is clipped; little on strong edges (half a pixel's misplacing is a big color error there)
        val base = DoubleArray(w * h)
        Stats.parallel(h) { y ->
            for (x in 0 until w) {
                val i = y * w + x
                fun l(xx: Int, yy: Int): Double = lo[(reflect(yy, h) * w + reflect(xx, w)) * 3].toDouble()
                val dx = (l(x + 1, y - 1) - l(x - 1, y - 1) + 2 * (l(x + 1, y) - l(x - 1, y)) + l(x + 1, y + 1) - l(x - 1, y + 1)) / 8
                val dy = (l(x - 1, y + 1) - l(x - 1, y - 1) + 2 * (l(x, y + 1) - l(x, y - 1)) + l(x + 1, y + 1) - l(x + 1, y - 1)) / 8
                val g = hypot(dx, dy)
                val clipped = maxOf(ours[i * 3], ours[i * 3 + 1], ours[i * 3 + 2]) >= 0.98f || maxOf(phone[i * 3], phone[i * 3 + 1], phone[i * 3 + 2]) >= 0.98f
                base[i] = if (clipped) 0.0 else weight[i] / (1 + (g / EDGE) * (g / EDGE))
            }
        }
        val identity = DoubleArray(12).also { it[0] = 1.0; it[4] = 1.0; it[8] = 1.0 }
        var a = DoubleArray(cells * 12) { identity[it % 12] }
        val robust = DoubleArray(w * h) { 1.0 }
        // The normal equations' rows spread over the cores, each band its own sums (10 of X'X's 16 and X'Y's 12 a cell: about 4 MB a band, at most four: the Java heap is shared with the rest of the development)
        val bands = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val parts = Array(bands) { DoubleArray(cells * 22) }
        for (it in 0..ITERATIONS) {
            if (it > 0) {
                // Cauchy reweighting by the residual under the current fit
                val current = a
                Stats.parallel(h) { y ->
                    val idx = IntArray(24)
                    val wts = DoubleArray(24)
                    for (x in 0 until w) {
                        val i = y * w + x
                        val r = residual(lo, lp, current, i, x, y, w, h, gy, gx, idx, wts) / CAUCHY
                        robust[i] = 1 / (1 + r * r)
                    }
                }
            }
            for (part in parts) part.fill(0.0)
            Stats.parallel(bands) { band ->
                val sums = parts[band]
                val idx = IntArray(24)
                val wts = DoubleArray(24)
                for (y in band * h / bands until (band + 1) * h / bands) for (x in 0 until w) {
                    val i = y * w + x
                    val wp = base[i] * robust[i]
                    if (wp <= 0.0) continue
                    val count = corners(lo, i, x, y, w, h, gy, gx, idx, wts)
                    val l = lo[i * 3]; val aa = lo[i * 3 + 1]; val bb = lo[i * 3 + 2]
                    val pl = lp[i * 3]; val pa = lp[i * 3 + 1]; val pb = lp[i * 3 + 2]
                    for (k in 0 until count) {
                        val ww = wp * wts[k]
                        if (ww <= 1e-7) continue
                        val o = idx[k] * 22
                        sums[o] += ww * l * l; sums[o + 1] += ww * l * aa; sums[o + 2] += ww * l * bb; sums[o + 3] += ww * l
                        sums[o + 4] += ww * aa * aa; sums[o + 5] += ww * aa * bb; sums[o + 6] += ww * aa
                        sums[o + 7] += ww * bb * bb; sums[o + 8] += ww * bb; sums[o + 9] += ww
                        sums[o + 10] += ww * l * pl; sums[o + 11] += ww * l * pa; sums[o + 12] += ww * l * pb
                        sums[o + 13] += ww * aa * pl; sums[o + 14] += ww * aa * pa; sums[o + 15] += ww * aa * pb
                        sums[o + 16] += ww * bb * pl; sums[o + 17] += ww * bb * pa; sums[o + 18] += ww * bb * pb
                        sums[o + 19] += ww * pl; sums[o + 20] += ww * pa; sums[o + 21] += ww * pb
                    }
                }
            }
            val s = parts[0]
            for (b in 1 until bands) for (j in s.indices) s[j] += parts[b][j]
            // Neighbors' statistics, weighted by their samples (a cell with plenty keeps its own)
            val n = DoubleArray(cells) { s[it * 22 + 9] }  // the cells' own samples, before the smoothing
            val blurred = blurCells(s, gy, gx, L_BINS * BINS * 22)
            for (c in 0 until cells) {
                val own = n[c] / (n[c] + PRIOR)
                for (j in 0 until 22) s[c * 22 + j] = own * s[c * 22 + j] + (1 - own) * blurred[c * 22 + j]
            }
            // Shrinking toward no change by PRIOR pseudo-samples with the cell's own spread
            val next = DoubleArray(cells * 12)
            val m = Array(4) { DoubleArray(4) }
            val r = Array(4) { DoubleArray(3) }
            for (c in 0 until cells) {
                val o = c * 22
                val count = s[o + 9]
                if (count <= 1e-6) {
                    System.arraycopy(identity, 0, next, c * 12, 12)
                    continue
                }
                val xtx = arrayOf(
                    doubleArrayOf(s[o], s[o + 1], s[o + 2], s[o + 3]),
                    doubleArrayOf(s[o + 1], s[o + 4], s[o + 5], s[o + 6]),
                    doubleArrayOf(s[o + 2], s[o + 5], s[o + 7], s[o + 8]),
                    doubleArrayOf(s[o + 3], s[o + 6], s[o + 8], s[o + 9]),
                )
                val scale = PRIOR / max(count, 1e-9)
                for (p in 0 until 4) {
                    for (q in 0 until 4) m[p][q] = xtx[p][q] * (1 + scale) + if (p == q) 1e-6 else 0.0
                    for (q in 0 until 3) r[p][q] = s[o + 10 + p * 3 + q] + scale * xtx[p][q]
                }
                val solved = solve(m, r)
                val trust = if (OWN_TRUST > 0) n[c] / (n[c] + OWN_TRUST) else 1.0
                for (p in 0 until 4) for (q in 0 until 3) {
                    val id = identity[p * 3 + q]
                    next[c * 12 + p * 3 + q] = id + trust * ((solved?.get(p)?.get(q) ?: id) - id)
                }
            }
            a = next
        }
        return Grid(gy, gx, FloatArray(a.size) { a[it].toFloat() })
    }

    private fun reflect(v: Int, n: Int): Int = when {
        n == 1 -> 0
        v < 0 -> -v
        v >= n -> 2 * n - 2 - v
        else -> v
    }

    /** Pixel [i]'s 24 cells (4 places × 2 lightness bins × 3 hue bins) and their weights; returns how many. */
    private fun corners(lab: FloatArray, i: Int, x: Int, y: Int, w: Int, h: Int, gy: Int, gx: Int, idx: IntArray, wts: DoubleArray): Int {
        val fy = ((y + 0.5f) / h * (gy - 1)).toDouble()
        val fx = ((x + 0.5f) / w * (gx - 1)).toDouble()
        val y0 = floor(fy).toInt().coerceIn(0, gy - 2)
        val x0 = floor(fx).toInt().coerceIn(0, gx - 2)
        val ty = fy - y0
        val tx = fx - x0
        val lv = lab[i * 3].toDouble().coerceIn(0.0, 1.0) * (L_BINS - 1)
        val l0 = floor(lv).toInt().coerceIn(0, L_BINS - 2)
        val tl = lv - l0
        val a = lab[i * 3 + 1].toDouble()
        val b = lab[i * 3 + 2].toDouble()
        val gray = (1 - hypot(a, b) / NEUTRAL_CHROMA).coerceIn(0.0, 1.0)
        val hv = ((atan2(b, a) / (2 * PI)) % 1.0 + 1.0) % 1.0 * HUES
        val h0 = floor(hv).toInt() % HUES
        val th = hv - floor(hv)
        var k = 0
        for (dy in 0..1) for (dx in 0..1) {
            val ws = (if (dy == 0) 1 - ty else ty) * (if (dx == 0) 1 - tx else tx)
            val place = (y0 + dy) * gx + x0 + dx
            for (dl in 0..1) {
                val wl = if (dl == 0) 1 - tl else tl
                val lb = l0 + dl
                for (hb in 0..2) {
                    val (bin, wh) = when (hb) {
                        0 -> h0 to (1 - gray) * (1 - th)
                        1 -> (h0 + 1) % HUES to (1 - gray) * th
                        else -> HUES to gray
                    }
                    idx[k] = (place * L_BINS + lb) * BINS + bin
                    wts[k] = ws * wl * wh
                    k++
                }
            }
        }
        return k
    }

    /** How far pixel [i] of [lab] through the grid's transforms [a] (blended over its 24 cells) lands from [target] (Oklab distance). */
    private fun residual(lab: FloatArray, target: FloatArray, a: DoubleArray, i: Int, x: Int, y: Int, w: Int, h: Int, gy: Int, gx: Int, idx: IntArray, wts: DoubleArray): Double {
        val count = corners(lab, i, x, y, w, h, gy, gx, idx, wts)
        val l = lab[i * 3].toDouble(); val aa = lab[i * 3 + 1].toDouble(); val bb = lab[i * 3 + 2].toDouble()
        var r = 0.0
        for (c in 0 until 3) {
            var v = 0.0
            for (k in 0 until count) {
                val o = idx[k] * 12
                v += wts[k] * (l * a[o + c] + aa * a[o + 3 + c] + bb * a[o + 6 + c] + a[o + 9 + c])
            }
            val d = v - target[i * 3 + c]
            r += d * d
        }
        return sqrt(r)
    }

    /** A Gaussian of σ [SMOOTH] cells over the grid's rows and columns (SciPy's `gaussian_filter`: radius 4σ, nearest edges) of [per] values a place. */
    private fun blurCells(values: DoubleArray, gy: Int, gx: Int, per: Int): DoubleArray {
        val radius = (4 * SMOOTH + 0.5).toInt()
        val kernel = DoubleArray(2 * radius + 1) { exp(-0.5 * ((it - radius) / SMOOTH).pow(2)) }
        val sum = kernel.sum()
        for (k in kernel.indices) kernel[k] /= sum
        val rows = DoubleArray(values.size)
        for (y in 0 until gy) for (x in 0 until gx) for (k in kernel.indices) {
            val xx = (x + k - radius).coerceIn(0, gx - 1)
            val to = (y * gx + x) * per
            val from = (y * gx + xx) * per
            for (j in 0 until per) rows[to + j] += kernel[k] * values[from + j]
        }
        val out = DoubleArray(values.size)
        for (y in 0 until gy) for (x in 0 until gx) for (k in kernel.indices) {
            val yy = (y + k - radius).coerceIn(0, gy - 1)
            val to = (y * gx + x) * per
            val from = (yy * gx + x) * per
            for (j in 0 until per) out[to + j] += kernel[k] * rows[from + j]
        }
        return out
    }

    /** Gaussian elimination with partial pivoting (as LAPACK's LU for a 4 × 4); null when singular. */
    private fun solve(m: Array<DoubleArray>, r: Array<DoubleArray>): Array<DoubleArray>? {
        val n = m.size
        val a = Array(n) { m[it].copyOf() }
        val b = Array(n) { r[it].copyOf() }
        for (col in 0 until n) {
            var pivot = col
            for (row in col + 1 until n) if (kotlin.math.abs(a[row][col]) > kotlin.math.abs(a[pivot][col])) pivot = row
            if (kotlin.math.abs(a[pivot][col]) < 1e-300) return null
            if (pivot != col) {
                a[col] = a[pivot].also { a[pivot] = a[col] }
                b[col] = b[pivot].also { b[pivot] = b[col] }
            }
            for (row in col + 1 until n) {
                val f = a[row][col] / a[col][col]
                for (k in col until n) a[row][k] -= f * a[col][k]
                for (k in b[row].indices) b[row][k] -= f * b[col][k]
            }
        }
        val x = Array(n) { DoubleArray(b[0].size) }
        for (row in n - 1 downTo 0) for (c in b[0].indices) {
            var v = b[row][c]
            for (k in row + 1 until n) v -= a[row][k] * x[k][c]
            x[row][c] = v / a[row][row]
        }
        return x
    }
}
