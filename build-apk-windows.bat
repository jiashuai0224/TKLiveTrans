@echo off
setlocal
echo Requires JDK 17, Android SDK Platform 35, Build Tools 35.0.0, and Gradle 8.7.
where gradle >nul 2>nul
if errorlevel 1 (
  echo Gradle was not found. Install Gradle 8.7 or use the GitHub Actions workflow.
  pause
  exit /b 1
)
gradle --no-daemon :app:assembleDebug
if errorlevel 1 (
  echo Build failed. Check the error output above.
  pause
  exit /b 1
)
echo APK: app\build\outputs\apk\debug\app-debug.apk
pause
