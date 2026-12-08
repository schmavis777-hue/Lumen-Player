package app.lumen.player

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.util.Rational
import android.view.TextureView
import android.view.View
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
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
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
 * Oberfläche: dieselbe HTML-Oberfläche wie am PC (WebView, durchsichtig).
 * Wiedergabe: libVLC zeichnet das Video in eine Fläche unter der WebView.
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
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var libVLC: LibVLC
    private lateinit var player: MediaPlayer

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private val ytInit = CountDownLatch(1)
    @Volatile private var ytOk = false
    private val proxy = RangeProxy()
    private val remotes = HashMap<String, JSONObject>()
    private val DEFER = Any()

    private var pfd: ParcelFileDescriptor? = null
    private var jsReady = false
    private val pendingOpen = JSONArray()
    private var pendingShare: String? = null
    private var pickId = 0
    private var night = false
    private var metaSent = false
    private var videoW = 0
    private var videoH = 0
    private var lastTime = 0L
    private var fullscreen = false
    private var videoVisible = false

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val id = pickId
        io.execute { reply(id, JSONArray().also { arr -> uris.forEach { u -> keepPermission(u); entryFor(u)?.let { arr.put(it) } } }) }
    }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val id = pickId
        io.execute { reply(id, if (uri == null) JSONArray() else walkTree(uri)) }
    }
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

        videoLayout = VLCVideoLayout(this)
        videoLayout.setBackgroundColor(Color.BLACK)
        videoLayout.visibility = View.INVISIBLE
        root.addView(videoLayout, FrameLayout.LayoutParams(1, 1))

        web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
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

        libVLC = LibVLC(this, arrayListOf("--audio-time-stretch", "--http-reconnect", "--no-stats"))
        player = MediaPlayer(libVLC)
        player.attachViews(videoLayout, null, true, true)
        player.setEventListener { ev -> onPlayerEvent(ev) }

        proxy.start()
        io.execute {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                ytOk = true
            } catch (e: Throwable) {
                Log.e(TAG, "yt-dlp konnte nicht starten", e)
                log("[start] yt-dlp Fehler: " + e.message)
            } finally {
                ytInit.countDown()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.__lumenBack&&window.__lumenBack())?'1':'0'") { r ->
                    if (r?.contains("1") != true) moveTaskToBack(true)
                }
            }
        })

        handleIntent(intent)
        web.loadUrl("file:///android_asset/app/index.html")
        log("[start] Lumen Android " + versionName())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        try { player.stop(); player.detachViews(); player.release(); libVLC.release() } catch (e: Throwable) { }
        try { pfd?.close() } catch (e: Throwable) { }
        proxy.stop()
        web.destroy()
        super.onDestroy()
    }

    // Beim Verlassen der App läuft ein Video im Bild-im-Bild-Fenster weiter
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (player.isPlaying && videoW > 0) enterPip()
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
        fun registerRemote(json: String): String = doRegisterRemote(JSONObject(json))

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
            JSONObject().put("ffmpeg", true).put("ytdlp", ytOk).put("deno", false).put("android", true).put("version", versionName())
        }
        "pickFiles" -> { pickId = id; main.post { pickFiles.launch(arrayOf("*/*")) }; DEFER }
        "pickFolder" -> { pickId = id; main.post { pickFolder.launch(null) }; DEFER }
        "pickSub" -> { pickId = id; main.post { pickSub.launch(arrayOf("*/*")) }; DEFER }
        "expand" -> expand(a.optJSONArray(0) ?: JSONArray())
        "prepare" -> prepare(a.optString(0))
        "snapshot" -> { snapshot(id, a.optString(0, "Lumen.png")); DEFER }
        "toast" -> { val m = a.optString(0); main.post { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }; true }
        "openExternal" -> { openExternal(a.optString(0)); true }
        "settingsGet" -> settingsGet()
        "settingsSet" -> settingsSet(a.optJSONObject(0) ?: JSONObject())
        "ytExec" -> ytExec(a.optJSONArray(0) ?: JSONArray())
        "ytVersion" -> { ytInit.await(90, TimeUnit.SECONDS); try { YoutubeDL.getInstance().version(applicationContext) } catch (e: Throwable) { null } }
        "ytUpdate" -> ytUpdate()
        "httpText" -> httpText(a.optString(0))
        "publish" -> publish(a.optJSONArray(0) ?: JSONArray(), a.optString(1), a.optString(2))
        "testRemote" -> testRemote(a.optString(0))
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

    /* ------------------------------------------------------------------ Wiedergabe (libVLC) */

    private fun playerCmd(cmd: String, o: JSONObject) {
        when (cmd) {
            "load" -> load(o.optString("url"))
            "play" -> player.play()
            "pause" -> player.pause()
            "stop" -> { player.stop(); closeFd(); metaSent = false; videoW = 0; videoH = 0; updateVideoVisibility() }
            "seek" -> player.setTime((o.optDouble("t", 0.0) * 1000).toLong())
            "rate" -> player.setRate(o.optDouble("r", 1.0).toFloat())
            "track" -> {
                val tid = o.optInt("id", -1)
                if (o.optString("kind") == "audio") player.setAudioTrack(tid) else player.setSpuTrack(tid)
            }
            "fx" -> applyFx(o)
            "fit" -> player.setVideoScale(when (o.optString("fit")) {
                "cover" -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
                "fill" -> MediaPlayer.ScaleType.SURFACE_FILL
                else -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
            })
            "rect" -> placeVideo(o)
            "fullscreen" -> setFullscreen(o.optBoolean("on"))
            "pip" -> enterPip()
            "theme" -> setTheme(o.optString("color", "#09090b"))
            "keepOn" -> if (o.optBoolean("on")) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun closeFd() {
        try { pfd?.close() } catch (e: Throwable) { }
        pfd = null
    }

    private fun load(url: String) {
        player.stop()
        closeFd()
        metaSent = false; videoW = 0; videoH = 0
        val media: Media = when {
            url.startsWith("native:") -> {
                val uri = Uri.parse(url.removePrefix("native:"))
                if (uri.scheme == "content") {
                    val fd = contentResolver.openFileDescriptor(uri, "r") ?: run { evt("pl", JSONObject().put("type", "error")); return }
                    pfd = fd
                    Media(libVLC, fd.fileDescriptor)
                } else Media(libVLC, uri)
            }
            url.startsWith("lumen-remote:") -> {
                val r = synchronized(remotes) { remotes[url.removePrefix("lumen-remote:").substringBefore("?")] }
                    ?: run { evt("pl", JSONObject().put("type", "error")); return }
                val inputs = r.getJSONArray("inputs")
                val first = inputs.getJSONObject(0)
                val m = Media(libVLC, Uri.parse(first.getString("url")))
                if (inputs.length() > 1) m.addOption(":input-slave=" + inputs.getJSONObject(1).getString("url"))
                first.optString("ua").takeIf { it.isNotEmpty() }?.let { m.addOption(":http-user-agent=$it") }
                first.optString("ref").takeIf { it.isNotEmpty() }?.let { m.addOption(":http-referrer=$it") }
                m
            }
            else -> Media(libVLC, Uri.parse(url))
        }
        media.setHWDecoderEnabled(true, false)
        media.addOption(":network-caching=1500")
        if (night) media.addOption(":audio-filter=compressor")
        player.setMedia(media)
        media.release()
    }

    private fun onPlayerEvent(ev: MediaPlayer.Event) {
        when (ev.type) {
            MediaPlayer.Event.Opening -> evt("pl", JSONObject().put("type", "opening"))
            MediaPlayer.Event.Playing -> {
                evt("pl", JSONObject().put("type", "playing"))
                if (!metaSent) main.postDelayed({ sendMeta() }, 450)
            }
            MediaPlayer.Event.Paused -> evt("pl", JSONObject().put("type", "paused"))
            MediaPlayer.Event.EndReached -> evt("pl", JSONObject().put("type", "ended"))
            MediaPlayer.Event.EncounteredError -> evt("pl", JSONObject().put("type", "error"))
            MediaPlayer.Event.Buffering -> evt("pl", JSONObject().put("type", "buffering").put("p", ev.buffering.toDouble()))
            MediaPlayer.Event.Vout -> if (ev.voutCount > 0) main.postDelayed({ sendMeta() }, 150)
            MediaPlayer.Event.TimeChanged -> {
                val now = System.currentTimeMillis()
                if (now - lastTime > 200) {
                    lastTime = now
                    evt("pl", JSONObject().put("type", "time").put("t", ev.timeChanged).put("len", player.length))
                }
            }
        }
    }

    private fun sendMeta() {
        var w = 0
        var h = 0
        val vt = try { player.currentVideoTrack } catch (e: Throwable) { null }
        if (vt != null && vt.width > 0) {
            w = vt.width; h = vt.height
            if (vt.sarNum > 0 && vt.sarDen > 0 && vt.sarNum != vt.sarDen) w = (w.toLong() * vt.sarNum / vt.sarDen).toInt()
        }
        if (metaSent && w == videoW && h == videoH) return
        videoW = w; videoH = h; metaSent = true
        evt("pl", JSONObject().put("type", "meta").put("w", w).put("h", h).put("len", player.length))
        updateVideoVisibility()
    }

    private fun applyFx(o: JSONObject) {
        night = o.optBoolean("night", night)
        val vol = o.optDouble("vol", 1.0)
        player.setVolume((vol * 100).toInt().coerceIn(0, 200))
        val eq = o.optJSONArray("eq")
        val pre = o.optDouble("pre", 0.0)
        if (eq == null) return
        var flat = pre == 0.0
        val ours = doubleArrayOf(32.0, 64.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
        val gains = DoubleArray(10) { eq.optDouble(it, 0.0).also { g -> if (g != 0.0) flat = false } }
        if (flat) { player.setEqualizer(null); return }
        val e = MediaPlayer.Equalizer.create()
        e.setPreAmp(pre.toFloat())
        for (b in 0 until MediaPlayer.Equalizer.getBandCount()) {
            val f = MediaPlayer.Equalizer.getBandFrequency(b).toDouble()
            // nächstliegendes Lumen-Band auf logarithmischer Skala
            var best = 0
            for (i in ours.indices) if (Math.abs(Math.log(ours[i] / f)) < Math.abs(Math.log(ours[best] / f))) best = i
            e.setAmp(b, gains[best].toFloat())
        }
        player.setEqualizer(e)
    }

    private fun placeVideo(o: JSONObject) {
        val d = resources.displayMetrics.density
        val lp = FrameLayout.LayoutParams(
            Math.max(1, (o.optDouble("w") * d).toInt()),
            Math.max(1, (o.optDouble("h") * d).toInt())
        )
        lp.leftMargin = (o.optDouble("x") * d).toInt()
        lp.topMargin = (o.optDouble("y") * d).toInt()
        videoLayout.layoutParams = lp
        videoVisible = o.optBoolean("visible")
        updateVideoVisibility()
    }

    private fun updateVideoVisibility() {
        videoLayout.visibility = if (videoVisible || isInPictureInPictureMode) View.VISIBLE else View.INVISIBLE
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
            videoLayout.visibility = View.VISIBLE
        } catch (e: Throwable) { Log.w(TAG, "PiP", e) }
    }

    private fun setTheme(color: String) {
        try {
            val c = Color.parseColor(color)
            root.setBackgroundColor(c)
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

    private fun findTexture(v: View): TextureView? {
        if (v is TextureView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findTexture(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun snapshot(id: Int, name: String) {
        main.post {
            val bmp = findTexture(videoLayout)?.bitmap
            if (bmp == null) { reply(id, null); return@post }
            io.execute {
                val uri = saveToStore(null, bmp, name.replace(Regex("[\\\\/:*?\"<>|]"), "_"),
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_PICTURES + "/Lumen Player", "image/png")
                reply(id, if (uri != null) Environment.DIRECTORY_PICTURES + "/Lumen Player/" + name else null)
            }
        }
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
        if (Regex("\\.(ass|ssa)$", RegexOption.IGNORE_CASE).containsMatchIn(name)) {
            // ASS/SSA zeichnet VLC selbst – als Zusatzspur einhängen
            val f = File(cacheDir, "sub-" + System.currentTimeMillis() + "-" + name.replace(Regex("[^\\w.-]"), "_"))
            f.writeBytes(bytes)
            main.post { player.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(f), true) }
            return JSONObject().put("name", name).put("slave", true)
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

    /** Analysiert eine Datei mit libVLC: Dauer, Bild, Ton- und Untertitelspuren, Cover. */
    private fun prepare(u: String): JSONObject {
        val uri = Uri.parse(u)
        val fd = try { contentResolver.openFileDescriptor(uri, "r") } catch (e: Throwable) { null }
            ?: return JSONObject().put("ok", false).put("error", "Die Datei konnte nicht geöffnet werden.")
        try {
            val m = Media(libVLC, fd.fileDescriptor)
            m.parse(IMedia.Parse.ParseLocal or IMedia.Parse.FetchLocal)
            val audio = JSONArray()
            val subs = JSONArray()
            var w = 0; var h = 0; var fps = 0.0; var vcodec = ""; var acodec = ""; var hasVideo = false
            for (i in 0 until m.trackCount) {
                val t = m.getTrack(i) ?: continue
                when (t.type) {
                    IMedia.Track.Type.Video -> if (!hasVideo) {
                        val v = t as IMedia.VideoTrack
                        hasVideo = true
                        w = v.width; h = v.height
                        if (v.sarNum > 0 && v.sarDen > 0 && v.sarNum != v.sarDen) w = (w.toLong() * v.sarNum / v.sarDen).toInt()
                        if (v.frameRateDen > 0) fps = Math.round(v.frameRateNum.toDouble() / v.frameRateDen * 100) / 100.0
                        vcodec = t.codec ?: ""
                    }
                    IMedia.Track.Type.Audio -> {
                        val a = t as IMedia.AudioTrack
                        if (acodec.isEmpty()) acodec = t.codec ?: ""
                        audio.put(JSONObject().put("i", audio.length()).put("vid", t.id).put("codec", (t.codec ?: "").lowercase())
                            .put("ch", a.channels).put("lang", (t.language ?: "").lowercase()).put("title", t.description ?: ""))
                    }
                    IMedia.Track.Type.Text -> subs.put(JSONObject().put("i", subs.length()).put("vid", t.id).put("codec", (t.codec ?: "").lowercase())
                        .put("lang", (t.language ?: "").lowercase()).put("title", t.description ?: "").put("text", true))
                }
            }
            val fname = entryFor(uri)?.optString("fname") ?: ""
            fun meta(k: Int): String = (m.getMeta(k) ?: "").let { if (it == fname || it == fname.substringBeforeLast('.')) "" else it }
            var cover: String? = null
            m.getMeta(IMedia.Meta.ArtworkURL)?.let { art ->
                try {
                    val f = File(Uri.parse(art).path ?: "")
                    if (f.exists() && f.length() < 3_000_000) cover = "data:image/jpeg;base64," + Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
                } catch (e: Throwable) { }
            }
            val res = JSONObject()
                .put("ok", true).put("direct", true).put("url", "native:$u")
                .put("duration", m.duration / 1000.0).put("hasVideo", hasVideo).put("width", w).put("height", h).put("fps", fps)
                .put("vcodec", vcodec.lowercase()).put("acodec", acodec.lowercase()).put("channels", if (audio.length() > 0) audio.getJSONObject(0).optInt("ch") else 0)
                .put("container", fname.substringAfterLast('.', "").uppercase()).put("bitrate", 0).put("canCopy", false)
                .put("vi", 0).put("audio", audio).put("subs", subs)
                .put("title", meta(IMedia.Meta.Title)).put("artist", meta(IMedia.Meta.Artist)).put("album", meta(IMedia.Meta.Album))
                .put("cover", cover ?: JSONObject.NULL).put("thumb", JSONObject.NULL)
            m.release()
            return res
        } finally {
            try { fd.close() } catch (e: Throwable) { }
        }
    }

    /** Legt eine Datei oder ein Bild in der Mediathek ab (Filme, Musik, Bilder). */
    private fun saveToStore(src: File?, bmp: Bitmap?, name: String, collection: Uri, relPath: String, mime: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values) ?: return null
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                if (bmp != null) bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                else src?.inputStream()?.use { it.copyTo(out, 1 shl 16) }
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
            val uri = saveToStore(f, null, f.name, collection, dir, mime)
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

    private fun doRegisterRemote(o: JSONObject): String {
        val token = java.util.UUID.randomUUID().toString().replace("-", "")
        val src = o.optJSONArray("inputs") ?: JSONArray()
        val inputs = JSONArray()
        for (i in 0 until src.length()) {
            val inp = src.getJSONObject(i)
            val h = inp.optJSONObject("headers") ?: JSONObject()
            val headers = HashMap<String, String>()
            h.keys().forEach { k -> headers[k] = h.optString(k) }
            val url = inp.optString("url")
            if (inp.optBoolean("direct")) {
                inputs.put(JSONObject().put("url", proxy.register(url, headers, inp.optLong("chunk", 0))))
            } else {
                inputs.put(JSONObject().put("url", url).put("ua", headers["User-Agent"] ?: "").put("ref", headers["Referer"] ?: ""))
            }
        }
        synchronized(remotes) {
            remotes[token] = JSONObject().put("inputs", inputs).put("live", o.optBoolean("live"))
            if (remotes.size > 100) remotes.keys.firstOrNull()?.let { remotes.remove(it) }
        }
        return token
    }

    private fun testRemote(stream: String): Boolean {
        val r = synchronized(remotes) { remotes[stream.removePrefix("lumen-remote:").substringBefore("?")] } ?: return false
        val first = r.getJSONArray("inputs").getJSONObject(0).getString("url")
        return if (first.startsWith("http://127.0.0.1")) proxy.test(first) else true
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
