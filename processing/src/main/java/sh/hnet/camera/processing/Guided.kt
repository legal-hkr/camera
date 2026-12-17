package sh.hnet.camera.processing

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The phone's own photo of the same moment (D39 A, 28 Nov 2026, and D45 A: its tones and colors are the owner's reference, the merged series gives
 * the detail): sRGB 0..1, row by row, [width] × [height] (half the photo's size: the detail's fit needs its finer octaves), lying as the sensor does (the
 * camera told no turn). [zoom]: how much narrower than the developed picture the photo is expected to be (the zoom over the raw frames' lens; the phone's
 * own photo is a little narrower still – 14.6 % at 1× on the Pixel – which the search finds).
 */
class GuideImage(val width: Int, val height: Int, val rgb: ByteArray, val zoom: Double = 1.0, val subsample: Int = 2, val gain: GuideGain? = null) {
    /** A channel's value (0..1) at a pixel. */
    fun at(x: Int, y: Int, c: Int): Float = (rgb[(y * width + x) * 3 + c].toInt() and 0xff) / 255f

    /** The photo [factor] times smaller (each pixel the mean of its block, as OpenCV's area resize). */
    internal fun reduced(factor: Int): GuideImage {
        val w = width / factor
        val h = height / factor
        val out = ByteArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until 3) {
            var sum = 0
            for (b in 0 until factor) for (a in 0 until factor) sum += rgb[((y * factor + b) * width + x * factor + a) * 3 + c].toInt() and 0xff
            out[(y * w + x) * 3 + c] = ((sum + factor * factor / 2) / (factor * factor)).toByte()
        }
        return GuideImage(w, h, out, zoom, subsample * factor)
    }

    companion object {
        /**
         * From a decoded picture's RGBA bytes (8 bits a channel, row by row, as `Bitmap.copyPixelsToBuffer` gives an ARGB_8888 bitmap: its values as
         * decoded, in sRGB – the Pixel's photos are Display P3, read as sRGB their colors lost saturation), [subsample] the decoder's reduction. Kept as
         * bytes: at half the photo's size floats took 38 MB.
         */
        fun fromRgba(bytes: ByteArray, width: Int, height: Int, zoom: Double = 1.0, subsample: Int = 2, gain: GuideGain? = null): GuideImage {
            val rgb = ByteArray(width * height * 3)
            for (i in 0 until width * height) {
                rgb[i * 3] = bytes[i * 4]
                rgb[i * 3 + 1] = bytes[i * 4 + 1]
                rgb[i * 3 + 2] = bytes[i * 4 + 2]
            }
            return GuideImage(width, height, rgb, zoom, subsample, gain)
        }
    }
}

/**
 * The photo's Ultra HDR gain map (D46): one value a pixel ([values], [width] × [height], covering the whole photo as it lies in the [GuideImage]), each
 * the log2 boost between [minStops] and [maxStops] by the value raised to the map's [gamma] (ISO 21496-1 / Android's `Gainmap`).
 */
class GuideGain(val width: Int, val height: Int, val values: ByteArray, val minStops: Float, val maxStops: Float, val gamma: Float) {
    // Each stored value's boost in stops, once (the sampling reads millions): log2 boost = mix(log2 min, log2 max, value^gamma), as Android's Gainmap
    private val stops = FloatArray(256) { minStops + (maxStops - minStops) * (it / 255.0).pow(gamma.toDouble()).toFloat() }

    /** The boost in stops at a pixel. */
    fun stopsAt(x: Int, y: Int): Float = stops[values[y * width + x].toInt() and 0xff]

    companion object {
        /**
         * From a decoded photo's `Gainmap` (its first channel: the Pixel writes one), turned by [quarterTurns] counterclockwise quarter turns as the
         * photo was; null when it can't be read.
         */
        fun from(gainmap: android.graphics.Gainmap, quarterTurns: Int = 0): GuideGain? {
            // A map that takes an HDR base down to SDR (possible from Android 16) isn't the scene's boost
            if (android.os.Build.VERSION.SDK_INT >= 36 && gainmap.gainmapDirection != android.graphics.Gainmap.GAINMAP_DIRECTION_SDR_TO_HDR) return null
            val contents = gainmap.gainmapContents
            val w = contents.width
            val h = contents.height
            val pixels = IntArray(w * h)
            contents.getPixels(pixels, 0, w, 0, 0, w, h)
            // One channel (ALPHA_8): the value is the alpha; three: their first
            val alpha = contents.config == android.graphics.Bitmap.Config.ALPHA_8
            var values = ByteArray(w * h) { (if (alpha) pixels[it] ushr 24 else (pixels[it] shr 16) and 0xff).toByte() }
            var cw = w
            var ch = h
            repeat(((quarterTurns % 4) + 4) % 4) {
                // One counterclockwise quarter turn: (x, y) to (y, w − 1 − x)
                val turned = ByteArray(cw * ch)
                for (y in 0 until ch) for (x in 0 until cw) turned[(cw - 1 - x) * ch + y] = values[y * cw + x]
                values = turned
                val t = cw
                cw = ch
                ch = t
            }
            val ratioMin = gainmap.ratioMin[0]
            val ratioMax = gainmap.ratioMax[0]
            val gamma = gainmap.gamma[0]
            // Broken metadata (zero, negative, not a number) would make the whole fitted map garbage: no map then
            if (!(ratioMin > 0f && ratioMin.isFinite() && ratioMax > 0f && ratioMax.isFinite() && gamma > 0f && gamma.isFinite())) return null
            return GuideGain(cw, ch, values, log2(ratioMin), log2(ratioMax), gamma)
        }
    }
}

/**
 * The phone's photo as the reference of the tones, the colors and the detail (D45 A, 29 Nov 2026; the computer prototype's `curve.py`). Across the
 * owner's scenes the phone's photo is, within 1–3 L*, one global curve of our scene-linear luminance, while a local mapping (D39's light grid) kept our
 * own dark places exactly where the two differed most. So, on small copies:
 * - [place]: where the photo lies on our picture (a scale and a shift);
 * - [fitCurve]: the tone curve from our linear luminance to the photo's, which replaces our own tone mapping;
 * - [fitColor]: a global color table, and the light left over after the curve as a coarse grid by place and brightness – at most half a stop, faded
 *   toward the photo's frame's edge;
 * - [fitDetail]: per octave of the lightness, the photo's local contrast over ours, as a table over the lightness and the octave's amplitude.
 */
internal object Guided {
    const val LUT = 17

    /** The leftover light's grid: cells along the longer side, brightness bins, the largest change in stops. */
    const val CELLS = 32
    const val BINS = 8
    const val STOPS = 0.5f

    /** The leftover light's weight: the photo's frame shrunk by this many small pixels, blurred by this σ (no edge of the frame shows). */
    private const val FADE_ERODE = 5
    private const val FADE_SIGMA = 7.5

    /** The small copies' factor: the registration, the tone curve and its flatness weights work on 1/8 of the picture. */
    const val SMALL = 8

    /** The tone curve's quantile bins and the luminance's floor (log2 −16). */
    const val CURVE_BINS = 64
    const val FLOOR = 1f / 65536

    /**
     * The octaves of the detail (a Laplacian pyramid's levels); the tables are fitted on half-size copies (the photo's size; quarter-size ones missed
     * its finest detail), whose octaves are the full picture's from the second.
     */
    const val LEVELS = 5
    const val FIT_SHIFT = 1

    /**
     * The tone curve's base (D53): the guide – the log luminance's median over 15 pixels along rows, then columns, at least the luminance's own
     * 3 × 3 mean ([Shaders.PHONE_MEDIAN]; radius 16 dimmed a window's thin frames on a dark wall by a third, the owner) – smoothed by itself with
     * the guided filter of this radius (pixels), edges over √[BASE_EPS] stops kept. Where the median keeps an edge (a lamp, a TV's frame) the base
     * keeps it; where it took thin dark structures away – branches against the sky, a screen's or a page's letters – the base is their surroundings'
     * level, so a branch takes the sky's lift, not a shadow's. The log luminance made linear in the guide (until 6 Dec 2026) took the window's mean
     * there, letters included, and lit the paper beside them (a light rim). The owner saw the closing tried first, as the base a dark oval in a sky
     * and noise between letters, as the guide blocks between lines of text.
     */
    const val BASE_RADIUS = 4
    const val BASE_EPS = 0.25f

    /**
     * The curve's lift over the base evened out (D53, 3 Dec 2026): a guided filter by our log luminance, this radius, edges over √[LIFT_EPS] stops kept
     * – a plate's "911" had lighter cores (the median keeps a 10 px stroke's core and takes its edges away).
     */
    const val LIFT_RADIUS = 8
    const val LIFT_EPS = 0.04f

