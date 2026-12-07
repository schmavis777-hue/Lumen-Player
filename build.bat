@echo off
setlocal EnableExtensions
title Lumen Player - Build
cd /d "%~dp0"
echo.
echo   ==========================================
echo     LUMEN PLAYER  -  Programm bauen
echo   ==========================================
echo.

where node >nul 2>nul
if errorlevel 1 (
  echo   [FEHLER] Node.js ist nicht installiert.
  echo   Bitte die LTS-Version installieren: https://nodejs.org
  if not defined CI start "" "https://nodejs.org/de/download"
  if not defined CI pause
  exit /b 1
)
for /f "delims=" %%v in ('node -v') do set NODEV=%%v
for /f "delims=" %%v in ('npm -v') do set NPMV=%%v
echo   Node.js %NODEV% / npm %NPMV% gefunden.
echo.
if not exist "tools" mkdir "tools"

rem ===============================================================
echo   [1/5] Lade Electron und Build-Werkzeuge ...
echo         (einmalig, dauert je nach Internet 1-5 Minuten)
call npm install --no-fund --no-audit --loglevel=error --ignore-scripts=false
if errorlevel 1 goto :fail

rem ===============================================================
echo.
echo   [2/5] FFmpeg ...
rem aeltere Version dieses Projekts hatte FFmpeg im Ordner "ffmpeg"
if exist "ffmpeg\ffmpeg.exe" if not exist "tools\ffmpeg.exe" copy /y "ffmpeg\ffmpeg.exe" "tools\ffmpeg.exe" >nul
if exist "ffmpeg\ffprobe.exe" if not exist "tools\ffprobe.exe" copy /y "ffmpeg\ffprobe.exe" "tools\ffprobe.exe" >nul
if not exist "tools\ffmpeg.exe" (
  if not exist "node_modules\ffmpeg-static\ffmpeg.exe" if exist "node_modules\ffmpeg-static\install.js" node "node_modules\ffmpeg-static\install.js"
  if exist "node_modules\ffmpeg-static\ffmpeg.exe" copy /y "node_modules\ffmpeg-static\ffmpeg.exe" "tools\ffmpeg.exe" >nul
)
if not exist "tools\ffprobe.exe" (
  if exist "node_modules\@ffprobe-installer\win32-x64\ffprobe.exe" copy /y "node_modules\@ffprobe-installer\win32-x64\ffprobe.exe" "tools\ffprobe.exe" >nul
)
if exist "tools\ffmpeg.exe" if exist "tools\ffprobe.exe" goto :ffok
echo         Lade FFmpeg direkt herunter ...
call :zip "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip" "ffmpeg.exe,ffprobe.exe"
if exist "tools\ffmpeg.exe" if exist "tools\ffprobe.exe" goto :ffok
call :zip "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip" "ffmpeg.exe,ffprobe.exe"
if exist "tools\ffmpeg.exe" if exist "tools\ffprobe.exe" goto :ffok
echo.
echo   [FEHLER] FFmpeg konnte nicht geladen werden. Von Hand:
echo     https://www.gyan.dev/ffmpeg/builds/  -  "ffmpeg-release-essentials.zip"
echo     ffmpeg.exe und ffprobe.exe aus "bin" nach %~dp0tools\ kopieren.
if not defined CI start "" "https://www.gyan.dev/ffmpeg/builds/"
if not defined CI start "" "%~dp0tools"
goto :fail
:ffok
tools\ffmpeg.exe -hide_banner -version >nul 2>nul
if errorlevel 1 ( echo   [FEHLER] tools\ffmpeg.exe ist defekt - Datei loeschen und neu starten. & goto :fail )
echo         FFmpeg bereit.

rem ===============================================================
echo.
echo   [3/5] yt-dlp (fuer YouTube) ...
if not exist "tools\yt-dlp.exe" call :file "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe" "tools\yt-dlp.exe"
if not exist "tools\yt-dlp.exe" (
  echo   [FEHLER] yt-dlp konnte nicht geladen werden. Von Hand:
  echo     https://github.com/yt-dlp/yt-dlp/releases/latest  -  "yt-dlp.exe"
  echo     nach %~dp0tools\ kopieren.
  if not defined CI start "" "https://github.com/yt-dlp/yt-dlp/releases/latest"
  if not defined CI start "" "%~dp0tools"
  goto :fail
)
tools\yt-dlp.exe -U >nul 2>nul
for /f "delims=" %%v in ('tools\yt-dlp.exe --version 2^>nul') do echo         yt-dlp %%v bereit.

