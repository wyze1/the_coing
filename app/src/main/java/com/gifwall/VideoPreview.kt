package com.gifwall

import android.content.Context
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.util.AttributeSet
import android.view.Surface
import android.view.TextureView
import kotlin.math.min

/**
 * In-app video preview. Unlike VideoView (a SurfaceView, which can't be filtered), this is a
 * TextureView, so the same color matrix as the wallpaper (hue, brightness, saturation, contrast,
 * tint, invert) can be applied with [setColorFilter]. Sizes itself to fit the video's shape.
 */
class VideoPreview(context: Context, attrs: AttributeSet?) : TextureView(context, attrs),
    TextureView.SurfaceTextureListener {

    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var path: String? = null
    private var prepared = false
    private var wantPlay = false
    private var videoW = 0
    private var videoH = 0
    private var onPrepared: ((MediaPlayer) -> Unit)? = null
    private var onError: ((MediaPlayer, Int, Int) -> Boolean)? = null

    init {
        surfaceTextureListener = this
        isOpaque = false
    }

    fun setOnPreparedListener(l: (MediaPlayer) -> Unit) { onPrepared = l }
    fun setOnErrorListener(l: (MediaPlayer, Int, Int) -> Boolean) { onError = l }

    fun setVideoPath(p: String) {
        path = p
        wantPlay = false
        open()
    }

    fun start() {
        wantPlay = true
        if (prepared) runCatching { player?.start() }
    }

    fun pause() {
        wantPlay = false
        if (prepared) runCatching { player?.pause() }
    }

    fun stopPlayback() {
        path = null
        releasePlayer()
    }

    /** Applies a color filter to every frame (null = original colors). */
    fun setColorFilter(f: ColorFilter?) {
        setLayerPaint(if (f == null) null else Paint().apply { colorFilter = f })
    }

    private fun open() {
        releasePlayer()
        val s = surface ?: return // opened again once the surface exists
        val p = path ?: return
        player = MediaPlayer().apply {
            setSurface(s)
            setOnVideoSizeChangedListener { _, w, h ->
                videoW = w; videoH = h
                requestLayout()
            }
            setOnPreparedListener {
                prepared = true
                onPrepared?.invoke(it)
                if (wantPlay) runCatching { it.start() }
            }
            setOnErrorListener { mp, what, extra -> onError?.invoke(mp, what, extra) ?: true }
            runCatching {
                setDataSource(p)
                prepareAsync()
            }.onFailure { onError?.invoke(this, 0, 0) }
        }
    }

    private fun releasePlayer() {
        prepared = false
        player?.let { runCatching { it.reset(); it.release() } }
        player = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val maxH = MeasureSpec.getSize(heightMeasureSpec)
        if (videoW <= 0 || videoH <= 0 || maxW == 0 || maxH == 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        // Fit inside the space we're given, keeping the video's shape.
        val k = min(maxW.toFloat() / videoW, maxH.toFloat() / videoH)
        setMeasuredDimension((videoW * k).toInt(), (videoH * k).toInt())
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(st)
        if (path != null) {
            val play = wantPlay
            open()
            wantPlay = play
        }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        releasePlayer()
        surface?.release()
        surface = null
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
}
