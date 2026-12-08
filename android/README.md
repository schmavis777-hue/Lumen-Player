# Lumen Player für Android

Dieselbe Oberfläche und dieselben Funktionen wie am PC, als Handy-App (Android 10 oder neuer).

## So bekommst du die APK (ohne Android Studio)

1. Auf GitHub im Repository oben auf **Actions** tippen.
2. Links **Android-Build** wählen, rechts **Run workflow** → **Run workflow**.
3. Etwa 10 Minuten warten, bis der Lauf einen grünen Haken hat. Dann den Lauf öffnen.
4. Ganz unten unter **Artifacts** auf **Lumen-Player-Android** tippen. Es lädt eine ZIP-Datei.
5. ZIP auf dem Handy öffnen und **Lumen-Player-arm64-v8a.apk** antippen.
   (Nur sehr alte Handys brauchen `armeabi-v7a`.)
6. Android fragt einmal, ob der Browser bzw. die Dateien-App Apps installieren darf: **Zulassen** → **Installieren**.

Noch einfacher: Wird ein Versions-Tag wie `v1.5.0` gepusht, hängt GitHub die APK automatisch an das Release. Dann reicht auf dem Handy ein Tipp auf die APK unter **Releases**.

Neue Versionen lassen sich einfach über die alte installieren – die Einstellungen bleiben erhalten.

## Selbst bauen (optional, mit Android Studio)

```
node android/prepare-assets.js      # Oberfläche + YouTube-Logik übernehmen
```
Dann den Ordner `android/` in Android Studio öffnen und **Build › Build APK(s)** wählen.

## Was am Handy wie funktioniert

| Bereich | Handy |
|---|---|
| Formate | Alles, was VLC kann (libVLC): MKV, AVI, WMV, HEVC, AV1, AC-3, DTS, FLAC … |
| Tonspuren, Untertitel | Umschalten ohne Neuladen; eingebettete Untertitel, SRT/VTT/ASS-Dateien |
| Equalizer, Lautstärke bis 200 % | ja (über VLC) |
| Bildformat Einpassen/Füllen/Strecken | ja |
| YouTube: Suche, Kanäle, Playlists, Wiedergabe | ja, gleiche Logik wie am PC |
| Downloads | landen in **Movies/Lumen Player/‹Kanal›** und **Music/Lumen Player/‹Kanal›** – direkt in der Galerie und Musik-App sichtbar |
| Standbild | ja, in **Pictures/Lumen Player** |
| Bild-im-Bild | ja – auch automatisch beim Verlassen der App |
| „Teilen“ aus der YouTube-App | ja: Teilen → Lumen öffnet das Video |
| „Öffnen mit“ aus Dateien-App | ja |

Nicht am Handy: DVD-Laufwerke, Helligkeit/Kontrast/Drehen, Balance, Einzelbild-Schritt. Der Nachtmodus wirkt ab der nächsten Datei.

## Aufbau

```
android/
  app/src/main/java/app/lumen/player/
    MainActivity.kt   WebView-Oberfläche, libVLC-Wiedergabe, Brücke, Dateien, Mediathek, PiP
    RangeProxy.kt     lokaler Zwischenserver: holt YouTube-Daten in 10-MB-Stücken
  bridge.js           window.lumen für Android, virtuelles Video-Element, Node-Ersatz für yt.js
  prepare-assets.js   baut assets/app/index.html aus app/index.html + yt.js + bridge.js
```

Die APK ist mit dem Schlüssel `app/lumen.keystore` signiert (Passwort steht in `app/build.gradle.kts`), damit Updates sauber installieren. Für den Play Store einen eigenen, geheimen Schlüssel verwenden.
