@echo off
title Lumen Player - Testlauf
cd /d "%~dp0"
where node >nul 2>nul
if errorlevel 1 (
  echo Node.js fehlt. Bitte installieren: https://nodejs.org
  pause
  exit /b 1
)
if not exist "tools\ffmpeg.exe" (
  echo Werkzeuge fehlen noch - bitte zuerst build.bat ausfuehren.
  pause
  exit /b 1
)
if not exist "node_modules\electron\dist\electron.exe" (
  if exist "node_modules\electron\install.js" node "node_modules\electron\install.js"
)
call npx --no-install electron .
