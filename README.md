# Lumen Player

Ein Mediaplayer für Windows und Android, der praktisch jedes Video- und Audioformat abspielt, YouTube direkt im Player zeigt und Videos, Musik und ganze Playlists herunterlädt. Gebaut mit Electron, FFmpeg und yt-dlp. Die Oberfläche gibt es auf Deutsch und Englisch.

*A Windows desktop media player that plays practically any video or audio format, streams YouTube inside the player and downloads videos, music and whole playlists. German and English interface – see [English summary](#english-summary).*

![Lumen Player mit Info-Reiter und Download-Menü](docs/screenshots/player-info.png)

## Funktionen

**Lokale Wiedergabe**
- Spielt praktisch jedes Format: Was Windows selbst kann (H.264, HEVC, AV1, VP9, MP3, FLAC …), läuft über die Grafikkarte. Alles andere (AVI, DivX/Xvid, WMV, MPEG-2, VOB, FLV, ProRes, AC-3, DTS, TrueHD, WMA, APE …) wandelt das eingebaute FFmpeg live um, ohne Zwischendateien und mit Spulen.
- Mehrere Tonspuren, eingebettete Untertitel (SRT, ASS, Blu-ray-PGS, DVD-VobSub) und externe SRT/VTT/ASS-Dateien
- 10-Band-Equalizer mit Voreinstellungen, Vorverstärker, Balance, Nachtmodus, Lautstärke bis 200 %
- Bildregler, Zoom, Drehen, Spiegeln, A-B-Schleife, Einzelbild, Tempo 0,25×–4×, Standbilder, Bild-im-Bild
- Playlist mit Suche, Sortieren per Ziehen, Wiederholen und „Weiterschauen, wo du aufgehört hast“
- Shuffle wie bei Spotify: gemischte Reihenfolge ohne Wiederholungen, „Zurück“ springt zum vorherigen Zufallstitel, „Alle wiederholen“ mischt neu (Tasten **Z** und **R**)
- Bei Musik: Visualisierung mit Cover

**DVDs und Discs**
- Erkennt eingelegte DVDs sofort und startet den Hauptfilm automatisch (abschaltbar)
- Liest das DVD-Inhaltsverzeichnis (IFO): Hauptfilm, Laufzeit, Ton- und Untertitelsprachen; Menüs und Trailer werden übersprungen
- Deinterlacing und korrektes 16:9-Seitenverhältnis, Tonspurwahl (z. B. Deutsch 5.1 / Englisch), DVD-Untertitel
- Titelauswahl, Auswerfen per Knopf, ungeschützte Blu-rays, Daten-Discs mit Videos
- Kopiergeschützte Discs (CSS/AACS) werden erkannt und klar gemeldet – Lumen umgeht keinen Kopierschutz

**YouTube**
- Suchen oder Links zu Videos, Playlists und Kanälen einfügen
- Kanalseiten wie auf YouTube: Banner, Abonnenten, Reiter Videos / Shorts / Live / Playlists
- Wiedergabe im Lumen-Player bis 4K, mit Equalizer, Kapiteln, YouTube-Untertiteln und Qualitätswahl
- Mini-Player, während du weitersuchst

**Downloads**
- Einzelne Videos oder ganze Playlists als Video (MP4/MKV bis 4K) oder Audio (MP3 320 kbit/s, M4A, Original)
- Beim Abspielen aus einer Playlist: „Ganze Playlist“ oder „Nur dieses Video“
- Ordner automatisch: `Videos\Lumen Player\<Kanal>\` und `Musik\Lumen Player\<Kanal>\`, Playlists nummeriert in eigenem Ordner
- Cover, Titel, Kanal und Kapitel werden eingebettet; Fortschritt, Abbrechen, Wiederholen

| YouTube-Kanal | Playlist herunterladen | Downloads |
|---|---|---|
| ![Kanalseite](docs/screenshots/youtube-kanal.png) | ![Playlist-Menü](docs/screenshots/playlist-download.png) | ![Download-Manager](docs/screenshots/downloads.png) |

*Screenshots mit Testdaten.*

## Handy (Android)

Lumen gibt es auch als Android-App, mit derselben Oberfläche und denselben Funktionen: Wiedergabe über Lumens eigene Engine wie am PC (Equalizer, Nachtmodus, Bildregler, Untertitel; was Android nicht selbst kann, wandelt FFmpeg in Echtzeit um), YouTube mit Kanälen und Playlists, Downloads direkt in **Movies/Lumen Player** und **Music/Lumen Player**, Bild-im-Bild und „Teilen“ aus der YouTube-App.

Nur am Handy, wie bei Samsung Music:

- **Bibliothek** mit Titeln, Alben, Interpreten und Ordnern (mit Covern, Suche, Sortierung)
- **Playlists** erstellen, umbenennen, per Finger sortieren, löschen; Warteschlange als Playlist speichern
- **Warteschlange** am Griff verschieben, „Als Nächstes abspielen“ und „Zur Warteschlange hinzufügen“ aus jedem Album
- **Sperrbildschirm und Benachrichtigung** mit Cover, Zeitleiste und Tasten; Musik läuft im Hintergrund weiter, Kopfhörer- und Bluetooth-Tasten funktionieren
- **Standard-App** für Videos und Musik: Datei öffnen, „Lumen Player“ und „Immer“ wählen

**APK herunterladen:** [Releases](https://github.com/schmavis777-hue/Lumen-Player/releases/latest) → `Lumen-Player-arm64-v8a.apk`. Eigene Projektseite fürs Handy: [`website/android/`](website/android/).

**APK am PC bauen:** Doppelklick auf `build-apk.bat` – lädt Java, Android-Werkzeuge und Gradle beim ersten Mal selbst, danach liegt `Lumen-Player-arm64-v8a.apk` im Ordner `dist-android`.

**Oder auf GitHub bauen lassen:** auf GitHub **Actions → Android-Build → Run workflow**, nach etwa 10 Minuten unter **Artifacts** die Datei `Lumen-Player-Android` laden, auf dem Handy `Lumen-Player-arm64-v8a.apk` öffnen und installieren. Mehr dazu in [`android/README.md`](android/README.md).

## Herunterladen

Fertige Versionen – Windows-Installer, portable EXE und Android-APK – erscheinen unter [**Releases**](../../releases), sobald ein Versions-Tag wie `v1.6.0` gepusht wird. Jeder manuelle Lauf des Workflows „Windows-Build“ legt die EXE-Dateien ausserdem als Artefakt ab.

## Selbst bauen (Windows)

1. [Node.js](https://nodejs.org) (LTS) installieren
2. Repository herunterladen, am besten in einen einfachen Pfad wie `C:\LumenPlayer`
3. `build.bat` doppelklicken

`build.bat` lädt einmalig Electron sowie FFmpeg, yt-dlp und Deno in den Ordner `tools/` und baut danach:

- `dist/Lumen-Player-Setup-<version>.exe`: Installer mit Startmenü, Desktop-Verknüpfung und Dateizuordnung
- `dist/Lumen-Player-Portable-<version>.exe`: läuft ohne Installation

Zum schnellen Ausprobieren ohne Installer: nach dem ersten Build `start.bat`.

Lokale Dateien spielt Lumen komplett offline ab. Für YouTube braucht es natürlich Internet.

## Projektseite (Netlify)

Die Projektseite liegt in [`website/`](website/) – eine eigenständige HTML-Seite, unabhängig vom Player, auf Deutsch und Englisch, dazu eine eigene Seite für die Handy-App unter `website/android/` (auf Netlify: `/android/`) (Umschalter oben rechts, Sprache des Browsers wird erkannt, `?lang=en` erzwingt Englisch).

Auf Netlify: **Add new site → Import from Git → dieses Repository**. Die [`netlify.toml`](netlify.toml) stellt alles ein (Veröffentlichungsordner `website`, kein Build-Befehl). Alternativ den Ordner `website` per Drag & Drop auf [app.netlify.com/drop](https://app.netlify.com/drop) ziehen.

## Wenn YouTube nicht lädt

Im Bereich **Downloads → yt-dlp**:
1. **Verbindung testen**: prüft Schritt für Schritt yt-dlp, Deno, FFmpeg, Suche, Video-Infos und Stream
2. **Jetzt aktualisieren**: YouTube ändert sich oft; ein yt-dlp-Update hilft meistens. Lumen aktualisiert sonst alle paar Tage automatisch.
3. **Protokoll öffnen**: `%APPDATA%\Lumen Player\lumen.log` mit den genauen Fehlermeldungen

## Aufbau

```
main.js         Programmfenster, Dateidialoge, Einstellungen, IPC
preload.js      sichere Brücke zwischen Oberfläche und Node
media.js        Medien-Engine: ffprobe-Analyse, Direkt-Wiedergabe mit Range-Requests,
                FFmpeg-Echtzeit-Umwandlung, Vorschaubilder, Cover, Untertitel,
                Online-Streams (Bild + Ton ohne Neukodierung zusammengesetzt)
yt.js           YouTube-Engine: Suche, Kanäle, Playlists, Stream-Infos, Download-Warteschlange
disc.js         Disc-Engine: Laufwerke überwachen, DVD-IFO lesen, Hauptfilm, Kopierschutz erkennen
android/        Handy-App: Kotlin-Hülle mit Medien-Engine (FFmpeg) und yt-dlp, nutzt dieselbe Oberfläche und yt.js
app/index.html  komplette Oberfläche (HTML, CSS, JS in einer Datei, inkl. DE/EN-Übersetzung)
build/          App-Icon
tools/          ffmpeg.exe, ffprobe.exe, yt-dlp.exe, deno.exe (von build.bat befüllt, nicht im Git)
website/        Projektseite für Netlify (DE/EN), unabhängig vom Player
netlify.toml    Netlify-Einstellungen
docs/           Screenshots
```

**Wie die Wiedergabe funktioniert:** Ein kleiner HTTP-Server auf `127.0.0.1` liefert dem Chromium-Videoelement entweder die Originaldatei (mit Range-Requests) oder einen fragmentierten MP4-Stream, den FFmpeg live erzeugt. Beim Spulen im Umwandlungsmodus startet FFmpeg an der neuen Stelle neu. YouTube-Streams holt ein Zwischenserver wie yt-dlp in Stücken von höchstens 10 MB, weil YouTube grössere Anfragen blockt.

## Rechtliches

Lade nur herunter, was du darfst: eigene Videos, frei lizenzierte Inhalte oder solche mit Erlaubnis der Urheber. Beachte die Nutzungsbedingungen von YouTube.

Lumen Player steht unter der [MIT-Lizenz](LICENSE). Mitgelieferte Werkzeuge haben eigene Lizenzen: [FFmpeg](https://ffmpeg.org/legal.html) (GPL), [yt-dlp](https://github.com/yt-dlp/yt-dlp) (Unlicense), [Deno](https://github.com/denoland/deno) (MIT).

---

## English summary

Lumen Player is a media player for Windows (Electron) and Android (same web interface and playback engine, with FFmpeg on the phone).

- **Any format**: hardware decoding where Windows supports it; everything else (AVI, WMV, AC-3, DTS, …) is converted on the fly by the bundled FFmpeg, with seeking, multiple audio tracks and embedded subtitles.
- **YouTube inside the player**: search, channel pages (videos, shorts, live, playlists), playlists, up to 4K, chapters and subtitles.
- **Downloader**: single videos or whole playlists as video (MP4/MKV) or audio (MP3/M4A), sorted into `Videos\Lumen Player\<channel>\` and `Music\Lumen Player\<channel>\`.
- **DVDs**: detected on insert, main feature starts automatically with the right audio language, deinterlacing and 16:9; copy-protected discs (CSS/AACS) are detected and reported, never circumvented.
- **Interface** in German or English (switch top right).

**Website:** `website/` is a standalone bilingual landing page; `netlify.toml` makes Netlify publish it as-is.

**Android:** run the *Android-Build* workflow under Actions and install `Lumen-Player-arm64-v8a.apk` from the artifact – see `android/README.md`.

**Build:** install Node.js LTS and run `build.bat`. It fetches Electron, FFmpeg, yt-dlp and Deno and produces an installer and a portable EXE in `dist/`. Tagged pushes (`v*`) build both on GitHub Actions and attach them to a release.
