package com.gifwall

import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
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
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Plays a video onto the wallpaper surface with OpenGL, so it can be zoomed,
 * fitted or cropped. All GL and MediaPlayer work happens on its own thread.
 */
class VideoRenderer(private val output: Surface, private val file: File) {

    private val thread = HandlerThread("video-wallpaper").apply { start() }
    private val h = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texId = 0
    private var texture: SurfaceTexture? = null
    private var player: MediaPlayer? = null
    private var ready = false
    private var hasFrame = false

    private var viewW = 1
    private var viewH = 1
    private var videoW = 0
    private var videoH = 0
    private var visible = false
    private var fit = false
    private var zoom = 1f
    private var flipH = false
    private var flipV = false
    private var panX = 0f
    private var panY = 0f
    private var hue = Hue.columns(0f)
    private var breath: Breath.Config? = null

    // While breathing, redraw ~60 times a second so the zoom stays smooth between video frames.
    private val breathTick = object : Runnable {
        override fun run() {
            if (!visible || !needsTick()) return
            draw(updateTexture = false)
            h.postDelayed(this, max(16L, frameInterval))
        }
    }

    private fun startBreathTick() {
        h.removeCallbacks(breathTick)
        if (visible && needsTick()) h.post(breathTick)
    }

    private var swirl: Swirl.Config? = null
    private fun needsTick() = breath?.on == true || swirl?.animated == true || colorCfg?.cycling == true

    fun setSwirl(cfg: Swirl.Config) = h.post {
        swirl = cfg
        startBreathTick()
        draw(updateTexture = false)
    }

    fun setBreath(cfg: Breath.Config) = h.post {
        breath = cfg
        startBreathTick()
    }
    private var speed = 1f

    private val texMatrix = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** Call [setLayout] and [setColor] right after this to apply the user's settings. */
    fun start(width: Int, height: Int, speed: Float) = h.post {
        viewW = max(1, width); viewH = max(1, height)
        this.speed = speed
        runCatching {
            initEgl()
            initGl()
            initPlayer()
        }
    }

    fun setSize(width: Int, height: Int) = h.post {
        viewW = max(1, width); viewH = max(1, height)
        draw(updateTexture = false)
    }

    /** Column-major 3x3 color matrix (hue, brightness, saturation). */
    private var colorCfg: ColorFx.Config? = null

    /** All color settings; recomputed every frame so color cycling animates. */
    fun setColor(cfg: ColorFx.Config) = h.post {
        colorCfg = cfg
        startBreathTick()
        draw(updateTexture = false)
    }

    fun setLayout(
        fit: Boolean, zoom: Float, flipH: Boolean, flipV: Boolean, panX: Float, panY: Float,
    ) = h.post {
        this.fit = fit; this.zoom = zoom
        this.flipH = flipH; this.flipV = flipV
        this.panX = panX; this.panY = panY
        draw(updateTexture = false)
    }

    // Frame rate limit: at most one drawn frame per this many ms (0 = no limit).
    private var frameInterval = 0L
    private var lastDrawAt = 0L

    fun setFrameInterval(ms: Long) = h.post { frameInterval = ms }

    fun setSpeed(speed: Float) = h.post {
        this.speed = speed
        if (visible) applySpeed()
    }

    // Animation clock that stands still while hidden or paused (see the engine's clock).
    private var clockOffset = 0L
    private var frozenAt = -1L
    private fun clock() =
        if (frozenAt >= 0) frozenAt else android.os.SystemClock.uptimeMillis() - clockOffset

    fun setVisible(v: Boolean) = h.post {
        visible = v
        if (v && frozenAt >= 0) {
            clockOffset = android.os.SystemClock.uptimeMillis() - frozenAt
            frozenAt = -1
        } else if (!v && frozenAt < 0) {
            frozenAt = clock()
        }
        startBreathTick()
        val p = player ?: return@post
        if (!ready) return@post
        runCatching {
            if (v) { p.start(); applySpeed() } else p.pause()
        }
    }

