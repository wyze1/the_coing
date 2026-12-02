# GIF Wallpaper: project handoff

> **Rolled back on Dec 2, 2026.** At the user's request, `app/`, `windows/` and `README.md` were restored to the Nov 26 code (commit `1628fc7`, Android 2.4), which worked on their phone.
> - Two additions to that code:
>   - the version number comes from the CI run, so it installs over builds 30–47;
>   - `Prefs` moves settings and pictures back from device-protected storage, where builds 45–47 kept them.
> - Everything from Nov 30 to Dec 1 is still in git history: pause, lock-screen picture, battery saver, auto-update, new look, GPU GIF rendering, the hue changes and the emulator device test. See commits after `1628fc7` up to `00c3ba2`.
> - Android 2.4.1 (build 51) adds only the auto-updater back on top of the restored app: `Updater.kt` with its own "updater" prefs file, and `UpdateJob.kt`, a daily JobScheduler check. The wallpaper engine and renderer are unchanged from Nov 26.
> - The restored Windows app likewise has only the updater added back: `Updater.cs`, tray "Check for updates", and an Updates row in Settings. It checks 1 min after start and every 6 h.
> - Both apps share the CI run number as their build number (Android versionCode 100+N, Windows version 2.4.N), so they stay in step.
> - Feature notes below describe the newer code; the device test (`test/device`) targets it and now runs only by hand.

Paste this into a new chat to pick up where we left off.

