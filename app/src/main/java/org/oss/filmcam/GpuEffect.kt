package org.oss.filmcam

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.GLES30
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.exp

/**
 * [FilmEffect.apply] for live frames, as GPU passes: same steps, same constants, no grain.
 * Unlike the CPU path without `still`, day frames also get the [Halo] filter.
 * Saved photos stay on the CPU. The context is released after every frame, so any one thread may call.
 * ponytail: the colour polynomial is written out here a second time; change both together.
 */
class GpuEffect {

    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: android.opengl.EGLContext
    private val surface: android.opengl.EGLSurface

    private class Target(val texture: Int, val frame: Int, val w: Int, val h: Int)

    private var targets = emptyList<Target>()
    private var programs = emptyMap<String, Int>()
    private var source = 0
    private var w = 0
    private var h = 0
    private var scale = 0f
    private var pixels: ByteBuffer? = null

    init {
        EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val es3 = 0x40 // EGL_OPENGL_ES3_BIT_KHR
        EGL14.eglChooseConfig(
            display,
            intArrayOf(EGL14.EGL_RENDERABLE_TYPE, es3, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE),
            0, configs, 0, 1, IntArray(1), 0,
        )
        context = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "no OpenGL ES 3" }
        surface = EGL14.eglCreatePbufferSurface(
            display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        current()
        // Half floats: the glows and colour sums must not be rounded to 8 bits between passes.
        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS)
        val renderable = "GL_EXT_color_buffer_half_float" in extensions || "GL_EXT_color_buffer_float" in extensions
        release()
        check(renderable) { "no half-float render targets" }
    }

    /** [src] is an upright ARGB_8888 frame; returns it developed, same size. */
    fun render(src: Bitmap, dark: Boolean, lookScale: Float): Bitmap {
        current()
        try {
            if (src.width != w || src.height != h || lookScale != scale) build(src.width, src.height, lookScale)
            bind(0, source)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, src, 0)
            val (raw, baseH, base, high, bloomH) = targets
            val bloom = targets[5]
            val glowH = targets[6]
            val glow = targets[7]
            val color = targets[8]
            val lumaH = targets[9]
            val soft = targets[10]
            val sharp = targets[11]
            val edgeH = targets[12]
            val out = targets[13]
            val edged = targets[14]
            pass("shift", raw, source)
            pass("baseH", baseH, raw.texture)
            pass("baseV", base, baseH.texture)
            pass("high", high, raw.texture)
            pass("bloomH", bloomH, high.texture)
            pass("bloomV", bloom, bloomH.texture)
            pass("glowH", glowH, high.texture)
            pass("glowV", glow, glowH.texture)
            pass(if (dark) "night" else "day", color, base.texture, bloom.texture, glow.texture)
            pass("lumaH", lumaH, color.texture, raw.texture)
            pass("lumaV", soft, lumaH.texture)
            pass("detail", sharp, color.texture, raw.texture, soft.texture)
            if (dark) {
                pass("copy", out, sharp.texture)
            } else {
                pass("edgeH", edgeH, sharp.texture)
                pass("edge", color, edgeH.texture, sharp.texture) // colour is free once detail is done
                pass("smear", edged, color.texture)
                pass("halo", out, edged.texture)
            }
            val buffer = pixels!!
            buffer.rewind()
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buffer)
            val error = GLES30.glGetError()
            check(error == GLES30.GL_NO_ERROR) { "GL error $error" }
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(buffer) }
        } finally {
            release()
        }
    }

    private fun current() {
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent" }
    }

    private fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
    }

    private fun bind(unit: Int, texture: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
    }

    /** Draws [name] into [to]; the inputs become samplers a, b and c. */
    private fun pass(name: String, to: Target, vararg inputs: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, to.frame)
        GLES30.glViewport(0, 0, to.w, to.h)
        GLES30.glUseProgram(programs.getValue(name))
        inputs.forEachIndexed { unit, texture -> bind(unit, texture) }
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    private fun texture(filter: Int): Int {
        val id = IntArray(1)
        GLES30.glGenTextures(1, id, 0)
        bind(0, id[0])
        for ((key, value) in listOf(
            GLES30.GL_TEXTURE_MIN_FILTER to filter, GLES30.GL_TEXTURE_MAG_FILTER to filter,
            GLES30.GL_TEXTURE_WRAP_S to GLES30.GL_CLAMP_TO_EDGE, GLES30.GL_TEXTURE_WRAP_T to GLES30.GL_CLAMP_TO_EDGE,
        )) GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, key, value)
        return id[0]
    }

    private fun target(tw: Int, th: Int, format: Int = GLES30.GL_RGBA16F, filter: Int = GLES30.GL_NEAREST): Target {
        val id = texture(filter)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, format, tw, th)
        val frame = IntArray(1)
        GLES30.glGenFramebuffers(1, frame, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, frame[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, id, 0)
        check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "framebuffer" }
        return Target(id, frame[0], tw, th)
    }

    private fun build(width: Int, height: Int, lookScale: Float) {
        for (t in targets) {
            GLES30.glDeleteTextures(1, intArrayOf(t.texture), 0)
            GLES30.glDeleteFramebuffers(1, intArrayOf(t.frame), 0)
        }
        if (source != 0) GLES30.glDeleteTextures(1, intArrayOf(source), 0)
        for (p in programs.values) GLES30.glDeleteProgram(p)
        w = width
        h = height
        scale = lookScale
        val down = FilmEffect.BLOOM_DOWN
        val sw = (w + down - 1) / down
        val sh = (h + down - 1) / down
        source = texture(GLES30.GL_NEAREST)
        targets = listOf(
            target(w, h), target(w, h), target(w, h), // raw, baseH, base
            target(sw, sh), target(sw, sh), target(sw, sh, filter = GLES30.GL_LINEAR), // high, bloomH, bloom
            target(sw, sh), target(sw, sh, filter = GLES30.GL_LINEAR), // glowH, glow
            target(w, h, filter = GLES30.GL_LINEAR), // color
            target(w, h), target(w, h), target(w, h), target(w, h), // lumaH, soft, sharp, edgeH
            target(w, h, GLES30.GL_RGBA8), // out
            target(w, h, filter = GLES30.GL_LINEAR), // edged
        )
        pixels = ByteBuffer.allocateDirect(w * h * 4)
        programs = shaders().mapValues { link(it.key, it.value) }
    }

    private fun link(name: String, fragment: String): Int {
        val program = GLES30.glCreateProgram()
        fun add(type: Int, code: String) {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, code)
            GLES30.glCompileShader(s)
            GLES30.glAttachShader(program, s)
            GLES30.glDeleteShader(s)
        }
        add(GLES30.GL_VERTEX_SHADER, "#version 300 es\nvoid main() { gl_Position = vec4(vec2((gl_VertexID & 1) * 4, (gl_VertexID >> 1) * 4) - 1.0, 0.0, 1.0); }")
        add(
            GLES30.GL_FRAGMENT_SHADER,
            "#version 300 es\nprecision highp float;\nprecision highp sampler2D;\nuniform sampler2D a, b, c;\nout vec4 o;\n" +
                "vec4 at(sampler2D s, ivec2 p) { return texelFetch(s, clamp(p, ivec2(0), textureSize(s, 0) - 1), 0); }\n" +
                "void main() {\n ivec2 p = ivec2(gl_FragCoord.xy);\n $fragment\n}",
        )
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "$name: " + GLES30.glGetProgramInfoLog(program) }
        GLES30.glUseProgram(program)
        listOf("a", "b", "c").forEachIndexed { unit, sampler ->
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, sampler), unit)
        }
        return program
    }

    private fun n(v: Float) = String.format(Locale.US, "%.9f", v)

    /** The CPU blur's truncated, normalised kernel, padded with zeros to [radius]. */
    private fun kernel(sigma: Float, radius: Int): FloatArray {
        val r = maxOf(1, (3 * sigma + 0.5f).toInt())
        val k = FloatArray(2 * r + 1) { exp(-0.5f * ((it - r) / sigma) * ((it - r) / sigma)) }
        val total = k.sum()
        return FloatArray(2 * radius + 1) { val j = it - radius + r; if (j in k.indices) k[j] / total else 0f }
    }

    /** One blur direction; every channel may use its own sigma. */
    private fun blur(horizontal: Boolean, sigmas: List<Float>, fetch: (String) -> String): String {
        val radius = sigmas.maxOf { maxOf(1, (3 * it + 0.5f).toInt()) }
        val kernels = sigmas.map { kernel(it, radius) }
        return (-radius..radius).joinToString("\n ", "o = vec4(0.0);\n ") { i ->
            val weights = (0..3).joinToString(",") { c -> n(kernels.getOrNull(c)?.get(i + radius) ?: 0f) }
            val at = if (horizontal) "p + ivec2($i, 0)" else "p + ivec2(0, $i)"
            "o += vec4($weights) * ${fetch(at)};"
        }
    }

    private fun shaders(): Map<String, String> {
        val down = FilmEffect.BLOOM_DOWN
        val soft = List(3) { FilmEffect.SOFT_SIGMA * scale }
        // bloom: the 0.7 highlights at three widths; glow: the GLOW list, two thresholds in two channels each.
        val bloom = FilmEffect.BLOOM_SIGMAS.map { it * scale / down }
        val glow = FilmEffect.GLOW.map { it.second * scale / down }
        val t = FilmEffect.GLOW.map { it.first }.distinct()
        val fine = listOf(scale, scale)
        val edge = List(3) { FilmEffect.EDGE_SIGMA * scale }
        val luma = "vec3(0.299, 0.587, 0.114)"
        val radial = "vec2 q = (vec2(p) + 0.5 - vec2(${w / 2f}, ${h / 2f})) / vec2(${w / 2f}, ${h / 2f});\n float d2 = dot(q, q) / 2.0;"
        return mapOf(
            "shift" to "o = at(a, p - ivec2(0, 1));", // reference output sits 1px lower
            "baseH" to blur(true, soft) { "at(a, $it)" },
            "baseV" to blur(false, soft) { "at(a, $it)" },
            "high" to """vec3 sum = vec3(0.0); float count = 0.0;
                for (int y = 0; y < $down; y++) for (int x = 0; x < $down; x++) {
                    ivec2 s = p * $down + ivec2(x, y);
                    if (s.x >= $w || s.y >= $h) continue;
                    float l = dot(texelFetch(a, s, 0).rgb, $luma);
                    sum += clamp((vec3(l) - vec3(0.7, ${n(t[0])}, ${n(t[1])})) / (1.0 - vec3(0.7, ${n(t[0])}, ${n(t[1])})), 0.0, 1.0);
                    count += 1.0;
                }
                o = vec4(sum / count, 1.0);""",
            "bloomH" to blur(true, bloom) { "at(a, $it).rrrr" },
            "bloomV" to blur(false, bloom) { "at(a, $it)" },
            "glowH" to blur(true, glow) { "at(a, $it).ggbb" },
            "glowV" to blur(false, glow) { "at(a, $it)" },
            "day" to colour(false, radial),
            "night" to colour(true, radial),
            "lumaH" to blur(true, fine) { "vec4(dot(at(a, $it).rgb, $luma), dot(at(b, $it).rgb, $luma), 0.0, 0.0)" },
            "lumaV" to blur(false, fine) { "at(a, $it)" },
            "detail" to """vec3 col = at(a, p).rgb;
                vec2 sharp = vec2(dot(col, $luma), dot(at(b, p).rgb, $luma)) - at(c, p).rg;
                o = vec4(col + ${n(FilmEffect.DETAIL)} * sharp.y + ${n(FilmEffect.SHARPEN)} * sharp.x, 1.0);""",
            "copy" to "o = vec4(at(a, p).rgb, 1.0);",
            "edgeH" to blur(true, edge) { "at(a, $it)" },
            "edge" to blur(false, edge) { "at(a, $it)" } + """
                $radial
                float m = clamp((sqrt(d2) - ${n(FilmEffect.EDGE_START)}) / ${n(FilmEffect.EDGE_END - FilmEffect.EDGE_START)}, 0.0, 1.0);
                o = vec4(mix(at(b, p).rgb, o.rgb, m), 1.0);""",
            "smear" to """$radial
                float m = clamp((sqrt(d2) - ${n(FilmEffect.EDGE_START)}) / ${n(FilmEffect.EDGE_END - FilmEffect.EDGE_START)}, 0.0, 1.0);
                vec2 from = vec2(p) + 0.5 - vec2(${w / 2f}, ${h / 2f});
                vec2 reach = from * (${n(FilmEffect.EDGE_SMEAR * scale)} * m / max(length(from), 1.0));
                vec3 sum = vec3(0.0);
                for (int s = -4; s <= 4; s++) sum += texture(a, (vec2(p) + 0.5 + reach * float(s) / 8.0) / vec2($w.0, $h.0)).rgb;
                o = vec4(sum / 9.0, 1.0);""",
            "halo" to halo(),
        )
    }

    /**
     * [Halo.apply] in a shader. Its offsets were fitted on 640 px pictures, so they are scaled to this
     * size and read in between pixels. Feature order: 24 neighbours x RGB, 25 glare taps, bias.
     */
    private fun halo(): String {
        val weights = Halo.WEIGHTS
        var i = 0
        fun add(value: String) = "s += vec3(${n(weights[0][i])}, ${n(weights[1][i])}, ${n(weights[2][i])}) * $value;".also { i++ }
        fun tap(dx: Int, dy: Int) =
            "q = clamp(texture(a, (vec2(p) + 0.5 - vec2(${n(dx * scale)}, ${n(dy * scale)})) / vec2($w.0, $h.0)).rgb, 0.0, 1.0);"
        val lines = ArrayList<String>()
        for (dy in -2..2) for (dx in -2..2) {
            if (dx == 0 && dy == 0) continue
            lines += tap(dx, dy)
            for (c in listOf("r", "g", "b")) lines += add("(q.$c - centre.$c)")
        }
        for (dy in -4..4 step 2) for (dx in -4..4 step 2) {
            lines += tap(dx, dy)
            lines += add("(glare(q) * (1.0 - here))")
        }
        lines += add("1.0")
        check(i == weights[0].size) { "halo terms $i != ${weights[0].size}" }
        return """vec3 raw = at(a, p).rgb, centre = clamp(raw, 0.0, 1.0), q, s = vec3(0.0);
            #define glare(v) clamp((dot(v, vec3(0.299, 0.587, 0.114)) - 0.7) / 0.3, 0.0, 1.0)
            float here = glare(centre);
            ${lines.joinToString("\n ")}
            o = vec4(raw + s, 1.0);"""
    }

    /** [FilmEffect]'s piecewise-linear tone curve as one expression: the first level plus each segment's rise. */
    private fun tone(v: String, curve: Pair<IntArray, IntArray>): String {
        val (x, y) = curve
        return n(y[0] / 255f) + (0 until x.size - 1).joinToString("") {
            " + ${n((y[it + 1] - y[it]) / 255f)} * clamp(($v - ${n(x[it] / 255f)}) / ${n((x[it + 1] - x[it]) / 255f)}, 0.0, 1.0)"
        }
    }

    /** The fitted polynomial, term by term in the order of [FilmEffect.apply]. */
    private fun colour(dark: Boolean, radial: String): String {
        val coef = if (dark) FilmEffect.COEF_NIGHT else FilmEffect.COEF
        val down = FilmEffect.BLOOM_DOWN
        val sw = (w + down - 1) / down
        val sh = (h + down - 1) / down
        val terms = ArrayList<String>()
        fun power(name: String, count: Int) = List(count) { name }
        fun product(parts: List<String>) = if (parts.isEmpty()) "1.0" else parts.joinToString("*")
        for (i in 0..3) for (j in 0..3 - i) for (k in 0..3 - i - j) terms += product(power("r", i) + power("g", j) + power("bl", k))
        for (i in 1..2) for (m in listOf("", "*r", "*g", "*bl")) terms += product(power("d2", i)) + m
        for (v in listOf("bm.x", "bm.y", "bm.z")) terms += listOf(v, "$v*mean", "$v*d2")
        // GLOW order is (0.45, 6), (0.45, 24), (0.85, 3), (0.85, 12), the channel order of the glow texture.
        for (v in listOf("gl.x", "gl.y", "gl.z", "gl.w")) terms += listOf(v, "$v*r", "$v*g", "$v*bl")
        if (!dark) {
            for (i in 0..4) for (j in 0..4 - i) terms += product(power("r", i) + power("g", j) + power("bl", 4 - i - j))
        }
        check(terms.size == coef[0].size) { "colour terms ${terms.size} != ${coef[0].size}" }
        val sum = terms.indices.joinToString("\n ") {
            "s += vec3(${n(coef[0][it])}, ${n(coef[1][it])}, ${n(coef[2][it])}) * (${terms[it]});"
        }
        val white = if (dark) "clamp((min(r, min(g, bl)) - 0.72) / 0.15, 0.0, 1.0)" else "0.0"
        return """$radial
            vec3 rgb = at(a, p).rgb;
            float r = rgb.r, g = rgb.g, bl = rgb.b, mean = (r + g + bl) / 3.0;
            vec2 uv = (vec2(p) + 0.5) / vec2(${down * sw}.0, ${down * sh}.0);
            vec4 bm = texture(b, uv), gl = texture(c, uv);
            vec3 s = vec3(0.0);
            $sum
            s = clamp(s, 0.0, 1.0);
            s += $white * (1.0 - s);
            o = vec4(${if (dark) "s" else "vec3(${tone("s.r", FilmEffect.TONE_RG)}, ${tone("s.g", FilmEffect.TONE_RG)}, ${tone("s.b", FilmEffect.TONE_B)})"}, 1.0);"""
    }
}
