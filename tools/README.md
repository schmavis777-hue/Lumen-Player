# tools/

Hier legt `build.bat` die Werkzeuge ab, die ins Programm gepackt werden:

| Datei | Wofür | Quelle |
|---|---|---|
| `ffmpeg.exe`, `ffprobe.exe` | Formate analysieren, umwandeln, Streams zusammensetzen | [gyan.dev](https://www.gyan.dev/ffmpeg/builds/) bzw. npm `ffmpeg-static` |
| `yt-dlp.exe` | YouTube-Suche, Stream-Infos, Downloads | [yt-dlp Releases](https://github.com/yt-dlp/yt-dlp/releases/latest) |
| `deno.exe` | JavaScript-Laufzeit, die yt-dlp für YouTube braucht | [Deno Releases](https://github.com/denoland/deno/releases/latest) |

Die Dateien sind nicht im Git (zu gross). Schlägt der automatische Download fehl, kannst du sie von Hand hier hineinlegen.
