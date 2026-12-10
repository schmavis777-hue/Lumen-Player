package app.lumen.player

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.provider.MediaStore
import android.util.Size
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Lumen Medien-Engine für Android – dieselbe Arbeitsweise wie media.js am PC.
 *
 * Abgespielt wird immer im <video>-Element der Lumen-Oberfläche (WebView). Dieser Server
 * auf 127.0.0.1 liefert ihm:
 *   /f/<t>      die Datei selbst (mit Range), wenn Android sie direkt dekodieren kann
 *   /s/<t>      alles andere, in Echtzeit von FFmpeg in fragmentiertes MP4 umgewandelt
 *   /thumb/<t>  Vorschaubilder für die Zeitleiste, /cover/<t> eingebettete Cover
 *   /p/<t>      YouTube-Daten in Stücken von höchstens 10 MB (YouTube blockt grössere)
 *   /y/<t>      YouTube-Bild und -Ton, von FFmpeg ohne Neukodierung zusammengesetzt
 *   /art/<id>   Album-Cover aus dem Android-Medienspeicher (Bibliothek, Sperrbildschirm)
 * FFmpeg stammt aus youtubedl-android (dasselbe Programm, das auch die Downloads zusammensetzt).
 */
class MediaEngine(private val ctx: Context, private val log: (String) -> Unit) {

    companion object {
        // Was die Android-WebView (Chromium) selbst dekodiert
        private val V_OK = setOf("h264", "vp8", "vp9", "av1")
        private val V_TRY = setOf("hevc")                    // mit Hardware-Decoder, sonst Rückfall
        private val A_OK = setOf("aac", "mp3", "opus", "vorbis", "flac", "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le", "pcm_u8")
        private val C_OK = Regex("^(mov,mp4|matroska|ogg$|mp3$|wav$|flac$|aac$)")
        private val TEXT_SUB = setOf("subrip", "srt", "ass", "ssa", "webvtt", "mov_text", "text", "subviewer", "microdvd")
        private val DEEP = Regex("\\.(vob|m2ts|mts|ts|mpg|mpeg)$", RegexOption.IGNORE_CASE)
        private val MIME = mapOf(
            "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/mp4", "m4a" to "audio/mp4", "m4b" to "audio/mp4",
            "webm" to "video/webm", "weba" to "audio/webm", "mkv" to "video/webm", "mka" to "audio/webm",
            "ogg" to "audio/ogg", "oga" to "audio/ogg", "ogv" to "video/ogg", "opus" to "audio/ogg",
            "mp3" to "audio/mpeg", "wav" to "audio/wav", "flac" to "audio/flac", "aac" to "audio/aac"
        )
    }

    private class Src(val uri: String, val name: String) {
        @Volatile var vcodec: String = ""
    }
    private class Proxy(val url: String, val headers: Map<String, String>, val chunk: Long) {
        @Volatile var size: Long = -1
    }
    private class Remote(val live: Boolean, val inputs: List<Pair<String, String>>)   // URL, Kopfzeilen

    private val files = ConcurrentHashMap<String, Src>()
    private val byUri = ConcurrentHashMap<String, String>()
    private val proxies = ConcurrentHashMap<String, Proxy>()
    private val remotes = ConcurrentHashMap<String, Remote>()
    private val procs = ConcurrentHashMap.newKeySet<Process>()
    @Volatile private var lastThumb: Process? = null
    private var server: ServerSocket? = null
    var port = 0
        private set

    private var ffmpeg: File? = null
    private var libPath = ""
    private var certFile = ""
    @Volatile var ffOk = false
        private set
    private var encoders: Set<String> = emptySet()

    /* ------------------------------------------------------------------ Start */

