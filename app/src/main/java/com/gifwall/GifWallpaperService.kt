package com.gifwall

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.PowerManager
import java.io.File
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import android.view.ViewConfiguration
import android.app.WallpaperManager
import android.os.Bundle
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class GifWallpaperService : WallpaperService() {

    override fun onCreate() {
        super.onCreate()
        DebugLog.installCrashLogger(this)
    }

    override fun onCreateEngine(): Engine = GifEngine()

    inner class GifEngine : Engine(),
        SharedPreferences.OnSharedPreferenceChangeListener,
        Drawable.Callback {

        private val ctx get() = this@GifWallpaperService
        private val handler = Handler(Looper.getMainLooper())
        private val prefs = Prefs.get(ctx)

        // GIF at normal speed: Android's AnimatedImageDrawable.
        private var drawable: Drawable? = null

        // GIF at a custom speed: Movie, which lets us choose the time of each frame.
        private var movie: Movie? = null
        private var movieTime = 0.0
        private var lastTick = 0L
        private var movieScale = 1f
        private var movieLeft = 0f
        private var movieTop = 0f
        // Breathing / animated swirl: redraw ~30 times a second so motion is smooth even for slow GIFs.
        private var breath = Breath.config(this@GifWallpaperService)
        private var swirl = Swirl.config(this@GifWallpaperService)
        private var colorCfg = ColorFx.config(this@GifWallpaperService)
        private fun needsTick() = breath.on || swirl.animated || colorCfg.cycling

        // Paused (double-tap or the app's switch): show a still frame, stop all animation.
        private var paused = Prefs.paused(this@GifWallpaperService)
        private val power = ctx.getSystemService(PowerManager::class.java)
        private var screenOn = power.isInteractive
        private var powerSave = power.isPowerSaveMode
        private val saverPaused get() = powerSave && Prefs.saverMode(ctx) == Prefs.SAVER_PAUSE

        /** Animating only while seen: screen on, wallpaper showing, not paused by the user or saver. */
        private val playing get() = visible && screenOn && !paused && !saverPaused

        /** Smallest time between drawn frames (0 = no limit), from the cap and Power saving. */
        private fun frameIntervalMs(): Long {
            var fps = Prefs.fpsCap(ctx)
            if (powerSave && Prefs.saverMode(ctx) == Prefs.SAVER_CAP) {
                fps = if (fps == 0) Prefs.SAVER_FPS else min(fps, Prefs.SAVER_FPS)
            }
            return if (fps <= 0) 0L else 1000L / fps
        }
        private var frameInterval = 0L
        private var lastDrawAt = 0L
        private var drawPending = false
        private val pendingDraw = Runnable { drawPending = false; drawFrame() }

        /** A redraw request from the animation, held back to respect the frame rate limit. */
        private fun requestDraw() {
            val wait = lastDrawAt + frameInterval - SystemClock.uptimeMillis()
            if (frameInterval == 0L || wait <= 0) { drawFrame(); return }
            if (!drawPending) { drawPending = true; handler.postDelayed(pendingDraw, wait) }
        }

        // Lock screen vs home screen: which picture this engine is showing right now.
        private var onLock = false
        private var mediaFile: File = Prefs.mediaFile(this@GifWallpaperService)

        private fun shouldShowLock(): Boolean {
            if (!Prefs.lockSeparate(ctx)) return false
            if (Build.VERSION.SDK_INT >= 34) {
                // Android 14+ says which screen(s) this engine draws for.
                val f = wallpaperFlags
                if (f == WallpaperManager.FLAG_LOCK) return true
                if (f == WallpaperManager.FLAG_SYSTEM) return false
            }
            // One engine for both screens: go by whether the lock screen is up (or about to be).
            return !screenOn || ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        }

        // While the lock screen picture is up, watch for the unlock ourselves: the "user present"
        // broadcast doesn't always come (seen on the emulator), which left the lock picture on
        // the home screen. Only runs while the lock picture is visible, so it costs ~nothing.
        private val unlockHandler = Handler(Looper.getMainLooper())
        private val unlockWatch = object : Runnable {
            override fun run() {
                if (!visible || !onLock) return
                DebugLog.guard(ctx, "unlock check") { checkScreen() }
                if (visible && onLock) unlockHandler.postDelayed(this, 250)
            }
        }

        private fun watchForUnlock() {
            unlockHandler.removeCallbacks(unlockWatch)
            if (visible && onLock && screenOn) unlockHandler.postDelayed(unlockWatch, 250)
        }

        /** Switch to the lock or home picture if that changed. */
        private fun checkScreen() {
            val lock = shouldShowLock()
            if (lock != onLock) {
                log("switch to ${if (lock) "lock" else "home"} picture" +
                    if (Build.VERSION.SDK_INT >= 34) " (flags=$wallpaperFlags)" else "")
                onLock = lock
                load()
                drawFrame()
            }
        }

        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) = DebugLog.guard(ctx, "screen event") {
                log("event ${intent?.action?.substringAfterLast('.')}")
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        updatePlayback()
                        checkScreen() // get the lock screen picture ready while the screen is dark
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenOn = true
                        Updater.maybeCheckInBackground(ctx)
                        checkScreen()
                        if (visible) heal()
                        updatePlayback()
                        watchForUnlock()
                    }
                    Intent.ACTION_USER_PRESENT -> checkScreen() // unlocked: back to the home picture
                    // First unlock after a restart: make sure everything is loaded and showing.
                    Intent.ACTION_USER_UNLOCKED -> { checkScreen(); if (visible) heal() }
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                        powerSave = power.isPowerSaveMode
                        applyFrameRate()
                        updatePlayback()
                    }
                    else -> {}
                }
            }
        }

        private fun applyFrameRate() {
            frameInterval = frameIntervalMs()
            video?.setFrameInterval(frameInterval)
        }

        // Animation clock that stands still while not playing, so breathing / swirl / color
        // cycling carry on from the same spot instead of jumping.
        private var clockOffset = 0L
        private var frozenAt = -1L
        private fun clock() = if (frozenAt >= 0) frozenAt else SystemClock.uptimeMillis() - clockOffset
        private fun freezeClock() { if (frozenAt < 0) frozenAt = clock() }
        private fun thawClock() {
            if (frozenAt >= 0) { clockOffset = SystemClock.uptimeMillis() - frozenAt; frozenAt = -1 }
        }

        // Double-tap detection from the launcher's tap commands (taps on empty home-screen space).
        private var lastTapAt = 0L
        private var lastTapX = 0
        private var lastTapY = 0
        private var settingFilter = false

        /** Applies the color settings (at this moment, for cycling) to whatever draws the picture. */
        private fun applyColor() {
            // On the GPU path the renderer's shader does the colors; frames are handed over plain.
            val f = if (onGpu) null else ColorFx.filter(colorCfg, clock())
            settingFilter = true // setting a filter makes the drawable ask for a redraw; skip that
            try {
                drawable?.colorFilter = f
                moviePaint.colorFilter = f
            } finally {
                settingFilter = false
            }
        }
        private val breathTick = object : Runnable {
            override fun run() {
                if (!playing || !needsTick() || onGpu) return
                if (colorCfg.cycling) applyColor()
                if (movie == null) drawFrame() // the Movie path already redraws on its own timer
                handler.postDelayed(this, max(33L, frameInterval))
            }
        }

        private fun startBreathTick() {
            handler.removeCallbacks(breathTick)
            if (playing && needsTick() && !onGpu) handler.post(breathTick)
        }

        private val movieTick = object : Runnable {
            override fun run() {
                drawFrame()
                if (playing && movie != null) handler.postDelayed(this, max(20L, frameInterval))
            }
        }

        // GPU renderer (OpenGL) for videos and, unless it failed on this phone, for GIFs too.
        private var video: VideoRenderer? = null
        private var isVideo = false
        private var gpuFailed = false
        /** Whether pictures go through the GPU renderer (videos always do). */
        private val onGpu get() = isVideo || !gpuFailed
        private val restartTimes = ArrayDeque<Long>()

        // GPU path for GIFs: each new frame is drawn at its own size into one of two bitmaps and
        // handed to the renderer, which scales it to the screen and applies all the effects.
        private val frames = arrayOfNulls<android.graphics.Bitmap>(2)
        private val frameBusy = arrayOf(
            java.util.concurrent.atomic.AtomicBoolean(false), java.util.concurrent.atomic.AtomicBoolean(false),
        )
        private var frameIdx = 0
        private var frameDirty = true
        // True while we draw a frame ourselves: the drawable's own "please redraw" calls during that
        // (e.g. from resizing it) must be ignored, or drawing would call itself forever.
        private var drawingOwnFrame = false
        private val framePaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

        private var hasSurface = false
        private var visible = false
        private var surfaceW = 0
        private var surfaceH = 0
        private var speed = 1f

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            prefs.registerOnSharedPreferenceChangeListener(this)
            log("engine created (preview=$isPreview, unlocked since restart=${Prefs.isUnlocked(ctx)})")
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_USER_UNLOCKED)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else ctx.registerReceiver(receiver, filter)
            frameInterval = frameIntervalMs()
            onLock = shouldShowLock()
            load()
        }

        override fun onDestroy() {
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            runCatching { ctx.unregisterReceiver(receiver) }
            unlockHandler.removeCallbacksAndMessages(null)
            log("engine destroyed")
            release()
            super.onDestroy()
        }

        override fun onSharedPreferenceChanged(p: SharedPreferences?, key: String?) {
            // Settings that don't change the picture: never reload for these.
            if (key == Prefs.KEY_DOUBLE_TAP_PAUSE || key == Updater.KEY_AUTO || key == Updater.KEY_LAST_CHECK) return
            if (key == Prefs.KEY_FPS_CAP || key == Prefs.KEY_SAVER_MODE) {
                applyFrameRate()
                updatePlayback()
                return
            }
            if (key == Prefs.KEY_LOCK_SEPARATE) {
                onLock = shouldShowLock()
                load()
                drawFrame()
                return
            }
            if (key == Prefs.KEY_PAUSED) {
                paused = Prefs.paused(ctx)
                updatePlayback()
                return
            }
            if (key == Prefs.KEY_SPEED && isVideo) {
                // Change video speed in place, without restarting it.
                speed = Prefs.speed(ctx)
                video?.setSpeed(speed)
                return
            }
            if (key in Prefs.LIVE_KEYS) {
                // Look changes (zoom, pan, flip, colors): apply in place so sliders feel instant.
                applyLook()
                updateBounds()
                drawFrame()
                return
            }
            load()
            drawFrame()
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            hasSurface = true
            log("surface created")
            if (hasContent()) startRenderer()
        }

        override fun onVisibilityChanged(isVisible: Boolean) {
            log("visible=$isVisible")
            visible = isVisible
            if (isVisible) {
                // If we're being shown, the screen is on (don't wait for the broadcast).
                screenOn = true
                checkScreen()
                heal()
            }
            updatePlayback()
            if (isVisible) watchForUnlock() else unlockHandler.removeCallbacks(unlockWatch)
        }

        /** Event log for diagnosing problems on the phone (preview engines are left out). */
        private fun log(msg: String) {
            if (!isPreview) DebugLog.add(ctx, "[${hashCode().toString(16).takeLast(4)}${if (onLock) " lock" else ""}] $msg")
        }

        private fun hasContent() = isVideo || drawable != null || movie != null

        /**
         * Make sure the picture is really there: reload if it was lost, rebuild the GPU renderer if
         * it stopped working (Android may take the decoder or GPU surface back while hidden).
         */
        private fun heal() = DebugLog.guard(ctx, "heal") {
            if (!hasContent()) {
                if (mediaFile.exists()) { DebugLog.add(ctx, "heal: content missing, reloading"); load() }
                return@guard
            }
            if (!hasSurface || !onGpu) return@guard
            val r = video
            if (r == null) { DebugLog.add(ctx, "heal: renderer missing, starting"); startRenderer() }
            else if (r.broken) { DebugLog.add(ctx, "heal: renderer broken, rebuilding"); restartRenderer() }
        }

        /** Start or stop everything that moves, from [visible] and [paused]. */
        private fun updatePlayback() {
            val anim = drawable as? AnimatedImageDrawable
            if (playing) {
                thawClock()
                anim?.start()
                video?.setVisible(true)
                if (movie != null) {
                    lastTick = SystemClock.uptimeMillis()
                    handler.removeCallbacks(movieTick)
                    handler.post(movieTick)
                }
                startBreathTick()
            } else {
                // Pause when the screen is off, an app covers the wallpaper, or the user paused it.
                freezeClock()
                anim?.stop()
                video?.setVisible(false)
                handler.removeCallbacksAndMessages(null)
            }
            drawFrame()
        }

        override fun onCommand(
            action: String?, x: Int, y: Int, z: Int, extras: Bundle?, resultRequested: Boolean,
        ): Bundle? {
            if (action == WallpaperManager.COMMAND_TAP && Prefs.doubleTapPause(ctx)) {
                val now = SystemClock.uptimeMillis()
                val slop = ViewConfiguration.get(ctx).scaledDoubleTapSlop
                val dx = x - lastTapX
                val dy = y - lastTapY
                if (now - lastTapAt <= DOUBLE_TAP_MS && dx * dx + dy * dy <= slop * slop) {
                    lastTapAt = 0L // a third tap starts a new pair
                    Prefs.get(ctx).edit().putBoolean(Prefs.KEY_PAUSED, !paused).apply()
                } else {
                    lastTapAt = now
                    lastTapX = x
                    lastTapY = y
                }
            }
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            surfaceW = width
            surfaceH = height
            video?.setSize(width, height)
            updateBounds()
            drawFrame()
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            log("surface destroyed")
            visible = false
            hasSurface = false
            releasePlayer()
            (drawable as? AnimatedImageDrawable)?.stop()
            handler.removeCallbacksAndMessages(null)
            super.onSurfaceDestroyed(holder)
        }

        private fun load() {
            release()
            val (file, fileIsVideo) = Prefs.media(ctx, onLock)
            log("load ${if (onLock) "lock" else "home"} picture ${file.name} video=$fileIsVideo exists=${file.exists()}")
            mediaFile = file
            if (!file.exists()) return
            speed = Prefs.speed(ctx)
            breath = Breath.config(ctx)
            swirl = Swirl.config(ctx)
            colorCfg = ColorFx.config(ctx)
            isVideo = fileIsVideo
            frameDirty = true
            if (isVideo) {
                if (hasSurface) startRenderer()
                return
            }

            if (speed != 1f) {
                movie = runCatching { Movie.decodeFile(file.path) }.getOrNull()
                    ?.takeIf { it.duration() > 0 && it.width() > 0 }
                if (movie != null) {
                    movieTime = 0.0
                    lastTick = SystemClock.uptimeMillis()
                    updateBounds()
                    applyColor()
                    if (onGpu && hasSurface) startRenderer()
                    if (playing) handler.post(movieTick)
                    return
                }
                // Not a GIF Movie can read (e.g. animated WebP): play at normal speed.
            }

            drawable = runCatching {
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))
            }.onFailure { DebugLog.add(ctx, "decode failed: $it") }.getOrNull()?.also { d ->
                d.callback = this
                d.colorFilter = if (onGpu) null else ColorFx.filter(colorCfg, clock())
                (d as? AnimatedImageDrawable)?.let {
                    it.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                    if (playing) it.start()
                }
            }
            updateBounds()
            if (onGpu && hasSurface && drawable != null) startRenderer()
            startBreathTick()
        }

        /** Starts the GPU renderer for the current picture or video (replacing any old one). */
        private fun startRenderer(seekMs: Int = 0) {
            releasePlayer()
            if (!onGpu || !hasSurface) return
            log("start renderer (video=$isVideo, seek=$seekMs, surface valid=${surfaceHolder.surface.isValid})")
            val r = VideoRenderer(surfaceHolder.surface, if (isVideo) mediaFile else null, image = !isVideo)
            r.log = { log(it) }
            r.onBroken = { onRendererBroken(r) }
            r.setFrameInterval(frameInterval)
            val frame = surfaceHolder.surfaceFrame
            r.start(
                if (surfaceW > 0) surfaceW else frame.width(),
                if (surfaceH > 0) surfaceH else frame.height(),
                speed, seekMs,
            )
            video = r
            frameDirty = true
            applyLook()
            if (playing) r.setVisible(true)
            drawFrame()
        }

        /** Rebuild the renderer, continuing a video from where it was. */
        private fun restartRenderer() {
            val pos = video?.positionMs() ?: 0
            startRenderer(pos)
        }

        private fun onRendererBroken(r: VideoRenderer) {
            if (r !== video) return // an old renderer
            DebugLog.add(ctx, "renderer stopped working (video=$isVideo)")
            val now = SystemClock.uptimeMillis()
            restartTimes.addLast(now)
            while (restartTimes.isNotEmpty() && now - restartTimes.first() > 60_000) restartTimes.removeFirst()
            if (restartTimes.size > 3) {
                // Keeps failing: for GIFs fall back to drawing without the GPU.
                if (!isVideo) {
                    DebugLog.add(ctx, "GPU keeps failing; switching GIFs to CPU drawing")
                    gpuFailed = true
                    releasePlayer()
                    load()
                    drawFrame()
                }
                return
            }
            if (visible && hasSurface) restartRenderer() else releasePlayer() // rebuilt by heal() when shown
        }

        /** GPU path for GIFs: draw the current frame (if it changed) and hand it to the renderer. */
        private fun submitImageFrame(r: VideoRenderer) {
            val m = movie
            if (m != null) { advanceMovie(m); frameDirty = true }
            if (!frameDirty) return
            val d = drawable
            val srcW = m?.width() ?: d?.intrinsicWidth?.takeIf { it > 0 } ?: surfaceW
            val srcH = m?.height() ?: d?.intrinsicHeight?.takeIf { it > 0 } ?: surfaceH
            if (srcW <= 0 || srcH <= 0 || (m == null && d == null)) return
            val i = when {
                !frameBusy[frameIdx].get() -> frameIdx
                !frameBusy[1 - frameIdx].get() -> 1 - frameIdx
                else -> return // both still being copied to the GPU; try again when one is free
            }
            val k = min(1f, MAX_FRAME / max(srcW, srcH))
            val bw = max(1, (srcW * k).roundToInt())
            val bh = max(1, (srcH * k).roundToInt())
            var bmp = frames[i]
            if (bmp == null || bmp.width != bw || bmp.height != bh) {
                bmp?.recycle()
                bmp = android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888)
                frames[i] = bmp
            }
            bmp!!.eraseColor(Color.TRANSPARENT)
            val c = Canvas(bmp)
            drawingOwnFrame = true
            try {
                if (m != null) {
                    c.scale(bw.toFloat() / srcW, bh.toFloat() / srcH)
                    m.draw(c, 0f, 0f, framePaint)
                } else {
                    // On the GPU path the drawable always lives at frame size (no screen bounds).
                    val b = d!!.bounds
                    if (b.left != 0 || b.top != 0 || b.right != bw || b.bottom != bh) d.setBounds(0, 0, bw, bh)
                    d.draw(c) // for an animated GIF this also schedules its next frame
                }
            } finally {
                drawingOwnFrame = false
            }
            frameDirty = false
            frameIdx = 1 - i
            frameBusy[i].set(true)
            r.submitFrame(bmp) {
                frameBusy[i].set(false)
                handler.post { if (frameDirty && visible) drawFrame() }
            }
        }

        private fun releasePlayer() {
            video?.release()
            video = null
        }

        private fun release() {
            releasePlayer()
            isVideo = false
            movie = null
            handler.removeCallbacksAndMessages(null)
            drawable?.let {
                (it as? AnimatedImageDrawable)?.stop()
                it.callback = null
            }
            drawable = null
        }

        private fun updateBounds() {
            if (surfaceW == 0 || surfaceH == 0) return
            val fit = Prefs.scale(ctx) == Prefs.SCALE_FIT
            val zoom = Prefs.zoom(ctx)
            fun scaleFor(iw: Int, ih: Int): Float {
                val sx = surfaceW.toFloat() / iw
                val sy = surfaceH.toFloat() / ih
                return (if (fit) min(sx, sy) else max(sx, sy)) * zoom
            }

            movie?.let { m ->
                movieScale = scaleFor(m.width(), m.height())
                movieLeft = (surfaceW - m.width() * movieScale) / 2f
                movieTop = (surfaceH - m.height() * movieScale) / 2f
            }

            val d = drawable ?: return
            if (onGpu) return // the GPU path sizes the drawable to the frame bitmap instead
            val iw = d.intrinsicWidth.takeIf { it > 0 } ?: surfaceW
            val ih = d.intrinsicHeight.takeIf { it > 0 } ?: surfaceH
            val s = scaleFor(iw, ih)
            val w = (iw * s).roundToInt()
            val h = (ih * s).roundToInt()
            val left = (surfaceW - w) / 2
            val top = (surfaceH - h) / 2
            d.setBounds(left, top, left + w, top + h)
        }

        private fun drawFrame() {
            // While a video is attached, OpenGL owns the surface.
            if (drawPending) { handler.removeCallbacks(pendingDraw); drawPending = false }
            if (!visible) return
            val r = video
            if (r != null) {
                lastDrawAt = SystemClock.uptimeMillis()
                if (!isVideo) DebugLog.guard(ctx, "frame") { submitImageFrame(r) }
                return
            }
            if (onGpu) return // the renderer is starting (or will be rebuilt when shown)
            lastDrawAt = SystemClock.uptimeMillis()
            val holder = surfaceHolder
            val canvas = try { holder.lockCanvas() } catch (e: Exception) { null } ?: return
            try {
                canvas.drawColor(Color.BLACK)
                canvas.save()
                // Breathing: zoom the whole picture around the focal point (outermost transform).
                Breath.at(breath, clock())?.let { b ->
                    val (px, py) = imageToScreen(b.fx, b.fy)
                    canvas.scale(b.scale, b.scale, px, py)
                }
                // Pan, then flip around the center of the screen.
                canvas.translate(Prefs.panX(ctx) * surfaceW, Prefs.panY(ctx) * surfaceH)
                canvas.scale(
                    if (Prefs.flipH(ctx)) -1f else 1f, if (Prefs.flipV(ctx)) -1f else 1f,
                    surfaceW / 2f, surfaceH / 2f,
                )
                val m = movie
                val sw = Swirl.at(swirl, clock())
                if (sw != null) drawSwirled(canvas, sw)
                else if (m != null) drawMovie(canvas, m)
                else drawable?.draw(canvas)
                canvas.restore()
            } finally {
                try { holder.unlockCanvasAndPost(canvas) } catch (_: Exception) {}
            }
        }

        /** Where a spot on the image (fractions 0..1) currently is on screen, before breathing. */
        private fun imageToScreen(fx: Float, fy: Float): Pair<Float, Float> {
            val m = movie
            val (left, top, w, h) = if (m != null) {
                listOf(movieLeft, movieTop, m.width() * movieScale, m.height() * movieScale)
            } else {
                val b = drawable?.bounds ?: return surfaceW / 2f to surfaceH / 2f
                listOf(b.left.toFloat(), b.top.toFloat(), b.width().toFloat(), b.height().toFloat())
            }
            var x = left + fx * w
            var y = top + fy * h
            if (Prefs.flipH(ctx)) x = surfaceW - x
            if (Prefs.flipV(ctx)) y = surfaceH - y
            return x + Prefs.panX(ctx) * surfaceW to y + Prefs.panY(ctx) * surfaceH
        }

        private val moviePaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

        /** Push the current colors and layout to whichever renderer is active. */
        private fun applyLook() {
            breath = Breath.config(ctx)
            swirl = Swirl.config(ctx)
            video?.setBreath(breath)
            video?.setSwirl(swirl)
            startBreathTick()
            colorCfg = ColorFx.config(ctx)
            applyColor()
            video?.setColor(colorCfg)
            video?.setLayout(
                Prefs.scale(ctx) == Prefs.SCALE_FIT, Prefs.zoom(ctx),
                Prefs.flipH(ctx), Prefs.flipV(ctx), Prefs.panX(ctx), Prefs.panY(ctx),
            )
        }

        private fun advanceMovie(m: Movie) {
            val now = SystemClock.uptimeMillis()
            // While paused, redraws (e.g. rotation) keep showing the same frame.
            if (playing) movieTime = (movieTime + (now - lastTick) * speed) % m.duration()
            lastTick = now
            m.setTime(movieTime.toInt())
        }

        // ---- Swirl (software path): draw the current frame into a bitmap, then draw that
        // bitmap through a warped mesh. Canvas.drawBitmapMesh works on the wallpaper's canvas.
        private var frameBmp: android.graphics.Bitmap? = null
        private val meshPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val mesh = 48
        private val verts = FloatArray((mesh + 1) * (mesh + 1) * 2)
        private val warped = FloatArray(2)

        private fun drawSwirled(canvas: Canvas, sw: Swirl.State) {
            val m = movie
            val srcW: Int
            val srcH: Int
            val left: Float
            val top: Float
            val w: Float
            val h: Float
            if (m != null) {
                srcW = m.width(); srcH = m.height()
                left = movieLeft; top = movieTop; w = srcW * movieScale; h = srcH * movieScale
            } else {
                val d = drawable ?: return
                val b = d.bounds
                srcW = d.intrinsicWidth.takeIf { it > 0 } ?: b.width()
                srcH = d.intrinsicHeight.takeIf { it > 0 } ?: b.height()
                left = b.left.toFloat(); top = b.top.toFloat(); w = b.width().toFloat(); h = b.height().toFloat()
            }
            if (srcW <= 0 || srcH <= 0) return
            // Keep the work bitmap reasonably small.
            val k = min(1f, 1080f / max(srcW, srcH))
            val bw = max(1, (srcW * k).roundToInt())
            val bh = max(1, (srcH * k).roundToInt())
            var bmp = frameBmp
            if (bmp == null || bmp.width != bw || bmp.height != bh) {
                bmp?.recycle()
                bmp = android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888)
                frameBmp = bmp
            }
            bmp!!.eraseColor(Color.TRANSPARENT)
            val c = Canvas(bmp)
            if (m != null) {
                advanceMovie(m)
                c.scale(bw.toFloat() / srcW, bh.toFloat() / srcH)
                m.draw(c, 0f, 0f, moviePaint) // moviePaint carries the color filter
            } else {
                val d = drawable!!
                val saved = android.graphics.Rect(d.bounds)
                d.setBounds(0, 0, bw, bh) // the drawable carries the color filter
                d.draw(c)
                d.bounds = saved
            }
            val aspect = srcW.toFloat() / srcH
            var i = 0
            for (row in 0..mesh) for (col in 0..mesh) {
                Swirl.warp(sw, aspect, col.toFloat() / mesh, row.toFloat() / mesh, warped)
                verts[i++] = left + warped[0] * w
                verts[i++] = top + warped[1] * h
            }
            canvas.drawBitmapMesh(bmp, mesh, mesh, verts, 0, null, 0, meshPaint)
        }

        private fun drawMovie(canvas: Canvas, m: Movie) {
            advanceMovie(m)
            canvas.save()
            canvas.translate(movieLeft, movieTop)
            canvas.scale(movieScale, movieScale)
            m.draw(canvas, 0f, 0f, moviePaint)
            canvas.restore()
        }

        // Drawable.Callback — the animated drawable asks us to redraw on each new frame.
        override fun invalidateDrawable(who: Drawable) {
            if (who === drawable && !settingFilter && !drawingOwnFrame) {
                frameDirty = true
                requestDraw()
            }
        }

        override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
            if (visible) handler.postAtTime(what, who, `when`)
        }

        override fun unscheduleDrawable(who: Drawable, what: Runnable) {
            handler.removeCallbacks(what, who)
        }
    }

    private companion object {
        const val DOUBLE_TAP_MS = 400L
        const val MAX_FRAME = 2048f // largest GIF frame side sent to the GPU
    }
}