    /**
     * The robust curve fit (D53): the flatness weight's width (stops), the second pass' limit (stops off the first curve), the least and the most slope
     * kept between knots – next to a tone the photo covers (a sky inside its frame) the bins below can hold other things the phone made much darker (a
     * pole), and a cliff there (slope 20) turned a sky's own gradient outside the photo's frame into a dark oval (the owner, 2 Dec 2026).
     */
    const val FLAT_STOPS = 0.3
    const val RESIDUAL = 0.75f
    const val MIN_SLOPE = 0.1
    const val MAX_SLOPE = 4.0

    /** The robust curve's knots: bins closer than this (stops) merged, and the smoothing's reach in our value (a Gaussian's width, stops). */
    const val MERGE_STOPS = 0.05
    const val SMOOTH_STOPS = 0.1
    private val SMOOTH_TAPS = doubleArrayOf(1.0, 2.0, 3.0, 2.0, 1.0)

    /** The detail table's lightness (L*) and amplitude (L* units) bins: their edges for the fit, their centers for the lookup. */
    private val L_EDGES = floatArrayOf(0f, 20f, 35f, 50f, 65f, 80f, 101f)
    private val A_EDGES = floatArrayOf(0f, 0.5f, 1.5f, 4f, 1e9f)
    val L_CENTERS = floatArrayOf(10f, 27.5f, 42.5f, 57.5f, 72.5f, 90.5f)
    val A_CENTERS = floatArrayOf(0.25f, 1f, 2.75f, 6f)
    private const val GAIN_MIN = 0.8f
    private const val GAIN_MAX = 1.8f

    /**
     * The detail gain's ceiling for the faintest amplitude bins (in [A_EDGES]' order): under 0.5 L* our octaves are mostly the sensor's noise, while
     * the photo's are texture after its denoising and sharpening – matching them multiplied our noise by up to 1.8 (6 Dec 2026, the owner: "the
     * noise at edges went up"; fine noise in flat places 4–20 % down, the edges unchanged). The next bin (0.5–1.5 L*) holds a wooden floor's grain:
     * a ceiling there too (1.2) took it away (the owner: "a blurred patch").
     */
    private val LOW_CAPS = floatArrayOf(1.2f)

    /** The octave's local amplitude: its square blurred by this σ (in the level's own pixels). */
    const val AMPLITUDE_SIGMA = 2.0

    /** The ratios' histogram (log2, ±[HIST_RANGE]) the medians come from. */
    private const val HIST = 256
    private const val HIST_RANGE = 3.0

    private val LUMA = doubleArrayOf(0.2126, 0.7152, 0.0722)

    /**
     * Where the photo lies on our picture ([fullWidth] × [fullHeight]), as [place] found it: a scale and a shift, and after [refined] each place's own
     * correction (D54).
     */
    class Placement internal constructor(
        private val guide: GuideImage, private val fullWidth: Int, private val fullHeight: Int, val scale: Double, internal val tx: Double, internal val ty: Double, val score: Double,
        /** [scale] over the one the sizes and the zoom say (the camera's own crop of its photo). */
        internal val relative: Double,
        /** D54: the photo's full-size coordinates at each place of ours; null: the scale and shift alone. */
        internal val field: PhonePlace.Field? = null,
    ) {
        /** The photo's full-size X at our full-size ([x], [y]): the field's, else the scale and shift (around both centers). */
        private fun photoX(x: Double, y: Double): Double = field?.photoX(x, y) ?: ((x - fullWidth / 2.0) * scale + guide.width * guide.subsample / 2.0 + tx)

        /** As [photoX], down. */
        private fun photoY(x: Double, y: Double): Double = field?.photoY(x, y) ?: ((y - fullHeight / 2.0) * scale + guide.height * guide.subsample / 2.0 + ty)

        /**
         * D54: this placement with each place's own correction, measured against [ours] – our picture's gray at half size (0..255, sRGB-encoded;
         * [fullWidth] / 2 × [fullHeight] / 2) – tile by tile ([PhonePlace]); itself when the photo isn't decoded at half or full size or the pictures
         * are too small for a tile.
         */
        fun refined(ours: PhonePlace.Gray): Placement {
            val photo = when (guide.subsample) {
                2 -> guide
                1 -> guide.reduced(2)
                else -> return this
            }
            val values = FloatArray(photo.width * photo.height)
            Stats.parallel(photo.height) { y ->
                for (x in 0 until photo.width) {
                    values[y * photo.width + x] = ((LUMA[0] * photo.at(x, y, 0) + LUMA[1] * photo.at(x, y, 1) + LUMA[2] * photo.at(x, y, 2)) * 255).toFloat()
                }
            }
            val gray = PhonePlace.Gray(photo.width, photo.height, values)
            // Photo X = scale · our X + offset, both full size from the corner
            val ox = guide.width * guide.subsample / 2.0 + tx - fullWidth / 2.0 * scale
            val oy = guide.height * guide.subsample / 2.0 + ty - fullHeight / 2.0 * scale
            val field = PhonePlace.field(ours, gray, scale, ox, oy)?.halved() ?: return this
            return Placement(guide, fullWidth, fullHeight, scale, tx, ty, score, relative, field)
        }

        /**
         * The photo on a [w] × [h] grid over our picture: RGB (sRGB 0..1), each cell the mean over its whole area (k × k bilinear samples, k its size in
         * the photo's pixels rounded up – as OpenCV's area resize of the prototype's moved photo: one sample at the center blurred the photo's finest
         * detail and left the detail's tables 0.14–0.2 low), and whether the whole cell lies inside the photo (the prototype's moved frame, over 0.99).
         */
        fun sample(w: Int, h: Int): Sampled {
            val rgb = FloatArray(w * h * 3)
            val inside = cells(w, h) { i, mean -> for (c in 0 until 3) rgb[i * 3 + c] = mean[c] }
            return Sampled(w, h, rgb, inside)
        }

        /**
         * As [sample], each cell's color as its CIELAB L* (one value a cell: a half-size grid's RGB took 37 MB) – the detail's side, so sampled sharp:
         * bicubic samples, as many a side as the cell's size in the photo's pixels rounded (one on the half-size grid). The prototype moves the whole photo
         * with a cubic and takes each cell's area; the k × k bilinear samples of [sample] (k rounded up: two a side for a cell of 1.16 pixels) left the
         * photo's finest fitted octave 27 % weaker, its tables that much lower, and ours as much flatter than the phone's (17 Dec 2026: "milky" bricks,
         * grass, half-transparent branches).
         */
        fun lightness(w: Int, h: Int): Sampled {
            val values = FloatArray(w * h)
            val inside = cells(w, h, sharp = true) { i, mean -> values[i] = lightnessOf(mean[0], mean[1], mean[2]) }
            return Sampled(w, h, values, inside)
        }

        /**
         * The photo's gain map (stops) on a [w] × [h] grid over our picture, each cell the mean of k × k bilinear samples over its area (as the photo's
         * colors); null without a map.
         */
        fun gain(w: Int, h: Int): Sampled? {
            val map = guide.gain ?: return null
            val values = FloatArray(w * h)
            val f = guide.subsample.toDouble()
            val stepX = scale * fullWidth / w / f
            val stepY = scale * fullHeight / h / f
            val kx = kotlin.math.ceil(stepX).toInt().coerceAtLeast(1)
            val ky = kotlin.math.ceil(stepY).toInt().coerceAtLeast(1)
            // The map covers the whole photo: a guide pixel's center to the map's
            val sx = map.width.toDouble() / guide.width
            val sy = map.height.toDouble() / guide.height
            val inside = BooleanArray(w * h)
            Stats.parallel(h) { v ->
                val y = (v + 0.5) * fullHeight / h
                for (u in 0 until w) {
                    val x = (u + 0.5) * fullWidth / w
                    val gy = photoY(x, y) / f - 0.5
                    if (gy - stepY / 2 < -0.5 || gy + stepY / 2 > guide.height - 0.5) continue
                    val gx = photoX(x, y) / f - 0.5
                    if (gx - stepX / 2 < -0.5 || gx + stepX / 2 > guide.width - 0.5) continue
                    var sum = 0f
                    for (b in 0 until ky) for (a in 0 until kx) {
                        val mx = ((gx + ((a + 0.5) / kx - 0.5) * stepX) + 0.5) * sx - 0.5
                        val my = ((gy + ((b + 0.5) / ky - 0.5) * stepY) + 0.5) * sy - 0.5
                        val x0 = floor(mx).toInt().coerceIn(0, map.width - 1)
                        val y0 = floor(my).toInt().coerceIn(0, map.height - 1)
                        val x1 = min(x0 + 1, map.width - 1)
                        val y1 = min(y0 + 1, map.height - 1)
                        val fx = (mx - x0).toFloat().coerceIn(0f, 1f)
                        val fy = (my - y0).toFloat().coerceIn(0f, 1f)
                        sum += (map.stopsAt(x0, y0) * (1 - fx) + map.stopsAt(x1, y0) * fx) * (1 - fy) + (map.stopsAt(x0, y1) * (1 - fx) + map.stopsAt(x1, y1) * fx) * fy
                    }
                    values[v * w + u] = sum / (kx * ky)
                    inside[v * w + u] = true
                }
            }
            return Sampled(w, h, values, inside)
        }

        /**
         * Each cell of a [w] × [h] grid inside the photo given its RGB ([take]): the mean of k × k samples over its area – bilinear, k the cell's size
         * rounded up, or with [sharp] bicubic, k rounded (a single sample at its center for a cell of about a pixel); which cells are inside.
         */
        private inline fun cells(w: Int, h: Int, sharp: Boolean = false, crossinline take: (Int, FloatArray) -> Unit): BooleanArray {
            val inside = BooleanArray(w * h)
            val f = guide.subsample.toDouble()
            val stepX = scale * fullWidth / w / f
            val stepY = scale * fullHeight / h / f
            val kx = (if (sharp) kotlin.math.round(stepX) else kotlin.math.ceil(stepX)).toInt().coerceAtLeast(1)
            val ky = (if (sharp) kotlin.math.round(stepY) else kotlin.math.ceil(stepY)).toInt().coerceAtLeast(1)
            // Each row on its own (the rows spread over the cores)
            Stats.parallel(h) { v ->
                val sum = FloatArray(3)
                // The guide's coordinates (Registration.guideX and guideY rearranged, or the field's), inline: a half-size grid has 3 million cells
                val y = (v + 0.5) * fullHeight / h
                for (u in 0 until w) {
                    val x = (u + 0.5) * fullWidth / w
                    val gy = photoY(x, y) / f - 0.5
                    if (gy - stepY / 2 < -0.5 || gy + stepY / 2 > guide.height - 0.5) continue
                    val gx = photoX(x, y) / f - 0.5
                    if (gx - stepX / 2 < -0.5 || gx + stepX / 2 > guide.width - 0.5) continue
                    val i = v * w + u
                    inside[i] = true
                    sum.fill(0f)
                    for (b in 0 until ky) for (a in 0 until kx) {
                        val sx = gx + ((a + 0.5) / kx - 0.5) * stepX
                        val sy = gy + ((b + 0.5) / ky - 0.5) * stepY
                        if (sharp) Registration.bicubic(guide, sx, sy, sum) else Registration.bilinear(guide, sx, sy, sum)
                    }
                    for (c in 0 until 3) sum[c] /= kx * ky
                    take(i, sum)
                }
            }
            return inside
        }
    }