rem ===============================================================
echo.
echo   [4/5] Deno (wird von yt-dlp fuer YouTube benoetigt) ...
if not exist "tools\deno.exe" call :zip "https://github.com/denoland/deno/releases/latest/download/deno-x86_64-pc-windows-msvc.zip" "deno.exe"
if not exist "tools\deno.exe" (
  echo   [WARNUNG] Deno fehlt. YouTube funktioniert dann nur eingeschraenkt.
  echo     Von Hand: https://github.com/denoland/deno/releases/latest
  echo     "deno-x86_64-pc-windows-msvc.zip" entpacken, deno.exe nach %~dp0tools\ kopieren.
) else (
  for /f "tokens=2" %%v in ('tools\deno.exe --version 2^>nul ^| findstr /b "deno"') do echo         Deno %%v bereit.
)

rem ===============================================================
echo.
echo   [5/5] Baue Installer und portable EXE ...
set CSC_IDENTITY_AUTO_DISCOVERY=false
call npx --no-install electron-builder --win --publish never
if errorlevel 1 (
  echo.
  echo   Erster Versuch fehlgeschlagen - versuche es ohne EXE-Bearbeitung erneut ...
  call npx --no-install electron-builder --win --publish never -c.win.signAndEditExecutable=false
  if errorlevel 1 goto :fail
)

echo.
echo   Fertig!
echo.
echo   Im Ordner "dist" findest du:
echo     Lumen-Player-Setup-*.exe     - Installer (Startmenue, Desktop, Dateizuordnung)
echo     Lumen-Player-Portable-*.exe  - laeuft ohne Installation, z. B. vom USB-Stick
echo.
echo   Lokale Dateien spielt Lumen komplett offline ab.
echo   YouTube schauen und herunterladen braucht natuerlich Internet.
echo.
if not defined CI explorer "%~dp0dist"
if not defined CI pause
exit /b 0

rem ===============================================================
rem  :zip URL "name1.exe,name2.exe"  -  ZIP laden, Dateien nach tools\ kopieren
:zip
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$ErrorActionPreference='Stop'; $ProgressPreference='SilentlyContinue';" ^
  "[Net.ServicePointManager]::SecurityProtocol=[Net.SecurityProtocolType]::Tls12;" ^
  "$z=Join-Path $env:TEMP ('lumen-'+[guid]::NewGuid()+'.zip'); $d=$z+'-x';" ^
  "try { Write-Host '        Lade %~1';" ^
  "Invoke-WebRequest -UseBasicParsing -Uri '%~1' -OutFile $z;" ^
  "Expand-Archive -Path $z -DestinationPath $d -Force;" ^
  "Get-ChildItem $d -Recurse -Include ('%~2' -split ',') | Copy-Item -Destination 'tools' -Force;" ^
  "Write-Host '        OK' } catch { Write-Host ('        fehlgeschlagen: ' + $_.Exception.Message) }" ^
  "finally { Remove-Item $z,$d -Recurse -Force -ErrorAction SilentlyContinue }"
exit /b 0

rem  :file URL ZIEL  -  einzelne Datei laden
:file
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$ErrorActionPreference='Stop'; $ProgressPreference='SilentlyContinue';" ^
  "[Net.ServicePointManager]::SecurityProtocol=[Net.SecurityProtocolType]::Tls12;" ^
  "try { Write-Host '        Lade %~1'; Invoke-WebRequest -UseBasicParsing -Uri '%~1' -OutFile '%~2'; Write-Host '        OK' }" ^
  "catch { Write-Host ('        fehlgeschlagen: ' + $_.Exception.Message); Remove-Item '%~2' -ErrorAction SilentlyContinue }"
exit /b 0

:fail
echo.
echo   Build fehlgeschlagen. Haeufige Ursachen:
echo     - Meldung "Cannot create symbolic link": build.bat per Rechtsklick
echo       "Als Administrator ausfuehren" oder Windows-Entwicklermodus aktivieren
echo     - Ordnerpfad mit Sonderzeichen: Projekt z. B. nach C:\LumenPlayer verschieben
echo     - Firmen-Proxy/Virenscanner blockiert Downloads
echo.
if not defined CI pause
exit /b 1
