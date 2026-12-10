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

## Am PC bauen mit build-apk.bat (Windows)

Im Projektordner `build-apk.bat` doppelklicken. Beim ersten Mal lädt es Java 17, die Android-Kommandozeilen-Werkzeuge, Plattform 35 und Gradle (zusammen etwa 1 GB) einmalig nach `%LOCALAPPDATA%\LumenPlayer\android-build` – nichts wird im System installiert, und neue Lumen-Versionen nutzen die Werkzeuge mit. Danach liegen die APKs in `dist-android`. Spätere Builds dauern nur noch wenige Minuten. Voraussetzung ist nur Node.js (wie für `build.bat`).

## Selbst bauen (optional, mit Android Studio)

```
node android/prepare-assets.js      # Oberfläche + YouTube-Logik übernehmen
```
Dann den Ordner `android/` in Android Studio öffnen und **Build › Build APK(s)** wählen.

## Was am Handy wie funktioniert

| Bereich | Handy |
|---|---|
| Wiedergabe | Lumens eigene Engine wie am PC: was Android selbst kann (MP4, MKV, WebM, H.264, HEVC, VP9, AV1, AAC, MP3, FLAC, Opus …) läuft direkt, alles andere (AVI, WMV, MPEG-2, AC-3, DTS, WMA …) wandelt das eingebaute FFmpeg in Echtzeit um |
| Tonspuren, Untertitel | wie am PC: mehrere Tonspuren, eingebettete Untertitel (Bild-Untertitel werden eingebrannt), SRT/VTT/ASS-Dateien |
| Equalizer, Nachtmodus, Balance, Lautstärke bis 200 %, Spektrum | ja, wie am PC |
| Helligkeit, Kontrast, Sättigung, Farbton, Zoom, Drehen, Spiegeln, Bildformat | ja, wie am PC |
| Einzelbild-Schritt, A-B-Schleife, Tempo | ja |
| YouTube: Suche, Kanäle, Playlists, Wiedergabe | ja, gleiche Logik wie am PC |
| Downloads | landen in **Movies/Lumen Player/‹Kanal›** und **Music/Lumen Player/‹Kanal›** – direkt in der Galerie und Musik-App sichtbar |
| Standbild | ja, in **Pictures/Lumen Player** |
| Bild-im-Bild | ja – auch automatisch beim Verlassen der App |
| „Teilen“ aus der YouTube-App | ja: Teilen → Lumen öffnet das Video |
| „Öffnen mit“ aus Dateien-App | ja – Lumen lässt sich als **Standard-App** für Videos und Musik wählen („Immer“) |
| Shuffle | wie bei Spotify: jeder Titel einmal, „Zurück“ geht zurück |
| **Bibliothek** (nur Handy) | Titel, Alben, Interpreten, Ordner aus dem Handy-Speicher, mit Covern, Suche und Sortierung |
| **Playlists** (nur Handy) | erstellen, umbenennen, per Finger sortieren, löschen; Warteschlange als Playlist speichern |
| **Warteschlange** (nur Handy) | am Griff verschieben, „Als Nächstes abspielen“, „Zur Warteschlange hinzufügen“ |
| **Sperrbildschirm** (nur Handy) | Cover, Titel, Zeitleiste und Tasten auf dem Sperrbildschirm und in der Benachrichtigung; Hintergrundwiedergabe; Kopfhörer-/Bluetooth-Tasten; Pause beim Abziehen der Kopfhörer |

Nicht am Handy: DVD-Laufwerke. Neu kodiert wird am Handy höchstens in 720p, damit es flüssig bleibt; Dateien, die Android selbst kann (die allermeisten), laufen in voller Auflösung.

## Aufbau

```
android/
  app/src/main/java/app/lumen/player/
    MainActivity.kt   WebView-Oberfläche, Brücke, Dateien, Mediathek, Vollbild, PiP
    Library.kt        Musikbibliothek aus dem Android-Medienspeicher (MediaStore)
    PlaybackService.kt Sperrbildschirm, Benachrichtigung, Kopfhörertasten, Hintergrundwiedergabe
    MediaEngine.kt    Medien-Engine wie media.js am PC: lokaler Server, Analyse, FFmpeg-Umwandlung,
                      YouTube-Zwischenserver (10-MB-Stücke) und -Zusammensetzung
  bridge.js           window.lumen für Android, Node-Ersatz für yt.js
  prepare-assets.js   baut assets/app/index.html aus app/index.html + yt.js + bridge.js
```

Die APK ist mit dem Schlüssel `app/lumen.keystore` signiert (Passwort steht in `app/build.gradle.kts`), damit Updates sauber installieren. Für den Play Store einen eigenen, geheimen Schlüssel verwenden.
