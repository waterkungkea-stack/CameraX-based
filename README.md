# RideCam

Android app for recording rides (motorcycle or bicycle) with the **rear camera**, the **front camera**, or **both at once** (Dual). Videos are saved to the phone's local storage in `Movies/RideCam/` and show up in the Gallery / Google Photos.

## Get the APK from GitHub (no Android Studio needed)

1. Create a new GitHub repository and upload everything in this folder (keep the `.github/workflows/build.yml` path).
2. Open the repo's **Actions** tab. The *Build APK* workflow runs on every push (or press **Run workflow**).
3. When it finishes (about 3-5 minutes), open the run and download the **RideCam-debug-apk** artifact. Unzip it to get `app-debug.apk`.
4. Copy it to the phone and install it (allow "Install unknown apps" when asked).

Tip: push a tag such as `v1.0` and the APK is also attached to a GitHub Release.

## Using the app

- Mount the phone in **landscape**. The app is landscape-only.
- Choose **Rear**, **Front** or **Dual**, pick 720p or 1080p, and tap **Record**.
- Dual mode records two files per ride: `RideCam_<time>_rear.mp4` and `RideCam_<time>_front.mp4`. Audio is on the rear file only (a phone mic cannot be shared between two recorders).
- The screen stays on while the app is open. Recording stops if you leave the app or lock the phone.

## Dual mode and the Oppo Reno3

Dual recording uses Android's concurrent-camera API (Android 11+), and each phone model decides whether it exposes it. When the phone does not, the Dual option shows "not supported" and Rear / Front still work. Oppo's own camera app has a vendor-only "Dual-View Video" mode that third-party apps cannot use.

## Project layout

- `app/src/main/java/com/walter/ridecam/MainActivity.kt` - camera, preview and recording (Camera2 + MediaRecorder)
- `app/src/main/res/layout/activity_main.xml` - screen layout
- `.github/workflows/build.yml` - GitHub Actions build

Requirements: Android 10 (API 29) or newer. The build uses JDK 17, Gradle 8.7, Android Gradle Plugin 8.5.2, and Kotlin 1.9.24.
