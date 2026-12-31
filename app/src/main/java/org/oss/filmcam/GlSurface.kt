package org.oss.filmcam

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Draws bitmaps full-frame onto an encoder surface, stamping each with its time.
 * The context is released from the thread after every draw, so [release] may run anywhere.
 */
class GlSurface(target: Surface, private val width: Int, private val height: Int, grain: Bitmap) {

    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: android.opengl.EGLContext
    private val surface: android.opengl.EGLSurface
    private var strength = 0
    private var offset = 0

    init {
        EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val recordable = 0x3142 // EGL_RECORDABLE_ANDROID
        EGL14.eglChooseConfig(
            display,
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, recordable, 1, EGL14.EGL_NONE,
            ),
            0, configs, 0, 1, IntArray(1), 0,
        )
        context = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        surface = EGL14.eglCreateWindowSurface(display, configs[0], target, intArrayOf(EGL14.EGL_NONE), 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "no EGL surface" }
        makeCurrent()

        val program = GLES20.glCreateProgram()
        fun shader(type: Int, source: String) {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, source)
            GLES20.glCompileShader(s)
            GLES20.glAttachShader(program, s)
        }
        shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 p; varying vec2 t; void main() { t = vec2(p.x + 1.0, 1.0 - p.y) * 0.5; gl_Position = vec4(p, 0.0, 1.0); }")
        shader(GLES20.GL_FRAGMENT_SHADER, "precision highp float; varying vec2 t; uniform sampler2D s; uniform sampler2D n; uniform vec2 size; uniform vec2 off; uniform float k; " +
            "void main() { vec3 g = texture2D(n, t * size + off).rgb - 128.0 / 255.0; gl_FragColor = vec4(texture2D(s, t).rgb + g * k, 1.0); }")
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "video shader: " + GLES20.glGetProgramInfoLog(program) }
        GLES20.glUseProgram(program)

        val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        quad.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
        val p = GLES20.glGetAttribLocation(program, "p")
        GLES20.glEnableVertexAttribArray(p)
        GLES20.glVertexAttribPointer(p, 2, GLES20.GL_FLOAT, false, 0, quad)

        strength = GLES20.glGetUniformLocation(program, "k")
        offset = GLES20.glGetUniformLocation(program, "off")
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "n"), 1)
        // One grain texel per video pixel.
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "size"), width / grain.width.toFloat(), height / grain.height.toFloat())

        val texture = IntArray(2)
        GLES20.glGenTextures(2, texture, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[1])
        for ((key, value) in listOf(
            GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_NEAREST, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_NEAREST,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_REPEAT, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_REPEAT,
        )) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, key, value)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, grain, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0])
        for ((key, value) in listOf(
            GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE,
        )) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, key, value)
        GLES20.glViewport(0, 0, width, height)
        releaseCurrent()
    }

    /** [std] is the grain strength in 0..255 steps. */
    fun draw(bitmap: Bitmap, std: Float) {
        makeCurrent()
        GLES20.glUniform1f(strength, std / 32f)
        GLES20.glUniform2f(offset, Math.random().toFloat(), Math.random().toFloat())
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, surface, System.nanoTime())
        EGL14.eglSwapBuffers(display, surface)
        releaseCurrent()
    }

    fun release() {
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
    }

    private fun makeCurrent() {
        EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    private fun releaseCurrent() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
    }
}
