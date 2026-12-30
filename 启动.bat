@echo off
chcp 65001 >nul
cd /d "%~dp0"
title VoiceNote Server

set "NODE_EXE=node"
where node >nul 2>nul
if not errorlevel 1 goto run
if exist "C:\Program Files\nodejs\node.exe" (
  set "NODE_EXE=C:\Program Files\nodejs\node.exe"
  goto run
)
echo.
echo   [X] Node.js not found.
echo   Install LTS from https://nodejs.org/zh-cn , then run this file again.
echo.
pause
exit /b 1

:run
"%NODE_EXE%" server.js
echo.
echo   Server stopped.
pause