    fun start() {
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        port = s.localPort
        thread(isDaemon = true, name = "lumen-media") {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { break }
                thread(isDaemon = true, name = "lumen-media-conn") { try { handle(c) } catch (e: Throwable) { } }
            }
        }
    }

    fun stop() {
        procs.forEach { kill(it) }
        try { server?.close() } catch (e: IOException) { }
    }

    /** Sucht das FFmpeg aus youtubedl-android. Erst nach FFmpeg.getInstance().init() aufrufen. */
    fun initFfmpeg() {
        val nat = File(ctx.applicationInfo.nativeLibraryDir)
        ffmpeg = listOf("libffmpeg.so", "libffmpeg.bin.so").map { File(nat, it) }.firstOrNull { it.exists() }
        val pk = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
        libPath = (pk.listFiles()?.map { File(it, "usr/lib") }?.filter { it.isDirectory } ?: emptyList())
            .joinToString(":") { it.absolutePath }
        certFile = File(pk, "python/usr/etc/tls/cert.pem").absolutePath
        if (ffmpeg == null) { log("[engine] FFmpeg nicht gefunden in $nat"); return }
        val r = run(listOf("-hide_banner", "-encoders"), 20_000)
        val text = String(r.out ?: ByteArray(0)) + r.err
        encoders = Regex("(?m)^\\s[VAS][.A-Z]{5}\\s+(\\S+)").findAll(text).map { it.groupValues[1] }.toSet()
        ffOk = encoders.contains("aac")
        log("[engine] FFmpeg " + (if (ffOk) "bereit" else "NICHT nutzbar (code ${r.code})") +
            " · H.264-Encoder: " + (videoEncoder() ?: "keiner") + (if (!ffOk) " · " + r.err.take(400) else ""))
    }

    private fun videoEncoder(): String? = listOf("libx264", "libopenh264", "libvpx-vp9").firstOrNull { encoders.contains(it) }

    /* ------------------------------------------------------------------ Prozesse */

    private class RunResult(val code: Int, val out: ByteArray?, val err: String)

    private fun builder(args: List<String>): ProcessBuilder {
        val pb = ProcessBuilder(listOf(ffmpeg!!.absolutePath) + args)
        val env = pb.environment()
        env["LD_LIBRARY_PATH"] = libPath
        env["TMPDIR"] = ctx.cacheDir.absolutePath
        if (File(certFile).exists()) env["SSL_CERT_FILE"] = certFile
        pb.directory(ctx.cacheDir)
        return pb
    }

    private fun kill(p: Process) {
        try { p.destroyForcibly() } catch (e: Throwable) { }
        procs.remove(p)
    }

    /** Startet FFmpeg und sammelt Ausgabe (nur bei Erfolg) und Fehlermeldungen. */
    private fun run(args: List<String>, timeoutMs: Long, max: Int = 64_000_000): RunResult {
        if (ffmpeg == null) return RunResult(-1, null, "kein FFmpeg")
        val p = try { builder(args).start() } catch (e: Throwable) { return RunResult(-1, null, e.message ?: "start") }
        procs.add(p)
        try { p.outputStream.close() } catch (e: Throwable) { }
        val out = ByteArrayOutputStream()
        val err = StringBuilder()
        val to = thread(isDaemon = true) {
            try { p.inputStream.use { ins -> val b = ByteArray(65536); while (true) { val n = ins.read(b); if (n <= 0) break; if (out.size() < max) out.write(b, 0, n) } } } catch (e: IOException) { }
        }
        val te = thread(isDaemon = true) {
            try { p.errorStream.bufferedReader().use { r -> while (true) { val l = r.readLine() ?: break; if (err.length < 200_000) err.append(l).append('\n') } } } catch (e: IOException) { }
        }
        val done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!done) kill(p)
        to.join(2000); te.join(2000)
        procs.remove(p)
        val code = if (done) p.exitValue() else -2
        return RunResult(code, if (code == 0) out.toByteArray() else null, err.toString())
    }

    /* ------------------------------------------------------------------ Registrierung */

    private fun rnd() = UUID.randomUUID().toString().replace("-", "")
    private fun base() = "http://127.0.0.1:$port"

    private fun nameOf(uri: String): String {
        try {
            ctx.contentResolver.query(Uri.parse(uri), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getString(0)
            }
        } catch (e: Throwable) { }
        return Uri.decode(uri.substringAfterLast('/'))
    }

    private fun token(uri: String): String {
        byUri[uri]?.let { return it }
        val t = rnd()
        files[t] = Src(uri, nameOf(uri))
        byUri[uri] = t
        return t
    }

    /** Eingang für FFmpeg: immer über den eigenen Server, so liest FFmpeg auch content://-Dateien. */
    private fun input(t: String) = "${base()}/f/$t"

    fun registerProxy(url: String, headers: Map<String, String>, chunk: Long): String {
        val t = rnd()
        val e = Proxy(url, headers, if (chunk in 1_048_576L..10_485_760L) chunk else 10_485_760L)
        Regex("[?&]clen=(\\d+)").find(url)?.let { e.size = it.groupValues[1].toLong() }
        proxies[t] = e
        if (proxies.size > 300) proxies.keys.firstOrNull()?.let { proxies.remove(it) }
        return "${base()}/p/$t"
    }

    /** Wie media.registerRemote am PC: liefert die /y/-Adresse für das <video>-Element. */
    fun registerRemote(o: JSONObject): String {
        val src = o.optJSONArray("inputs") ?: JSONArray()
        val inputs = ArrayList<Pair<String, String>>()
        for (i in 0 until src.length()) {
            val inp = src.getJSONObject(i)
            val h = inp.optJSONObject("headers") ?: JSONObject()
            val headers = LinkedHashMap<String, String>()
            h.keys().forEach { k -> headers[k] = h.optString(k) }
            val url = inp.optString("url")
            if (inp.optBoolean("direct")) inputs.add(registerProxy(url, headers, inp.optLong("chunk", 0)) to "")
            else inputs.add(url to headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" })
        }
        val t = rnd()
        remotes[t] = Remote(o.optBoolean("live"), inputs)
        if (remotes.size > 100) remotes.keys.firstOrNull()?.let { remotes.remove(it) }
        return "${base()}/y/$t"
    }

    /** Verbindungstest (Downloads › Verbindung testen): liest die ersten ~200 KB über den Zwischenserver. */
    fun testRemote(stream: String): Boolean {
        val r = remotes[stream.substringAfter("/y/", "").substringBefore("?")] ?: return false
        val first = r.inputs.firstOrNull()?.first ?: return false
        val p = proxies[first.substringAfter("/p/", "").substringBefore("?")] ?: return true
        return try {
            val c = fetch(p, 0, 199_999)
            var n = 0
            c.inputStream.use { ins -> val b = ByteArray(32768); while (true) { val k = ins.read(b); if (k <= 0) break; n += k } }
            c.disconnect()
            n > 100_000
        } catch (e: Exception) { false }
    }

    /* ------------------------------------------------------------------ Analyse */

    private fun deepArgs(name: String) = if (DEEP.containsMatchIn(name)) listOf("-analyzeduration", "100M", "-probesize", "100M") else emptyList()

    private class Stream(val type: String, val codec: String, val rest: String, val lang: String) {
        val tags = HashMap<String, String>()
        val default get() = rest.contains("(default)")
        val forced get() = rest.contains("(forced)")
        val attached get() = rest.contains("(attached pic)")
    }

    /** Liest die Stream-Übersicht, die "ffmpeg -i" ausgibt (dieses FFmpeg hat kein ffprobe). */
    private fun probe(t: String): Triple<JSONObject, List<Stream>, Map<String, String>>? {
        val src = files[t] ?: return null
        val r = run(listOf("-hide_banner", "-nostdin") + deepArgs(src.name) + listOf("-i", input(t)), 60_000)
        val text = r.err
        if (!text.contains("Input #0")) { log("[analyse] " + text.takeLast(600).trim()); return null }
        val fmt = JSONObject()
        val gtags = HashMap<String, String>()
        val streams = ArrayList<Stream>()
        var cur: Stream? = null
        var afterDur = false
        val kv = Regex("^(\\S[^:]*?)\\s*:\\s(.*)$")
        val st = Regex("^Stream #0:(\\d+)(?:\\[[^\\]]*\\])?(?:\\(([^)]*)\\))?(?:\\[[^\\]]*\\])?: (\\w+): (\\w+)(.*)$")
        for (line in text.lines()) {
            val ind = line.length - line.trimStart().length
            val l = line.trim()
            when {
                l.startsWith("Input #0") -> fmt.put("format", Regex("Input #0, (.+?), from").find(l)?.groupValues?.get(1) ?: "")
                l.startsWith("Input #1") || l.startsWith("Output #") || l.startsWith("At least one output") -> break
                l.startsWith("Duration:") -> {
                    afterDur = true; cur = null
                    Regex("Duration: (\\d+):(\\d+):([\\d.]+)").find(l)?.let { m ->
                        fmt.put("duration", m.groupValues[1].toInt() * 3600 + m.groupValues[2].toInt() * 60 + m.groupValues[3].toDouble())
                    }
                    Regex("bitrate: (\\d+) kb/s").find(l)?.let { fmt.put("bitrate", it.groupValues[1].toLong() * 1000) }
                }
                l.startsWith("Chapter #") -> cur = null
                l.startsWith("Stream #0:") -> {
                    val m = st.find(l)
                    cur = if (m == null) null else {
                        val lang = m.groupValues[2].let { if (it == "und") "" else it }
                        Stream(m.groupValues[3], m.groupValues[4], m.groupValues[5], lang).also { streams.add(it) }
                    }
                }
                else -> kv.find(l)?.let { m ->
                    val k = m.groupValues[1].lowercase(); val v = m.groupValues[2].trim()
                    if (cur != null && ind >= 6) cur!!.tags.putIfAbsent(k, v)
                    else if (cur == null && !afterDur && ind == 4) gtags.putIfAbsent(k, v)
                }
            }
        }
        return Triple(fmt, streams, gtags)
    }

    private fun channels(rest: String): Int {
        val lay = Regex("\\d+ Hz, ([^,]+)").find(rest)?.groupValues?.get(1)?.trim() ?: return 2
        Regex("(\\d+) channels").find(lay)?.let { return it.groupValues[1].toInt() }
        return when {
            lay.startsWith("mono") -> 1
            lay.startsWith("stereo") -> 2
            lay.startsWith("2.1") || lay.startsWith("3.0") -> 3
            lay.startsWith("quad") || lay.startsWith("4.0") || lay.startsWith("3.1") -> 4
            lay.startsWith("5.0") || lay.startsWith("4.1") -> 5
            lay.startsWith("5.1") || lay.startsWith("6.0") -> 6
            lay.startsWith("6.1") || lay.startsWith("7.0") -> 7
            lay.startsWith("7.1") -> 8
            else -> 2
        }
    }

    /** Gleiches Ergebnis wie prepare() in media.js. */
    fun prepare(uriIn: String): JSONObject {
        val uri = uriIn.substringBefore('#')
        val t = token(uri)
        val src = files[t]!!
        val b = base()
        if (!ffOk) {
            // Ohne FFmpeg: direkt versuchen, mehr geht nicht
            val audio = Regex("\\.(mp3|m4a|m4b|aac|wav|flac|oga|ogg|opus|weba|wma|mka|ac3|dts|amr)$", RegexOption.IGNORE_CASE).containsMatchIn(src.name)
            return JSONObject().put("ok", true).put("direct", true).put("url", "$b/f/$t").put("stream", "$b/s/$t")
                .put("thumb", JSONObject.NULL).put("cover", JSONObject.NULL).put("vi", 0).put("duration", 0).put("hasVideo", !audio)
                .put("width", 0).put("height", 0).put("fps", 0).put("canCopy", false).put("audio", JSONArray()).put("subs", JSONArray())
                .put("container", src.name.substringAfterLast('.', "").uppercase()).put("title", "").put("artist", "").put("album", "")
        }
        val (fmt, streams, gtags) = probe(t) ?: return JSONObject().put("ok", false).put("error", "Die Datei ist beschädigt oder kein Medienformat.")
        val vAll = streams.filter { it.type == "Video" }
        val v = vAll.firstOrNull { !it.attached }
        val cov = vAll.firstOrNull { it.attached }
        val auds = streams.filter { it.type == "Audio" }
        val subs = streams.filter { it.type == "Subtitle" }
        val a = auds.firstOrNull()
        val fmtName = fmt.optString("format")

        var w = 0; var h = 0; var fps = 0.0; var pix = ""; var interlaced = false; var anamorphic = false
        if (v != null) {
            Regex(", (\\d{2,5})x(\\d{2,5})").find(v.rest)?.let { w = it.groupValues[1].toInt(); h = it.groupValues[2].toInt() }
            Regex(", (yuvj?\\w+|nv\\d+|p0\\d0\\w*|gray\\w*|rgb\\w*|bgr\\w*|pal8)(?:\\(([^)]*)\\))?").find(v.rest)?.let {
                pix = it.groupValues[1]
                interlaced = Regex("top first|bottom first|top coded|bottom coded").containsMatchIn(it.groupValues[2])
            }
            Regex("\\[SAR (\\d+):(\\d+)").find(v.rest)?.let { anamorphic = it.groupValues[1] != it.groupValues[2] && it.groupValues[1] != "0" }
            (Regex(", ([\\d.]+)(k?) fps").find(v.rest) ?: Regex(", ([\\d.]+)(k?) tbr").find(v.rest))?.let {
                fps = it.groupValues[1].toDouble() * (if (it.groupValues[2] == "k") 1000 else 1)
                fps = Math.round(fps * 100) / 100.0
            }
            src.vcodec = v.codec
        }
        var vOK = v == null || V_OK.contains(v.codec) || V_TRY.contains(v.codec)
        if (v != null && v.codec == "h264" && Regex("10|12|422|444").containsMatchIn(pix)) vOK = false
        val aOK = a == null || A_OK.contains(a.codec)
        val canCopy = v != null && ((v.codec == "h264" && Regex("^yuvj?420p$").matches(pix)) || (v.codec == "hevc" && pix.startsWith("yuv420p")))

        fun clean(s: String?): String {
            val x = s ?: ""
            return if (x == src.name || x == src.name.substringBeforeLast('.')) "" else x
        }
        val audio = JSONArray()
        auds.forEachIndexed { i, s ->
            audio.put(JSONObject().put("i", i).put("codec", s.codec).put("ch", channels(s.rest)).put("lang", s.tags["language"] ?: s.lang)
                .put("title", s.tags["title"] ?: "").put("def", s.default))
        }
        val subArr = JSONArray()
        subs.forEachIndexed { i, s ->
            subArr.put(JSONObject().put("i", i).put("codec", s.codec).put("lang", s.tags["language"] ?: s.lang)
                .put("title", s.tags["title"] ?: "").put("text", TEXT_SUB.contains(s.codec)).put("forced", s.forced))
        }
        val size = try { ctx.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { it.statSize } ?: 0L } catch (e: Throwable) { 0L }
        return JSONObject()
            .put("ok", true)
            .put("direct", C_OK.containsMatchIn(fmtName) && vOK && aOK && (v != null || a != null))
            .put("url", "$b/f/$t").put("stream", "$b/s/$t").put("thumb", "$b/thumb/$t")
            .put("cover", if (cov != null) "$b/cover/$t?vi=${vAll.indexOf(cov)}" else JSONObject.NULL)
            .put("vi", if (v != null) vAll.indexOf(v) else 0)
            .put("duration", fmt.optDouble("duration", 0.0))
            .put("hasVideo", v != null).put("width", w).put("height", h).put("fps", fps)
            .put("vcodec", v?.codec ?: JSONObject.NULL).put("pix", pix).put("acodec", a?.codec ?: JSONObject.NULL)
            .put("channels", if (a != null) channels(a.rest) else 0)
            .put("container", fmtName).put("bitrate", fmt.optLong("bitrate", 0)).put("size", size)
            .put("canCopy", canCopy).put("interlaced", interlaced).put("anamorphic", anamorphic)
            .put("audio", audio).put("subs", subArr)
            .put("title", clean(gtags["title"])).put("artist", gtags["artist"] ?: gtags["album_artist"] ?: "").put("album", gtags["album"] ?: "")
    }

    /** Eingebettete Textuntertitel als WebVTT. */
    fun extractSub(uriIn: String, i: Int): String? {
        val t = token(uriIn.substringBefore('#'))
        val r = run(listOf("-hide_banner", "-loglevel", "error", "-nostdin", "-i", input(t), "-map", "0:s:$i", "-f", "webvtt", "pipe:1"), 180_000)
        return r.out?.let { String(it, Charsets.UTF_8) }
    }

    /** ASS/SSA-Untertitel in WebVTT umwandeln (für Lumens eigene Untertitel-Anzeige). */
    fun assToVtt(bytes: ByteArray, name: String): String? {
        val f = File(ctx.cacheDir, "sub-" + System.nanoTime() + "." + name.substringAfterLast('.', "ass").lowercase())
        return try {
            f.writeBytes(bytes)
            run(listOf("-hide_banner", "-loglevel", "error", "-nostdin", "-i", f.absolutePath, "-f", "webvtt", "pipe:1"), 30_000).out?.let { String(it, Charsets.UTF_8) }
        } finally { f.delete() }
    }

    /* ------------------------------------------------------------------ HTTP */

    private class Req(val method: String, val path: String, val query: Map<String, String>, val range: String?)

    private fun handle(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 120_000
            sock.tcpNoDelay = true
            val input = BufferedInputStream(sock.getInputStream())
            val out = BufferedOutputStream(sock.getOutputStream(), 65536)
            val first = readLine(input) ?: return
            var range: String? = null
            while (true) {
                val l = readLine(input) ?: break
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0 && l.substring(0, i).trim().equals("range", ignoreCase = true)) range = l.substring(i + 1).trim()
            }
            val parts = first.split(" ")
            if (parts.size < 2) return
            val full = parts[1]
            val q = HashMap<String, String>()
            full.substringAfter('?', "").split('&').forEach { kv ->
                if (kv.isNotEmpty()) q[URLDecoder.decode(kv.substringBefore('='), "UTF-8")] = URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8")
            }
            val req = Req(parts[0].uppercase(), full.substringBefore('?'), q, range)
            if (req.method == "OPTIONS") {
                head(out, "204 No Content", mapOf("Access-Control-Allow-Headers" to "Range", "Content-Length" to "0")); out.flush(); return
            }
            val seg = req.path.split('/')
            val kind = seg.getOrNull(1) ?: ""
            val t = seg.getOrNull(2) ?: ""
            try {
                when (kind) {
                    "p" -> proxies[t]?.let { serveProxy(it, req, out) } ?: notFound(out)
                    "y" -> remotes[t]?.let { serveRemote(it, req, out) } ?: notFound(out)
                    "f" -> files[t]?.let { serveFile(it, req, out) } ?: notFound(out)
                    "s" -> files[t]?.let { serveStream(t, it, req, out) } ?: notFound(out)
                    "thumb" -> files[t]?.let { serveImage(t, req, out, false) } ?: notFound(out)
                    "cover" -> files[t]?.let { serveImage(t, req, out, true) } ?: notFound(out)
                    "art" -> serveArt(t.toLongOrNull() ?: -1L, req.query["s"]?.toIntOrNull() ?: 320, out)
                    else -> notFound(out)
                }
                out.flush()
            } catch (e: IOException) {
                // Player hat die Verbindung beendet (Spulen, Stopp) – kein Fehler
            }
        }
    }

    private fun head(out: OutputStream, status: String, h: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
        sb.append("Connection: close\r\n")
        h.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray())
    }

    private fun notFound(out: OutputStream) = head(out, "404 Not Found", mapOf("Content-Length" to "0"))

    private fun parseRange(r: String?): Pair<Long?, Long?>? {
        val m = r?.let { Regex("bytes=(\\d*)-(\\d*)").find(it) } ?: return null
        return m.groupValues[1].toLongOrNull() to m.groupValues[2].toLongOrNull()
    }

    /** Datei mit Range-Unterstützung (auch content://-Adressen aus der Dateiauswahl). */
    private fun serveFile(f: Src, req: Req, out: OutputStream) {
        val u = Uri.parse(f.uri)
        val pfd = try {
            if (u.scheme == "file" || u.scheme == null) android.os.ParcelFileDescriptor.open(File(u.path ?: f.uri), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            else ctx.contentResolver.openFileDescriptor(u, "r")
        } catch (e: Throwable) { null }
        if (pfd == null) { notFound(out); return }
        pfd.use { fd ->
            val size = fd.statSize
            val type = MIME[f.name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"
            if (size < 0) {
                // Grösse unbekannt (manche Anbieter streamen nur): ohne Spulen ausliefern
                head(out, "200 OK", mapOf("Content-Type" to type))
                if (req.method != "HEAD") FileInputStream(fd.fileDescriptor).use { it.copyTo(out, 131072) }
                return
            }
            var s = 0L
            var end = size - 1
            var partial = false
            parseRange(req.range)?.let { (a, b) ->
                if (a == null) s = maxOf(0L, size - (b ?: 0L)) else { s = a; if (b != null) end = minOf(b, size - 1) }
                partial = true
            }
            if (size >= 0 && s >= size && size > 0) { head(out, "416 Range Not Satisfiable", mapOf("Content-Range" to "bytes */$size", "Content-Length" to "0")); return }
            val h = linkedMapOf("Content-Type" to type, "Accept-Ranges" to "bytes", "Content-Length" to (end - s + 1).toString())
            if (partial) h["Content-Range"] = "bytes $s-$end/$size"
            head(out, if (partial) "206 Partial Content" else "200 OK", h)
            if (req.method == "HEAD") return
            FileInputStream(fd.fileDescriptor).use { fin ->
                val ch = fin.channel
                ch.position(s)
                var left = end - s + 1
                val buf = ByteArray(131072)
                while (left > 0) {
                    val n = fin.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
            }
        }
    }

    /** FFmpeg-Ausgabe direkt an den Player geben; bricht der Player ab, wird FFmpeg beendet. */
    private fun pipe(args: List<String>, type: String, out: OutputStream, tag: String, cache: String = "no-store", single: Boolean = false) {
        if (ffmpeg == null) { notFound(out); return }
        val p = try { builder(args).start() } catch (e: Throwable) { log("[$tag] " + e.message); notFound(out); return }
        procs.add(p)
        if (single) { lastThumb?.let { kill(it) }; lastThumb = p }
        try { p.outputStream.close() } catch (e: Throwable) { }
        val err = StringBuilder()
        thread(isDaemon = true) {
            try { p.errorStream.bufferedReader().use { r -> while (true) { val l = r.readLine() ?: break; err.append(l).append('\n'); if (err.length > 6000) err.delete(0, err.length - 3000) } } } catch (e: IOException) { }
        }
        head(out, "200 OK", mapOf("Content-Type" to type, "Cache-Control" to cache))
        out.flush()
        var aborted = false
        try {
            p.inputStream.use { ins ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    if (ins.available() == 0) out.flush()
                }
            }
        } catch (e: IOException) {
            aborted = true
        } finally {
            kill(p)
        }
        if (!aborted) {
            val code = try { p.waitFor(); p.exitValue() } catch (e: Throwable) { 0 }
            if (code != 0 && err.isNotBlank() && tag != "thumb") log("[$tag] " + err.toString().trim().takeLast(2000))
        }
    }

    private fun serveStream(t: String, f: Src, req: Req, out: OutputStream) {
        val q = req.query
        val time = maxOf(0.0, q["t"]?.toDoubleOrNull() ?: 0.0)
        val a = q["a"] ?: "0"
        var vm = q["v"] ?: "x264"
        val vi = q["vi"]?.toIntOrNull() ?: 0
        val h = q["h"]?.toIntOrNull() ?: 0
        val burn = q["burn"]?.takeIf { it.isNotEmpty() }
        val enc = videoEncoder()
        if (vm == "x264" && enc == null) { log("[ffmpeg] kein Video-Encoder in diesem FFmpeg"); vm = "copy" }
        val args = ArrayList(listOf("-hide_banner", "-loglevel", "error", "-nostdin") + deepArgs(f.name))
        if (time > 0) args += listOf("-ss", String.format(java.util.Locale.ROOT, "%.3f", time))
        args += listOf("-i", input(t))
        // Zeilensprung glätten, anamorphe Pixel quadratisch machen und am Handy höchstens 720p kodieren
        val di = q["di"] == "1" && vm == "x264"
        val sq = q["sq"] == "1" && vm == "x264"
        val pre = if (di) "yadif=0:-1:1" else ""
        val post = listOfNotNull(
            if (sq) "scale=trunc(iw*sar/2)*2:ih,setsar=1" else null,
            if (vm == "x264" && h > 720) "scale=-2:720" else null
        ).joinToString(",")
        if (vm != "none") {
            if (burn != null) {
                val src = if (pre.isNotEmpty()) "[0:v:$vi]$pre[d];[d]" else "[0:v:$vi]"
                args += listOf("-filter_complex", "$src[0:s:${burn.toIntOrNull() ?: 0}]overlay=eof_action=pass${if (post.isNotEmpty()) ",$post" else ""},format=yuv420p[v]", "-map", "[v]")
            } else {
                args += listOf("-map", "0:v:$vi")
                val vf = listOf(pre, post).filter { it.isNotEmpty() }.joinToString(",")
                if (vf.isNotEmpty()) args += listOf("-vf", vf)
            }
        }
        if (a != "none") args += listOf("-map", "0:a:${a.toIntOrNull() ?: 0}?")
        if (vm == "copy") {
            args += listOf("-c:v", "copy")
            if (f.vcodec == "hevc") args += listOf("-tag:v", "hvc1")
        } else if (vm != "none") {
            when (enc) {
                "libx264" -> args += listOf("-c:v", "libx264", "-preset", "ultrafast", "-tune", "fastdecode", "-crf", "23", "-g", "48", "-threads", "0")
                "libopenh264" -> args += listOf("-c:v", "libopenh264", "-b:v", "3M", "-g", "48")
                else -> args += listOf("-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8", "-row-mt", "1", "-b:v", "2500k", "-g", "48")
            }
            if (burn == null) args += listOf("-pix_fmt", "yuv420p")
        }
        if (a != "none") args += listOf("-c:a", "aac", "-b:a", "192k", "-ac", "2")
        args += listOf("-sn", "-dn", "-map_metadata", "-1", "-max_muxing_queue_size", "4096",
            "-f", "mp4", "-movflags", "frag_keyframe+empty_moov+default_base_moof", "pipe:1")
        pipe(args, if (vm == "none") "audio/mp4" else "video/mp4", out, "ffmpeg")
    }

    private fun serveRemote(r: Remote, req: Req, out: OutputStream) {
        val time = if (r.live) 0.0 else maxOf(0.0, req.query["t"]?.toDoubleOrNull() ?: 0.0)
        val args = ArrayList(listOf("-hide_banner", "-loglevel", "error", "-nostdin"))
        for ((url, headers) in r.inputs) {
            args += listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5")
            if (headers.isNotEmpty()) args += listOf("-headers", headers)
            if (time > 0) args += listOf("-ss", String.format(java.util.Locale.ROOT, "%.3f", time))
            args += listOf("-i", url)
        }
        if (r.inputs.size > 1) args += listOf("-map", "0:v:0", "-map", "1:a:0") else args += listOf("-map", "0:v:0?", "-map", "0:a:0?")
        args += listOf("-c", "copy", "-strict", "-2")
        if (r.live) args += listOf("-bsf:a", "aac_adtstoasc")
        args += listOf("-f", "mp4", "-movflags", "frag_keyframe+empty_moov+default_base_moof", "pipe:1")
        pipe(args, "video/mp4", out, "ffmpeg online")
    }

    private fun serveImage(t: String, req: Req, out: OutputStream, cover: Boolean) {
        val f = files[t] ?: return notFound(out)
        val vi = req.query["vi"]?.toIntOrNull() ?: 0
        val time = maxOf(0.0, req.query["t"]?.toDoubleOrNull() ?: 0.0)
        val args = ArrayList(listOf("-hide_banner", "-loglevel", "error", "-nostdin") + deepArgs(f.name))
        if (!cover && time > 0) args += listOf("-ss", time.toString())
        args += listOf("-i", input(t), "-map", "0:v:$vi", "-frames:v", "1",
            "-vf", if (cover) "scale='min(640,iw)':-2" else (if (req.query["sq"] == "1") "scale=trunc(iw*sar/2)*2:ih," else "") + "scale=320:-2",
            "-c:v", "mjpeg", "-q:v", "4", "-f", "image2pipe", "pipe:1")
        pipe(args, "image/jpeg", out, if (cover) "cover" else "thumb", if (cover) "max-age=3600" else "no-store", single = !cover)
    }

    /* ------------------------------------------------------------------ Album-Cover */

    private val noArt = ConcurrentHashMap<Long, Boolean>()

    /** Album-Cover als JPEG (Android erzeugt es aus dem eingebetteten Bild oder cover.jpg). */
    fun albumArt(albumId: Long, size: Int): ByteArray? {
        if (albumId < 0 || noArt.containsKey(albumId)) return null
        return try {
            val bmp = ctx.contentResolver.loadThumbnail(
                ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, albumId), Size(size, size), null)
            val bo = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 86, bo)
            bmp.recycle()
            bo.toByteArray()
        } catch (e: Throwable) { noArt[albumId] = true; null }
    }

    private fun serveArt(albumId: Long, size: Int, out: OutputStream) {
        val b = albumArt(albumId, size.coerceIn(64, 1024)) ?: return notFound(out)
        head(out, "200 OK", mapOf("Content-Type" to "image/jpeg", "Content-Length" to b.size.toString(), "Cache-Control" to "max-age=86400"))
        out.write(b)
    }

    fun artUrl(albumId: Long) = "${base()}/art/$albumId"

    /* ------------------------------------------------------------------ YouTube-Zwischenserver */

    private fun serveProxy(e: Proxy, req: Req, out: OutputStream) {
        val (ra, rb) = parseRange(req.range) ?: (null to null)
        val start = ra ?: 0L
        var first: HttpURLConnection? = null
        try {
            if (e.size < 0) {
                first = fetch(e, start, start + e.chunk - 1)
                first.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()?.let { e.size = it }
            }
        } catch (ex: IOException) {
            log("[proxy] " + ex.message + " · " + e.url.take(90))
            head(out, "502 Bad Gateway", mapOf("Content-Length" to "0")); return
        }
        val size = e.size
        if (size >= 0 && start >= size) {
            head(out, "416 Range Not Satisfiable", mapOf("Content-Range" to "bytes */$size", "Content-Length" to "0"))
            first?.disconnect(); return
        }
        val end: Long = when {
            rb != null -> if (size >= 0) minOf(rb, size - 1) else rb
            size >= 0 -> size - 1
            else -> -1L
        }
        val h = linkedMapOf("Accept-Ranges" to "bytes", "Content-Type" to "application/octet-stream", "Cache-Control" to "no-store")
        if (size >= 0) {
            h["Content-Length"] = (end - start + 1).toString()
            h["Content-Range"] = "bytes $start-$end/$size"
            head(out, "206 Partial Content", h)
        } else head(out, "200 OK", h)
        if (req.method == "HEAD") { first?.disconnect(); return }
        var pos = start
        val buf = ByteArray(65536)
        try {
            while (end < 0 || pos <= end) {
                val b = if (end < 0) pos + e.chunk - 1 else minOf(end, pos + e.chunk - 1)
                val conn = first ?: fetch(e, pos, b)
                first = null
                var got = 0L
                try {
                    conn.inputStream.use { ins ->
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            var w = n.toLong()
                            if (end >= 0 && pos + got + w > end + 1) w = end + 1 - pos - got
                            if (w <= 0) break
                            out.write(buf, 0, w.toInt())
                            got += w
                            if (end >= 0 && pos + got > end) break
                        }
                    }
                } finally { conn.disconnect() }
                if (got == 0L) break
                pos += got
                if (end < 0 && got < b - (pos - got) + 1) break
            }
        } finally { first?.disconnect() }
    }

    private fun fetch(e: Proxy, a: Long, b: Long): HttpURLConnection {
        var last: IOException? = null
        for (attempt in 0 until 4) {
            try {
                val c = URL(e.url).openConnection() as HttpURLConnection
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                c.instanceFollowRedirects = true
                for ((k, v) in e.headers) c.setRequestProperty(k, v)
                c.setRequestProperty("Range", "bytes=$a-$b")
                val code = c.responseCode
                if (code == 206 || code == 200) return c
                c.disconnect()
                last = IOException("HTTP $code")
                if (code == 403 || code == 404 || code == 410) throw last
            } catch (ex: IOException) {
                last = ex
                if (ex.message?.startsWith("HTTP 4") == true) throw ex
            }
            Thread.sleep(300L * (attempt + 1))
        }
        throw last ?: IOException("Upstream-Fehler")
    }

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val ch = i.read()
            if (ch < 0) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) break
            if (ch != '\r'.code) sb.append(ch.toChar())
        }
        return sb.toString()
    }
}
