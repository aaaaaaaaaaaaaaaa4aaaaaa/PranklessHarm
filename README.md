# Display Hz & Thermal Stress Calibrator (harmless prank)

A self-contained Android app that looks like a display and thermal benchmark. Over 150 seconds it slides into visual, haptic and audio "chaos", shows a fake "No command." recovery bootloop, and **always** ends on a clear "Harmless Prank Simulation Complete" screen.

## Timeline (150 s)

| Time | Phase | What happens |
|---|---|---|
| before start | Setup | Real telemetry: model, Android version, hardware, RAM, battery % and °C, panel Hz |
| 0–25 s | Clean | Immersive mode, screen kept on, a screen-pinning attempt (try/catch), smooth refresh-sweep + touch grid, a simulated status bar (clock, battery, signal/Wi-Fi) |
| 25–55 s | Creep | Sparse edge warnings, occasional flicker, faint whine, light touch smear, light haptics |
| 55–75 s | Breakdown #1 | Cracked-LCD fracture lines, stuck/dead pixel blocks, vertical streaks, RGB scanline smears; crash pop-ups start stacking (up to 16) |
| 75–80 s | **False calm #1** | A brief "DIAGNOSTIC_OK" banner — looks stabilised, then snaps back harder |
| 80–103 s | Chaos | Heavy pop-up pile-up, phantom "TOUCH_GHOST" ripples, status-bar corruption, full sensor/audio/brightness/frame-pacing chaos, a tappable "System UI isn't responding" card at 90 s |
| 103–105 s | **Thermal shutdown** | Full-red "CRITICAL THERMAL SHUTDOWN" + 3-2-1 countdown, then the whole picture collapses like a dying CRT (squash to a bright line, shrink to a dot, black) |
| 105–128 s | Recovery | Fake "No command." screen with the Android robot, warning badge and real hardware/recovery log lines; flickers and does one glitch-reboot loop |
| 128–134 s | **False calm #2** | A dim "RESET OK" reset illusion |
| 134–150 s | Surge | A final 16 s of pop-ups + tearing, then a clean fade to the reveal |
| 150 s | Reveal | Everything stops; the reveal screen offers Run Again and Exit |

## Hardware coupling

- **Accelerometer:** tilting away from the starting pose turns the RGB aberration vector and sets which way slices smear and slide. Shaking adds tears.
- **Proximity:** covering the sensor (far → near) blacks the screen out for 450 ms with a static snap, then the sequence resumes. Cooldown 1.5 s.
- **Live audio level:** the synthesis loop publishes its peak level. That level scales how far slices and tears are displaced, how wide the scanline bands are, and how many scanlines are drawn. Above a threshold it also drives vibration bursts (110 ms cooldown) and backlight spikes.
- **Backlight flicker:** `screenBrightness` drops low and jumps high for about 130–200 ms during Phase 2 audio spikes and during the Phase 3 "No command." flickers, with at least 650 ms between spikes. It is reset to `BRIGHTNESS_OVERRIDE_NONE` on every exit path.
- **Frame pacing:** locked to vsync in Phases 0–1. In Phase 2, frames are deliberately skipped (24–280 ms hitches) so dragging feels sluggish.
- **Haptic profiles:** creep tick (12–18 ms, amplitude 40–70); drag friction about every 36 px with a 70 ms cooldown, scaled by speed; surge `[0,35,50,85]/[0,180,0,255]` for Back and heavy tears; a recovery double-thump on every "No command." flicker.

> ⚠️ **Photosensitivity:** this app flashes the screen and the backlight. Don't use it on anyone with photosensitive epilepsy or migraines.

## What this app deliberately does NOT do

It never draws on your real home screen or over other apps, and it does **not** request the "display over other apps" (`SYSTEM_ALERT_WINDOW`) permission. Every glitch — including the thermal-shutdown collapse and the "No command." bootloop — happens inside this app's own window. Pressing Home or Recents always escapes instantly to the real, untouched system. An overlay that faked system failure on top of the real launcher, where Home couldn't dismiss it, is exactly the scareware behaviour this prank refuses.

## Safety guarantees

- Permissions: only `VIBRATE`, plus `CAMERA`, which is optional, asked for at runtime and used only to pulse the flash LED. No internet, storage, overlay, accessibility or device-admin access.
- Home and Recents always work. Leaving the app mid-run stops everything immediately (`onPause`): audio, `vibrator.cancel()`, torch, `stopLockTask()`, sensor listeners and the brightness override.
- Two independent auto-reveal paths at 150 s: the timeline tick, and a real-time failsafe `postDelayed`.
- Hidden escape: tap the top-left corner (96 dp square) 4 times within 1.5 s. Audio, vibration and the torch stop, `stopLockTask()` runs, system bars come back, and the reveal screen shows.
- Back is intercepted only during phases 1–3. It triggers a tear effect and an "INPUT_OVERRIDDEN" flash, never a trap.
- Torch pulses: 90 ms long, at most 5 per run, 1.8 s cooldown, switched off on every stop path.

## Build

### GitHub Actions
Every push runs `.github/workflows/build-apk.yml`. Download the `app-debug` artifact from the run.

### Locally or in Termux
```sh
./gradlew assembleDebug
# -> app/build/outputs/apk/debug/app-debug.apk
```
Termux on ARM needs a native `aapt2` because the one from Maven is x86_64. Install it with `pkg install aapt2`, then add this line to `gradle.properties`:
```
android.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
```