## What this is
Two apps in the GitHub repo **wyze1/the_coing**, branch **`claude/gif-wallpaper-project-hn9tvy`** (earlier work was on `ccr-f912ad8e-ynokh4`):
- **Android** live wallpaper for a Galaxy S25+ (`app/`, Kotlin, version 2.7; versionCode = 100 + CI run number).
- **Windows 11** tray app that plays the wallpaper behind the desktop icons (`windows/GifWallpaper/`, C# .NET 8 WinForms + WebView2).

Both play GIFs, animated WebP and videos (MP4 etc.).

## How builds and installs work
- Nothing is built locally (the session container can't download the Android SDK or .NET).
- Every push runs GitHub Actions (`.github/workflows/build.yml`). It builds `GifWallpaper.apk` and a single-file self-contained `GifWallpaper.exe`, then publishes both to the **"latest" release** at github.com/wyze1/the_coing/releases.
- **Phone update:** download the APK and open it. It installs over the old version (fixed signing key in `app/debug.keystore`).
- **PC update:** run the new `.exe`. A newer copy tells the running one to quit and takes over, and **Start with Windows** re-points to whichever copy last ran.

## Features (both apps unless noted)
- Pick a file: Google Photos button and file picker on the phone; file dialog on Windows.
- Fill (crop) / Fit (no crop).
- Zoom 10–1000% (log scale), Speed 0.1–5× (log scale).
- Pan: drag the preview plus a **Center** button on the phone; arrow buttons on Windows.
- Flip horizontal and vertical.
- Colors, combined into one affine color matrix with identical math on both apps (`ColorFx.kt` / the page JS): hue (±180°), brightness 0–300%, saturation 0–400%, contrast 0–300%, tint color + strength, invert, and color cycling (seconds per rainbow cycle).
- **Breathing:** slow zoom in/out. Depth 1–50%, length 1–30 s. Focus mode is Center, Point 1–4, or Cycle through points. The 4 focal points are stored as image fractions:
  - Phone: tap **Set N**, then tap the preview.
  - Windows: click on a still frame in Settings.
- **Swirl / twirl warp:** depth −3…+3 turns, size, motion (back-and-forth period), center = picture center or a focal point.
  - Phone: GL shader for videos, `drawBitmapMesh` for GIFs, AGSL preview on Android 13+.
  - Windows: a WebGL layer.
- **Pause:** phone = double-tap an empty spot on the home screen (launcher `COMMAND_TAP`, toggleable) or the Paused switch; Windows = middle-click the tray icon, tray **Pause**, or the Settings checkbox. Saved in prefs/settings; the animation clock freezes so breathing/swirl/color cycling resume from the same spot.
- **Lock screen (phone):** optional separate picture (`Prefs.lockMediaFile`). The engine uses Android 14+ `wallpaperFlags`, or the keyguard state when one engine serves both screens, and swaps on screen off / unlock. Look settings are shared.
- **Battery:** frame rate limit (No limit/60/30/24/15/10/5). Power saving (phone) / Energy saver (Windows) can cap to 15 fps or pause. Everything stops when the screen is off (phone), or when the PC is locked or the display is off (Windows), as well as when covered.
- **Auto-update:** CI writes `version.json` (`build`, `versionCode`) to the release.
  - Phone: checks when the app opens (every 6 h at most) and once a day from the wallpaper. It downloads in the background, posts a notification and installs via PackageInstaller. The first update needs a confirm tap and "allow installs from this app".
  - Windows: checks 1 min after start and every 6 h. It downloads to `%LOCALAPPDATA%\GifWallpaper\app\GifWallpaper-N.exe` and launches it, and the new copy takes over.
  - Downloads are used only if their build is really newer.
- **Android rendering:** everything goes through `VideoRenderer` (OpenGL). Videos use MediaPlayer; GIFs are drawn at their own size into two alternating bitmaps (`submitImageFrame`) and uploaded (image mode, `sampler2D`). The CPU canvas path is only a fallback if the GPU fails more than 3 times a minute.
- **Self-healing:** the renderer flags `broken` on EGL swap failure or a MediaPlayer error. The engine rebuilds it (video resumes at its position) on that event, on becoming visible, and on screen on. `DebugLog` keeps errors and crashes in `files/debug.log` (Updates → Share debug log).
- **Look:** phone uses `AppTheme` (light/dark, `values-night`), rounded cards, pill buttons. Windows uses `Theme.cs` (light/dark, rounded Win11 corners, `RoundButton`, themed tray menu).
- **Phone UI:** scrollable settings screen; every slider has **− / +** buttons (hold to repeat) and Reset.
- **Windows UI:** Settings window (double-click the tray icon) with sliders and − / + / Reset, plus right-click tray menu shortcuts. It pauses when a maximized or full-screen app covers it, works on every monitor, and has an app icon (`art/make_icons.py` generates all icons).

## Key files
- **Android** (`app/src/main/java/com/gifwall/`):
  - `GifWallpaperService` (engine; GIF via AnimatedImageDrawable or Movie for custom speed)
  - `VideoRenderer` (OpenGL video, swirl/color shader)
  - `MainActivity` (settings UI, `addSlider` helper)
  - `Prefs` (keys; `LIVE_KEYS` apply without reload)
  - `ColorFx`, `Hue`, `Breath`, `Swirl`, `FocalOverlay`, `Fmt`
- **Windows** (`windows/GifWallpaper/`):
  - `TrayApp` (menu, setters, rebuild)
  - `WallpaperForm` (WebView2 page HTML/JS with breathing, swirl and color matrix)
  - `SettingsForm`, `PointPicker`, `Settings` (JSON in `%LOCALAPPDATA%\GifWallpaper`)
  - `Desktop` (WorkerW / Windows 11 24H2 desktop attach)

## Device test (emulator)
- `.github/workflows/device-test.yml` runs `test/device/run.sh` on an Android 14 emulator on every push to the GIF Wallpaper branch.
- It sets the wallpaper through the system picker, then checks screenshot colors on the home screen, the lock screen after screen off/on, after unlock, and after an app switch (twice).
- Scenarios: GIF, GIF with a separate lock picture, GIF at 2× with breathing, and video.
- Results, the app's debug log and logcat are printed in the job log (artifact downloads are blocked from the cloud session).
- It found and verified fixes for the GPU-path redraw crash and the lock picture staying on after unlock.
- Only this branch builds and publishes the "latest" release. Forensi and FencePost are separate projects in their own repos, unrelated to this one.

## Status / caveats
- All builds pass, but **no feature has been tested on a real device yet**. That especially applies to:
  - the Windows behind-icons placement on 24H2
  - Android video rendering and rotation
  - the breathing and swirl look
- Color cycling isn't animated in the phone's in-app preview, and the video preview (`VideoPreview`, a TextureView) shows colors but not swirl (the wallpaper itself does both).
- Hue is a true color-wheel rotation around RGB's grey axis (`Hue.hueRows` / page `hueRows`), range ±360°.

## Ideas not done yet
- Playlist / rotate wallpapers
- Separate look settings (zoom/colors) for the lock screen picture
- Presets
