package app.lumen.player

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.util.Rational
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.documentfile.provider.DocumentFile
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lumen Player für Android.
 * Oberfläche und Wiedergabe: dieselbe HTML-Oberfläche wie am PC (WebView mit <video>,
 * Lumens Equalizer, Bildreglern und Untertiteln).
 * Medien-Engine: MediaEngine.kt – wie media.js am PC; FFmpeg wandelt um, was Android nicht kann.
 * YouTube und Downloads: yt-dlp über youtubedl-android; die Logik (yt.js) läuft in der WebView.
 */
class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "Lumen"
        private val MEDIA_EXT = Regex("\\.(mp4|m4v|mov|mkv|mka|webm|avi|divx|wmv|wma|asf|flv|f4v|mpg|mpeg|m2v|ts|m2ts|mts|vob|3gp|3g2|ogv|ogm|ogg|oga|opus|mp3|m4a|m4b|aac|flac|wav|aif|aiff|alac|ape|ac3|eac3|dts|wv|tta|amr|caf|rm|rmvb|weba)$", RegexOption.IGNORE_CASE)
        private val SUB_EXT = Regex("\\.(srt|vtt|ass|ssa)$", RegexOption.IGNORE_CASE)
    }

    private lateinit var root: FrameLayout
    private lateinit var web: WebView

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private val ytInit = CountDownLatch(1)
    @Volatile private var ytOk = false
    private lateinit var engine: MediaEngine
    private val DEFER = Any()

    private var jsReady = false
    private val pendingOpen = JSONArray()
    private var pendingShare: String? = null
    private var pickId = 0
    private var videoW = 0
    private var videoH = 0
    private var playingVideo = false
    private var fullscreen = false

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val id = pickId
        io.execute { reply(id, JSONArray().also { arr -> uris.forEach { u -> keepPermission(u); entryFor(u)?.let { arr.put(it) } } }) }
    }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val id = pickId
        io.execute { reply(id, if (uri == null) JSONArray() else walkTree(uri)) }
    }
    // Bibliothek: Leserecht für Musik (Android 13+: READ_MEDIA_AUDIO)
    private var libId = 0
    private val audioPerm = if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_AUDIO else android.Manifest.permission.READ_EXTERNAL_STORAGE
    private val askAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val id = libId
        io.execute { reply(id, if (ok) libraryJson() else JSONObject().put("denied", true)) }
    }
    private fun hasAudio() = checkSelfPermission(audioPerm) == android.content.pm.PackageManager.PERMISSION_GRANTED
    private fun libraryJson() = JSONObject().put("songs", Library.songs(this)).put("art", engine.artUrl(0).removeSuffix("/0") + "/")

    private val pickSub = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = pickId
        io.execute { reply(id, if (uri == null) null else readSubtitle(uri)) }
    }

    /* ------------------------------------------------------------------ Start */

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#09090b"))

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#09090b"))
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
            textZoom = 100
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                openExternal(request.url.toString())
                return true
            }
        }
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "LumenAndroid")

        engine = MediaEngine(applicationContext) { log(it) }
        engine.start()
        io.execute {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                ytOk = true
            } catch (e: Throwable) {
                Log.e(TAG, "yt-dlp konnte nicht starten", e)
                log("[start] yt-dlp Fehler: " + e.message)
            }
            try {
                FFmpeg.getInstance().init(applicationContext)
                engine.initFfmpeg()
            } catch (e: Throwable) {
                Log.e(TAG, "FFmpeg konnte nicht starten", e)
                log("[start] FFmpeg Fehler: " + e.message)
            }
            ytInit.countDown()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.__lumenBack&&window.__lumenBack())?'1':'0'") { r ->
                    if (r?.contains("1") != true) moveTaskToBack(true)
                }
            }
        })

        // Tasten vom Sperrbildschirm, aus der Benachrichtigung und von Kopfhörern
        PlaybackService.listener = { action, pos -> evt("media-key", JSONObject().put("action", action).put("pos", pos / 1000.0)) }

        handleIntent(intent)
        web.loadUrl("file:///android_asset/app/index.html")
        log("[start] Lumen Android " + versionName())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        PlaybackService.listener = null
        PlaybackService.stop()
        engine.stop()
        web.destroy()
        super.onDestroy()
    }

    // Beim Verlassen der App läuft ein Video im Bild-im-Bild-Fenster weiter
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (playingVideo && videoW > 0) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        evt("pip", JSONObject().put("on", isInPictureInPictureMode))
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { u ->
                io.execute {
                    keepPermission(u)
                    val e = entryFor(u) ?: return@execute
                    if (jsReady) evt("open-paths", JSONArray().put(e)) else synchronized(pendingOpen) { pendingOpen.put(e) }
                }
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                val url = Regex("https?://\\S+").find(text)?.value ?: return
                if (jsReady) evt("share-url", JSONObject().put("url", url)) else pendingShare = url
            }
        }
    }

    /* ------------------------------------------------------------------ Brücke */

    inner class Bridge {
        @JavascriptInterface
        fun call(id: Int, method: String, argsJson: String) {
            val args = try { JSONArray(argsJson) } catch (e: Exception) { JSONArray() }
            io.execute {
                val r: Any? = try { dispatch(id, method, args) } catch (e: Throwable) {
                    Log.e(TAG, "Fehler in $method", e); log("[fehler] $method: ${e.message}"); null
                }
                if (r !== DEFER) reply(id, r)
            }
        }

        @JavascriptInterface
        fun pl(cmd: String, json: String) {
            val o = try { JSONObject(json) } catch (e: Exception) { JSONObject() }
            main.post { try { playerCmd(cmd, o) } catch (e: Throwable) { Log.e(TAG, "Player $cmd", e) } }
        }

        @JavascriptInterface
        fun registerRemote(json: String): String = engine.registerRemote(JSONObject(json))

        @JavascriptInterface
        fun cacheDir(): String = this@MainActivity.cacheDir.absolutePath

        @JavascriptInterface
        fun log(msg: String) = this@MainActivity.log(msg)

        @JavascriptInterface
        fun spawn(id: String, argsJson: String) {
            io.execute { runYt(id, try { JSONArray(argsJson) } catch (e: Exception) { JSONArray() }) }
        }

        @JavascriptInterface
        fun kill(id: String) {
            try { YoutubeDL.getInstance().destroyProcessById(id) } catch (e: Throwable) { }
        }
    }

    private fun dispatch(id: Int, method: String, a: JSONArray): Any? = when (method) {
        "ready" -> {
            jsReady = true
            synchronized(pendingOpen) { if (pendingOpen.length() > 0) { evt("open-paths", JSONArray(pendingOpen.toString())); while (pendingOpen.length() > 0) pendingOpen.remove(0) } }
            pendingShare?.let { evt("share-url", JSONObject().put("url", it)); pendingShare = null }
            true
        }
        "engine" -> {
            ytInit.await(90, TimeUnit.SECONDS)
            JSONObject().put("ffmpeg", engine.ffOk).put("ytdlp", ytOk).put("deno", false).put("android", true).put("version", versionName())
        }
        "pickFiles" -> { pickId = id; main.post { pickFiles.launch(arrayOf("*/*")) }; DEFER }
        "pickFolder" -> { pickId = id; main.post { pickFolder.launch(null) }; DEFER }
        "pickSub" -> { pickId = id; main.post { pickSub.launch(arrayOf("*/*")) }; DEFER }
        "library" -> if (hasAudio()) libraryJson() else if (a.optBoolean(0)) { libId = id; main.post { askAudio.launch(audioPerm) }; DEFER } else JSONObject().put("denied", true)
        "defaultApps" -> { main.post { try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) } catch (e: Throwable) { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } }; true }
        "expand" -> expand(a.optJSONArray(0) ?: JSONArray())
        "prepare" -> { ytInit.await(90, TimeUnit.SECONDS); engine.prepare(a.optString(0)) }
        "extractSub" -> { ytInit.await(90, TimeUnit.SECONDS); engine.extractSub(a.optString(0), a.optInt(1)) }
        "readSub" -> readSubPath(a.optString(0))
        "saveSnap" -> saveSnap(a.optString(0, "Lumen.png"), a.optString(1))
        "toast" -> { val m = a.optString(0); main.post { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }; true }
        "openExternal" -> { openExternal(a.optString(0)); true }
        "settingsGet" -> settingsGet()
        "settingsSet" -> settingsSet(a.optJSONObject(0) ?: JSONObject())
        "ytExec" -> ytExec(a.optJSONArray(0) ?: JSONArray())
        "ytVersion" -> { ytInit.await(90, TimeUnit.SECONDS); try { YoutubeDL.getInstance().version(applicationContext) } catch (e: Throwable) { null } }
        "ytUpdate" -> ytUpdate()
        "httpText" -> httpText(a.optString(0))
        "publish" -> publish(a.optJSONArray(0) ?: JSONArray(), a.optString(1), a.optString(2))
        "testRemote" -> engine.testRemote(a.optString(0))
        "readLog" -> readLog()
        else -> null
    }

    private fun reply(id: Int, r: Any?) {
        val json = when (r) {
            null -> "null"
            is JSONObject, is JSONArray -> r.toString()
            is String -> JSONObject.quote(r)
            else -> r.toString()
        }
        main.post { web.evaluateJavascript("window.__lumenReply&&window.__lumenReply($id, ${JSONObject.quote(json)})", null) }
    }

    private fun evt(name: String, data: Any) {
        val json = data.toString()
        main.post { web.evaluateJavascript("window.__lumenEvt&&window.__lumenEvt(${JSONObject.quote(name)}, ${JSONObject.quote(json)})", null) }
    }

    /* ------------------------------------------------------------------ Fenster (Vollbild, Bild im Bild, Farben) */

    private fun playerCmd(cmd: String, o: JSONObject) {
        if (o.has("w")) { videoW = o.optInt("w"); videoH = o.optInt("h") }
        when (cmd) {
            "fullscreen" -> setFullscreen(o.optBoolean("on"))
            "pip" -> enterPip()
            "theme" -> setTheme(o.optString("color", "#09090b"))
            "session" -> PlaybackService.update(applicationContext, o)
            "sessionStop" -> PlaybackService.stop()
            "keepOn" -> {
                playingVideo = o.optBoolean("on")
                if (o.optBoolean("on")) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun setFullscreen(on: Boolean) {
        fullscreen = on
        val c = WindowInsetsControllerCompat(window, root)
        if (on) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
            if (videoW > 0 && videoW >= videoH) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun enterPip() {
        try {
            val w = if (videoW > 0) videoW else 16
            val h = if (videoH > 0) videoH else 9
            val ratio = Rational(w, h).let { r -> if (r.toFloat() > 2.39f) Rational(239, 100) else if (r.toFloat() < 0.42f) Rational(42, 100) else r }
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(ratio).build())
        } catch (e: Throwable) { Log.w(TAG, "PiP", e) }
    }

    private fun setTheme(color: String) {
        try {
            val c = Color.parseColor(color)
            root.setBackgroundColor(c)
            web.setBackgroundColor(c)
            @Suppress("DEPRECATION")
            window.statusBarColor = c
            @Suppress("DEPRECATION")
            window.navigationBarColor = c
            val light = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000 > 140
            WindowCompat.getInsetsController(window, root).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
        } catch (e: Throwable) { }
    }

    /** Standbild aus der Oberfläche (PNG, Base64) in Bilder › Lumen Player ablegen. */
    private fun saveSnap(name: String, b64: String): String? {
        val bytes = try { Base64.decode(b64, Base64.DEFAULT) } catch (e: Throwable) { return null }
        val clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val f = File(cacheDir, "snap-" + System.nanoTime() + ".png")
        f.writeBytes(bytes)
        val uri = saveToStore(f, clean, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_PICTURES + "/Lumen Player", "image/png")
        f.delete()
        return if (uri != null) Environment.DIRECTORY_PICTURES + "/Lumen Player/" + clean else null
    }

    /* ------------------------------------------------------------------ Dateien */

    private fun keepPermission(u: Uri) {
        try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Throwable) { }
    }

    private fun entryFor(u: Uri, rel: String? = null): JSONObject? {
        var name: String? = null
        var size = 0L
        try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0)
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        } catch (e: Throwable) { }
        val n = name ?: u.lastPathSegment?.substringAfterLast('/') ?: return null
        return JSONObject().put("path", u.toString()).put("fname", n).put("size", size).put("rel", rel ?: n)
    }

    /** Ordner rekursiv nach Medien und Untertiteln durchsuchen (bis 5 Ebenen). */
    private fun walkTree(tree: Uri): JSONArray {
        keepPermission(tree)
        val out = JSONArray()
        val rootDoc = DocumentFile.fromTreeUri(this, tree) ?: return out
        fun walk(d: DocumentFile, prefix: String, depth: Int) {
            for (f in d.listFiles()) {
                val n = f.name ?: continue
                if (n.startsWith(".")) continue
                if (f.isDirectory) { if (depth < 5) walk(f, "$prefix$n/", depth + 1) }
                else if (MEDIA_EXT.containsMatchIn(n) || SUB_EXT.containsMatchIn(n)) {
                    out.put(JSONObject().put("path", f.uri.toString()).put("fname", n).put("size", f.length()).put("rel", prefix + n))
                }
            }
        }
        walk(rootDoc, "", 0)
        return out
    }

    /** Wandelt Pfade (content://…#Name) in Playlist-Einträge um. */
    private fun expand(paths: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until paths.length()) {
            val p = paths.optString(i)
            if (p.isEmpty()) continue
            val name = p.substringAfter('#', "")
            val uri = Uri.parse(p.substringBefore('#'))
            val e = entryFor(uri) ?: continue
            if (name.isNotEmpty()) e.put("fname", Uri.decode(name)).put("rel", Uri.decode(name))
            out.put(e)
        }
        return out
    }

    private fun readSubtitle(u: Uri): JSONObject? {
        val e = entryFor(u) ?: return null
        val name = e.optString("fname")
        val bytes = try { contentResolver.openInputStream(u)?.use { it.readBytes() } } catch (ex: Throwable) { null } ?: return null
        return subtitleJson(name, bytes)
    }

    /** Untertitel-Datei aus der Playlist (Pfad = content://…) lesen. */
    private fun readSubPath(p: String): JSONObject? {
        val u = Uri.parse(p.substringBefore('#'))
        val name = p.substringAfter('#', "").let { if (it.isNotEmpty()) Uri.decode(it) else entryFor(u)?.optString("fname") ?: "Untertitel" }
        val bytes = try { contentResolver.openInputStream(u)?.use { it.readBytes() } } catch (ex: Throwable) { null } ?: return null
        return subtitleJson(name, bytes)
    }

    private fun subtitleJson(name: String, bytes: ByteArray): JSONObject? {
        if (Regex("\\.(ass|ssa)$", RegexOption.IGNORE_CASE).containsMatchIn(name)) {
            ytInit.await(90, TimeUnit.SECONDS)
            val vtt = engine.assToVtt(bytes, name) ?: return null
            return JSONObject().put("name", name).put("text", vtt)
        }
        return JSONObject().put("name", name).put("text", decodeText(bytes))
    }

    private fun decodeText(b: ByteArray): String {
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, Charsets.UTF_16BE)
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString()
        } catch (e: CharacterCodingException) {
            String(b, Charset.forName("windows-1252"))
        }
    }

    /** Legt eine Datei oder ein Bild in der Mediathek ab (Filme, Musik, Bilder). */
    private fun saveToStore(src: File, name: String, collection: Uri, relPath: String, mime: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values) ?: return null
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out, 1 shl 16) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return uri
        } catch (e: Throwable) {
            contentResolver.delete(uri, null, null)
            log("[ablage] " + e.message)
            return null
        }
    }

    private fun mimeFor(n: String): String = when (n.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mp3" -> "audio/mpeg"
        "m4a", "m4b" -> "audio/mp4"
        "opus", "ogg", "oga" -> "audio/ogg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "jpg", "jpeg" -> "image/jpeg"
        "srt" -> "application/x-subrip"
        else -> "application/octet-stream"
    }

    /** Fertige Downloads aus dem App-Cache nach Filme/… bzw. Musik/… verschieben. */
    private fun publish(files: JSONArray, kind: String, base: String): JSONArray {
        val out = JSONArray()
        val baseDir = File(base)
        for (i in 0 until files.length()) {
            val f = File(files.optString(i))
            if (!f.exists()) continue
            val rel = try { f.parentFile?.relativeTo(baseDir)?.path ?: "" } catch (e: Throwable) { "" }
            val mime = mimeFor(f.name)
            val audio = kind == "audio" || mime.startsWith("audio/")
            val collection = if (audio) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val dir = (if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES) + "/Lumen Player" + (if (rel.isNotEmpty()) "/$rel" else "")
            val uri = saveToStore(f, f.name, collection, dir, mime)
            if (uri != null) {
                out.put(uri.toString() + "#" + Uri.encode(f.name))
                f.delete()
            }
        }
        // leere Ordner im Cache aufräumen
        baseDir.walkBottomUp().forEach { if (it.isDirectory && it != baseDir && (it.list()?.isEmpty() == true)) it.delete() }
        if (out.length() == 0 && files.length() > 0) throw IllegalStateException("Datei konnte nicht in der Mediathek abgelegt werden")
        return out
    }

    /* ------------------------------------------------------------------ yt-dlp */

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** Baut eine yt-dlp-Anfrage. Optionen gehen über eine Konfigurationsdatei, damit
     *  sich wiederholte Optionen (z. B. --print) genau wie am PC verhalten. */
    private fun ytRequest(args: JSONArray): YoutubeDLRequest? {
        val list = ArrayList<String>()
        for (i in 0 until args.length()) list.add(args.optString(i))
        val clean = ArrayList<String>()
        var i = 0
        while (i < list.size) {
            val a = list[i]
            if (a == "--ffmpeg-location" || a == "--js-runtimes") { i += 2; continue }
            clean.add(a); i++
        }
        if (clean.isEmpty() || clean.last().startsWith("-")) return null
        val url = clean.removeAt(clean.size - 1)
        val cfgDir = File(cacheDir, "ytcfg").apply { mkdirs() }
        cfgDir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 3_600_000) it.delete() }
        val cfg = File(cfgDir, "a-" + System.nanoTime() + ".conf")
        cfg.writeText(clean.joinToString("\n") { quote(it) })
        val req = YoutubeDLRequest(url)
        req.addOption("--config-locations", cfg.absolutePath)
        return req
    }

    private fun ytExec(args: JSONArray): JSONObject {
        ytInit.await(90, TimeUnit.SECONDS)
        if (!ytOk) return JSONObject().put("code", 1).put("out", "").put("err", "ERROR: yt-dlp konnte auf diesem Gerät nicht gestartet werden.")
        val req = ytRequest(args) ?: return JSONObject().put("code", 1).put("out", "").put("err", "ERROR: leere Anfrage")
        return try {
            val r = YoutubeDL.getInstance().execute(req)
            JSONObject().put("code", r.exitCode).put("out", r.out ?: "").put("err", r.err ?: "")
        } catch (e: Throwable) {
            JSONObject().put("code", 1).put("out", "").put("err", e.message ?: e.toString())
        }
    }

    private fun procEvt(id: String, type: String, data: Any) {
        evt("proc", JSONObject().put("id", id).put("type", type).put("data", data))
    }

    /** Download: Zeilen live an yt.js melden (Fortschritt, Dateinamen). */
    private fun runYt(id: String, args: JSONArray) {
        ytInit.await(90, TimeUnit.SECONDS)
        val req = if (ytOk) ytRequest(args) else null
        if (req == null) { procEvt(id, "err", "ERROR: yt-dlp nicht verfügbar"); procEvt(id, "close", 1); return }
        var lines = 0
        var code: Int
        try {
            val r = YoutubeDL.getInstance().execute(req, id) { _, _, line ->
                lines++
                procEvt(id, "out", line + "\n")
            }
            if (lines == 0 && !r.out.isNullOrEmpty()) procEvt(id, "out", r.out)
            if (!r.err.isNullOrBlank()) procEvt(id, "err", r.err)
            code = r.exitCode
        } catch (e: Throwable) {
            procEvt(id, "err", e.message ?: e.toString())
            code = 1
        }
        procEvt(id, "close", code)
    }

    private fun ytUpdate(): JSONObject {
        ytInit.await(90, TimeUnit.SECONDS)
        return try {
            val st = YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
            JSONObject().put("ok", true).put("message", when (st?.toString()) {
                "DONE" -> "yt-dlp wurde aktualisiert"
                "ALREADY_UP_TO_DATE" -> "yt-dlp is up to date"
                else -> st?.toString() ?: ""
            }).put("version", YoutubeDL.getInstance().version(applicationContext) ?: JSONObject.NULL)
        } catch (e: Throwable) {
            JSONObject().put("ok", false).put("message", e.message ?: "Update fehlgeschlagen")
        }
    }

    private fun httpText(url: String): String? {
        if (!url.startsWith("https://")) return null
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) LumenPlayer")
            if (c.responseCode !in 200..299) { c.disconnect(); return null }
            val bytes = c.inputStream.use { ins ->
                val bo = ByteArrayOutputStream()
                val buf = ByteArray(32768)
                while (bo.size() < 8_000_000) { val n = ins.read(buf); if (n <= 0) break; bo.write(buf, 0, n) }
                bo.toByteArray()
            }
            c.disconnect()
            String(bytes, Charsets.UTF_8)
        } catch (e: Throwable) { null }
    }

    /* ------------------------------------------------------------------ Einstellungen & Protokoll */

    private fun prefs() = getSharedPreferences("lumen", MODE_PRIVATE)

    private fun settingsGet(): JSONObject {
        val d = JSONObject()
            .put("videoDir", Environment.DIRECTORY_MOVIES + "/Lumen Player")
            .put("audioDir", Environment.DIRECTORY_MUSIC + "/Lumen Player")
            .put("byChannel", true).put("videoQuality", "1080").put("videoFormat", "mp4").put("audioFormat", "mp3")
            .put("embedSubs", false).put("parallel", 2).put("watchQuality", "720").put("lang", "de")
        val saved = try { JSONObject(prefs().getString("settings", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
        saved.keys().forEach { k -> if (k != "videoDir" && k != "audioDir" && d.has(k)) d.put(k, saved.get(k)) }
        return d
    }

    private fun settingsSet(p: JSONObject): JSONObject {
        val cur = settingsGet()
        p.keys().forEach { k -> if (cur.has(k) && k != "videoDir" && k != "audioDir") cur.put(k, p.get(k)) }
        prefs().edit().putString("settings", cur.toString()).apply()
        return cur
    }

    private fun log(msg: String) {
        try {
            val f = File(filesDir, "lumen.log")
            if (f.length() > 1_000_000) f.renameTo(File(filesDir, "lumen.log.1"))
            f.appendText(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date()) + " " + msg.take(4000) + "\n")
        } catch (e: Throwable) { }
    }

    private fun readLog(): String {
        val f = File(filesDir, "lumen.log")
        if (!f.exists()) return "(Protokoll ist leer)"
        val t = f.readText()
        return if (t.length > 20000) t.takeLast(20000) else t
    }

    private fun openExternal(url: String) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) return
        main.post { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Throwable) { } }
    }

    @Suppress("DEPRECATION")
    private fun versionName(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (e: Throwable) { "" }
}
