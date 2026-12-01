package com.gifwall

import android.app.Activity
import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    private lateinit var preview: ImageView
    private lateinit var videoPreview: VideoPreview
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.installCrashLogger(this)
        setContentView(R.layout.activity_main)
        preview = findViewById(R.id.preview)
        videoPreview = findViewById(R.id.videoPreview)
        status = findViewById(R.id.status)
        findViewById<View>(R.id.previewFrame).clipToOutline = true // rounded preview corners

        val group = findViewById<RadioGroup>(R.id.scaleGroup)
        group.check(if (Prefs.scale(this) == Prefs.SCALE_FIT) R.id.scaleFit else R.id.scaleFill)
        group.setOnCheckedChangeListener { _, id ->
            val mode = if (id == R.id.scaleFit) Prefs.SCALE_FIT else Prefs.SCALE_FILL
            Prefs.get(this).edit().putString(Prefs.KEY_SCALE, mode).apply()
        }

        buildSliders()
        setupBreathing()
        setupSwirl()
        setupPreviewDrag()

        listOf(R.id.flipH to Prefs.KEY_FLIP_H, R.id.flipV to Prefs.KEY_FLIP_V).forEach { (id, key) ->
            val sw = findViewById<Switch>(id)
            sw.isChecked = Prefs.get(this).getBoolean(key, false)
            sw.setOnCheckedChangeListener { _, on ->
                Prefs.get(this).edit().putBoolean(key, on).apply()
                refreshPreviewLook()
            }
        }
        listOf(R.id.doubleTapSwitch to Prefs.KEY_DOUBLE_TAP_PAUSE, R.id.pausedSwitch to Prefs.KEY_PAUSED)
            .forEach { (id, key) ->
                val sw = findViewById<Switch>(id)
                sw.isChecked = Prefs.get(this).getBoolean(key, key == Prefs.KEY_DOUBLE_TAP_PAUSE)
                sw.setOnCheckedChangeListener { _, on -> Prefs.get(this).edit().putBoolean(key, on).apply() }
            }
        // Pan needs the preview's size, which is known only after layout.
        findViewById<View>(R.id.previewFrame).post { refreshPreviewLook() }

        findViewById<Button>(R.id.photosButton).setOnClickListener { pickFromGooglePhotos(REQ_PICK) }
        findViewById<Button>(R.id.pickButton).setOnClickListener { pickFile(REQ_PICK) }
        setupBatteryAndLock()
        setupUpdates()
        handleIntent(intent)
        findViewById<Button>(R.id.setButton).setOnClickListener { setWallpaper() }

        showPreview()
    }

    override fun onResume() {
        super.onResume()
        // The wallpaper may have been paused by a double-tap while we were away.
        findViewById<Switch>(R.id.pausedSwitch).isChecked = Prefs.paused(this)
        if (videoPreview.visibility == View.VISIBLE) videoPreview.start()
        showWallpaperState()
    }

    // ---- Is GIF Wallpaper really on the home and lock screens?

    private var lockPromptShown = false

    /** (on home screen, on lock screen), as far as Android will say. */
    private fun wallpaperState(): Pair<Boolean, Boolean> {
        val wm = WallpaperManager.getInstance(this)
        fun ours(info: android.app.WallpaperInfo?) = info?.packageName == packageName
        return if (android.os.Build.VERSION.SDK_INT >= 34) {
            val home = ours(wm.getWallpaperInfo(WallpaperManager.FLAG_SYSTEM))
            // A null lock answer means "same as home" unless a separate lock picture is set.
            val lockInfo = wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK)
            val lock = if (lockInfo != null) ours(lockInfo) else home && wm.getWallpaperId(WallpaperManager.FLAG_LOCK) <= 0
            home to lock
        } else {
            val home = ours(wm.wallpaperInfo)
            // Before Android 14: the lock screen shows the live wallpaper unless a separate
            // still picture has been set for it.
            home to (home && wm.getWallpaperId(WallpaperManager.FLAG_LOCK) <= 0)
        }
    }

    private fun showWallpaperState() {
        if (!Prefs.mediaFile(this).exists()) return
        val (home, lock) = runCatching { wallpaperState() }.getOrDefault(true to true)
        DebugLog.add(this, "app opened: on home=$home, on lock=$lock (Android ${android.os.Build.VERSION.SDK_INT})")
        val state = findViewById<TextView>(R.id.wallpaperState)
        val set = findViewById<Button>(R.id.setButton)
        state.text = when {
            home && lock -> "✓ On your home and lock screens"
            home -> "⚠ Not on your lock screen. Tap below and choose Home and lock screens."
            lock -> "⚠ Not on your home screen. Tap below and choose Home and lock screens."
            else -> "Not set as your wallpaper yet."
        }
        set.text = if (home && lock) "Set as wallpaper" else if (home || lock) "Fix: put it back on both screens" else "Set as wallpaper"
        if (home && !lock && !lockPromptShown) {
            lockPromptShown = true
            android.app.AlertDialog.Builder(this)
                .setTitle("Missing from your lock screen")
                .setMessage(
                    "GIF Wallpaper is on your home screen but not your lock screen. The phone can " +
                        "remove it from the lock screen after a crash, and won't put it back by itself.\n\n" +
                        "Tap Fix, then Set wallpaper and choose Home and lock screens."
                )
                .setPositiveButton("Fix") { _, _ -> setWallpaper() }
                .setNegativeButton("Not now", null)
                .show()
        }
    }

    override fun onPause() {
        super.onPause()
        videoPreview.pause() // don't keep decoding video while the app is in the background
    }

    /** Opens Google Photos directly (includes cloud-only items, no settings needed). */
    private fun pickFromGooglePhotos(req: Int) {
        val attempts = listOf(
            Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*")),
            Intent(Intent.ACTION_PICK).setType("image/* video/*"),
            Intent(Intent.ACTION_GET_CONTENT).setType("image/*"),
        )
        for (intent in attempts) {
            intent.setPackage(GOOGLE_PHOTOS)
            try {
                startActivityForResult(intent, req)
                return
            } catch (_: ActivityNotFoundException) {
            }
        }
        toast("Google Photos isn't installed. Opening the file picker instead.")
        pickFile(req)
    }

    private fun pickFile(req: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/gif", "image/webp", "video/*"))
        }
        try {
            startActivityForResult(intent, req)
        } catch (e: ActivityNotFoundException) {
            toast("No file picker available")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        if (requestCode == REQ_PICK) importMedia(uri, lock = false)
        if (requestCode == REQ_PICK_LOCK) importMedia(uri, lock = true)
    }

    private fun importMedia(uri: Uri, lock: Boolean) {
        val statusView = if (lock) findViewById<TextView>(R.id.lockStatus) else status
        statusView.text = "Importing…"
        val mime = contentResolver.getType(uri) ?: ""
        Thread {
            val result = runCatching {
                val dest = if (lock) Prefs.lockMediaFile(this) else Prefs.mediaFile(this)
                val tmp = File(dest.parentFile, "wallpaper.tmp")
                contentResolver.openInputStream(uri)!!.use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                val isVideo = mime.startsWith("video/") || hasVideoTrack(tmp)
                var animated = true
                if (!isVideo) {
                    // Make sure it decodes before replacing the current one.
                    val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(tmp))
                    animated = d is AnimatedImageDrawable
                }
                if (!tmp.renameTo(dest)) error("Could not save file")
                val editor = Prefs.get(this).edit().putString(
                    if (lock) Prefs.KEY_LOCK_TYPE else Prefs.KEY_TYPE,
                    if (isVideo) Prefs.TYPE_VIDEO else Prefs.TYPE_IMAGE,
                )
                if (lock) editor.putBoolean(Prefs.KEY_LOCK_SEPARATE, true)
                editor.commit()
                animated
            }
            runOnUiThread {
                if (result.isSuccess) {
                    Prefs.bumpVersion(this)
                    if (lock) {
                        findViewById<Switch>(R.id.lockSwitch).isChecked = true
                        showLockStatus()
                    } else showPreview()
                    if (result.getOrNull() == true) {
                        toast("Saved. Tap \"Set as wallpaper\".")
                    } else {
                        toast("Saved, but that image isn't animated, so it will be a still wallpaper.")
                    }
                } else {
                    statusView.text = "Couldn't open that file: ${result.exceptionOrNull()?.message}"
                }
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    // ---- Updates

    private val updateStatus get() = findViewById<TextView>(R.id.updateStatus)
    private var updating = false

    private fun setupUpdates() {
        val sw = findViewById<Switch>(R.id.autoUpdateSwitch)
        sw.isChecked = Updater.autoEnabled(this)
        sw.setOnCheckedChangeListener { _, on ->
            Prefs.get(this).edit().putBoolean(Updater.KEY_AUTO, on).apply()
            if (on) askForNotifications()
        }
        findViewById<Button>(R.id.updateButton).setOnClickListener { checkForUpdate(manual = true) }
        findViewById<Button>(R.id.shareLogButton).setOnClickListener { shareDebugLog() }
        val v = packageManager.getPackageInfo(packageName, 0).versionName
        updateStatus.text = "This is version $v (build ${Updater.buildOf(Updater.currentCode(this))})."
        if (Updater.autoEnabled(this)) {
            askForNotifications()
            // On opening the app, check if it's been a few hours.
            if (System.currentTimeMillis() - Updater.lastCheck(this) > 6 * 3600_000L) checkForUpdate(manual = false)
        }
    }

    /** Sends the debug log as text (e.g. paste it into a chat) to help find problems. */
    private fun shareDebugLog() {
        val v = packageManager.getPackageInfo(packageName, 0).versionName
        val header = "GIF Wallpaper $v (build ${Updater.buildOf(Updater.currentCode(this))}), " +
            "Android ${android.os.Build.VERSION.RELEASE}, ${android.os.Build.MODEL}\n" +
            "Wallpaper: ${if (Prefs.isVideo(this)) "video" else "GIF/image"}, " +
            "lock screen picture: ${Prefs.lockSeparate(this)}\n\n"
        val log = DebugLog.read(this).ifBlank { "(no errors logged)" }
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "GIF Wallpaper debug log")
            .putExtra(Intent.EXTRA_TEXT, header + log.takeLast(60_000))
        startActivity(Intent.createChooser(send, "Share debug log"))
    }

    private fun askForNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 3)
    }

    private fun checkForUpdate(manual: Boolean, installNow: Boolean = false) {
        if (updating) return
        updating = true
        if (manual) updateStatus.text = "Checking for updates…"
        Thread {
            val latest = Updater.latestCode()
            Updater.markChecked(this)
            val current = Updater.currentCode(this)
            runOnUiThread {
                updating = false
                when {
                    latest == null -> if (manual) updateStatus.text = "Couldn't reach GitHub. Try again later."
                    latest <= current -> if (manual) updateStatus.text =
                        "You're up to date (build ${Updater.buildOf(current)})."
                    installNow -> downloadAndInstall(latest)
                    else -> android.app.AlertDialog.Builder(this)
                        .setTitle("Update available")
                        .setMessage(
                            "Build ${Updater.buildOf(latest)} is out (you have build ${Updater.buildOf(current)}). " +
                                "Install it now? Your wallpaper and settings stay as they are."
                        )
                        .setPositiveButton("Install") { _, _ -> downloadAndInstall(latest) }
                        .setNegativeButton("Later", null)
                        .show()
                }
            }
        }.start()
    }

    private fun downloadAndInstall(latest: Long) {
        // Android asks once to allow this app to install updates.
        if (!packageManager.canRequestPackageInstalls()) {
            toast("Allow GIF Wallpaper to install updates, then come back and tap Check for updates.")
            startActivity(
                Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
            )
            return
        }
        updating = true
        updateStatus.text = "Downloading update…"
        Thread {
            val apk = runCatching { Updater.download(this, latest) }.getOrNull()
            runOnUiThread {
                updating = false
                if (apk == null) {
                    updateStatus.text = "The download didn't work. Try again later."
                    return@runOnUiThread
                }
                updateStatus.text = "Installing…"
                runCatching { Updater.install(this, apk) }
                    .onFailure { updateStatus.text = "Couldn't start the installer: ${it.message}" }
            }
        }.start()
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        if (intent.getBooleanExtra(Updater.EXTRA_INSTALL, false)) {
            intent.removeExtra(Updater.EXTRA_INSTALL)
            checkForUpdate(manual = true, installNow = true)
        }
        if (intent.action == Updater.ACTION_INSTALL_RESULT) {
            intent.action = null
            when (intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -999)) {
                android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm != null) startActivity(confirm)
                }
                android.content.pm.PackageInstaller.STATUS_SUCCESS -> updateStatus.text = "Updated."
                else -> updateStatus.text = "Update not installed: " +
                    (intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "cancelled")
            }
        }
    }

    /** Frame rate limit, Power saving behavior and the lock screen picture. */
    private fun setupBatteryAndLock() {
        val p = Prefs.get(this)
        fun spinner(id: Int, names: List<String>, selected: Int, onPick: (Int) -> Unit) {
            val s = findViewById<android.widget.Spinner>(id)
            s.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
            s.setSelection(selected.coerceIn(0, names.size - 1))
            s.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(a: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = onPick(pos)
                override fun onNothingSelected(a: android.widget.AdapterView<*>?) {}
            }
        }
        spinner(R.id.fpsCap, Prefs.FPS_NAMES, Prefs.FPS_CHOICES.indexOf(Prefs.fpsCap(this)).coerceAtLeast(0)) {
            p.edit().putInt(Prefs.KEY_FPS_CAP, Prefs.FPS_CHOICES[it]).apply()
        }
        spinner(R.id.saverMode, Prefs.SAVER_NAMES, Prefs.saverMode(this)) {
            p.edit().putInt(Prefs.KEY_SAVER_MODE, it).apply()
        }

        val lockSwitch = findViewById<Switch>(R.id.lockSwitch)
        lockSwitch.isChecked = Prefs.lockSeparate(this)
        lockSwitch.setOnCheckedChangeListener { _, on ->
            p.edit().putBoolean(Prefs.KEY_LOCK_SEPARATE, on).apply()
            showLockStatus()
        }
        findViewById<Button>(R.id.lockPhotosButton).setOnClickListener { pickFromGooglePhotos(REQ_PICK_LOCK) }
        findViewById<Button>(R.id.lockPickButton).setOnClickListener { pickFile(REQ_PICK_LOCK) }
        showLockStatus()
    }

    private fun showLockStatus() {
        val file = Prefs.lockMediaFile(this)
        val on = Prefs.lockSeparate(this)
        findViewById<View>(R.id.lockButtons).visibility = if (on) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.lockStatus).text = when {
            !on -> "The lock screen shows the same picture as the home screen."
            !file.exists() -> "Choose a lock screen picture below. Until then it shows the home picture."
            else -> "Lock screen " + (if (Prefs.lockIsVideo(this)) "video" else "picture") +
                ": ${file.length() / 1024} KB"
        }
    }

    private fun hasVideoTrack(file: File): Boolean = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.path)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
        } finally {
            r.release()
        }
    }.getOrDefault(false)

    private fun showPreview() {
        val file = Prefs.mediaFile(this)
        if (!file.exists()) return
        val sizeText = "${file.length() / 1024} KB"
        if (Prefs.isVideo(this)) {
            preview.setImageDrawable(null)
            videoPreview.visibility = View.VISIBLE
            videoPreview.setOnPreparedListener { mp ->
                mp.isLooping = true
                mp.setVolume(0f, 0f)
                previewPlayer = mp
                videoPreview.start()
                videoPreview.post { refreshPreviewLook() } // focal dots need the video's size
                applyPreviewSpeed()
            }
            videoPreview.setOnErrorListener { _, _, _ ->
                status.text = "Video saved, but the preview can't play it."
                true
            }
            videoPreview.setVideoPath(file.path)
            status.text = "Current video: $sizeText"
        } else {
            previewPlayer = null
            videoPreview.stopPlayback()
            videoPreview.visibility = View.GONE
            runCatching {
                val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))
                preview.setImageDrawable(d)
                (d as? AnimatedImageDrawable)?.start()
                status.text = "Current GIF: $sizeText"
            }.onFailure { status.text = "Saved file couldn't be read; choose another." }
        }
        findViewById<View>(R.id.previewFrame).post { refreshPreviewLook() }
    }


    private fun buildSliders() {
        addSlider("Zoom", Prefs.ZOOM_MIN, Prefs.ZOOM_MAX, 0.001f, 1f, log = true,
            get = { Prefs.zoom(this) },
            save = { putFloat(Prefs.KEY_ZOOM, it) },
            label = { "Zoom: ${Fmt.num(it * 100, 1)}%" })
        addSlider("Hue", -Prefs.HUE_MAX, Prefs.HUE_MAX, 0.5f, 0f,
            get = { Prefs.hue(this) },
            save = { putFloat(Prefs.KEY_HUE, it) },
            label = { Hue.label(it) })
        addSlider("Brightness", Prefs.BRIGHT_MIN, Prefs.BRIGHT_MAX, 0.005f, 1f,
            get = { Prefs.brightness(this) },
            save = { putFloat(Prefs.KEY_BRIGHTNESS, it) },
            label = { "Brightness: ${Fmt.num(it * 100, 1)}%" })
        addSlider("Saturation", 0f, Prefs.SAT_MAX, 0.005f, 1f,
            get = { Prefs.saturation(this) },
            save = { putFloat(Prefs.KEY_SATURATION, it) },
            label = {
                if (it == 0f) "Saturation: 0% (black & white)" else "Saturation: ${Fmt.num(it * 100, 1)}%"
            })
        addSlider("Contrast", 0f, 3f, 0.005f, 1f,
            get = { Prefs.get(this).getFloat(Prefs.KEY_CONTRAST, 1f) },
            save = { putFloat(Prefs.KEY_CONTRAST, it) },
            label = { "Contrast: ${Fmt.num(it * 100, 1)}%" })
        addSlider("Tint color", 0f, 360f, 1f, 30f, resetText = "Reset",
            get = { Prefs.get(this).getFloat(Prefs.KEY_TINT_HUE, 30f) },
            save = { putFloat(Prefs.KEY_TINT_HUE, it) },
            label = { "Tint color: ${ColorFx.tintName(it)} (${Fmt.num(it, 0)}°)" })
        addSlider("Tint strength", 0f, 1f, 0.005f, 0f,
            get = { Prefs.get(this).getFloat(Prefs.KEY_TINT_STRENGTH, 0f) },
            save = { putFloat(Prefs.KEY_TINT_STRENGTH, it) },
            label = { if (it == 0f) "Tint strength: off" else "Tint strength: ${Fmt.num(it * 100, 1)}%" })
        addSlider("Color cycle", 0f, 120f, 0.5f, 0f,
            get = { Prefs.get(this).getFloat(Prefs.KEY_COLOR_CYCLE, 0f) },
            save = { putFloat(Prefs.KEY_COLOR_CYCLE, it) },
            label = {
                if (it == 0f) "Color cycling: off" else "Color cycling: full rainbow every ${Fmt.num(it, 1)} s"
            })
        findViewById<android.widget.LinearLayout>(R.id.sliders).addView(Switch(this).apply {
            text = "Invert colors (negative)"
            isChecked = Prefs.get(this@MainActivity).getBoolean(Prefs.KEY_INVERT, false)
            setPadding(0, dp(8), 0, 0)
            setOnCheckedChangeListener { _, on ->
                Prefs.get(this@MainActivity).edit().putBoolean(Prefs.KEY_INVERT, on).apply()
                refreshPreviewLook()
            }
        })
        // Speed is saved when you let go (changing it can restart the GIF decoder).
        addSlider("Speed", Prefs.SPEED_MIN, Prefs.SPEED_MAX, 0.01f, 1f, log = true, live = false,
            get = { Prefs.speed(this) },
            save = { putFloat(Prefs.KEY_SPEED, it) },
            label = { "Speed: ${Fmt.num(it)}×" + if (it == 1f) " (normal)" else "" },
            onSaved = { applyPreviewSpeed() })
    }

    /**
     * Adds a row (label, −, +, reset) and a slider for one setting.
     * [step] is the value change per slider tick (and per − / + tap). With [log], ticks are spread
     * evenly on a log scale, so there's fine control near 100% as well as a wide range.
     */
    private fun addSlider(
        @Suppress("UNUSED_PARAMETER") name: String,
        min: Float, max: Float, step: Float, default: Float,
        log: Boolean = false,
        live: Boolean = true,
        resetText: String = "Reset",
        get: () -> Float,
        save: android.content.SharedPreferences.Editor.(Float) -> Unit,
        label: (Float) -> String,
        onSaved: () -> Unit = {},
        containerId: Int = R.id.sliders,
    ): SeekBar {
        val ticks = if (log) 1000 else Math.round((max - min) / step)
        fun valueAt(p: Int): Float {
            val raw = if (log) (min * Math.pow((max / min).toDouble(), p.toDouble() / ticks)).toFloat()
            else min + p * step
            val perUnit = Math.round(1f / step).toFloat() // e.g. step 0.005 -> 200
            return (Math.round(raw * perUnit) / perUnit).coerceIn(min, max) // snap to the step size
        }
        fun progressOf(v: Float): Int =
            if (log) Math.round(ticks * Math.log((v / min).toDouble()) / Math.log((max / min).toDouble())).toInt()
            else Math.round((v - min) / step)

        val container = findViewById<android.widget.LinearLayout>(containerId)
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val text = TextView(this)
        row.addView(text, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        fun smallButton(t: String) = Button(this, null, android.R.attr.buttonStyleSmall).apply {
            this.text = t
            minWidth = dp(44); minimumWidth = dp(44)
            row.addView(this, android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }
        val minus = smallButton("−")
        val plus = smallButton("+")
        val reset = smallButton(resetText)
        val bar = SeekBar(this)
        container.addView(row)
        container.addView(bar)

        bar.max = ticks
        bar.progress = progressOf(get()).coerceIn(0, ticks)
        text.text = label(valueAt(bar.progress))

        fun store(v: Float) {
            Prefs.get(this).edit().apply { save(v) }.apply()
            refreshPreviewLook()
            onSaved()
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar, progress: Int, fromUser: Boolean) {
                val v = valueAt(progress)
                text.text = label(v)
                // Buttons / reset / preview-drag change it in code (fromUser = false): save right away.
                if (live || !fromUser) store(v)
            }
            override fun onStartTrackingTouch(b: SeekBar) {}
            override fun onStopTrackingTouch(b: SeekBar) {
                if (!live) store(valueAt(b.progress))
            }
        })
        // − / + : one tick per tap; hold to repeat.
        fun repeatOnHold(btn: Button, delta: Int) {
            val handler = android.os.Handler(mainLooper)
            val repeat = object : Runnable {
                override fun run() {
                    bar.progress = (bar.progress + delta).coerceIn(0, ticks)
                    handler.postDelayed(this, 60)
                }
            }
            btn.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        bar.progress = (bar.progress + delta).coerceIn(0, ticks)
                        handler.postDelayed(repeat, 400)
                        v.isPressed = true
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        handler.removeCallbacks(repeat)
                        v.isPressed = false
                    }
                }
                true
            }
        }
        repeatOnHold(minus, -1)
        repeatOnHold(plus, +1)
        reset.setOnClickListener { bar.progress = progressOf(default).coerceIn(0, ticks) }
        return bar
    }

    private fun dp(v: Int) = Math.round(v * resources.displayMetrics.density)

    /** Dragging the preview pans the picture; the Center button resets it. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupPreviewDrag() {
        val frame = findViewById<View>(R.id.previewFrame)
        var lastX = 0f
        var lastY = 0f
        fun setPan(x: Float, y: Float) {
            Prefs.get(this).edit()
                .putFloat(Prefs.KEY_PAN_X, x.coerceIn(-Prefs.PAN_MAX, Prefs.PAN_MAX))
                .putFloat(Prefs.KEY_PAN_Y, y.coerceIn(-Prefs.PAN_MAX, Prefs.PAN_MAX))
                .apply()
            refreshPreviewLook()
        }
        frame.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    lastX = e.x; lastY = e.y
                    v.parent.requestDisallowInterceptTouchEvent(true) // don't scroll the page
                    if (focalOverlay.placingIndex >= 0) {
                        placePoint(focalOverlay.placingIndex, e.x, e.y)
                        return@setOnTouchListener true
                    }
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    // Finger movement as a fraction of the preview = pan as a fraction of the screen.
                    setPan(
                        Prefs.panX(this) + (e.x - lastX) / v.width,
                        Prefs.panY(this) + (e.y - lastY) / v.height,
                    )
                    lastX = e.x; lastY = e.y
                }
            }
            true
        }
        findViewById<Button>(R.id.panCenter).setOnClickListener { setPan(0f, 0f) }
    }

    /** Makes the in-app preview match zoom, flip, pan and colors. */
    private fun refreshPreviewLook() {
        val z = Prefs.zoom(this)
        val sx = z * (if (Prefs.flipH(this)) -1 else 1)
        val sy = z * (if (Prefs.flipV(this)) -1 else 1)
        val frame = findViewById<View>(R.id.previewFrame)
        for (v in listOf<View>(preview, videoPreview)) {
            v.scaleX = sx; v.scaleY = sy
            v.translationX = Prefs.panX(this) * frame.width
            v.translationY = Prefs.panY(this) * frame.height
        }
        val colors = Prefs.colorFilter(this)
        preview.colorFilter = colors
        videoPreview.setColorFilter(colors) // the video preview shows colors too now
        if (::focalOverlay.isInitialized) focalOverlay.invalidate()
        applyPreviewSwirl()
    }

    // ---------- Swirl ----------

    private fun setupSwirl() {
        val sw = findViewById<Switch>(R.id.swirlSwitch)
        sw.isChecked = Prefs.get(this).getBoolean(Prefs.KEY_SWIRL, false)
        sw.setOnCheckedChangeListener { _, on ->
            Prefs.get(this).edit().putBoolean(Prefs.KEY_SWIRL, on).apply()
            refreshPreviewLook()
        }
        addSlider("Depth", -3f, 3f, 0.01f, 1f, containerId = R.id.swirlSliders,
            get = { Prefs.get(this).getFloat(Prefs.KEY_SWIRL_DEPTH, 1f) },
            save = { putFloat(Prefs.KEY_SWIRL_DEPTH, it) },
            label = {
                when {
                    it == 0f -> "Swirl depth: none"
                    it > 0f -> "Swirl depth: ${Fmt.num(it)} turns ⟲"
                    else -> "Swirl depth: ${Fmt.num(-it)} turns ⟳"
                }
            })
        addSlider("Size", 0.1f, 2f, 0.01f, 1f, containerId = R.id.swirlSliders,
            get = { Prefs.get(this).getFloat(Prefs.KEY_SWIRL_SIZE, 1f) },
            save = { putFloat(Prefs.KEY_SWIRL_SIZE, it) },
            label = { "Swirl size: ${Fmt.num(it * 100, 0)}%" })
        addSlider("Motion", 0f, 30f, 0.1f, 0f, containerId = R.id.swirlSliders,
            get = { Prefs.get(this).getFloat(Prefs.KEY_SWIRL_PERIOD, 0f) },
            save = { putFloat(Prefs.KEY_SWIRL_PERIOD, it) },
            label = { if (it == 0f) "Swirl motion: still" else "Swirl motion: twists back and forth every ${Fmt.num(it, 1)} s" })

        val spinner = findViewById<android.widget.Spinner>(R.id.swirlCenter)
        spinner.adapter = android.widget.ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, Swirl.CENTER_NAMES,
        )
        spinner.setSelection(Prefs.get(this).getInt(Prefs.KEY_SWIRL_CENTER, 0))
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                Prefs.get(this@MainActivity).edit().putInt(Prefs.KEY_SWIRL_CENTER, pos).apply()
                refreshPreviewLook()
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        if (android.os.Build.VERSION.SDK_INT < 33) {
            findViewById<TextView>(R.id.swirlNote).append(" The swirl shows on the wallpaper, not in this preview.")
        }
    }

    /** Shows the swirl on the GIF preview (Android 13+; video previews can't be warped). */
    private fun applyPreviewSwirl() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val d = preview.drawable
        val st = Swirl.at(Swirl.config(this), 0L)?.let {
            // preview shows the swirl at full depth (no motion)
            it.copy(angle = (Prefs.get(this).getFloat(Prefs.KEY_SWIRL_DEPTH, 1f) * 2 * Math.PI).toFloat())
        }
        if (st == null || d == null || d.intrinsicWidth <= 0 || preview.visibility != View.VISIBLE) {
            preview.setRenderEffect(null)
            return
        }
        val r = android.graphics.RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        preview.imageMatrix.mapRect(r)
        val aspect = d.intrinsicWidth.toFloat() / d.intrinsicHeight
        val shader = android.graphics.RuntimeShader(PREVIEW_SWIRL_AGSL)
        shader.setFloatUniform("rect", r.left, r.top, r.width(), r.height())
        shader.setFloatUniform("sw", st.cx, st.cy, st.size * kotlin.math.min(aspect, 1f) * 0.5f, st.angle)
        shader.setFloatUniform("aspect", aspect)
        preview.setRenderEffect(android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content"))
    }

    // ---------- Breathing ----------

    private lateinit var focalOverlay: FocalOverlay
    private val pointButtons = mutableListOf<Button>()

    private fun setupBreathing() {
        val frame = findViewById<android.widget.FrameLayout>(R.id.previewFrame)
        focalOverlay = FocalOverlay(this).apply { positionOf = { i -> imageToFrame(Breath.point(this@MainActivity, i)) } }
        frame.addView(focalOverlay, android.widget.FrameLayout.LayoutParams(-1, -1))

        val sw = findViewById<Switch>(R.id.breatheSwitch)
        sw.isChecked = Prefs.get(this).getBoolean(Prefs.KEY_BREATHE, false)
        sw.setOnCheckedChangeListener { _, on ->
            Prefs.get(this).edit().putBoolean(Prefs.KEY_BREATHE, on).apply()
            refreshBreathUi()
        }

        addSlider("Depth", 0.01f, 0.5f, 0.005f, 0.08f, containerId = R.id.breathSliders,
            get = { Prefs.get(this).getFloat(Prefs.KEY_BREATHE_DEPTH, 0.08f) },
            save = { putFloat(Prefs.KEY_BREATHE_DEPTH, it) },
            label = { "Breath depth: +${Fmt.num(it * 100, 1)}% zoom" })
        addSlider("Length", 1f, 30f, 0.1f, 6f, containerId = R.id.breathSliders,
            get = { Prefs.get(this).getFloat(Prefs.KEY_BREATHE_PERIOD, 6f) },
            save = { putFloat(Prefs.KEY_BREATHE_PERIOD, it) },
            label = { "Breath length: ${Fmt.num(it, 1)} s per breath" })

        val spinner = findViewById<android.widget.Spinner>(R.id.breatheMode)
        spinner.adapter = android.widget.ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, Breath.MODE_NAMES,
        )
        spinner.setSelection(Prefs.get(this).getInt(Prefs.KEY_BREATHE_MODE, Breath.MODE_CENTER))
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                Prefs.get(this@MainActivity).edit().putInt(Prefs.KEY_BREATHE_MODE, pos).apply()
                refreshBreathUi()
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        val row = findViewById<android.widget.LinearLayout>(R.id.pointButtons)
        for (i in 0 until 4) {
            val b = Button(this, null, android.R.attr.buttonStyleSmall).apply {
                text = "Set ${i + 1}"
                setOnClickListener {
                    val o = focalOverlay
                    o.placingIndex = if (o.placingIndex == i) -1 else i
                    refreshBreathUi()
                    if (o.placingIndex == i) toast("Now tap the spot for point ${i + 1} on the preview")
                }
            }
            row.addView(b, android.widget.LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = if (i == 0) 0 else dp(4); marginEnd = if (i == 3) 0 else dp(4)
                topMargin = dp(6)
            })
            pointButtons += b
        }
        refreshBreathUi()
    }

    private fun refreshBreathUi() {
        val mode = Prefs.get(this).getInt(Prefs.KEY_BREATHE_MODE, Breath.MODE_CENTER)
        focalOverlay.showPoints = true
        focalOverlay.activeIndex = if (mode in 1..4) mode - 1 else -1
        pointButtons.forEachIndexed { i, b ->
            val placing = focalOverlay.placingIndex == i
            b.text = if (placing) "Tap preview…" else "Set ${i + 1}"
            // The point being placed gets the filled accent look.
            b.background = getDrawable(if (placing) R.drawable.btn_primary else R.drawable.btn_tonal)
            b.setTextColor(getColor(if (placing) R.color.on_accent else R.color.on_tonal))
        }
        focalOverlay.invalidate()
    }

    private fun placePoint(i: Int, x: Float, y: Float) {
        val (fx, fy) = frameToImage(x, y) ?: return toast("Choose a GIF or video first")
        Prefs.get(this).edit()
            .putFloat(Prefs.keyPointX(i), fx.coerceIn(0f, 1f))
            .putFloat(Prefs.keyPointY(i), fy.coerceIn(0f, 1f))
            .apply()
        focalOverlay.placingIndex = -1
        refreshBreathUi()
        refreshPreviewLook() // the swirl may be centered on this point
    }

    /** The preview view currently showing the picture, and the size of the picture inside it. */
    private fun previewTarget(): Triple<View, android.graphics.Matrix, Pair<Float, Float>>? {
        if (videoPreview.visibility == View.VISIBLE) {
            if (videoPreview.width == 0) return null
            return Triple(videoPreview, android.graphics.Matrix(),
                videoPreview.width.toFloat() to videoPreview.height.toFloat())
        }
        val d = preview.drawable ?: return null
        if (d.intrinsicWidth <= 0) return null
        return Triple(preview, android.graphics.Matrix(preview.imageMatrix),
            d.intrinsicWidth.toFloat() to d.intrinsicHeight.toFloat())
    }

    /** Image fractions (0..1) -> position in the preview frame (includes zoom, pan, flip). */
    private fun imageToFrame(p: Pair<Float, Float>): Pair<Float, Float>? {
        val (v, content, size) = previewTarget() ?: return null
        val pts = floatArrayOf(p.first * size.first, p.second * size.second)
        content.mapPoints(pts)
        v.matrix.mapPoints(pts)
        return pts[0] + v.left to pts[1] + v.top
    }

    /** Position in the preview frame -> image fractions (0..1). */
    private fun frameToImage(x: Float, y: Float): Pair<Float, Float>? {
        val (v, content, size) = previewTarget() ?: return null
        val pts = floatArrayOf(x - v.left, y - v.top)
        val inv = android.graphics.Matrix()
        if (!v.matrix.invert(inv)) return null
        inv.mapPoints(pts)
        val invContent = android.graphics.Matrix()
        if (!content.invert(invContent)) return null
        invContent.mapPoints(pts)
        return pts[0] / size.first to pts[1] / size.second
    }

    private var previewPlayer: android.media.MediaPlayer? = null

    /** The video preview follows the speed setting (the GIF preview always plays at 1×). */
    private fun applyPreviewSpeed() {
        val mp = previewPlayer ?: return
        if (videoPreview.visibility != View.VISIBLE) return
        runCatching { mp.playbackParams = mp.playbackParams.setSpeed(Prefs.speed(this)) }
    }

    private fun setWallpaper() {
        if (!Prefs.mediaFile(this).exists()) {
            toast("Choose a GIF or video first")
            return
        }
        val component = ComponentName(this, GifWallpaperService::class.java)
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
            .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
                toast("Pick \"GIF Wallpaper\" from the list")
            } catch (e2: ActivityNotFoundException) {
                toast("This device has no live wallpaper picker")
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_PICK = 1
        private const val REQ_PICK_LOCK = 2

        /** Same swirl as the wallpaper (inverse warp), in the preview view's pixel space. */
        private const val PREVIEW_SWIRL_AGSL = """
            uniform shader content;
            uniform float4 rect;   // picture rect inside the view: left, top, width, height
            uniform float4 sw;     // cx, cy, radius, angle
            uniform float aspect;
            half4 main(float2 p) {
                float2 img = (p - rect.xy) / rect.zw;
                float2 d = (img - sw.xy) * float2(aspect, 1.0);
                float r = length(d);
                if (sw.z > 0.0 && r < sw.z) {
                    float t = 1.0 - r / sw.z;
                    float a = -sw.w * t * t;
                    float c = cos(a);
                    float s = sin(a);
                    d = float2(d.x * c - d.y * s, d.x * s + d.y * c);
                    img = sw.xy + d / float2(aspect, 1.0);
                }
                return content.eval(rect.xy + img * rect.zw);
            }
        """
        private const val GOOGLE_PHOTOS = "com.google.android.apps.photos"
    }
}
