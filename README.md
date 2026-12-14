# Lumen Camera

Android camera + photo editor (Kotlin, Jetpack Compose, CameraX). minSdk 29.

## Camera
- 3:4 viewfinder, grid, level line, zoom chips (live value on the active chip), pinch zoom, tap to focus,
  flash, 3s/10s timer, front/back flip, gallery picker.
- **Subject lock (✦):** draw a box around something. The app locks focus + exposure on it, smoothly zooms in
  until it fills the frame, and tracks it as you move (box turns red if it loses it). The shutter saves a shot
  auto-cropped around the subject. ↺ drops the lock and zooms back out.
- The camera also records how tilted the phone was, for one-tap auto-level in the editor.

## Editor
- **Looks:** 10 looks with a strength slider. **Adjust:** one-tap Auto enhance, brightness, contrast,
  saturation, warmth. **Crop:** 1:1, 4:5, 3:4, 9:16, 16:9, straighten, auto level.
  **Effects:** sharpen, vignette, grain. **Frames:** Polaroid, white, black.
- Hold the photo to compare with the original. Undo/redo. Save to Pictures/Lumen, or Share.

## Build
Android Studio: open this folder, press Run (or Build > Build APK).
Command line (JDK 17 + Android SDK): `./gradlew assembleDebug` -> `app/build/outputs/apk/debug/app-debug.apk`
No Android Studio: push to GitHub; the "Build APK" workflow produces the APK under Actions > Artifacts.
