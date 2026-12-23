package com.fersaiyan.cyanbridge.media.rtsp

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import org.videolan.libvlc.MediaPlayer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * LibVLC's picture without a window, as ARGB_8888 bitmaps the consumer owns: the decoder feeds local vision.
 *
 * LibVLC draws with OpenGL in the pixel format the phone lists first, which on some phones is 10 bits per colour
 * (Galaxy A14 5G). An ImageReader refuses frames that are not in its own format, and Android 14 cannot open one for
 * RGBA_1010102. So LibVLC draws into a [SurfaceTexture], which takes any format, and [GlCopy] reads it back as RGBA.
 */
internal class VlcFrameReader(
    threadName: String,
    private val width: Int,
    private val height: Int,
    onFrame: (Bitmap) -> Unit,
    onError: (Throwable) -> Unit,
) {
    private val thread = HandlerThread(threadName).apply { start() }
    private val handler = Handler(thread.looper)
    private val texture = SurfaceTexture(false).apply { setDefaultBufferSize(width, height) }
    private val surface = Surface(texture)

    /** Used on [thread] only. */
    private var copy: GlCopy? = null
    private var closed = false

    init {
        texture.setOnFrameAvailableListener({
            if (!closed) {
                try {
                    val gl = copy ?: GlCopy(texture, width, height).also { copy = it }
                    onFrame(gl.next())
                } catch (error: Exception) {
                    onError(error)
                }
            }
        }, handler)
    }

    fun attach(player: MediaPlayer) {
        player.vlcVout.apply {
            setVideoSurface(surface, null)
            setWindowSize(width, height)
            attachViews()
        }
    }

    fun close(player: MediaPlayer?) {
        player?.takeUnless { it.isReleased }?.vlcVout?.detachViews()
        handler.post {
            if (closed) return@post
            closed = true
            texture.setOnFrameAvailableListener(null)
            copy?.close()
            surface.release()
            texture.release()
        }
        thread.quitSafely()
    }
}

/** Draws each frame of [texture] into an off-screen RGBA_8888 buffer and reads that back. One thread only. */
private class GlCopy(private val texture: SurfaceTexture, private val width: Int, private val height: Int) {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var target: EGLSurface = EGL14.EGL_NO_SURFACE
    private val pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
    private val transform = FloatArray(16)
    private var transformAt = 0

    init {
        try {
            setUp()
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    private fun setUp() {
        check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)) { "no EGL display" }
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        )
        val config = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, wanted, 0, config, 0, 1, count, 0) && count[0] > 0) { "no EGL configuration" }
        context = EGL14.eglCreateContext(
            display, config[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        target = EGL14.eglCreatePbufferSurface(
            display, config[0], intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0,
        )
        check(EGL14.eglMakeCurrent(display, target, target, context)) { "EGL error 0x${EGL14.eglGetError().toString(16)}" }

        val program = GLES20.glCreateProgram()
        for ((type, source) in listOf(GLES20.GL_VERTEX_SHADER to VERTEX, GLES20.GL_FRAGMENT_SHADER to FRAGMENT)) {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            GLES20.glAttachShader(program, shader)
        }
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "shader: ${GLES20.glGetProgramInfoLog(program)}" }
        GLES20.glUseProgram(program)
        transformAt = GLES20.glGetUniformLocation(program, "transform")
        val corner = GLES20.glGetAttribLocation(program, "corner")
        GLES20.glEnableVertexAttribArray(corner)
        GLES20.glVertexAttribPointer(corner, 2, GLES20.GL_FLOAT, false, 0, CORNERS)
        GLES20.glViewport(0, 0, width, height)

        val name = IntArray(1)
        GLES20.glGenTextures(1, name, 0)
        texture.attachToGLContext(name[0])
        for (filter in listOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) {
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, filter, GLES20.GL_LINEAR)
        }
    }

    fun next(): Bitmap {
        texture.updateTexImage()
        texture.getTransformMatrix(transform)
        GLES20.glUniformMatrix4fv(transformAt, 1, false, transform, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        pixels.rewind()
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        val error = GLES20.glGetError()
        check(error == GLES20.GL_NO_ERROR) { "OpenGL error 0x${error.toString(16)}" }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            it.copyPixelsFromBuffer(pixels)
            it.setHasAlpha(false)
        }
    }

    fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (target != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, target)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        target = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        // Not eglTerminate: the display is shared with the app's own drawing.
    }

    private companion object {
        /** glReadPixels starts at the bottom row and a bitmap at the top one, so the picture is drawn upside down. */
        const val VERTEX = """
            attribute vec2 corner;
            uniform mat4 transform;
            varying vec2 at;
            void main() {
                gl_Position = vec4(corner.x * 2.0 - 1.0, 1.0 - corner.y * 2.0, 0.0, 1.0);
                at = (transform * vec4(corner, 0.0, 1.0)).xy;
            }
        """
        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES frame;
            varying vec2 at;
            void main() { gl_FragColor = vec4(texture2D(frame, at).rgb, 1.0); }
        """
        val CORNERS: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)).apply { rewind() }
    }
}