    /** The photo on a grid: [rgb] its RGB (three values a cell) or its L* (one), [inside] the cells within it. */
    class Sampled(val width: Int, val height: Int, val rgb: FloatArray, val inside: BooleanArray)

    /** The tone curve's knots (log2 of our linear luminance → log2 of the photo's) and its slopes beyond them. */
    class Curve(val x: FloatArray, val y: FloatArray, val lowSlope: Float, val highSlope: Float)

    /**
     * [lut] LUT³ × 3 (r outermost); [light] (gain, offset) of the lightness per (row cell, column cell, brightness bin) – [gy] × [gx] × [BINS]; [fade]
     * the light's weight, [width] × [height] (the small copy's size) 0..1.
     */
    class Fit(val lut: FloatArray, val light: FloatArray, val gy: Int, val gx: Int, val fade: FloatArray, val width: Int, val height: Int)

    /**
     * Where the photo lies on [ours] (a small copy, RGB [w] × [h], of a picture [fullWidth] × [fullHeight] – only its structure matters, not its tones);
     * null when the photo can't be matched to it.
     */
    fun place(ours: FloatArray, w: Int, h: Int, fullWidth: Int, fullHeight: Int, guide: GuideImage): Placement? {
        val key = String.format(Locale.ROOT, "%dx%d/%d %dx%d %.3f", guide.width, guide.height, guide.subsample, fullWidth, fullHeight, guide.zoom)
        return Registration.place(ours, w, h, fullWidth, fullHeight, guide, lastScales[key])?.also { lastScales[key] = it.relative }
    }

    /**
     * D49: the photo's scale against ours as last found, relative to what the sizes and the zoom say, by the sizes and zoom it was found for. The camera
     * frames its photo the same way each time for a lens and zoom – only the hand moves it – so the next search starts there.
     */
    private val lastScales = ConcurrentHashMap<String, Double>()

    /**
     * Our linear small copy (RGB at the highlights' gain) shown for the registration: sRGB-encoded after a lift that brings its log-average to a mid-gray,
     * so the structure is where the photo's is (the photo's tones lift the darker parts a lot).
     */
    fun provisional(linear: FloatArray): FloatArray {
        val gain = provisionalGain(linear)
        return FloatArray(linear.size) { srgb(linear[it] * gain).toFloat() }
    }

    /** [provisional]'s lift: what brings the small copy's log-average luminance to a mid-gray. */
    fun provisionalGain(linear: FloatArray): Double {
        val n = linear.size / 3
        var logs = 0.0
        // A sample that isn't a number counts as the floor (one NaN would make the whole copy NaN)
        for (i in 0 until n) logs += ln(luma(linear, i).takeIf { it.isFinite() }?.let { max(it, FLOOR.toDouble()) } ?: FLOOR.toDouble())
        return 0.18 / exp(logs / max(n, 1))
    }

    /** D54: a linear luminance (at the highlights' gain) lifted by [gain] ([provisionalGain]) and sRGB-encoded, 0..255 – our gray for [Placement.refined]. */
    fun provisionalGray(luminance: Float, gain: Double): Float = (srgb(luminance * gain) * 255).toFloat()

    /**
     * The prototype's `curve.fit_robust` (D53, 2 Dec 2026): our linear small copy's luminance (RGB at the highlights' gain) against the photo [sampled]
     * on the same grid (log2), over the places inside the photo, each pair weighted by how flat our picture is there ([flat]: each small pixel's spread
     * of log2 luminance at full size, a Gaussian of width [FLAT_STOPS]) – in texture (branches, foliage, text) the phone's local processing and the
     * registration make the small copies disagree, and a global curve fitted there lifted thin dark branches to the sky's lightness. Fitted twice, the
     * second time without the pairs over [RESIDUAL] stops off the first curve (things that moved between the photo and the series); with too few flat
     * places every place counts alike, and a second pass left with too few pairs keeps the first. Null with too few places or bins.
     */
    fun fitCurve(linear: FloatArray, sampled: Sampled, flat: FloatArray): Curve? {
        require(flat.size == sampled.width * sampled.height) { "flatness ${flat.size} for ${sampled.width} × ${sampled.height}" }
        val photo = sampled.rgb
        // Inside the photo's frame (shrunk by 2 small pixels, as the prototype's 5 × 5 erosion)
        val inside = erode(sampled.inside, sampled.width, sampled.height, 2)
        val n = inside.size
        val lo = FloatArray(n)
        val lp = FloatArray(n)
        val weight = DoubleArray(n)
        var count = 0
        for (i in 0 until n) {
            if (!inside[i]) continue
            lo[count] = log2(max(luma(linear, i), FLOOR.toDouble())).toFloat()
            val p = LUMA[0] * linearFromSrgb(photo[i * 3]) + LUMA[1] * linearFromSrgb(photo[i * 3 + 1]) + LUMA[2] * linearFromSrgb(photo[i * 3 + 2])
            lp[count] = log2(max(p, FLOOR.toDouble())).toFloat()
            val spread = flat[i] / FLAT_STOPS
            weight[count] = exp(-0.5 * spread * spread)
            count++
        }
        var flatPairs = 0
        for (i in 0 until count) if (weight[i] > 0.05) flatPairs++
        // Too few flat places (texture only: leaves close up, a noisy night): every place inside the photo's frame counts alike
        if (flatPairs < CURVE_BINS * 20) weight.fill(1.0, 0, count)
        val (x1, y1) = robustKnots(lo, lp, weight, count) ?: return null
        val kept = DoubleArray(count) { if (abs(lp[it] - interpolate(lo[it], x1, y1)) < RESIDUAL) weight[it] else 0.0 }
        // A second pass left with too few pairs keeps the first (the prototype would fail there: the photo's look would be lost for nothing)
        val (x, y) = robustKnots(lo, lp, kept, count) ?: (x1 to y1)
        val m = x.size
        // Beyond the knots the end slopes go on: the darkest bins' slope below, the brightest's (not falling) above
        val low = (y[min(3, m - 1)] - y[0]) / max(x[min(3, m - 1)] - x[0], 1e-3f)
        val high = max((y[m - 1] - y[m - 4]) / max(x[m - 1] - x[m - 4], 1e-3f), 0f)
        return Curve(x, y, low, high)
    }

