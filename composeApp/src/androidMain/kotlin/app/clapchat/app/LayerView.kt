package app.clapchat.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.TextureView
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A video over the preview that can be see-through. No phone decoder gives transparency, so the server sends such a file
 * as a picture twice as tall, its colour above its opacity ([app.clapchat.shared.api.ApiPaths.LAYER]), and this puts the
 * two together. The player draws on the surface [onSurface] brings; [onPicture] tells on the main thread that a frame of
 * it is on screen.
 */
@SuppressLint("ViewConstructor")
internal class LayerView(context: Context, private val stacked: Boolean, private val onSurface: (Surface?) -> Unit, private val onPicture: () -> Unit) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private var painter: Painter? = null

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        painter = Painter(texture, width, height, stacked, ready = { from, surface -> post { if (painter === from) onSurface(surface) } }, drawn = { from -> post { if (painter === from) onPicture() } })
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) { painter?.resize(width, height) }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        val gone = painter ?: return true
        painter = null
        // The player lets go of the surface before it is taken away; the painter frees the view's texture when it is done.
        onSurface(null)
        gone.release()
        return false
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
}

/** Draws every frame the decoder brings onto [target], on a thread of its own. */
private class Painter(
    private val target: SurfaceTexture, private var width: Int, private var height: Int, private val stacked: Boolean,
    private val ready: (Painter, Surface) -> Unit, private val drawn: (Painter) -> Unit,
) {
    private val thread = HandlerThread("clapchat-layer").apply { start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var gl: EGLContext = EGL14.EGL_NO_CONTEXT
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var frames: SurfaceTexture? = null
    private var surface: Surface? = null
    private var program = 0
    private var texture = 0
    private var any = false
    private val place = FloatArray(16)
    private val corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).also { it.position(0) }

    init {
        // Without this the still picture of the overlay stays, as on a phone that cannot play it.
        handler.post { runCatching { start() }.onFailure { Log.w("Clapchat", "The overlay cannot be drawn", it) } }
    }

    fun resize(w: Int, h: Int) { handler.post { width = w; height = h; if (any) draw() } }

    fun release() {
        handler.post {
            surface?.release()
            frames?.release()
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
                if (gl != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, gl)
                EGL14.eglReleaseThread()
            }
            target.release()
            thread.quitSafely()
        }
    }

    private fun start() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)) { "no EGL display" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val wanted = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE)
        EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, IntArray(1), 0)
        val config = checkNotNull(configs[0]) { "no EGL config with transparency" }
        gl = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        window = EGL14.eglCreateWindowSurface(display, config, target, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, window, window, gl)) { "no EGL surface" }
        program = GLES20.glCreateProgram()
        for ((kind, code) in listOf(GLES20.GL_VERTEX_SHADER to VERTEX, GLES20.GL_FRAGMENT_SHADER to if (stacked) STACKED else PLAIN)) {
            val s = GLES20.glCreateShader(kind)
            GLES20.glShaderSource(s, code); GLES20.glCompileShader(s); GLES20.glAttachShader(program, s)
        }
        GLES20.glLinkProgram(program)
        val linked = IntArray(1).also { GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, it, 0) }[0]
        check(linked == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(program) }
        texture = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        for ((name, value) in listOf(GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE))
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name, value)
        frames = SurfaceTexture(texture).also { it.setOnFrameAvailableListener({ t -> t.updateTexImage(); any = true; draw(); drawn(this) }, handler) }
        surface = Surface(frames).also { ready(this, it) }
    }

    private fun draw() {
        val from = frames ?: return
        from.getTransformMatrix(place)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        val corner = GLES20.glGetAttribLocation(program, "corner")
        GLES20.glEnableVertexAttribArray(corner)
        GLES20.glVertexAttribPointer(corner, 2, GLES20.GL_FLOAT, false, 0, corners)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "place"), 1, false, place, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, window, from.timestamp)
        EGL14.eglSwapBuffers(display, window)
    }

    private companion object {
        const val VERTEX = "attribute vec2 corner; varying vec2 at; void main() { at = corner * 0.5 + 0.5; gl_Position = vec4(corner, 0.0, 1.0); }"
        const val HEAD = "#extension GL_OES_EGL_image_external : require\nprecision highp float; uniform samplerExternalOES frame; uniform mat4 place; varying vec2 at;\n" +
            "vec4 take(vec2 p) { return texture2D(frame, (place * vec4(p, 0.0, 1.0)).xy); }\n"
        const val PLAIN = HEAD + "void main() { gl_FragColor = vec4(take(at).rgb, 1.0); }"
        /** The halves keep a hair from their shared edge, where the filter would mix colour with opacity. The colour comes already times its opacity. */
        const val STACKED = HEAD + "void main() { float y = clamp(at.y, 0.002, 0.998) * 0.5; float a = take(vec2(at.x, y)).g; gl_FragColor = vec4(min(take(vec2(at.x, y + 0.5)).rgb, vec3(a)), a); }"
    }
}
