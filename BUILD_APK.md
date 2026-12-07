# TKLiveTrans APK build

## GitHub Actions (no local Android build setup needed)
1. Create an empty GitHub repository.
2. Upload the complete contents of this project to the repository root. The `app`, `build.gradle`, `settings.gradle`, `gradle.properties`, and `.github` items must be at the root.
3. Open **Actions** and run **Build TKLiveTrans APK** (or push to `main` / `master`).
4. Open the completed workflow run, find **Artifacts**, and download `TKLiveTrans-debug-apk`.
5. Extract `app-debug.apk` and install it on the Android device.

## Local Windows build
Requirements: JDK 17, Android SDK Platform 35, Android Build Tools 35.0.0, Gradle 8.7.
Run `build-apk-windows.bat` from the project root.
Output: `app/build/outputs/apk/debug/app-debug.apk`.

## Important
This is only the first-stage live-room detection prototype. It does NOT yet capture TikTok audio, perform speech recognition, translate speech, or display translated subtitles. It is not yet verified on a device. The LSPosed hooks are candidate hooks and must be validated in TikTok 48.0.4 logs.