    /**
     * The prototype's `curve.robust_knots`: over the pairs whose [weight] is above 0.05, our values' 64 quantile bins, in each our median and the
     * other's weighted median; bins closer than [MERGE_STOPS] merged, the values smoothed over close neighbors and made non-decreasing at [MIN_SLOPE] at least by pooling adjacent
     * violators (weighted by the bins' weights) – a running maximum turned every dip of the medians into a flat run, and a flat run a range of tones
     * into one (bands, as posterization) –, then held at [MAX_SLOPE] at most. Null with too few values or bins.
     */
    private fun robustKnots(ours: FloatArray, other: FloatArray, weight: DoubleArray, count: Int): Pair<FloatArray, FloatArray>? {
        var chosenCount = 0
        for (i in 0 until count) if (weight[i] > 0.05) chosenCount++
        if (chosenCount < CURVE_BINS * 20) return null
        val chosen = IntArray(chosenCount)
        var at = 0
        for (i in 0 until count) if (weight[i] > 0.05) chosen[at++] = i
        val keys = LongArray(chosen.size) { k -> (sortableBits(ours[chosen[k]]).toLong() shl 32) or chosen[k].toLong() }.also { it.sort() }
        val order = IntArray(keys.size) { (keys[it] and 0xffffffffL).toInt() }
        val sortedO = FloatArray(order.size) { ours[order[it]] }
        val edges = DoubleArray(CURVE_BINS + 1) { percentileSorted(sortedO, it * 100.0 / CURVE_BINS) }
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        val ns = ArrayList<Double>()
        for (k in 0 until CURVE_BINS) {
            // Both edges included, as the prototype's (lo >= e[k]) & (lo <= e[k + 1])
            val from = lowerBound(sortedO, edges[k])
            val to = upperBound(sortedO, edges[k + 1])
            if (to - from < 20) continue
            xs += median(sortedO, from, to)
            // The other's weighted median: its values sorted, the first whose running weight reaches half the bin's (NumPy's searchsorted)
            val byOther = LongArray(to - from) { j -> (sortableBits(other[order[from + j]]).toLong() shl 32) or order[from + j].toLong() }.also { it.sort() }
            var binWeight = 0.0
            for (key in byOther) binWeight += weight[(key and 0xffffffffL).toInt()]
            var running = 0.0
            var half = other[(byOther.last() and 0xffffffffL).toInt()].toDouble()
            for (key in byOther) {
                val i = (key and 0xffffffffL).toInt()
                running += weight[i]
                if (running >= binWeight / 2) {
                    half = other[i].toDouble()
                    break
                }
            }
            ys += half
            ns += binWeight
        }
        if (xs.size < 8) return null
        // Bins closer than MERGE_STOPS in our value (a burnt-out lamp or sky: many blocks at one value) as one knot, their values averaged by weight –
        // repeated knots let the smoothing pull a highlight's white down to its darker neighbors, and the slope limit then held it there (gray highlights)
        val mx = ArrayList<Double>()
        val my = ArrayList<Double>()
        val mn = ArrayList<Double>()
        for (k in xs.indices) {
            val j = mx.size - 1
            if (j >= 0 && xs[k] - mx[j] < MERGE_STOPS) {
                val sum = mn[j] + ns[k]
                mx[j] = (mx[j] * mn[j] + xs[k] * ns[k]) / sum
                my[j] = (my[j] * mn[j] + ys[k] * ns[k]) / sum
                mn[j] = sum
            } else {
                mx += xs[k]
                my += ys[k]
                mn += ns[k]
            }
        }
        val m = mx.size
        if (m < 4) return null
        // Lightly smoothed over the two neighboring knots each side ([1, 2, 3, 2, 1]), each weighted down by its distance in our value (a Gaussian of
        // SMOOTH_STOPS): thin bins of close values are evened out, a highlight's white isn't mixed with the darker tones a stop or two below
        val smoothed = DoubleArray(m) { k ->
            var sum = 0.0
            var weights = 0.0
            for (j in max(k - 2, 0)..min(k + 2, m - 1)) {
                val d = (mx[j] - mx[k]) / SMOOTH_STOPS
                val w = SMOOTH_TAPS[j - k + 2] * exp(-0.5 * d * d)
                sum += w * my[j]
                weights += w
            }
            sum / weights
        }
        // Non-decreasing at MIN_SLOPE at least: the pooling on the values less that slope's line, which is then added back
        val pooled = pool(DoubleArray(m) { smoothed[it] - MIN_SLOPE * mx[it] }, DoubleArray(m) { mn[it] })
        val y = DoubleArray(m) { pooled[it] + MIN_SLOPE * mx[it] }
        // At MAX_SLOPE at most: the steps between knots clipped, the curve then moved as a whole back to the bins' weighted level
        val clipped = DoubleArray(m)
        clipped[0] = y[0]
        for (i in 1 until m) {
            val dx = mx[i] - mx[i - 1]
            clipped[i] = clipped[i - 1] + (y[i] - y[i - 1]).coerceIn(MIN_SLOPE * dx, MAX_SLOPE * dx)
        }
        var moved = 0.0
        var total = 0.0
        for (i in 0 until m) {
            moved += mn[i] * (y[i] - clipped[i])
            total += mn[i]
        }
        val shift = moved / total
        return FloatArray(m) { mx[it].toFloat() } to FloatArray(m) { (clipped[it] + shift).toFloat() }
    }

    /** Weighted isotonic (non-decreasing) regression by pooling adjacent violators, as the prototype's `curve.pav`. */
    private fun pool(values: DoubleArray, weights: DoubleArray): DoubleArray {
        val sums = DoubleArray(values.size)
        val totals = DoubleArray(values.size)
        val counts = IntArray(values.size)
        var blocks = 0
        for (i in values.indices) {
            sums[blocks] = values[i] * weights[i]
            totals[blocks] = weights[i]
            counts[blocks] = 1
            blocks++
            while (blocks > 1 && sums[blocks - 2] / totals[blocks - 2] > sums[blocks - 1] / totals[blocks - 1]) {
                sums[blocks - 2] += sums[blocks - 1]
                totals[blocks - 2] += totals[blocks - 1]
                counts[blocks - 2] += counts[blocks - 1]
                blocks--
            }
        }
        val out = DoubleArray(values.size)
        var at = 0
        for (b in 0 until blocks) repeat(counts[b]) { out[at++] = sums[b] / totals[b] }
        return out
    }

