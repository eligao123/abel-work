package org.mobileagent.v2.app.video

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Hardware-encoder frame pusher: draws each CPU-rendered [Bitmap] slide onto a
 * `MediaCodec#createInputSurface()` [Surface] through an EGL14 + GLES20 textured quad and
 * stamps every frame with an exact presentation timestamp via
 * [EGLExt.eglPresentationTimeANDROID] right before `eglSwapBuffers`.
 *
 * Notes:
 * - The caller owns [inputSurface] (typically a MediaCodec input surface) and must not release it
 *   while the pusher is alive; [close] only tears down the EGL surface / context / program / texture.
 * - Any EGL / GL failure releases resources through [close] and fails closed (returns `false`), so
 *   a half-initialized context never leaks or keeps rendering.
 * - `eglPresentationTimeANDROID` expects nanoseconds on Android's EGL implementation (the NDK
 *   header takes `EGLnsecsANDROID`), so [drawBitmapAndSwap] takes the frame PTS in microseconds and
 *   converts it to nanoseconds for the push while keeping the µs contract explicit.
 */
class EglBitmapSurfacePusher(
    inputSurface: Surface,
    private val width: Int,
    private val height: Int,
) : AutoCloseable {

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var config: EGLConfig? = null
    private var program: Int = 0
    private var textureId: Int = 0
    private var positionHandle: Int = -1
    private var texCoordHandle: Int = -1
    private var texMatrixHandle: Int = -1
    private val texMatrix = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }

    @Volatile
    private var released: Boolean = false

    @Volatile
    private var initialized: Boolean = false

    init {
        require(width > 0 && height > 0) { "width/height must be positive" }
        try {
            initEgl(inputSurface)
            initGl()
            initialized = true
        } catch (err: Throwable) {
            runCatching { close() }
            throw IllegalStateException("EGL hardware surface init failed: ${err.message}", err)
        }
    }

    private fun initEgl(inputSurface: Surface) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        checkEglError("eglGetDisplay")
        check(display != EGL14.EGL_NO_DISPLAY) { "unable to obtain EGL default display" }

        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "unable to initialize EGL14" }
        checkEglError("eglInitialize")

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, configs.size, numConfigs, 0) &&
                numConfigs[0] > 0,
        ) { "unable to find an EGLConfig with RGBA8888 + GLES2" }
        checkEglError("eglChooseConfig")
        val chosen = configs[0] ?: error("EGLConfig was null")
        config = chosen

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE,
        )
        context = EGL14.eglCreateContext(display, chosen, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        checkEglError("eglCreateContext")
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext returned no context" }

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(display, chosen, inputSurface, surfaceAttribs, 0)
        checkEglError("eglCreateWindowSurface")
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface returned no surface" }

        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed" }
        checkEglError("eglMakeCurrent")
    }

    private fun initGl() {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram()
        check(program != 0) { "glCreateProgram failed" }
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        check(linkStatus[0] == GLES20.GL_TRUE) { "GL program link failed: ${GLES20.glGetProgramInfoLog(program)}" }
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
        texMatrixHandle = GLES20.glGetUniformLocation(program, "uTexMatrix")
        check(positionHandle >= 0 && texCoordHandle >= 0 && texMatrixHandle >= 0) { "GL attribute lookup failed" }

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        check(textureId != 0) { "glGenTextures failed" }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        checkGlError("initGl")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "glCreateShader failed (type=$type)" }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("GL shader compile failed: $log")
        }
        return shader
    }

    /**
     * Uploads [bitmap] into the pusher texture, draws a center-cropped full-viewport quad and
     * commits the frame with presentation time [ptsUs] (microseconds). Returns `false` when the
     * pusher is closed, the bitmap is unusable, or any EGL/GL step fails (resources are released).
     */
    fun drawBitmapAndSwap(bitmap: Bitmap, ptsUs: Long): Boolean {
        if (released || !initialized || display == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) {
            return false
        }
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0 || ptsUs < 0L) return false
        return try {
            val madeCurrent = EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
            checkEglError("eglMakeCurrent(push)")
            if (!madeCurrent) {
                close()
                return false
            }
            GLES20.glViewport(0, 0, width, height)
            // Warm neutral clear so any uncovered edge never flashes pure black / pure white.
            GLES20.glClearColor(0.078f, 0.078f, 0.074f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)

            val quad = buildQuad(bitmap.width, bitmap.height)
            val positionBuffer = quad.first
            val texCoordBuffer = quad.second
            GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, positionBuffer)
            GLES20.glEnableVertexAttribArray(positionHandle)
            GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
            GLES20.glEnableVertexAttribArray(texCoordHandle)
            GLES20.glUniformMatrix4fv(texMatrixHandle, 1, false, texMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(positionHandle)
            GLES20.glDisableVertexAttribArray(texCoordHandle)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glUseProgram(0)
            val glError = GLES20.glGetError()
            if (glError != GLES20.GL_NO_ERROR) {
                close()
                return false
            }

            // Exact presentation timestamp: µs -> ns, stamped right before swap.
            val stamped = EGLExt.eglPresentationTimeANDROID(display, eglSurface, ptsUs * 1_000L)
            if (!stamped) {
                close()
                return false
            }
            val swapped = EGL14.eglSwapBuffers(display, eglSurface)
            if (!swapped) {
                close()
                return false
            }
            val error = EGL14.eglGetError()
            if (error != EGL14.EGL_SUCCESS) {
                close()
                return false
            }
            true
        } catch (_: Throwable) {
            runCatching { close() }
            false
        }
    }

    /** Center-crop quads so the bitmap always fills the encoder viewport without distortion. */
    private fun buildQuad(bitmapWidth: Int, bitmapHeight: Int): Pair<FloatBuffer, FloatBuffer> {
        val srcAspect = bitmapWidth.toFloat() / bitmapHeight.toFloat()
        val dstAspect = width.toFloat() / height.toFloat()
        var scaleX = 1f
        var scaleY = 1f
        if (srcAspect > dstAspect) {
            scaleX = srcAspect / dstAspect
        } else if (srcAspect < dstAspect) {
            scaleY = dstAspect / srcAspect
        }
        val positions = floatArrayOf(
            -scaleX, -scaleY,
            scaleX, -scaleY,
            -scaleX, scaleY,
            scaleX, scaleY,
        )
        // Bitmap rows start at the top; flip V so the texture is upright on the encoder surface.
        val texCoords = floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f,
        )
        return floatBuffer(positions) to floatBuffer(texCoords)
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(values); position(0) }

    private fun checkEglError(op: String) {
        val error = EGL14.eglGetError()
        check(error == EGL14.EGL_SUCCESS) { "$op failed: EGL error 0x${Integer.toHexString(error)}" }
    }

    private fun checkGlError(op: String) {
        val error = GLES20.glGetError()
        check(error == GLES20.GL_NO_ERROR) { "$op failed: GL error 0x${Integer.toHexString(error)}" }
    }

    /**
     * Idempotent teardown: deletes the texture / program, destroys the EGL surface + context and
     * terminates the display, each wrapped in [runCatching] so a partially initialized pusher or a
     * second call can never throw. The caller-owned encoder input surface is never released here.
     */
    override fun close() {
        if (released) return
        released = true
        val hadDisplay = display != EGL14.EGL_NO_DISPLAY
        if (hadDisplay) {
            runCatching { EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
            if (textureId != 0) {
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
            }
            if (program != 0) {
                runCatching { GLES20.glDeleteProgram(program) }
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(display, eglSurface) }
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(display, context) }
            }
        }
        textureId = 0
        program = 0
        eglSurface = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        config = null
        if (hadDisplay) {
            runCatching { EGL14.eglTerminate(display) }
        }
        display = EGL14.EGL_NO_DISPLAY
        runCatching { EGL14.eglReleaseThread() }
        initialized = false
    }

    private companion object {
        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexture;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, (uTexMatrix * vec4(vTexCoord, 0.0, 1.0)).xy);
            }
        """
    }
}