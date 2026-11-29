package sh.hnet.camera.processing

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The phone's own photo of the same moment (D39 A, 28 Nov 2026: its colors and light are the owner's reference, the merged series gives the detail):
 * sRGB 0..1, row by row, [width] × [height] (a quarter of the photo's size is enough), lying as the sensor does (the camera told no turn). [zoom]: how
 * much narrower than the developed picture the photo is expected to be (the zoom over the raw frames' lens; the phone's own photo is a little narrower
 * still – 14.6 % at 1× on the Pixel – which the search finds).
 */
class GuideImage(val width: Int, val height: Int, val rgb: FloatArray, val zoom: Double = 1.0, val subsample: Int = 4) {
    companion object {
        /**
         * From a decoded picture's RGBA bytes (8 bits a channel, row by row, as `Bitmap.copyPixelsToBuffer` gives an ARGB_8888 bitmap: its values as
         * stored, in the picture's own color space), [subsample] the decoder's reduction.
         */
        fun fromRgba(bytes: ByteArray, width: Int, height: Int, zoom: Double = 1.0, subsample: Int = 4): GuideImage {
            val rgb = FloatArray(width * height * 3)
            for (i in 0 until width * height) {
                rgb[i * 3] = (bytes[i * 4].toInt() and 0xff) / 255f
                rgb[i * 3 + 1] = (bytes[i * 4 + 1].toInt() and 0xff) / 255f
                rgb[i * 3 + 2] = (bytes[i * 4 + 2].toInt() and 0xff) / 255f
            }
            return GuideImage(width, height, rgb, zoom, subsample)
        }
    }
}

/**
 * The computer prototype's `guided.py` (two stages) on the small copies: our developed picture (an eighth of its size) and the phone's photo moved
 * onto it give a global color table (each color its own mapping, so a red book stays red), a bilateral grid of the lightness (place × brightness:
 * the phone's local light), the places where both show the same thing (elsewhere – a person who moved, the border outside the phone's narrower frame –
 * one affine transform of the whole picture) – everything [Shaders.GUIDE_APPLY] needs at full size.
 */
internal object Guided {
    const val LUT = 17
    /** The light grid's cells along the longer side (D43 A: 48, about 80 px of the full picture, so a lamp's shadows take the phone's lightness too). */
    const val CELLS = 48
    const val BINS = 8
    const val DETAIL_RADIUS = 6
    const val DETAIL_EPS = 1e-3f
    private val LUMA = doubleArrayOf(0.2126, 0.7152, 0.0722)

    /**
     * [lut] LUT³ × 3 (r outermost), [light] (gain, offset) per (row cell, column cell, brightness bin) – [gy] × [gx] × [BINS], [sure] [width] × [height]
     * (the small copy's size) 0..1, [safe] the whole picture's affine transform (4 rows of 3: r, g, b, 1 → r, g, b).
     */
    class Fit(val lut: FloatArray, val light: FloatArray, val gy: Int, val gx: Int, val sure: FloatArray, val width: Int, val height: Int, val safe: DoubleArray, val scale: Double, val score: Double)

    /** [ours] the developed picture's small copy (RGB, [w] × [h]) – null when the phone's photo can't be matched to it. */
    fun fit(ours: FloatArray, w: Int, h: Int, fullWidth: Int, fullHeight: Int, guide: GuideImage): Fit? {
        val placed = Registration.place(ours, w, h, fullWidth, fullHeight, guide) ?: return null
        val phone = placed.rgb
        // Inside the phone's frame (shrunk by 2 small pixels, as the prototype's 5 × 5 erosion) and showing the same thing
        val inside = erode(placed.inside, w, h, 2)
        val valid = FloatArray(w * h) { if (inside[it]) 1f else 0f }
        val agree = agreement(ours, phone, valid, w, h)
        for (i in valid.indices) valid[i] *= agree[i]
        val safe = globalAffine(ours, phone, valid, 0.3f)
        val lut = fitLut(ours, phone, valid, safe)
        val colored = applyLut(ours, lut)
        val (light, gy, gx) = fitLight(colored, phone, valid, w, h)
        val blurred = Stats.blur(valid, w, h, 3.0)
        val sure = FloatArray(w * h) { ((blurred[it] - 0.2f) / 0.5f).coerceIn(0f, 1f) }
        return Fit(lut, light, gy, gx, sure, w, h, safe, placed.scale, placed.score)
    }

    private fun luma(rgb: FloatArray, i: Int) = LUMA[0] * rgb[i * 3] + LUMA[1] * rgb[i * 3 + 1] + LUMA[2] * rgb[i * 3 + 2]

    /** A mask shrunk by [r] pixels (a (2r+1)² minimum; outside the picture counts as inside, as OpenCV's erosion's border). */
    private fun erode(mask: BooleanArray, w: Int, h: Int, r: Int): BooleanArray = BooleanArray(w * h) { i ->
        val y = i / w
        val x = i % w
        var ok = true
        for (dy in -r..r) for (dx in -r..r) {
            val yy = y + dy
            val xx = x + dx
            if (yy in 0 until h && xx in 0 until w && !mask[yy * w + xx]) ok = false
        }
        ok
    }

    /** OpenCV's normalized box filter (mirrored borders, reflect 101). */
    private fun box(values: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val across = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0.0
            for (k in -r..r) s += values[y * w + Stats.reflect(x + k, w)]
            across[y * w + x] = (s / (2 * r + 1)).toFloat()
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0.0
            for (k in -r..r) s += across[Stats.reflect(y + k, h) * w + x]
            out[y * w + x] = (s / (2 * r + 1)).toFloat()
        }
        return out
    }

    /** The prototype's `agreement`: the local structure correlated, and the lightness close once the whole picture's lightness is matched. */
    private fun agreement(ours: FloatArray, phone: FloatArray, valid: FloatArray, w: Int, h: Int): FloatArray {
        val n = w * h
        val lo = FloatArray(n) { luma(ours, it).toFloat() }
        val lp = FloatArray(n) { luma(phone, it).toFloat() }
        val inside = (0 until n).filter { valid[it] > 0.5f }
        if (inside.size < 16) return FloatArray(n)
        val vo = FloatArray(inside.size) { lo[inside[it]] }
        val vp = FloatArray(inside.size) { lp[inside[it]] }
        val qo = doubleArrayOf(Stats.percentile(vo, 25.0), Stats.percentile(vo, 75.0))
        val qp = doubleArrayOf(Stats.percentile(vp, 25.0), Stats.percentile(vp, 75.0))
        val slope = (qp[1] - qp[0]) / max(qo[1] - qo[0], 1e-3)
        val mo0 = Stats.percentile(vo, 50.0)
        val mp0 = Stats.percentile(vp, 50.0)
        val matched = FloatArray(n) { ((lo[it] - mo0) * slope + mp0).toFloat() }
        val mo = box(matched, w, h, 3)
        val mp = box(lp, w, h, 3)
        val moo = box(FloatArray(n) { matched[it] * matched[it] }, w, h, 3)
        val mpp = box(FloatArray(n) { lp[it] * lp[it] }, w, h, 3)
        val mop = box(FloatArray(n) { matched[it] * lp[it] }, w, h, 3)
        return FloatArray(n) { i ->
            val co = moo[i] - mo[i] * mo[i]
            val cp = mpp[i] - mp[i] * mp[i]
            val ncc = (mop[i] - mo[i] * mp[i]) / sqrt(max(co * cp, 1e-8f))
            val structured = ((sqrt(max(min(co, cp), 0f)) - 0.01f) / 0.02f).coerceIn(0f, 1f)
            val same = 1 - structured * (1 - ((ncc - 0.3f) / 0.4f).coerceIn(0f, 1f))
            val d = (mo[i] - mp[i]) / 0.12f
            same * exp(-d * d)
        }
    }

    /** Weighted least squares of [rgb, 1] → rgb over the places weighed above [threshold] (√weight per row, as the prototype's lstsq). */
    private fun globalAffine(ours: FloatArray, phone: FloatArray, valid: FloatArray, threshold: Float): DoubleArray {
        val a = Array(4) { DoubleArray(4) }
        val b = Array(4) { DoubleArray(3) }
        for (i in valid.indices) {
            val wt = valid[i].toDouble()
            if (valid[i] <= threshold) continue
            val x = doubleArrayOf(ours[i * 3].toDouble(), ours[i * 3 + 1].toDouble(), ours[i * 3 + 2].toDouble(), 1.0)
            for (r in 0 until 4) {
                for (c in 0 until 4) a[r][c] += wt * x[r] * x[c]
                for (c in 0 until 3) b[r][c] += wt * x[r] * phone[i * 3 + c]
            }
        }
        val solved = solve(a, b) ?: return doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0)
        return DoubleArray(12) { solved[it / 3][it % 3] }
    }

    /** The prototype's `fit_lut`: each node the weighted mean of the phone's colors around it, leaning on the affine transform where few colors are. */
    private fun fitLut(ours: FloatArray, phone: FloatArray, valid: FloatArray, safe: DoubleArray, priorWeight: Double = 200.0): FloatArray {
        val s = LUT
        val num = DoubleArray(s * s * s * 3)
        val den = DoubleArray(s * s * s)
        // The table's own affine prior: fitted where the weight is above 0.05 (the prototype's), not the 0.3 of the safe transform
        val prior = globalAffine(ours, phone, valid, 0.05f)
        for (i in valid.indices) {
            val w = valid[i].toDouble()
            if (valid[i] <= 0.05f) continue
            val pos = DoubleArray(3) { ours[i * 3 + it].toDouble().coerceIn(0.0, 1.0) * (s - 1) }
            val i0 = IntArray(3) { floor(pos[it]).toInt() }
            val f = DoubleArray(3) { pos[it] - i0[it] }
            for (d in 0 until 8) {
                val o = intArrayOf((d shr 2) and 1, (d shr 1) and 1, d and 1)
                val idx = IntArray(3) { min(i0[it] + o[it], s - 1) }
                var wt = w
                for (k in 0 until 3) wt *= if (o[k] == 1) f[k] else 1 - f[k]
                val node = (idx[0] * s + idx[1]) * s + idx[2]
                den[node] += wt
                for (c in 0 until 3) num[node * 3 + c] += wt * phone[i * 3 + c]
            }
        }
        val lut = DoubleArray(s * s * s * 3)
        for (r in 0 until s) for (g in 0 until s) for (b in 0 until s) {
            val node = (r * s + g) * s + b
            val x = doubleArrayOf(r / (s - 1.0), g / (s - 1.0), b / (s - 1.0), 1.0)
            for (c in 0 until 3) {
                var p = 0.0
                for (k in 0 until 4) p += x[k] * prior[k * 3 + c]
                lut[node * 3 + c] = (num[node * 3 + c] + priorWeight * p) / (den[node] + priorWeight)
            }
        }
        // A little smoothing between neighbouring colors (5 taps, σ 0.7, edges repeated – the prototype's cv2_blur_axis)
        var out = lut
        for (axis in 0 until 3) out = blurAxis(out, intArrayOf(s, s, s), 3, axis, 0.7)
        return FloatArray(out.size) { out[it].toFloat() }
    }

    /** The table on an RGB picture (trilinear between the nodes). */
    fun applyLut(rgb: FloatArray, lut: FloatArray): FloatArray {
        val s = LUT
        val n = rgb.size / 3
        val out = FloatArray(rgb.size)
        for (i in 0 until n) {
            val pos = FloatArray(3) { rgb[i * 3 + it].coerceIn(0f, 1f) * (s - 1) }
            val i0 = IntArray(3) { floor(pos[it]).toInt() }
            val f = FloatArray(3) { pos[it] - i0[it] }
            var r = 0f
            var g = 0f
            var b = 0f
            for (d in 0 until 8) {
                val o = intArrayOf((d shr 2) and 1, (d shr 1) and 1, d and 1)
                var wt = 1f
                for (k in 0 until 3) wt *= if (o[k] == 1) f[k] else 1 - f[k]
                val node = ((min(i0[0] + o[0], s - 1) * s) + min(i0[1] + o[1], s - 1)) * s + min(i0[2] + o[2], s - 1)
                r += wt * lut[node * 3]
                g += wt * lut[node * 3 + 1]
                b += wt * lut[node * 3 + 2]
            }
            out[i * 3] = r.coerceIn(0f, 1f)
            out[i * 3 + 1] = g.coerceIn(0f, 1f)
            out[i * 3 + 2] = b.coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * The prototype's `fit_light` (its `fit_grid` on the lightness, weighted): per (row cell, column cell, brightness bin) an affine transform of
     * [l, l, l, 1] leaning on the whole picture's one where a cell has little to go by, smoothed across the grid weighing each cell by its samples (D43 A:
     * a cell with plenty keeps its own fit, an empty one takes its neighbours'; a plain smoothing mixed a wall with empty brightness bins and left it
     * 4–5 L* darker than the phone's); reduced to (gain, offset) of the lightness.
     */
    private fun fitLight(ours: FloatArray, phone: FloatArray, valid: FloatArray, w: Int, h: Int, ridge: Double = 1e-3): Triple<FloatArray, Int, Int> {
        val gy = CELLS * h / max(h, w) + 1
        val gx = CELLS * w / max(h, w) + 1
        val bins = BINS
        val xtx = DoubleArray(gy * gx * bins * 16)
        val xty = DoubleArray(gy * gx * bins * 4)
        val g = Array(4) { DoubleArray(4) }
        val gb = Array(4) { DoubleArray(1) }
        for (yy in 0 until h) for (xx in 0 until w) {
            val i = yy * w + xx
            val lo = luma(ours, i).coerceIn(1e-3, 1.0)
            val lp = luma(phone, i).coerceIn(1e-3, 1.0)
            val x = doubleArrayOf(lo, lo, lo, 1.0)
            val v = valid[i].toDouble()
            for (r in 0 until 4) {
                for (c in 0 until 4) g[r][c] += v * x[r] * x[c]
                gb[r][0] += v * x[r] * lp
            }
            val y = (yy + 0.5) / h * (gy - 1)
            val xc = (xx + 0.5) / w * (gx - 1)
            val z = lo.coerceIn(0.0, 1.0) * (bins - 1)
            for (dy in 0..1) for (dx in 0..1) for (dz in 0..1) {
                val iy = (floor(y).toInt() + dy).coerceIn(0, gy - 1)
                val ix = (floor(xc).toInt() + dx).coerceIn(0, gx - 1)
                val iz = (floor(z).toInt() + dz).coerceIn(0, bins - 1)
                val wt = (1 - abs(y - iy)).coerceIn(0.0, 1.0) * (1 - abs(xc - ix)).coerceIn(0.0, 1.0) * (1 - abs(z - iz)).coerceIn(0.0, 1.0) * v
                if (wt == 0.0) continue
                val cell = (iy * gx + ix) * bins + iz
                for (r in 0 until 4) {
                    for (c in 0 until 4) xtx[cell * 16 + r * 4 + c] += wt * x[r] * x[c]
                    xty[cell * 4 + r] += wt * x[r] * lp
                }
            }
        }
        val trace = (g[0][0] + g[1][1] + g[2][2] + g[3][3]) / 4
        val gr = Array(4) { r -> DoubleArray(4) { c -> g[r][c] + if (r == c) ridge * trace else 0.0 } }
        val global = solve(gr, gb)?.map { it[0] } ?: listOf(1.0 / 3, 1.0 / 3, 1.0 / 3, 0.0)
        val cells = gy * gx * bins
        val a = DoubleArray(cells * 4)
        for (cell in 0 until cells) {
            val weight = xtx[cell * 16 + 15]
            val prior = 0.05 * max(weight, 1e-3) + 1.0
            val m = Array(4) { r -> DoubleArray(4) { c -> xtx[cell * 16 + r * 4 + c] + if (r == c) ridge * 10 + prior else 0.0 } }
            val rhs = Array(4) { r -> DoubleArray(1) { xty[cell * 4 + r] + prior * global[r] } }
            val sol = solve(m, rhs)
            for (r in 0 until 4) a[cell * 4 + r] = sol?.get(r)?.get(0) ?: global[r]
        }
        // Smoothed by the samples: the transforms times each cell's weight and the weights alone, blurred alike, then divided
        val support = DoubleArray(cells) { xtx[it * 16 + 15] + 1e-3 }
        var weighted = DoubleArray(cells * 4) { a[it] * support[it / 4] }
        var total = support
        for (axis in 0 until 3) {
            weighted = blurAxis(weighted, intArrayOf(gy, gx, bins), 4, axis, 1.0)
            total = blurAxis(total, intArrayOf(gy, gx, bins), 1, axis, 1.0)
        }
        val out = FloatArray(cells * 2)
        for (cell in 0 until cells) {
            out[cell * 2] = ((weighted[cell * 4] + weighted[cell * 4 + 1] + weighted[cell * 4 + 2]) / total[cell]).toFloat()
            out[cell * 2 + 1] = (weighted[cell * 4 + 3] / total[cell]).toFloat()
        }
        return Triple(out, gy, gx)
    }

    /** The prototype's cv2_blur_axis: 5 taps exp(−½ (k / σ)²), normalized, edges repeated, along [axis] of a [dims] grid of [channels]-vectors. */
    private fun blurAxis(values: DoubleArray, dims: IntArray, channels: Int, axis: Int, sigma: Double): DoubleArray {
        val k = DoubleArray(5) { exp(-0.5 * ((it - 2) / sigma) * ((it - 2) / sigma)) }
        val total = k.sum()
        for (i in k.indices) k[i] /= total
        val out = DoubleArray(values.size)
        val strides = intArrayOf(dims[1] * dims[2], dims[2], 1)
        for (a in 0 until dims[0]) for (b in 0 until dims[1]) for (c in 0 until dims[2]) {
            val at = intArrayOf(a, b, c)
            val base = (a * strides[0] + b * strides[1] + c) * channels
            for (t in 0 until 5) {
                val moved = at.copyOf()
                moved[axis] = (at[axis] + t - 2).coerceIn(0, dims[axis] - 1)
                val src = (moved[0] * strides[0] + moved[1] * strides[1] + moved[2]) * channels
                for (ch in 0 until channels) out[base + ch] += k[t] * values[src + ch]
            }
        }
        return out
    }

    /** Gaussian elimination with partial pivoting: A X = B (A n × n), null when singular. */
    private fun solve(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray>? {
        val n = a.size
        val m = Array(n) { a[it].copyOf() }
        val r = Array(n) { b[it].copyOf() }
        for (col in 0 until n) {
            var pivot = col
            for (row in col + 1 until n) if (abs(m[row][col]) > abs(m[pivot][col])) pivot = row
            if (abs(m[pivot][col]) < 1e-300) return null
            val tm = m[col]; m[col] = m[pivot]; m[pivot] = tm
            val tr = r[col]; r[col] = r[pivot]; r[pivot] = tr
            for (row in 0 until n) {
                if (row == col) continue
                val factor = m[row][col] / m[col][col]
                if (factor == 0.0) continue
                for (c in col until n) m[row][c] -= factor * m[col][c]
                for (c in r[row].indices) r[row][c] -= factor * r[col][c]
            }
        }
        return Array(n) { row -> DoubleArray(r[row].size) { r[row][it] / m[row][row] } }
    }

    /**
     * Where the phone's photo lies on ours: a scale and a shift (both pictures lie as the sensor does; the phone's frame is a little narrower – 14.6 %
     * at 1× on the Pixel – and shifted by the hand between the two). The scale searched coarse to fine, the shift by phase correlation at each.
     */
    private object Registration {
        class Placed(val rgb: FloatArray, val inside: BooleanArray, val scale: Double, val score: Double)

        fun place(ours: FloatArray, w: Int, h: Int, fullWidth: Int, fullHeight: Int, guide: GuideImage): Placed? {
            val gray = FloatArray(w * h) { luma(ours, it).toFloat() }
            // The guide's pixels per our full-size pixel, taking both pictures' full widths into account
            val guideFull = guide.width.toDouble() * guide.subsample
            val base = guideFull / fullWidth * guide.zoom.coerceAtLeast(1.0)
            // The scale on a half-size copy, coarse (2 % steps over the lenses' possible crops) then 0.4 % around the best; last 0.1 % steps with the
            // shift on the full small copy, ±1.2 % (the half-size peak can sit a step or two off where people moved; a scale off by 0.2 % already moves
            // the corners by half a small pixel)
            val half = Search(gray, w, h, fullWidth, fullHeight, guide, step = 2)
            val coarse = half.best((0..40).map { base * (0.85 + it * 0.02) }) ?: return null
            val fine = half.best((-5..5).map { coarse.scale + it * base * 0.004 }) ?: return null
            val best = Search(gray, w, h, fullWidth, fullHeight, guide, step = 1).best((-12..12).map { fine.scale + it * base * 0.001 }) ?: return null
            // A weak or edge-of-range peak: not the same picture
            if (best.score < MIN_SCORE) return null
            val rgb = FloatArray(w * h * 3)
            val inside = BooleanArray(w * h)
            for (v in 0 until h) for (u in 0 until w) {
                val (gx, gy) = toGuide(u, v, w, h, fullWidth, fullHeight, guide, best.scale, best.tx, best.ty)
                if (gx < 0 || gy < 0 || gx > guide.width - 1 || gy > guide.height - 1) continue
                val i = v * w + u
                inside[i] = true
                for (c in 0 until 3) rgb[i * 3 + c] = bilinear(guide, gx, gy, c)
            }
            return Placed(rgb, inside, best.scale, best.score)
        }

        private class Candidate(val scale: Double, val tx: Double, val ty: Double, val score: Double)

        /** Our small pixel (u, v) (the centre of its 8 × 8 block) in the guide's pixels: around both centres, at [scale], shifted by (tx, ty) guide pixels. */
        private fun toGuide(u: Int, v: Int, w: Int, h: Int, fullWidth: Int, fullHeight: Int, guide: GuideImage, scale: Double, tx: Double, ty: Double): Pair<Double, Double> {
            val px = (u + 0.5) * fullWidth / w - fullWidth / 2.0
            val py = (v + 0.5) * fullHeight / h - fullHeight / 2.0
            val f = guide.subsample.toDouble()
            val gx = (px * scale + guide.width * f / 2.0 + tx) / f - 0.5
            val gy = (py * scale + guide.height * f / 2.0 + ty) / f - 0.5
            return gx to gy
        }

        private fun bilinear(guide: GuideImage, x: Double, y: Double, c: Int): Float {
            val x0 = floor(x).toInt().coerceIn(0, guide.width - 1)
            val y0 = floor(y).toInt().coerceIn(0, guide.height - 1)
            val x1 = min(x0 + 1, guide.width - 1)
            val y1 = min(y0 + 1, guide.height - 1)
            val fx = (x - x0).toFloat().coerceIn(0f, 1f)
            val fy = (y - y0).toFloat().coerceIn(0f, 1f)
            val at = { xx: Int, yy: Int -> guide.rgb[(yy * guide.width + xx) * 3 + c] }
            return (at(x0, y0) * (1 - fx) + at(x1, y0) * fx) * (1 - fy) + (at(x0, y1) * (1 - fx) + at(x1, y1) * fx) * fy
        }

        private fun guideGray(guide: GuideImage, x: Double, y: Double): Float =
            (LUMA[0] * bilinear(guide, x, y, 0) + LUMA[1] * bilinear(guide, x, y, 1) + LUMA[2] * bilinear(guide, x, y, 2)).toFloat()

        /** Phase correlation of our gray (every [step]-th pixel) against the guide resampled at a scale, unshifted: the scale's shift and peak. */
        private class Search(val gray: FloatArray, val w: Int, val h: Int, val fullWidth: Int, val fullHeight: Int, val guide: GuideImage, val step: Int) {
            private val sw = w / step
            private val sh = h / step
            private val n = Fft.size(max(sw, sh))
            private val ours = Array(2) { DoubleArray(n * n) }.also {
                fill(it[0], n, sw, sh) { x, y -> gray[(y * step) * w + x * step].toDouble() }
                Fft.transform2d(it[0], it[1], n, inverse = false)
            }

            /** The best of [scales], each correlated on its own thread of the common pool (they share only our transform, read only). */
            fun best(scales: List<Double>): Candidate? =
                scales.parallelStream().map { at(it) }.toList().filterNotNull().maxByOrNull { it.score }

            private fun at(scale: Double): Candidate? {
                val re = DoubleArray(n * n)
                val im = DoubleArray(n * n)
                var inside = 0
                fill(re, n, sw, sh) { x, y ->
                    val (gx, gy) = toGuide(x * step, y * step, w, h, fullWidth, fullHeight, guide, scale, 0.0, 0.0)
                    if (gx < 0 || gy < 0 || gx > guide.width - 1 || gy > guide.height - 1) Double.NaN else guideGray(guide, gx, gy).toDouble().also { inside++ }
                }
                // Too little of ours under the photo to tell (the zoom makes it narrower: a quarter of the share expected)
                if (inside < sw * sh / 4 / (guide.zoom * guide.zoom).coerceAtLeast(1.0)) return null
                Fft.transform2d(re, im, n, inverse = false)
                // Normalized cross-power spectrum, back: a peak where the guide's picture must move to lie on ours
                for (i in 0 until n * n) {
                    val ar = ours[0][i]
                    val ai = ours[1][i]
                    val cr = ar * re[i] + ai * im[i]
                    val ci = ai * re[i] - ar * im[i]
                    val mag = sqrt(cr * cr + ci * ci) + 1e-12
                    re[i] = cr / mag
                    im[i] = ci / mag
                }
                Fft.transform2d(re, im, n, inverse = true)
                var peak = 0
                for (i in 1 until n * n) if (re[i] > re[peak]) peak = i
                var dy = peak / n
                var dx = peak % n
                if (dy > n / 2) dy -= n
                if (dx > n / 2) dx -= n
                // Our picture at (x) matches the guide's resampled one at (x − d): the guide is to be read d small pixels further back
                val tx = -dx * step * fullWidth.toDouble() / w * scale
                val ty = -dy * step * fullHeight.toDouble() / h * scale
                return Candidate(scale, tx, ty, re[peak])
            }
        }

        /** A zero-mean, Hann-windowed picture into an n × n square (the rest 0); NaN (outside the guide) counts as the mean. */
        private fun fill(target: DoubleArray, n: Int, w: Int, h: Int, value: (Int, Int) -> Double) {
            val v = DoubleArray(w * h)
            var sum = 0.0
            var count = 0
            for (y in 0 until h) for (x in 0 until w) {
                val a = value(x, y)
                v[y * w + x] = a
                if (!a.isNaN()) {
                    sum += a
                    count++
                }
            }
            val mean = if (count > 0) sum / count else 0.0
            for (y in 0 until h) for (x in 0 until w) {
                val a = v[y * w + x].let { if (it.isNaN()) mean else it }
                val hann = (0.5 - 0.5 * cos(2 * Math.PI * (x + 0.5) / w)) * (0.5 - 0.5 * cos(2 * Math.PI * (y + 0.5) / h))
                target[y * n + x] = (a - mean) * hann
            }
        }

        /** Below this phase-correlation peak the two pictures aren't taken as the same scene (the guide is left out). */
        const val MIN_SCORE = 0.03
    }

    /** A plain radix-2 FFT for the registration's squares. */
    private object Fft {
        fun size(atLeast: Int): Int {
            var n = 1
            while (n < atLeast) n = n shl 1
            return n
        }

        fun transform2d(re: DoubleArray, im: DoubleArray, n: Int, inverse: Boolean) {
            val rr = DoubleArray(n)
            val ri = DoubleArray(n)
            for (y in 0 until n) {
                System.arraycopy(re, y * n, rr, 0, n)
                System.arraycopy(im, y * n, ri, 0, n)
                transform(rr, ri, inverse)
                System.arraycopy(rr, 0, re, y * n, n)
                System.arraycopy(ri, 0, im, y * n, n)
            }
            for (x in 0 until n) {
                for (y in 0 until n) {
                    rr[y] = re[y * n + x]
                    ri[y] = im[y * n + x]
                }
                transform(rr, ri, inverse)
                for (y in 0 until n) {
                    re[y * n + x] = rr[y]
                    im[y * n + x] = ri[y]
                }
            }
        }

        private fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val angle = 2 * Math.PI / len * (if (inverse) 1 else -1)
                val wr = cos(angle)
                val wi = sin(angle)
                var i = 0
                while (i < n) {
                    var cr = 1.0
                    var ci = 0.0
                    for (k in 0 until len / 2) {
                        val ur = re[i + k]
                        val ui = im[i + k]
                        val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                        val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                        re[i + k] = ur + vr
                        im[i + k] = ui + vi
                        re[i + k + len / 2] = ur - vr
                        im[i + k + len / 2] = ui - vi
                        val nr = cr * wr - ci * wi
                        ci = cr * wi + ci * wr
                        cr = nr
                    }
                    i += len
                }
                len = len shl 1
            }
            if (inverse) for (i in 0 until n) {
                re[i] /= n
                im[i] /= n
            }
        }
    }
}