    /** NumPy's interp: linear between the knots, held at the end ones beyond them. */
    private fun interpolate(v: Float, x: FloatArray, y: FloatArray): Float {
        // Below the first knot only: a value equal to repeated first knots (the luminance's floor in a dark scene) takes the last of them, as NumPy's
        if (v < x[0]) return y[0]
        if (v >= x[x.size - 1]) return y[y.size - 1]
        var lo = 0
        var hi = x.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (x[mid] <= v) lo = mid else hi = mid
        }
        val span = x[hi] - x[lo]
        return if (span > 0f) y[lo] + (y[hi] - y[lo]) * (v - x[lo]) / span else y[lo]
    }

    /** A float's bits as a signed integer that orders as the float does (negative floats' magnitude bits turned round). */
    private fun sortableBits(v: Float): Int {
        val bits = java.lang.Float.floatToIntBits(v)
        return if (bits < 0) bits xor Int.MAX_VALUE else bits
    }

    /**
     * The knots of a curve from [ours] to [other] (the first [count] of each): [ours]' 64 quantile bins, in each the median of both, the other's lightly
     * smoothed over neighboring bins and made non-decreasing (the prototype's `gain_fit`; the tone curve has [robustKnots]). Null with too few values or bins.
     */
    private fun quantileKnots(ours: FloatArray, other: FloatArray, count: Int): Pair<FloatArray, FloatArray>? {
        if (count < CURVE_BINS * 20) return null
        // Ours sorted, the photo's values following: each bin a run of the sorted values
        // By our value, ties by place (a stable sort's order), as keys of the value's sortable bits and the index – no boxed index per place
        val keys = LongArray(count) { i ->
            val bits = java.lang.Float.floatToIntBits(ours[i])
            // Negative floats' magnitude bits turned round, so the signed integers order as the floats do
            val sortable = if (bits < 0) bits xor Int.MAX_VALUE else bits
            (sortable.toLong() shl 32) or i.toLong()
        }.also { it.sort() }
        val order = IntArray(count) { (keys[it] and 0xffffffffL).toInt() }
        val sortedO = FloatArray(count) { ours[order[it]] }
        val sortedP = FloatArray(count) { other[order[it]] }
        val edges = DoubleArray(CURVE_BINS + 1) { percentileSorted(sortedO, it * 100.0 / CURVE_BINS) }
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        for (k in 0 until CURVE_BINS) {
            // Both edges included, as the prototype's (lo >= e[k]) & (lo <= e[k + 1])
            val from = lowerBound(sortedO, edges[k])
            val to = upperBound(sortedO, edges[k + 1])
            if (to - from < 20) continue
            xs += median(sortedO, from, to)
            ys += median(sortedP.copyOfRange(from, to).also { it.sort() }, 0, to - from)
        }
        if (xs.size < 8) return null
        val m = xs.size
        // NumPy's convolve of the edge-padded values with [1, 2, 3, 2, 1] / 9, then the running maximum
        val padded = DoubleArray(m + 4) { ys[(it - 2).coerceIn(0, m - 1)] }
        val smoothed = DoubleArray(m) { i -> (padded[i] + 2 * padded[i + 1] + 3 * padded[i + 2] + 2 * padded[i + 3] + padded[i + 4]) / 9 }
        for (i in 1 until m) smoothed[i] = max(smoothed[i], smoothed[i - 1])
        return FloatArray(m) { xs[it].toFloat() } to FloatArray(m) { smoothed[it].toFloat() }
    }

    /**
     * D46: the prototype's `curve.gain_fit` – our linear small copy's luminance (log2, quantile bins over the places inside the photo) to the photo's
     * gain map ([sampled] in stops, as [Placement.gain]), as our map's value (the stops over [maxStops], 0..1): the medians, lightly smoothed,
     * non-decreasing, held at the ends. Null with too few places or bins.
     */
    fun fitGain(linear: FloatArray, sampled: Sampled, maxStops: Float): Curve? {
        val inside = erode(sampled.inside, sampled.width, sampled.height, 2)
        val n = inside.size
        val lo = FloatArray(n)
        val gv = FloatArray(n)
        var count = 0
        for (i in 0 until n) {
            if (!inside[i]) continue
            lo[count] = log2(max(luma(linear, i), FLOOR.toDouble())).toFloat()
            gv[count] = sampled.rgb[i] / maxStops
            count++
        }
        val knots = quantileKnots(lo, gv, count) ?: return null
        val y = FloatArray(knots.second.size) { knots.second[it].coerceIn(0f, 1f) }
        return Curve(knots.first, y, 0f, 0f)
    }

    /**
     * The color table and the leftover light, from our finished picture's small copy [ours] (RGB [w] × [h]) and the photo [photo] sampled on the same grid.
     */
    fun fitColor(ours: FloatArray, photo: Sampled, w: Int, h: Int): Fit {
        val phone = photo.rgb
        // Inside the photo's frame (shrunk by 2 small pixels, as the prototype's 5 × 5 erosion)
        val inside = erode(photo.inside, w, h, 2)
        val valid = FloatArray(w * h) { if (inside[it]) 1f else 0f }
        // The colors where both show the same thing at a like lightness (a person who moved doesn't)
        val agree = agreement(ours, phone, valid, w, h, lightness = true)
        val lut = fitLut(ours, phone, FloatArray(w * h) { valid[it] * agree[it] })
        val colored = applyLut(ours, lut)
        // The light where the structure is the same, whatever the lightness: D39's lightness term kept our own dark places where the two differed most
        val same = agreement(colored, phone, valid, w, h, lightness = false)
        val (light, gy, gx) = fitLight(colored, phone, FloatArray(w * h) { valid[it] * same[it] }, w, h)
        // Outside the picture counts as inside (OpenCV's erosion's border): a frame reaching our edge fades only where it ends
        val shrunk = erode(photo.inside, w, h, FADE_ERODE)
        val fade = Stats.blur(FloatArray(w * h) { if (shrunk[it]) 1f else 0f }, w, h, FADE_SIGMA)
        return Fit(lut, light, gy, gx, fade, w, h)
    }

    /**
     * The color grid ([ColorGrid.fit]) from our colored picture's quarter-size copy [ours] (RGB [w] × [h]) to the photo [photo] sampled on the same
     * grid: inside the photo's frame shrunk by 4 cells (the prototype's 9 × 9 erosion), weighed by the structure's agreement whatever the lightness, with
     * structure in either picture counting.
     */
    fun fitColorGrid(ours: FloatArray, photo: Sampled, w: Int, h: Int): ColorGrid.Grid {
        val inside = erode(photo.inside, w, h, 4)
        val valid = FloatArray(w * h) { if (inside[it]) 1f else 0f }
        val same = agreement(ours, photo.rgb, valid, w, h, lightness = false, either = true)
        return ColorGrid.fit(ours, photo.rgb, FloatArray(w * h) { valid[it] * same[it] }, w, h)
    }

    /**
     * The detail's tables ([LEVELS] × [L_CENTERS] × [A_CENTERS], row by row): for each octave of the lightness the photo's local amplitude over ours (the
     * median of their log ratio), by the place's lightness and our amplitude, 0.8–1.8; fitted on half-size copies – [ours] the L* of our picture after
     * the colors and the light ([w] × [h]), [photo] the photo's L* on the same grid ([Placement.lightness]) – the finest octave taking the finest
     * fitted one's.
     */
    fun fitDetail(ours: FloatArray, photo: Sampled, w: Int, h: Int): FloatArray = fitDetail(ours, detailPhoto(photo))

    /**
     * The photo's side of [fitDetail] – where it lies on ours (eroded) and each octave's local amplitude – which doesn't depend on our picture: prepared
     * on another thread while the GPU tones and finishes ours.
     */
    class DetailPhoto internal constructor(val width: Int, val height: Int, internal val valid: BooleanArray, internal val amplitudes: List<FloatArray>)

    /** [DetailPhoto] of the photo's L* on our half-size grid ([Placement.lightness]). */
    fun detailPhoto(photo: Sampled): DetailPhoto {
        val w = photo.width
        val h = photo.height
        val (_, bp) = Pyramid.build(photo.rgb, w, h, LEVELS - FIT_SHIFT)
        return DetailPhoto(w, h, erode(photo.inside, w, h, 4), bp.map { amplitude(it) })
    }

    /** [fitDetail] with the photo's side prepared ([detailPhoto]); [ours] on the same grid. */
    fun fitDetail(ours: FloatArray, photo: DetailPhoto): FloatArray {
        val w = photo.width
        val h = photo.height
        require(ours.size == w * h) { "Our copy (${ours.size}) isn't the photo's grid ($w × $h)" }
        val levels = LEVELS - FIT_SHIFT
        val valid = photo.valid
        val (go, bo) = Pyramid.build(ours, w, h, levels)
        val rows = L_CENTERS.size
        val columns = A_CENTERS.size
        // One octave after another (their inner loops use every core; all at once held 80 MB more for little gain)
        val fitted = arrayOfNulls<FloatArray>(levels)
        for (j in 0 until levels) {
            val lw = go[j].width
            val lh = go[j].height
            val vj = nearest(valid, w, h, lw, lh)
            val ro = amplitude(bo[j])
            val rp = photo.amplitudes[j]
            val base = Pyramid.resizeLinear(go[levels - 1], lw, lh)
            val hist = IntArray(rows * columns * HIST)
            var total = 0
            for (i in 0 until lw * lh) {
                if (!vj[i]) continue
                total++
                val li = bin(L_EDGES, base[i])
                val ai = bin(A_EDGES, ro[i])
                val r = log2(rp[i].toDouble() / ro[i])
                val hb = ((r + HIST_RANGE) / (2 * HIST_RANGE) * HIST).toInt().coerceIn(0, HIST - 1)
                hist[(li * columns + ai) * HIST + hb]++
            }
            val need = max(50, (total * 0.002).toInt())
            val table = FloatArray(rows * columns) { 1f }
            val counts = IntArray(rows * columns) { cell -> (0 until HIST).sumOf { hist[cell * HIST + it] } }
            for (cell in 0 until rows * columns) {
                if (counts[cell] < need) continue
                // The first bin where the running count reaches half (NumPy's searchsorted on the cumulative sum)
                var run = 0
                var at = 0
                while (at < HIST - 1) {
                    run += hist[cell * HIST + at]
                    if (run >= counts[cell] / 2.0) break
                    at++
                }
                table[cell] = 2.0.pow((at + 0.5) / HIST * 2 * HIST_RANGE - HIST_RANGE).toFloat()
            }
            // An empty cell takes the nearest filled one of its lightness (the lower on a tie), else stays 1
            for (row in 0 until rows) {
                val filled = (0 until columns).filter { counts[row * columns + it] >= need }
                for (c in 0 until columns) {
                    if (counts[row * columns + c] >= need || filled.isEmpty()) continue
                    table[row * columns + c] = table[row * columns + filled.minBy { abs(it - c) }]
                }
            }
            fitted[j] = FloatArray(table.size) { cell ->
                val column = cell % columns
                (if (column < LOW_CAPS.size) min(table[cell], LOW_CAPS[column]) else table[cell]).coerceIn(GAIN_MIN, GAIN_MAX)
            }
        }
        val all = List(FIT_SHIFT) { fitted[0]!! } + fitted.map { it!! }
        return FloatArray(LEVELS * rows * columns) { all[it / (rows * columns)][it % (rows * columns)] }
    }

    private fun luma(rgb: FloatArray, i: Int) = LUMA[0] * rgb[i * 3] + LUMA[1] * rgb[i * 3 + 1] + LUMA[2] * rgb[i * 3 + 2]

    private fun srgb(x: Double): Double {
        val c = x.coerceIn(0.0, 1.0)
        return if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1 / 2.4) - 0.055
    }

    private fun linearFromSrgb(e: Float): Double = if (e <= 0.04045f) e / 12.92 else ((e + 0.055) / 1.055).pow(2.4)

    /** CIELAB L* (0–100) of a display sRGB color, from its linear luminance (the GPU's [Shaders.DETAIL_LIGHTNESS]). */
    private fun lightnessOf(r: Float, g: Float, b: Float): Float {
        val y = max(LUMA[0] * linearFromSrgb(r.coerceIn(0f, 1f)) + LUMA[1] * linearFromSrgb(g.coerceIn(0f, 1f)) + LUMA[2] * linearFromSrgb(b.coerceIn(0f, 1f)), 0.0)
        val f = if (y > 0.008856) Math.cbrt(y) else 7.787 * y + 16.0 / 116
        return (116 * f - 16).toFloat()
    }

    /** An octave's local amplitude: the root of its square blurred (σ [AMPLITUDE_SIGMA]), plus 0.001. */
    private fun amplitude(band: Pyramid.Level): FloatArray {
        val squared = Stats.blur(FloatArray(band.values.size) { band.values[it] * band.values[it] }, band.width, band.height, AMPLITUDE_SIGMA)
        return FloatArray(squared.size) { sqrt(max(squared[it], 0f)) + 1e-3f }
    }

    /** The bin of [edges] a value falls in (NumPy's searchsorted, side right, minus one; clipped to the bins). */
    private fun bin(edges: FloatArray, v: Float): Int {
        var i = 0
        while (i < edges.size && edges[i] <= v) i++
        return (i - 1).coerceIn(0, edges.size - 2)
    }

    /** A mask resized as OpenCV's nearest neighbor does (each output pixel the input's at floor(x · in / out)). */
    private fun nearest(mask: BooleanArray, w: Int, h: Int, ow: Int, oh: Int): BooleanArray = BooleanArray(ow * oh) { i ->
        val x = min((i % ow) * w / ow, w - 1)
        val y = min((i / ow) * h / oh, h - 1)
        mask[y * w + x]
    }

    private fun percentileSorted(sorted: FloatArray, q: Double): Double {
        val at = q / 100 * (sorted.size - 1)
        val low = at.toInt().coerceIn(0, sorted.size - 1)
        val high = (low + 1).coerceAtMost(sorted.size - 1)
        return sorted[low] + (sorted[high] - sorted[low]) * (at - low)
    }

    /** The first index whose value is at least [v] / above [v] (sorted values). */
    private fun lowerBound(sorted: FloatArray, v: Double): Int {
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid] < v) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBound(sorted: FloatArray, v: Double): Int {
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid] <= v) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** NumPy's median of sorted[from until to]. */
    private fun median(sorted: FloatArray, from: Int, to: Int): Double {
        val n = to - from
        return if (n % 2 == 1) sorted[from + n / 2].toDouble() else (sorted[from + n / 2 - 1].toDouble() + sorted[from + n / 2]) / 2
    }

    /** A mask shrunk by [r] pixels (a (2r+1)² minimum; outside the picture counts as inside, as OpenCV's erosion's border). */
    private fun erode(mask: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        // Separable: a row's minimum, then the column's
        val across = BooleanArray(w * h)
        Stats.parallel(h) { y ->
            for (x in 0 until w) {
                var all = true
                for (k in max(x - r, 0)..min(x + r, w - 1)) if (!mask[y * w + k]) all = false
                across[y * w + x] = all
            }
        }
        val out = BooleanArray(w * h)
        Stats.parallel(h) { y ->
            for (x in 0 until w) {
                var all = true
                for (k in max(y - r, 0)..min(y + r, h - 1)) if (!across[k * w + x]) all = false
                out[y * w + x] = all
            }
        }
        return out
    }

    /** OpenCV's normalized box filter (mirrored borders, reflect 101). */
    private fun box(values: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val across = FloatArray(w * h)
        Stats.parallel(h) { y ->
            for (x in 0 until w) {
                var s = 0.0
                for (k in -r..r) s += values[y * w + Stats.reflect(x + k, w)]
                across[y * w + x] = (s / (2 * r + 1)).toFloat()
            }
        }
        val out = FloatArray(w * h)
        Stats.parallel(h) { y ->
            for (x in 0 until w) {
                var s = 0.0
                for (k in -r..r) s += across[Stats.reflect(y + k, h) * w + x]
                out[y * w + x] = (s / (2 * r + 1)).toFloat()
            }
        }
        return out
    }

    /**
     * The prototype's `agreement`: the local structure correlated (flat places count as agreeing), and with [lightness] the lightness close too once the
     * whole picture's lightness is matched.
     */
    private fun agreement(ours: FloatArray, phone: FloatArray, valid: FloatArray, w: Int, h: Int, lightness: Boolean, either: Boolean = false): FloatArray {
        val n = w * h
        val lo = FloatArray(n) { luma(ours, it).toFloat() }
        val lp = FloatArray(n) { luma(phone, it).toFloat() }
        var count = 0
        for (i in 0 until n) if (valid[i] > 0.5f) count++
        if (count < 16) return FloatArray(n)
        val inside = IntArray(count)
        var at = 0
        for (i in 0 until n) if (valid[i] > 0.5f) inside[at++] = i
        // Each sorted once for its three percentiles (Stats.percentile sorts a copy each time)
        val vo = FloatArray(inside.size) { lo[inside[it]] }.also { it.sort() }
        val vp = FloatArray(inside.size) { lp[inside[it]] }.also { it.sort() }
        val qo = doubleArrayOf(percentileSorted(vo, 25.0), percentileSorted(vo, 75.0))
        val qp = doubleArrayOf(percentileSorted(vp, 25.0), percentileSorted(vp, 75.0))
        val slope = (qp[1] - qp[0]) / max(qo[1] - qo[0], 1e-3)
        val mo0 = percentileSorted(vo, 50.0)
        val mp0 = percentileSorted(vp, 50.0)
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
            // [either] (the color grid): structure in either picture counts – a flat blur in ours (someone passing right before the lens) over the
            // phone's textured pavement isn't the same thing; the color table and the light keep the flat-is-agreeing rule
            val structured = ((sqrt(max(if (either) max(co, cp) else min(co, cp), 0f)) - 0.01f) / 0.02f).coerceIn(0f, 1f)
            val same = 1 - structured * (1 - ((ncc - 0.3f) / 0.4f).coerceIn(0f, 1f))
            if (lightness) {
                val d = (mo[i] - mp[i]) / 0.12f
                same * exp(-d * d)
            } else {
                same
            }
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
    private fun fitLut(ours: FloatArray, phone: FloatArray, valid: FloatArray, priorWeight: Double = 200.0): FloatArray {
        val s = LUT
        val num = DoubleArray(s * s * s * 3)
        val den = DoubleArray(s * s * s)
        val prior = globalAffine(ours, phone, valid, 0.05f)
        for (i in valid.indices) {
            val w = valid[i].toDouble()
            if (valid[i] <= 0.05f) continue
            // No arrays per pixel (the same arithmetic in the same order)
            val p0 = ours[i * 3].toDouble().coerceIn(0.0, 1.0) * (s - 1)
            val p1 = ours[i * 3 + 1].toDouble().coerceIn(0.0, 1.0) * (s - 1)
            val p2 = ours[i * 3 + 2].toDouble().coerceIn(0.0, 1.0) * (s - 1)
            val a0 = floor(p0).toInt()
            val a1 = floor(p1).toInt()
            val a2 = floor(p2).toInt()
            val f0 = p0 - a0
            val f1 = p1 - a1
            val f2 = p2 - a2
            for (d in 0 until 8) {
                val o0 = (d shr 2) and 1
                val o1 = (d shr 1) and 1
                val o2 = d and 1
                var wt = w
                wt *= if (o0 == 1) f0 else 1 - f0
                wt *= if (o1 == 1) f1 else 1 - f1
                wt *= if (o2 == 1) f2 else 1 - f2
                val node = (min(a0 + o0, s - 1) * s + min(a1 + o1, s - 1)) * s + min(a2 + o2, s - 1)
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
        // A little smoothing between neighboring colors (5 taps, σ 0.7, edges repeated – the prototype's cv2_blur_axis)
        var out = lut
        for (axis in 0 until 3) out = blurAxis(out, intArrayOf(s, s, s), 3, axis, 0.7)
        return FloatArray(out.size) { out[it].toFloat() }
    }

    /** The table on an RGB picture (trilinear between the nodes). */
    private fun applyLut(rgb: FloatArray, lut: FloatArray): FloatArray {
        val s = LUT
        val n = rgb.size / 3
        val out = FloatArray(rgb.size)
        Stats.parallel(n) { i ->
            val p0 = rgb[i * 3].coerceIn(0f, 1f) * (s - 1)
            val p1 = rgb[i * 3 + 1].coerceIn(0f, 1f) * (s - 1)
            val p2 = rgb[i * 3 + 2].coerceIn(0f, 1f) * (s - 1)
            val a0 = floor(p0).toInt()
            val a1 = floor(p1).toInt()
            val a2 = floor(p2).toInt()
            val f0 = p0 - a0
            val f1 = p1 - a1
            val f2 = p2 - a2
            var r = 0f
            var g = 0f
            var b = 0f
            for (d in 0 until 8) {
                val o0 = (d shr 2) and 1
                val o1 = (d shr 1) and 1
                val o2 = d and 1
                var wt = 1f
                wt *= if (o0 == 1) f0 else 1 - f0
                wt *= if (o1 == 1) f1 else 1 - f1
                wt *= if (o2 == 1) f2 else 1 - f2
                val node = ((min(a0 + o0, s - 1) * s) + min(a1 + o1, s - 1)) * s + min(a2 + o2, s - 1)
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
     * [l, l, l, 1] leaning on the whole picture's one where a cell has little to go by, smoothed across the grid weighing each cell by its samples (a cell
     * with plenty keeps its own fit, an empty one takes its neighbors'); reduced to (gain, offset) of the lightness.
     */
    private fun fitLight(ours: FloatArray, phone: FloatArray, valid: FloatArray, w: Int, h: Int, ridge: Double = 1e-3): Triple<FloatArray, Int, Int> {
        val gy = CELLS * h / max(h, w) + 1
        val gx = CELLS * w / max(h, w) + 1
        val bins = BINS
        val xtx = DoubleArray(gy * gx * bins * 16)
        val xty = DoubleArray(gy * gx * bins * 4)
        val g = Array(4) { DoubleArray(4) }
        val gb = Array(4) { DoubleArray(1) }
        val x = DoubleArray(4)
        for (yy in 0 until h) for (xx in 0 until w) {
            val i = yy * w + xx
            val lo = luma(ours, i).coerceIn(1e-3, 1.0)
            val lp = luma(phone, i).coerceIn(1e-3, 1.0)
            x[0] = lo
            x[1] = lo
            x[2] = lo
            x[3] = 1.0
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

    /** OpenCV's pyrDown, pyrUp and linear resize on single-channel pictures, as the GPU's [Shaders.pyrDown] and its up-sampling do them. */
    internal object Pyramid {
        class Level(val width: Int, val height: Int, val values: FloatArray)

        /** A Gaussian pyramid of [levels] + 1 levels and its [levels] octaves (each level minus the next one up-sampled). */
        fun build(values: FloatArray, w: Int, h: Int, levels: Int): Pair<List<Level>, List<Level>> {
            val g = ArrayList<Level>()
            g += Level(w, h, values)
            for (l in 1..levels) g += down(g[l - 1])
            val bands = (0 until levels).map { j ->
                val up = up(g[j + 1], g[j].width, g[j].height)
                Level(g[j].width, g[j].height, FloatArray(g[j].values.size) { g[j].values[it] - up[it] })
            }
            return g to bands
        }

        /** 5 × 5 binomial, mirrored (reflect 101), every other pixel: (w + 1) / 2 × (h + 1) / 2. */
        fun down(src: Level): Level {
            val k = floatArrayOf(1f, 4f, 6f, 4f, 1f)
            val ow = (src.width + 1) / 2
            val oh = (src.height + 1) / 2
            val out = FloatArray(ow * oh)
            Stats.parallel(oh) { y ->
                for (x in 0 until ow) {
                    var sum = 0f
                    for (j in 0 until 5) {
                        val yy = Stats.reflect(y * 2 + j - 2, src.height)
                        var line = 0f
                        for (i in 0 until 5) line += k[i] * src.values[yy * src.width + Stats.reflect(x * 2 + i - 2, src.width)]
                        sum += k[j] * line
                    }
                    out[y * ow + x] = sum / 256f
                }
            }
            return Level(ow, oh, out)
        }

        /** OpenCV's pyrUp to [ow] × [oh]: even outputs (1, 6, 1) / 8 around their source, odd ones (½, ½); left and top mirrored, right and bottom repeated. */
        fun up(src: Level, ow: Int, oh: Int): FloatArray {
            val out = FloatArray(ow * oh)
            Stats.parallel(oh) { y ->
                val ax = IntArray(3)
                val ay = IntArray(3)
                val wx = FloatArray(3)
                val wy = FloatArray(3)
                taps(y, src.height, ay, wy)
                for (x in 0 until ow) {
                    taps(x, src.width, ax, wx)
                    var sum = 0f
                    for (j in 0 until 3) {
                        var line = 0f
                        for (i in 0 until 3) line += wx[i] * src.values[ay[j] * src.width + ax[i]]
                        sum += wy[j] * line
                    }
                    out[y * ow + x] = sum
                }
            }
            return out
        }

        private fun taps(x: Int, n: Int, at: IntArray, w: FloatArray) {
            if (n == 1) {
                at.fill(0)
                w[0] = 1f; w[1] = 0f; w[2] = 0f
                return
            }
            if (x and 1 == 0) {
                val i = x / 2
                at[0] = if (i - 1 < 0) 1 else i - 1
                at[1] = i
                at[2] = min(i + 1, n - 1)
                w[0] = 1f / 8; w[1] = 6f / 8; w[2] = 1f / 8
            } else {
                val i = (x - 1) / 2
                at[0] = i
                at[1] = min(i + 1, n - 1)
                at[2] = i
                w[0] = 0.5f; w[1] = 0.5f; w[2] = 0f
            }
        }

        /** OpenCV's linear resize (half-pixel centers, the edge held). */
        fun resizeLinear(src: Level, ow: Int, oh: Int): FloatArray {
            val out = FloatArray(ow * oh)
            Stats.parallel(oh) { y ->
                val (y0, y1, fy) = position(y, oh, src.height)
                for (x in 0 until ow) {
                    val (x0, x1, fx) = position(x, ow, src.width)
                    val top = src.values[y0 * src.width + x0] * (1 - fx) + src.values[y0 * src.width + x1] * fx
                    val bottom = src.values[y1 * src.width + x0] * (1 - fx) + src.values[y1 * src.width + x1] * fx
                    out[y * ow + x] = top * (1 - fy) + bottom * fy
                }
            }
            return out
        }

        private fun position(o: Int, outSize: Int, inSize: Int): Triple<Int, Int, Float> {
            val at = (o + 0.5f) * inSize / outSize - 0.5f
            var i0 = floor(at).toInt()
            var f = at - i0
            if (at < 0) {
                i0 = 0
                f = 0f
            }
            if (i0 >= inSize - 1) {
                i0 = inSize - 1
                f = 0f
            }
            return Triple(i0, min(i0 + 1, inSize - 1), f)
        }
    }

    /**
     * Where the phone's photo lies on ours: a scale and a shift (both pictures lie as the sensor does; the phone's frame is a little narrower – 14.6 %
     * at 1× on the Pixel – and shifted by the hand between the two). The scale searched coarse to fine, the shift by phase correlation at each.
     */
    internal object Registration {
        fun place(ours: FloatArray, w: Int, h: Int, fullWidth: Int, fullHeight: Int, guide: GuideImage, remembered: Double? = null): Placement? {
            val gray = FloatArray(w * h) { luma(ours, it).toFloat() }
            // The search on a quarter of the photo's size, as it was tuned: each of our small pixels covers 8 × 8 of ours, which a finer photo's single
            // samples would alias (a lower peak)
            val search = if (guide.subsample < 4 && 4 % guide.subsample == 0) guide.reduced(4 / guide.subsample) else guide
            // The guide's pixels per our full-size pixel, taking both pictures' full widths into account
            val guideFull = search.width.toDouble() * search.subsample
            val base = guideFull / fullWidth * guide.zoom.coerceAtLeast(1.0)
            // The scale on a half-size copy, coarse (2 % steps over the lenses' possible crops) then 0.4 % around the best; last 0.1 % steps with the
            // shift on the full small copy, ±1.2 % (the half-size peak can sit a step or two off where people moved; a scale off by 0.2 % already moves
            // the corners by half a small pixel)
            val half = Search(gray, w, h, fullWidth, fullHeight, search, step = 2)
            fun around(center: Double) = half.best((-5..5).map { center + it * base * 0.004 })
            // D49: from the scale last found for these sizes and zoom, unless its best lies at the edge of the ±2 % searched around it or is weaker
            // than a clear match (the diag scenes' 0.16–0.61; the camera may have taken its photo with another lens) – then the whole range
            val near = remembered?.let { r -> around(base * r)?.takeIf { it.score >= NEAR_SCORE && abs(it.scale - base * r) < base * 0.019 } }
            val fine = near ?: around((half.best((0..40).map { base * (0.85 + it * 0.02) }) ?: return null).scale) ?: return null
            // On the full small copy ±1.2 % in 0.4 % steps, then 0.1 % steps around the best (14 correlations where 25 found the same peak)
            val full = Search(gray, w, h, fullWidth, fullHeight, search, step = 1)
            val rough = full.best((-3..3).map { fine.scale + it * base * 0.004 }) ?: return null
            val best = full.best((-3..3).map { rough.scale + it * base * 0.001 }) ?: return null
            // A weak or edge-of-range peak: not the same picture
            // A score that isn't a number (NaN from the copies) is no match either
            if (!(best.score >= MIN_SCORE)) return null
            return Placement(guide, fullWidth, fullHeight, best.scale, best.tx, best.ty, best.score, best.scale / base)
        }

        private class Candidate(val scale: Double, val tx: Double, val ty: Double, val score: Double)

        /** Our cell u of a [w]-wide grid (its center) in the guide's pixels across: around both centers, at [scale], shifted by [tx] guide pixels. */
        private fun guideX(u: Int, w: Int, fullWidth: Int, guide: GuideImage, scale: Double, tx: Double): Double {
            val px = (u + 0.5) * fullWidth / w - fullWidth / 2.0
            val f = guide.subsample.toDouble()
            return (px * scale + guide.width * f / 2.0 + tx) / f - 0.5
        }

        /** As [guideX], down. */
        private fun guideY(v: Int, h: Int, fullHeight: Int, guide: GuideImage, scale: Double, ty: Double): Double {
            val py = (v + 0.5) * fullHeight / h - fullHeight / 2.0
            val f = guide.subsample.toDouble()
            return (py * scale + guide.height * f / 2.0 + ty) / f - 0.5
        }

        /** The photo's RGB at (x, y) (bilinear, the edge held), added to [into]. */
        fun bilinear(guide: GuideImage, x: Double, y: Double, into: FloatArray) {
            val x0 = floor(x).toInt().coerceIn(0, guide.width - 1)
            val y0 = floor(y).toInt().coerceIn(0, guide.height - 1)
            val x1 = min(x0 + 1, guide.width - 1)
            val y1 = min(y0 + 1, guide.height - 1)
            val fx = (x - x0).toFloat().coerceIn(0f, 1f)
            val fy = (y - y0).toFloat().coerceIn(0f, 1f)
            for (c in 0 until 3) {
                into[c] += (guide.at(x0, y0, c) * (1 - fx) + guide.at(x1, y0, c) * fx) * (1 - fy) + (guide.at(x0, y1, c) * (1 - fx) + guide.at(x1, y1, c) * fx) * fy
            }
        }

        /**
         * The photo's RGB at (x, y) by OpenCV's cubic (a = −0.75, the edge held), each channel within 0..1 as the prototype's 8-bit warp saturates,
         * added to [into].
         */
        fun bicubic(guide: GuideImage, x: Double, y: Double, into: FloatArray) {
            val x0 = floor(x).toInt()
            val y0 = floor(y).toInt()
            val tx = (x - x0).toFloat()
            val ty = (y - y0).toFloat()
            // OpenCV's weights (a = −0.75) of the four samples around the point, written out: millions of samples, no array each
            val wx0 = cubicFar(tx + 1)
            val wx1 = cubicNear(tx)
            val wx2 = cubicNear(1 - tx)
            val wx3 = 1 - wx0 - wx1 - wx2
            val wy0 = cubicFar(ty + 1)
            val wy1 = cubicNear(ty)
            val wy2 = cubicNear(1 - ty)
            val wy3 = 1 - wy0 - wy1 - wy2
            val xs0 = (x0 - 1).coerceIn(0, guide.width - 1)
            val xs1 = x0.coerceIn(0, guide.width - 1)
            val xs2 = (x0 + 1).coerceIn(0, guide.width - 1)
            val xs3 = (x0 + 2).coerceIn(0, guide.width - 1)
            val ys0 = (y0 - 1).coerceIn(0, guide.height - 1)
            val ys1 = y0.coerceIn(0, guide.height - 1)
            val ys2 = (y0 + 1).coerceIn(0, guide.height - 1)
            val ys3 = (y0 + 2).coerceIn(0, guide.height - 1)
            for (c in 0 until 3) {
                fun row(y: Int) = wx0 * guide.at(xs0, y, c) + wx1 * guide.at(xs1, y, c) + wx2 * guide.at(xs2, y, c) + wx3 * guide.at(xs3, y, c)
                into[c] += (wy0 * row(ys0) + wy1 * row(ys1) + wy2 * row(ys2) + wy3 * row(ys3)).coerceIn(0f, 1f)
            }
        }

        /** OpenCV's cubic weight (a = −0.75) at a distance [d] of 0..1. */
        private fun cubicNear(d: Float): Float = ((A_CUBIC + 2) * d - (A_CUBIC + 3)) * d * d + 1

        /** OpenCV's cubic weight at a distance [d] of 1..2. */
        private fun cubicFar(d: Float): Float = ((A_CUBIC * d - 5 * A_CUBIC) * d + 8 * A_CUBIC) * d - 4 * A_CUBIC

        private const val A_CUBIC = -0.75f

        /** The photo's luma at (x, y), bilinear (no array per sample: the search takes millions). */
        private fun guideGray(guide: GuideImage, x: Double, y: Double): Float {
            val x0 = floor(x).toInt().coerceIn(0, guide.width - 1)
            val y0 = floor(y).toInt().coerceIn(0, guide.height - 1)
            val x1 = min(x0 + 1, guide.width - 1)
            val y1 = min(y0 + 1, guide.height - 1)
            val fx = (x - x0).toFloat().coerceIn(0f, 1f)
            val fy = (y - y0).toFloat().coerceIn(0f, 1f)
            var gray = 0.0
            for (c in 0 until 3) {
                val v = (guide.at(x0, y0, c) * (1 - fx) + guide.at(x1, y0, c) * fx) * (1 - fy) + (guide.at(x0, y1, c) * (1 - fx) + guide.at(x1, y1, c) * fx) * fy
                gray += LUMA[c] * v
            }
            return gray.toFloat()
        }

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
                scales.parallelStream().map { at(it) }.toList().filterNotNull().filter { it.score.isFinite() }.maxByOrNull { it.score }

            private fun at(scale: Double): Candidate? {
                val re = DoubleArray(n * n)
                val im = DoubleArray(n * n)
                var inside = 0
                fill(re, n, sw, sh) { x, y ->
                    val gx = guideX(x * step, w, fullWidth, guide, scale, 0.0)
                    val gy = guideY(y * step, h, fullHeight, guide, scale, 0.0)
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

        /** From this peak up a match near the scale last found is taken without searching the whole range. */
        const val NEAR_SCORE = 0.1
    }

    /** A plain radix-2 FFT for the registration's squares (and [PhonePlace]'s tiles; the inverse scaled by 1/n a side). */
    internal object Fft {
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
