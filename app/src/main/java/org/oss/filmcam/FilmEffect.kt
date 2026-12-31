package org.oss.filmcam

import android.graphics.Bitmap
import java.util.Random
import java.util.stream.IntStream
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Film look fitted by least squares from source -> reference-app photo pairs: a colour
 * polynomial with radial falloff and highlight glows on a slightly blurred source, fine
 * detail put back, then grain. One code path for live preview, shutter and gallery import.
 * Coefficients come from the scripts in rea-out/ (day: set2/anchor.py and set4/ceil.py;
 * night: night_glow.py); do not hand-tune.
 */
object FilmEffect {

    const val SOFT_SIGMA = 1.3f
    val BLOOM_SIGMAS = floatArrayOf(3f, 10f, 30f)
    // Saved day photos: measured from two imports of one picture into the reference (rea-out/set5/fitg.py).
    private const val GRAIN_STD_PHOTO = 7.3f
    private const val CHROMA_PHOTO = 1.3f
    // Clips: finer and almost colourless, measured between still frames of the reference app's clip.
    private const val VIDEO_GRAIN_STD = 4.8f
    private const val VIDEO_CHROMA = 0.75f
    private const val VIDEO_GRAIN_SIGMA = 0.65f
    @Volatile
    private var lastDark = false
    // Live preview, day: the reference app's screen shows more and more colourful grain than its saved clips.
    private const val PREVIEW_GRAIN_STD = 5.2f
    private const val PREVIEW_CHROMA = 1.6f
    private const val GRAIN_STD_NIGHT = 10f

    /** Which look to use; AUTO lets the picture decide. */
    const val AUTO = 0
    const val DAY = 1
    const val NIGHT = 2
    @Volatile
    var mode = AUTO
    @Volatile
    private var autoNight = false
    /** Scene light in EV (ISO 100), from the camera or the photo's EXIF; NaN when unknown. */
    @Volatile
    var sceneEv = Float.NaN
    @Volatile
    var holdLook = false

    /**
     * Night when the place is dark: below about EV 2.6 the reference app switched to its night look
     * (EV 2.0 and 2.4 night, 2.8, 3.3 and 4.5 day). The 2.5..2.7 gap stops flicker.
     * Without exposure data the picture itself has to decide. A [still] only reads the preview's state.
     */
    private fun isNight(argb: IntArray, light: Float, still: Boolean): Boolean {
        if (holdLook && !still) return autoNight
        val night = when {
            light.isNaN() -> looksNight(argb, undecided = !still && autoNight)
            light < 2.5f -> true
            light > 2.7f -> false
            else -> autoNight
        }
        if (!still) autoNight = night
        return night
    }

    /**
     * The reference app picks a look by itself. This rule agreed with it on 17 photos
     * (rea-out/set3/auto.py): night when the highlights stay short of white and the picture is not sky-blue.
     * The 226..234 gap keeps the live preview from flickering between the two.
     */
    private fun looksNight(argb: IntArray, undecided: Boolean): Boolean {
        val histogram = IntArray(256)
        var blueness = 0L
        for (p in argb) {
            val r = p shr 16 and 255
            val g = p shr 8 and 255
            val b = p and 255
            histogram[(299 * r + 587 * g + 114 * b) / 1000]++
            blueness += b - r
        }
        var above = argb.size / 20 // the brightest 5 %
        var p95 = 255
        while (p95 > 0 && above > histogram[p95]) above -= histogram[p95--]
        return when {
            blueness < -15L * argb.size || p95 > 234 -> false
            p95 < 226 -> true
            else -> undecided // an imported photo must not depend on what the camera sees right now: day
        }
    }
    const val DETAIL = 0.7f // source detail put back; with SHARPEN, see rea-out/hp.py
    const val SHARPEN = 0.5f
    // Day highlights came out less white and less blue than the reference, and the darkest tones deeper:
    // level in to level out, fitted per channel on matched views (preview, video and photos).
    val TONE_RG = intArrayOf(0, 8, 30, 225, 238, 247, 255) to intArrayOf(3, 12, 30, 225, 248, 254, 255)
    val TONE_B = intArrayOf(0, 8, 30, 150, 170, 196, 215, 234, 246, 255) to intArrayOf(3, 12, 30, 151, 173, 206, 230, 249, 254, 255)