    /** Blocks until GL has let go of the surface, as the wallpaper framework requires. */
    fun release() {
        val done = CountDownLatch(1)
        h.post {
            runCatching { player?.let { it.reset(); it.release() } }
            player = null
            texture?.release()
            texture = null
            releaseEgl()
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private fun applySpeed() {
        val p = player ?: return
        runCatching { p.playbackParams = p.playbackParams.setSpeed(speed) }
    }

    private fun initPlayer() {
        val st = SurfaceTexture(texId)
        st.setOnFrameAvailableListener({ draw(updateTexture = true) }, h)
        texture = st
        val surface = Surface(st)
        player = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            setSurface(surface)
            surface.release() // the player keeps its own reference
            setDataSource(file.path)
            isLooping = true
            setVolume(0f, 0f)
            setOnVideoSizeChangedListener { _, w, hgt ->
                videoW = w; videoH = hgt
                draw(updateTexture = false)
            }
            setOnPreparedListener {
                ready = true
                if (visible) { it.start(); applySpeed() }
                else runCatching { it.seekTo(0) } // starting paused: show the first frame
            }
            setOnErrorListener { _, _, _ -> true }
            prepareAsync()
        }
    }

    private fun draw(updateTexture: Boolean) {
        if (eglSurface == EGL14.EGL_NO_SURFACE) return
        val st = texture ?: return
        if (updateTexture) {
            runCatching { st.updateTexImage(); st.getTransformMatrix(texMatrix) }
            hasFrame = true
        }
        // Over the frame rate limit: keep the newest video frame but skip drawing it this time.
        val now = android.os.SystemClock.uptimeMillis()
        if (updateTexture && frameInterval > 0 && now - lastDrawAt < frameInterval) return
        lastDrawAt = now
        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (hasFrame && videoW > 0 && videoH > 0) {
            val sx = viewW.toFloat() / videoW
            val sy = viewH.toFloat() / videoH
            val s = (if (fit) min(sx, sy) else max(sx, sy)) * zoom
            // Half-size in GL units (screen = -1..1); a negative size mirrors the picture.
            val hw = videoW * s / viewW * (if (flipH) -1f else 1f)
            val hh = videoH * s / viewH * (if (flipV) -1f else 1f)
            // Pan: fraction of the screen -> GL units (GL's y axis points up).
            val ox = panX * 2f
            val oy = -panY * 2f
            // Breathing: scale every corner around the focal point. The image's top edge is at
            // oy + hh (texture v = 1), so image fraction fy maps to oy + hh - fy * 2hh.
            var bs = 1f
            var fx = 0f
            var fy = 0f
            breath?.let { cfg ->
                Breath.at(cfg, clock())?.let { b ->
                    bs = b.scale
                    fx = ox - hw + b.fx * 2f * hw
                    fy = oy + hh - b.fy * 2f * hh
                }
            }
            fun bx(x: Float) = fx + bs * (x - fx)
            fun by(y: Float) = fy + bs * (y - fy)
            quad.clear()
            // x, y, u, v for a triangle strip
            quad.put(floatArrayOf(
                bx(ox - hw), by(oy - hh), 0f, 0f,
                bx(ox + hw), by(oy - hh), 1f, 0f,
                bx(ox - hw), by(oy + hh), 0f, 1f,
                bx(ox + hw), by(oy + hh), 1f, 1f,
            ))
            GLES20.glUseProgram(program)
            val aPos = GLES20.glGetAttribLocation(program, "aPos")
            val aTex = GLES20.glGetAttribLocation(program, "aTex")
            quad.position(0)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aPos)
            quad.position(2)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, texMatrix, 0)
            // Colors: 3x3 matrix (column-major for GL) + offset.
            val aff = colorCfg?.let { ColorFx.affine(it, clock()) }
            if (aff != null) for (i in 0 until 9) hue[i] = aff[(i % 3) * 3 + i / 3]
            GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(program, "uHue"), 1, false, hue, 0)
            GLES20.glUniform3f(
                GLES20.glGetUniformLocation(program, "uOff"),
                aff?.get(9) ?: 0f, aff?.get(10) ?: 0f, aff?.get(11) ?: 0f,
            )
            // Swirl: center, radius (in aspect-corrected image units) and twist angle.
            val sw = swirl?.let { Swirl.at(it, clock()) }
            val aspect = videoW.toFloat() / videoH
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uAspect"), aspect)
            GLES20.glUniform4f(
                GLES20.glGetUniformLocation(program, "uSwirl"),
                sw?.cx ?: 0.5f, sw?.cy ?: 0.5f,
                (sw?.size ?: 0f) * min(aspect, 1f) * 0.5f, sw?.angle ?: 0f,
            )
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        EGL14.eglSwapBuffers(display, eglSurface)
    }

    private fun initEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(display, ver, 0, ver, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0)
        val config = configs[0] ?: error("No EGL config")
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        eglSurface = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) error("No EGL surface")
        EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
    }

    private fun releaseEgl() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
        eglSurface = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        display = EGL14.EGL_NO_DISPLAY
    }

    private fun initGl() {
        val vs = """
            attribute vec2 aPos;
            attribute vec4 aTex;
            varying vec2 vLocal;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vLocal = aTex.xy; // 0..1 across the picture, v pointing up
            }
        """
        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES sTex;
            uniform mat4 uTex;
            uniform mat3 uHue;
            uniform vec3 uOff;
            uniform vec4 uSwirl;   // cx, cy (image fractions, y down), radius, angle
            uniform float uAspect; // image width / height
            varying vec2 vLocal;
            void main() {
                // Image fractions with y pointing down (same as the rest of the app).
                vec2 img = vec2(vLocal.x, 1.0 - vLocal.y);
                vec2 d = (img - uSwirl.xy) * vec2(uAspect, 1.0);
                float r = length(d);
                if (uSwirl.z > 0.0 && r < uSwirl.z) {
                    float t = 1.0 - r / uSwirl.z;
                    float a = -uSwirl.w * t * t; // inverse of the forward twist
                    float c = cos(a), s = sin(a);
                    d = vec2(d.x * c - d.y * s, d.x * s + d.y * c);
                    img = uSwirl.xy + d / vec2(uAspect, 1.0);
                }
                if (img.x < 0.0 || img.x > 1.0 || img.y < 0.0 || img.y > 1.0) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                vec2 tex = (uTex * vec4(img.x, 1.0 - img.y, 0.0, 1.0)).xy;
                vec4 col = texture2D(sTex, tex);
                gl_FragColor = vec4(clamp(uHue * col.rgb + uOff, 0.0, 1.0), col.a);
            }
        """
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(program)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src.trimIndent())
        GLES20.glCompileShader(s)
        return s
    }
}
