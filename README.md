# Display Hz & Thermal Stress Calibrator (harmless prank)

A self-contained Android app that looks like a display and thermal benchmark. Over 28 seconds it slides into visual, haptic and audio "chaos", shows a fake "No command." recovery bootloop, and **always** ends on a clear "Harmless Prank Simulation Complete" screen.

## Timeline

| Time | Phase | What happens |
|---|---|---|
| before start | Setup | Real telemetry: model, Android version, hardware, RAM, battery % and °C, panel Hz |
| 0–4 s | Hook | Immersive mode, screen kept on, a screen-pinning attempt (wrapped in try/catch), a smooth refresh-sweep and touch-response grid |
| 4–10 s | Creep | A scanline flickers every 1.5 s, temperature creeps up, faint coil whine, 10–20 ms haptic ticks, small tears where you drag |
| 10–19 s | Chaos | The frame is rebuilt from 6–28 px slices: shifted, pixel-sorted, smeared, with RGB offsets. Dragging tears it hard. Static, rumble and buffer-buzz audio. Optional torch pulses. A fake "System UI isn't responding" card at 15 s. |
| 19–28 s | Recovery | Fake "No command." screen with a robot emblem, a warning badge and log lines that use the real `Build.MODEL` / `Build.HARDWARE`. One glitch-flash "reboot" loop. |
| 28 s | Reveal | Everything stops; the reveal screen offers Run Again and Exit |

## Safety guarantees

- Permissions: only `VIBRATE`, plus `CAMERA`, which is optional, asked for at runtime and used only to pulse the flash LED. No internet, storage, overlay, accessibility or device-admin access.
- Home and Recents always work. Leaving the app mid-run stops everything immediately (`onPause`).
- Two independent auto-reveal paths at 28 s: the timeline tick, and a real-time failsafe `postDelayed`.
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