    private fun tone(v: Float, curve: Pair<IntArray, IntArray>): Float {
        val (x, y) = curve
        val level = v * 255f
        var i = 0
        while (i < x.size - 2 && level > x[i + 1]) i++
        return (y[i] + (y[i + 1] - y[i]) * (level - x[i]) / (x[i + 1] - x[i])) / 255f
    }
    const val BLOOM_DOWN = 4
    // Edge softness, fitted on ten day pairs (rea-out/set2/safe.py).
    const val EDGE_SIGMA = 1.5f
    const val EDGE_START = 0.3f
    const val EDGE_END = 0.8f
    // The reference's day pictures also smear the corners outwards from the centre, like a zoom blur:
    // this many pixels of a 640 px picture, fitted on screen recordings of its preview.
    const val EDGE_SMEAR = 4f
    /** Extra highlight glow as (highlight threshold, sigma); cross-validated in rea-out/search.py. */
    val GLOW = arrayOf(0.45f to 6f, 0.45f to 24f, 0.85f to 3f, 0.85f to 12f)
    private const val TILE = 512
    // 2 px wide colour speckle: finer noise is thrown away by JPEG 4:2:0 (rea-out/set3/fitgrain.py).
    private const val CHROMA_SIGMA = 0.7f
    private const val CHROMA_NIGHT = 0.9f

    /** Built once: fresh noise per frame would dominate the preview cost. */
    private val tiles: Array<FloatArray> by lazy {
        val rnd = Random()
        Array(4) { grain(rnd, if (it == 0) 0.5f else CHROMA_SIGMA) } // 0 = brightness, 1..3 = colour
    }

    private val gpu by lazy { runCatching { GpuEffect() }.onFailure { it.printStackTrace() }.getOrNull() }

