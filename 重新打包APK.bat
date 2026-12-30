@echo off
chcp 65001 >nul
cd /d "%~dp0"
title Rebuild APK

echo.
echo   Building APK ...
echo.
powershell -ExecutionPolicy Bypass -File "%~dp0android-v2\build-apk.ps1"
if errorlevel 1 (
  echo.
  echo   [X] Build failed, see the error above.
  pause
  exit /b 1
)
echo.
echo   [OK] dist\VoiceNote-2.0.apk updated.
pause
