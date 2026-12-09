@echo off
setlocal EnableExtensions
title Lumen Player - Handy-App (APK) bauen
cd /d "%~dp0"
echo.
echo   ==========================================
echo     LUMEN PLAYER  -  Handy-App (APK) bauen
echo   ==========================================
echo.
echo   Alles Noetige wird beim ersten Mal automatisch geladen
echo   (Java, Android-Werkzeuge, Gradle - zusammen ca. 1 GB).
echo   Spaetere Builds gehen viel schneller.
echo.

where node >nul 2>nul
if errorlevel 1 goto :nonode

rem Werkzeuge ausserhalb des Projekts: Googles sdkmanager.bat stuerzt bei
rem Klammern im Pfad ab, und eine neue Lumen-Version muss nicht neu laden.
set "T=%LOCALAPPDATA%\LumenPlayer\android-build"
if not defined LOCALAPPDATA set "T=C:\LumenPlayer-build\android"
set "SDK=%T%\sdk"
set "GV=8.11.1"
if not exist "%T%" mkdir "%T%"

rem ===============================================================
echo   [1/5] Java 17 ...
if exist "%T%\jdk\bin\java.exe" goto :jdkok
call :get "https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse?project=jdk" "%T%\jdk.zip"
if errorlevel 1 goto :fail
if exist "%T%\jdk-tmp" rd /s /q "%T%\jdk-tmp"
call :unzip "%T%\jdk.zip" "%T%\jdk-tmp"
for /d %%d in ("%T%\jdk-tmp\*") do move "%%d" "%T%\jdk" >nul
rd /s /q "%T%\jdk-tmp" 2>nul
del "%T%\jdk.zip" 2>nul
if not exist "%T%\jdk\bin\java.exe" ( echo   [FEHLER] Java konnte nicht entpackt werden. & goto :fail )
:jdkok
set "JAVA_HOME=%T%\jdk"
set "PATH=%T%\jdk\bin;%PATH%"
echo         Java bereit.

rem ===============================================================
echo.
echo   [2/5] Android-Werkzeuge ...
if exist "%SDK%\cmdline-tools\latest\bin\sdkmanager.bat" goto :cltok
call :get "https://dl.google.com/android/repository/commandlinetools-win-13114758_latest.zip" "%T%\clt.zip"
if errorlevel 1 call :get "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip" "%T%\clt.zip"
if errorlevel 1 goto :fail
if exist "%T%\clt-tmp" rd /s /q "%T%\clt-tmp"
call :unzip "%T%\clt.zip" "%T%\clt-tmp"
if not exist "%SDK%\cmdline-tools" mkdir "%SDK%\cmdline-tools"
move "%T%\clt-tmp\cmdline-tools" "%SDK%\cmdline-tools\latest" >nul
rd /s /q "%T%\clt-tmp" 2>nul
del "%T%\clt.zip" 2>nul
if not exist "%SDK%\cmdline-tools\latest\bin\sdkmanager.bat" ( echo   [FEHLER] Android-Werkzeuge konnten nicht entpackt werden. & goto :fail )
:cltok
echo         Android-Werkzeuge bereit.

rem ===============================================================
echo.
echo   [3/5] Android-Plattform 35 ...
if exist "%SDK%\platforms\android-35\android.jar" if exist "%SDK%\build-tools\34.0.0" goto :sdkok
echo         Mit dem Build nimmst du die Android-SDK-Lizenz von Google an:
echo         https://developer.android.com/studio/terms
echo         Pakete werden geladen (einige Minuten) ...
if not exist "%SDK%\licenses" mkdir "%SDK%\licenses"
> "%SDK%\licenses\android-sdk-license" (
  echo.
  echo 24333f8a63b6825ea9c5514f83c2829b004d1fee
  echo 8933bad161af4178b1185d1a37fbf41ea5269c55
  echo d56f5187479451eabf01fb78af6dfcb131a6481e
)
> "%T%\yes.txt" (for /l %%i in (1,1,50) do @echo y)
call "%SDK%\cmdline-tools\latest\bin\sdkmanager.bat" --sdk_root="%SDK%" --licenses < "%T%\yes.txt" >nul 2>nul
call "%SDK%\cmdline-tools\latest\bin\sdkmanager.bat" --sdk_root="%SDK%" "platform-tools" "platforms;android-35" "build-tools;34.0.0" < "%T%\yes.txt"
if exist "%SDK%\platforms\android-35\android.jar" goto :sdkok
rem Virenscanner/Firmen-Proxy mit eigenem Zertifikat: Java den Windows-Zertifikaten vertrauen lassen
echo         Zweiter Versuch mit den Zertifikaten von Windows ...
set "JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStoreType=Windows-ROOT"
call "%SDK%\cmdline-tools\latest\bin\sdkmanager.bat" --sdk_root="%SDK%" "platform-tools" "platforms;android-35" "build-tools;34.0.0" < "%T%\yes.txt"
if not exist "%SDK%\platforms\android-35\android.jar" ( echo   [FEHLER] Android-Plattform konnte nicht geladen werden. & goto :fail )
:sdkok
set "ANDROID_HOME=%SDK%"
set "ANDROID_SDK_ROOT=%SDK%"
echo         Plattform bereit.