    fun apply(src: Bitmap, longEdge: Int = 640, still: Boolean = false, light: Float = sceneEv): Bitmap {
        val bmp = downscale(src, longEdge)
        val w = bmp.width
        val h = bmp.height
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        val scale = longEdge / 640f
        val dark = if (mode == AUTO) isNight(argb, light, still) else mode == NIGHT // one value for the whole frame
        val coef = if (dark) COEF_NIGHT else COEF
        if (!still) lastDark = dark
        // Live frames are developed on the GPU; the code below is for saved photos and as the fallback.
        if (!still) gpu?.let { g -> runCatching { g.render(bmp, dark, scale) }.onFailure { it.printStackTrace() }.getOrNull()?.let { return it } }

        val raw = Array(3) { FloatArray(w * h) }
        for (i in argb.indices) {
            val p = argb[maxOf(i - w, i % w)] // reference output sits 1px lower
            raw[0][i] = (p shr 16 and 255) / 255f
            raw[1][i] = (p shr 8 and 255) / 255f
            raw[2][i] = (p and 255) / 255f
        }
        val base = parallel(3) { blur(raw[it], w, h, SOFT_SIGMA * scale) }
        // Glows are low-frequency, so they are computed at quarter size.
        val sw = (w + BLOOM_DOWN - 1) / BLOOM_DOWN
        val sh = (h + BLOOM_DOWN - 1) / BLOOM_DOWN
        val luminance = FloatArray(w * h) { 0.299f * raw[0][it] + 0.587f * raw[1][it] + 0.114f * raw[2][it] }
        fun highlights(threshold: Float): FloatArray {
            val small = FloatArray(sw * sh)
            val count = IntArray(sw * sh)
            for (y in 0 until h) for (x in 0 until w) {
                val j = y / BLOOM_DOWN * sw + x / BLOOM_DOWN
                small[j] += ((luminance[y * w + x] - threshold) / (1f - threshold)).coerceIn(0f, 1f)
                count[j]++
            }
            for (j in small.indices) small[j] /= count[j].toFloat()
            return small
        }
        fun spread(small: FloatArray, sigma: Float) = upscale(blur(small, sw, sh, sigma * scale / BLOOM_DOWN), sw, sh, w, h)
        val bright = highlights(0.7f)
        // Thresholds repeat in GLOW, so each highlight map is made once; then all seven spreads share the cores.
        val lit = GLOW.map { it.first }.distinct().associateWith { highlights(it) }
        val spreads = parallel(3 + GLOW.size) {
            if (it < 3) spread(bright, BLOOM_SIGMAS[it]) else spread(lit.getValue(GLOW[it - 3].first), GLOW[it - 3].second)
        }
        val bloom = spreads.copyOfRange(0, 3)
        val glow = spreads.copyOfRange(3, spreads.size)


        val color = Array(3) { FloatArray(w * h) }
        IntStream.range(0, h).parallel().forEach { y ->
            val f = FloatArray(coef[0].size)
            val dy = (y + 0.5f - h / 2f) / (h / 2f)
            for (x in 0 until w) {
                val i = y * w + x
                val dx = (x + 0.5f - w / 2f) / (w / 2f)
                val d2 = (dx * dx + dy * dy) / 2f
                val r = base[0][i]
                val g = base[1][i]
                val b = base[2][i]
                var n = 0
                var rp = 1f
                for (a in 0..3) {
                    var gp = 1f
                    for (c in 0..3 - a) {
                        var bp = 1f
                        for (e in 0..3 - a - c) {
                            f[n++] = rp * gp * bp
                            bp *= b
                        }
                        gp *= g
                    }
                    rp *= r
                }
                var p = d2
                for (t in 0..1) {
                    f[n++] = p
                    f[n++] = p * r
                    f[n++] = p * g
                    f[n++] = p * b
                    p *= d2
                }
                val mean = (r + g + b) / 3f
                for (t in 0..2) {
                    val v = bloom[t][i]
                    f[n++] = v
                    f[n++] = v * mean
                    f[n++] = v * d2
                }
                for (map in glow) {
                    val v = map[i]
                    f[n++] = v
                    f[n++] = v * r
                    f[n++] = v * g
                    f[n++] = v * b
                }
                if (!dark) { // day also has the fourth-degree colour terms
                    var r4 = 1f
                    for (a in 0..4) {
                        var g4 = 1f
                        for (c in 0..4 - a) {
                            var b4 = 1f
                            repeat(4 - a - c) { b4 *= b }
                            f[n++] = r4 * g4 * b4
                            g4 *= g
                        }
                        r4 *= r
                    }
                }
                // The night colour model turns a blown-out window yellowish; the reference app keeps it white.
                val white = if (dark) ((minOf(r, g, b) - 0.72f) / 0.15f).coerceIn(0f, 1f) else 0f
                for (ch in 0..2) {
                    val k = coef[ch]
                    var s = 0f
                    for (j in k.indices) s += k[j] * f[j]
                    s = s.coerceIn(0f, 1f)
                    val out = s + white * (1f - s) // pure white, as the reference app's windows
                    color[ch][i] = if (dark) out else tone(out, if (ch == 2) TONE_B else TONE_RG)
                }
            }
        }

        val luma = FloatArray(w * h) { 0.299f * color[0][it] + 0.587f * color[1][it] + 0.114f * color[2][it] }
        val rawLuma = FloatArray(w * h) { 0.299f * raw[0][it] + 0.587f * raw[1][it] + 0.114f * raw[2][it] }
        val (soft, rawSoft) = parallel(2) { blur(if (it == 0) luma else rawLuma, w, h, scale) }
        for (i in 0 until w * h) {
            val detail = DETAIL * (rawLuma[i] - rawSoft[i]) + SHARPEN * (luma[i] - soft[i])
            for (channel in color) channel[i] += detail
        }
        if (!dark) softenEdges(color, w, h, EDGE_SIGMA * scale, EDGE_SMEAR * scale)
        if (!dark && still) Halo.apply(color, w, h)
        for (i in argb.indices) {
            var pixel = -0x1000000
            for (ch in 0..2) pixel = pixel or ((color[ch][i] * 255f + 0.5f).toInt().coerceIn(0, 255) shl (16 - 8 * ch))
            argb[i] = pixel
        }
        // Only saved photos get grain here; preview and clips add their own, finer one.
        if (still) speckle(argb, w, h, if (dark) GRAIN_STD_NIGHT else GRAIN_STD_PHOTO * grainScale(light), if (dark) CHROMA_NIGHT else CHROMA_PHOTO)
        return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun speckle(argb: IntArray, w: Int, h: Int, std: Float, chroma: Float) {
        val noise = tiles
        val rnd = Random()
        val offX = IntArray(4) { rnd.nextInt(TILE) }
        val offY = IntArray(4) { rnd.nextInt(TILE) }
        IntStream.range(0, h).parallel().forEach { y ->
            fun tile(t: Int, x: Int) = noise[t][((y + offY[t]) % TILE) * TILE + (x + offX[t]) % TILE]
            for (x in 0 until w) {
                val i = y * w + x
                val mono = tile(0, x)
                var pixel = -0x1000000
                for (ch in 0..2) {
                    val v = ((argb[i] shr (16 - 8 * ch) and 255) + std * (mono + chroma * tile(ch + 1, x)) + 0.5f).toInt()
                    pixel = pixel or (v.coerceIn(0, 255) shl (16 - 8 * ch))
                }
                argb[i] = pixel
            }
        }
    }

    /** The preview picture of a clean frame: enlarged first, so the grain is as fine as in a saved clip. */
    fun speckled(clean: Bitmap): Bitmap {
        val w = clean.width * 2
        val h = clean.height * 2
        val argb = IntArray(w * h)
        Bitmap.createScaledBitmap(clean, w, h, true).getPixels(argb, 0, w, 0, 0, w, h)
        val std = if (lastDark) GRAIN_STD_NIGHT else PREVIEW_GRAIN_STD * grainScale(sceneEv)
        speckle(argb, w, h, std, if (lastDark) CHROMA_NIGHT else PREVIEW_CHROMA)
        return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Grain tile for the video shader, at the clip's own resolution: 128 + 32 * unit noise. */
    fun videoGrain(): Bitmap {
        val rnd = Random()
        val n = Array(4) { grain(rnd, VIDEO_GRAIN_SIGMA) }
        val argb = IntArray(TILE * TILE) { i ->
            var pixel = -0x1000000
            for (ch in 0..2) {
                val v = (128.5f + 32f * (n[0][i] + VIDEO_CHROMA * n[ch + 1][i])).toInt()
                pixel = pixel or (v.coerceIn(0, 255) shl (16 - 8 * ch))
            }
            pixel
        }
        return Bitmap.createBitmap(argb, TILE, TILE, Bitmap.Config.ARGB_8888)
    }

    /** Grain strength in 0..255 steps for a clip frame. */
    fun videoStd(): Float = if (lastDark) GRAIN_STD_NIGHT else VIDEO_GRAIN_STD * grainScale(sceneEv)

    /**
     * The reference app's camera grain fades in a bright day scene (measured at EV 5.0..7.4).
     * ponytail: the 3.0..5.4 ramp fits pairs at EV 4.0 and 5.0, nothing below is measured yet.
     */
    private fun grainScale(ev: Float): Float = if (ev.isNaN()) 1f else 1f - 0.72f * ((ev - 3f) / 2.4f).coerceIn(0f, 1f)

    /** Cheap-lens softness: fades into a blurred copy away from the centre (seen in day shots only). */
    private fun softenEdges(color: Array<FloatArray>, w: Int, h: Int, sigma: Float, length: Float) {
        IntStream.range(0, color.size).parallel().forEach { c ->
            val channel = color[c]
            val blurred = blur(channel, w, h, sigma)
            for (y in 0 until h) for (x in 0 until w) {
                val dx = (x + 0.5f - w / 2f) / (w / 2f)
                val dy = (y + 0.5f - h / 2f) / (h / 2f)
                // 0 at the centre, 1 in the corners
                val t = ((sqrt((dx * dx + dy * dy) / 2f) - EDGE_START) / (EDGE_END - EDGE_START)).coerceIn(0f, 1f)
                val i = y * w + x
                channel[i] += t * (blurred[i] - channel[i])
            }
            val soft = channel.copyOf()
            for (y in 0 until h) for (x in 0 until w) {
                val px = x + 0.5f - w / 2f
                val py = y + 0.5f - h / 2f
                val dx = px / (w / 2f)
                val dy = py / (h / 2f)
                val t = ((sqrt((dx * dx + dy * dy) / 2f) - EDGE_START) / (EDGE_END - EDGE_START)).coerceIn(0f, 1f)
                if (t == 0f) continue
                val reach = length * t / sqrt(px * px + py * py)
                var sum = 0f
                for (s in -4..4) { // nine taps along the line to the centre, read between pixels
                    val sx = (x + px * reach * s / 8f).coerceIn(0f, w - 1f)
                    val sy = (y + py * reach * s / 8f).coerceIn(0f, h - 1f)
                    val x0 = minOf(sx.toInt(), w - 2)
                    val y0 = minOf(sy.toInt(), h - 2)
                    val fx = sx - x0
                    val j = y0 * w + x0
                    val top = soft[j] + (soft[j + 1] - soft[j]) * fx
                    val bottom = soft[j + w] + (soft[j + w + 1] - soft[j + w]) * fx
                    sum += top + (bottom - top) * (sy - y0)
                }
                channel[y * w + x] = sum / 9f
            }
        }
    }

    /** Halves before the final scale: one big bilinear step aliases into fake sharpness. */
    fun downscale(src: Bitmap, longEdge: Int): Bitmap {
        var b = src
        while (maxOf(b.width, b.height) >= longEdge * 2) {
            b = Bitmap.createScaledBitmap(b, b.width / 2, b.height / 2, true)
        }
        val scale = longEdge.toFloat() / maxOf(b.width, b.height)
        return Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true)
    }

    private fun upscale(src: FloatArray, sw: Int, sh: Int, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / BLOOM_DOWN - 0.5f).coerceIn(0f, sh - 1f)
            val y0 = fy.toInt()
            val y1 = minOf(y0 + 1, sh - 1)
            val ty = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5f) / BLOOM_DOWN - 0.5f).coerceIn(0f, sw - 1f)
                val x0 = fx.toInt()
                val x1 = minOf(x0 + 1, sw - 1)
                val tx = fx - x0
                val top = src[y0 * sw + x0] * (1 - tx) + src[y0 * sw + x1] * tx
                val bottom = src[y1 * sw + x0] * (1 - tx) + src[y1 * sw + x1] * tx
                out[y * w + x] = top * (1 - ty) + bottom * ty
            }
        }
        return out
    }

    /** Slightly clumped unit-variance noise, matching the reference grain size. */
    private fun grain(rnd: Random, sigma: Float): FloatArray {
        val n = blur(FloatArray(TILE * TILE) { rnd.nextGaussian().toFloat() }, TILE, TILE, sigma)
        var sum = 0.0
        for (v in n) sum += v * v
        val std = sqrt(sum / n.size).toFloat()
        for (i in n.indices) n[i] /= std
        return n
    }

    private fun blur(src: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
        val r = maxOf(1, (3 * sigma + 0.5f).toInt())
        val k = FloatArray(2 * r + 1) { exp(-0.5f * ((it - r) / sigma) * ((it - r) / sigma)) }
        val total = k.sum()
        for (i in k.indices) k[i] /= total
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        // Only the margins need their sample position clamped; the middle of a row never leaves it.
        val left = minOf(r, w)
        val right = maxOf(left, w - r)
        IntStream.range(0, h).parallel().forEach { y ->
            val row = y * w
            fun margin(x: Int) {
                var s = 0f
                for (j in k.indices) s += k[j] * src[row + (x + j - r).coerceIn(0, w - 1)]
                tmp[row + x] = s
            }
            for (x in 0 until left) margin(x)
            for (x in left until right) {
                val first = row + x - r
                var s = 0f
                for (j in k.indices) s += k[j] * src[first + j]
                tmp[row + x] = s
            }
            for (x in right until w) margin(x)
        }
        // Down the columns a whole source row is added at a time: one clamp per row, memory read in order.
        IntStream.range(0, h).parallel().forEach { y ->
            val row = y * w
            for (j in k.indices) {
                val from = (y + j - r).coerceIn(0, h - 1) * w
                val weight = k[j]
                for (x in 0 until w) out[row + x] += weight * tmp[from + x]
            }
        }
        return out
    }

    val COEF_NIGHT = arrayOf(
        floatArrayOf(-0.016395f, 0.225433f, -0.444866f, 0.061190f, 0.160552f, -0.703294f, 0.246768f, 0.016649f, 0.495395f, -0.093470f, 1.106266f, 0.235584f, -0.237267f, -0.296013f, 0.397375f, 0.063531f, 0.094114f, 0.136240f, -0.054744f, -0.221393f, 0.009665f, -0.108140f, -0.049720f, 0.107707f, 0.005756f, -0.028413f, 0.015035f, 0.006166f, 1.682308f, -2.049401f, 0.023979f, 0.269329f, -0.344522f, -0.073215f, -0.005960f, 0.016629f, 0.141611f, -0.053696f, 0.299962f, -0.449182f, 0.382228f, -0.038429f, 0.116601f, -0.075847f, -0.042186f, -0.604918f, -0.577151f, 1.000061f, 0.227638f, -0.225359f, -0.514979f, 0.468873f, 0.318717f),
        floatArrayOf(-0.015740f, 0.245390f, -0.676370f, 0.401705f, 1.500534f, -0.305733f, 0.052608f, -0.347205f, 0.195645f, 0.060709f, -0.037187f, 0.226792f, 0.016250f, -0.520761f, 0.159370f, 0.291146f, 0.062069f, -0.095273f, -0.124201f, 0.145133f, 0.008635f, -0.160278f, -0.049413f, 0.140856f, 0.006412f, 0.171984f, -0.110020f, -0.064767f, 1.862502f, -2.396919f, 0.182378f, 0.351350f, -0.358635f, -0.172884f, -0.063424f, 0.109498f, 0.120981f, -0.028372f, -0.074358f, 0.137179f, 0.134661f, 0.003502f, 0.180729f, -0.077918f, -0.180213f, -0.769748f, 1.004685f, -0.476602f, 0.381124f, -0.291196f, 0.254046f, -0.536239f, 0.577625f),
        floatArrayOf(-0.014171f, 1.226313f, 1.074794f, -1.255567f, 0.283894f, -1.585861f, 1.085358f, 0.179227f, 1.268038f, -0.323973f, 0.081158f, -0.160133f, -1.011187f, -0.872568f, 0.565202f, 0.362380f, -0.213394f, -0.071997f, 0.219111f, 0.473128f, -0.012498f, 0.329259f, -0.367400f, -0.000254f, 0.020918f, -0.410832f, 0.444816f, -0.021708f, 1.980869f, -2.619227f, 0.234146f, 1.871242f, -1.911219f, -0.200491f, 0.222262f, -0.457507f, -0.074203f, 0.664220f, -0.200173f, -1.705503f, 1.116246f, -0.349967f, -0.085984f, -0.042221f, 0.678448f, -1.338254f, 1.302234f, 0.087996f, 0.371485f, -0.811984f, 2.031943f, 0.647193f, -1.876360f),
    )

    val COEF = arrayOf(
        floatArrayOf(-0.013043f, -0.171681f, 0.382026f, -0.230770f, 0.216461f, 0.659316f, -1.003765f, -0.727822f, -0.327398f, 0.934592f, 1.330497f, -0.103573f, -0.000747f, 0.531732f, -1.091786f, -0.076043f, -2.188633f, 0.241171f, -0.772216f, 4.509380f, 0.000669f, -0.156844f, 0.032558f, 0.029756f, 0.026182f, 0.092896f, -0.072793f, -0.003840f, 0.869917f, -0.796518f, 0.018562f, 0.120750f, -0.253979f, 0.062459f, -0.084910f, 0.082101f, -0.021989f, 0.052110f, 0.467093f, -0.340828f, -0.089954f, 0.017461f, -0.054903f, 0.026992f, 0.028442f, -0.125095f, -0.155587f, -0.026608f, 0.158554f, -0.046970f, -0.433347f, 0.569908f, -0.022509f, 0.071097f, 0.242438f, 0.486330f, -0.003807f, -0.306403f, 0.176014f, 0.120000f, 0.622952f, -0.360551f, -0.455531f, 0.624676f, 0.155302f, 0.107719f, 0.077166f, -2.635124f),
        floatArrayOf(-0.008758f, 0.026890f, -0.389032f, 0.922177f, 1.668112f, 0.348731f, -1.024231f, -2.310865f, 0.507099f, 3.855861f, -0.048657f, -0.044932f, -0.172200f, -0.164361f, -1.322646f, 0.474418f, 0.030222f, 0.361729f, -0.253610f, 0.355249f, -0.028081f, -0.043721f, 0.028983f, -0.030824f, 0.050382f, -0.014055f, -0.089611f, 0.070960f, 1.782073f, -2.082891f, 0.059257f, 0.293690f, -0.423572f, -0.016246f, -0.112136f, 0.110065f, 0.023383f, -0.106857f, -0.365758f, 0.378395f, 0.222088f, 0.040703f, 0.076688f, 0.035806f, -0.126992f, -0.742826f, 0.035429f, 0.955043f, -0.114186f, -0.182007f, 0.528596f, -0.324551f, 0.024114f, -0.401676f, 0.189976f, 0.334557f, -0.641220f, -2.296843f, 0.050174f, 0.619345f, 0.809968f, -0.288868f, -0.174637f, 0.536202f, -0.397026f, -0.085065f, 0.367926f, -0.341013f),
        floatArrayOf(0.000766f, 1.216224f, -2.964829f, 7.311825f, 0.114539f, 0.623283f, 0.511101f, 0.209783f, -1.673731f, 0.828756f, -0.048893f, 1.791956f, -1.812809f, -0.523075f, -1.856536f, 0.266161f, 0.004511f, -3.967387f, -0.002867f, 0.780070f, -0.052256f, -0.186586f, 0.071866f, 0.119450f, 0.068296f, 0.128625f, -0.132993f, -0.057118f, 1.082533f, -1.425179f, 0.037492f, 1.493114f, -1.840102f, 0.026012f, 0.103789f, -0.146027f, -0.028208f, 0.706099f, -0.733966f, 1.077748f, -1.054446f, -0.207213f, -0.815943f, 0.744334f, 0.317443f, 0.127848f, -2.409546f, 2.083624f, 0.147801f, -0.888448f, 1.150707f, 0.768392f, -0.698471f, -4.696641f, -0.658136f, 0.124093f, 0.760759f, -1.656506f, 1.470061f, 0.284005f, 1.951489f, -0.549076f, 0.141615f, 1.363344f, -0.294874f, 2.590280f, 0.479305f, -0.715264f),
    )

    /** Independent image planes, one core each. */
    private fun parallel(n: Int, make: (Int) -> FloatArray): Array<FloatArray> {
        val out = arrayOfNulls<FloatArray>(n)
        IntStream.range(0, n).parallel().forEach { out[it] = make(it) }
        @Suppress("UNCHECKED_CAST")
        return out as Array<FloatArray>
    }
}