rem ===============================================================
echo.
echo   [4/5] Gradle %GV% ...
if exist "%T%\gradle-%GV%\bin\gradle.bat" goto :gradleok
call :get "https://services.gradle.org/distributions/gradle-%GV%-bin.zip" "%T%\gradle.zip"
if errorlevel 1 goto :fail
call :unzip "%T%\gradle.zip" "%T%"
del "%T%\gradle.zip" 2>nul
if not exist "%T%\gradle-%GV%\bin\gradle.bat" ( echo   [FEHLER] Gradle konnte nicht entpackt werden. & goto :fail )
:gradleok
echo         Gradle bereit.

rem ===============================================================
echo.
echo   [5/5] Handy-App bauen (beim ersten Mal 5-15 Minuten) ...
node android\prepare-assets.js
if errorlevel 1 goto :fail
call "%T%\gradle-%GV%\bin\gradle.bat" -p android assembleRelease --no-daemon
if not errorlevel 1 goto :built
if defined JAVA_TOOL_OPTIONS goto :fail
rem Haeufigster Grund: Virenscanner/Firmen-Proxy mit eigenem Zertifikat ("PKIX path building failed")
echo.
echo         Zweiter Versuch mit den Zertifikaten von Windows ...
set "JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStoreType=Windows-ROOT"
call "%T%\gradle-%GV%\bin\gradle.bat" -p android assembleRelease --no-daemon
if errorlevel 1 goto :fail
:built

if not exist "dist-android" mkdir "dist-android"
del /q "dist-android\*.apk" 2>nul
for %%f in ("android\app\build\outputs\apk\release\*.apk") do call :copyapk "%%f"
if not exist "dist-android\Lumen-Player-arm64-v8a.apk" goto :fail

echo.
echo   ==========================================
echo     FERTIG!
echo   ==========================================
echo.
echo   Deine Handy-App liegt im Ordner "dist-android":
echo     Lumen-Player-arm64-v8a.apk     fuer fast alle Handys (ab ca. 2017)
echo     Lumen-Player-armeabi-v7a.apk   nur fuer sehr alte Handys
echo.
echo   So kommt sie aufs Handy:
echo     1. APK aufs Handy schicken (USB-Kabel, Google Drive, Mail an dich ...)
echo     2. Auf dem Handy antippen und "Installieren" waehlen
echo     3. Beim ersten Mal die Installation aus dieser Quelle erlauben
echo.
if not defined CI start "" "%~dp0dist-android"
if not defined CI pause
exit /b 0

rem ===============================================================
:copyapk
set "n=%~n1"
set "n=%n:app-=Lumen-Player-%"
set "n=%n:-release=%"
copy /y "%~1" "dist-android\%n%.apk" >nul
exit /b 0

:get
echo         Lade %~nx2 ...
if exist "%~2" del "%~2"
curl.exe -L --fail --silent --show-error --ssl-revoke-best-effort -o "%~2" "%~1" 2>nul
if exist "%~2" exit /b 0
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ProgressPreference='SilentlyContinue';[Net.ServicePointManager]::SecurityProtocol='Tls12';Invoke-WebRequest -UseBasicParsing -Uri '%~1' -OutFile '%~2'"
if exist "%~2" exit /b 0
echo   [FEHLER] Download fehlgeschlagen: %~1
exit /b 1

:unzip
if not exist "%~2" mkdir "%~2"
tar -xf "%~1" -C "%~2" 2>nul
if errorlevel 1 powershell -NoProfile -ExecutionPolicy Bypass -Command "Expand-Archive -Force -LiteralPath '%~1' -DestinationPath '%~2'"
exit /b 0

:nonode
echo   [FEHLER] Node.js ist nicht installiert.
echo   Bitte die LTS-Version installieren: https://nodejs.org
if not defined CI start "" "https://nodejs.org/de/download"
if not defined CI pause
exit /b 1

:fail
echo.
echo   [FEHLER] Der Build ist nicht durchgelaufen.
echo   Bitte die roten Meldungen oben kopieren und mir schicken.
echo   Tipp: Ordner "%%LOCALAPPDATA%%\LumenPlayer\android-build" loeschen und
echo   neu starten hilft bei
echo   abgebrochenen Downloads. Blockiert ein Virenscanner (z. B. Avast,
echo   Kaspersky, ESET) Downloads, dessen HTTPS-Pruefung kurz ausschalten.
if not defined CI pause
exit /b 1
