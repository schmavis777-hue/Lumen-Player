package app.lumen.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Wiedergabe-Dienst wie bei Samsung Music:
 *  - Steuerung auf dem Sperrbildschirm und in der Benachrichtigung (Cover, Titel, Zeitleiste)
 *  - Kopfhörer- und Bluetooth-Tasten, Pause beim Abziehen der Kopfhörer
 *  - hält die App im Hintergrund am Leben, damit Musik weiterläuft
 * Abgespielt wird weiter in der Lumen-Oberfläche; der Dienst meldet nur Tasten zurück.
 */
class PlaybackService : Service() {

    companion object {
        private const val CH = "lumen_playback"
        private const val NID = 4711
        @Volatile var instance: PlaybackService? = null
        /** Tasten (play, pause, next, prev, seek, stop) an die Oberfläche weitergeben */
        @Volatile var listener: ((String, Long) -> Unit)? = null
        @Volatile private var last: JSONObject? = null

        fun update(ctx: Context, st: JSONObject) {
            last = st
            val i = instance
            if (i != null) i.main.post { i.apply(st) }
            else if (st.optString("state") == "playing") {
                try { ctx.startForegroundService(Intent(ctx, PlaybackService::class.java)) } catch (e: Throwable) { }
            }
        }

        fun stop() {
            last = null
            instance?.let { s -> s.main.post { s.shutdown() } }
        }
    }

    val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var session: MediaSession
    private var artUrl = ""
    private var art: Bitmap? = null
    private var foreground = false

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) listener?.invoke("pause", 0)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(NotificationChannel(CH, "Wiedergabe", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Steuerung der Musik auf dem Sperrbildschirm und in der Benachrichtigung"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
        }
        session = MediaSession(this, "Lumen Player").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { listener?.invoke("play", 0) }
                override fun onPause() { listener?.invoke("pause", 0) }
                override fun onSkipToNext() { listener?.invoke("next", 0) }
                override fun onSkipToPrevious() { listener?.invoke("prev", 0) }
                override fun onSeekTo(pos: Long) { listener?.invoke("seek", pos) }
                override fun onStop() { listener?.invoke("stop", 0) }
            })
            setSessionActivity(openApp())
            isActive = true
        }
        val f = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(noisy, f)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "play", "pause", "next", "prev" -> listener?.invoke(intent.action!!, 0)
            "close" -> { listener?.invoke("stop", 0); shutdown(); return START_NOT_STICKY }
        }
        val st = last
        if (st != null) apply(st)
        else if (!foreground) {
            // Ohne Daten sofort wieder beenden (Android verlangt trotzdem kurz eine Benachrichtigung)
            startFg(Notification.Builder(this, CH).setSmallIcon(R.drawable.ic_stat_lumen).setContentTitle("Lumen Player").build())
            shutdown()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // App aus den letzten Apps gewischt: Wiedergabe endet mit ihr
        listener?.invoke("stop", 0)
        shutdown()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        instance = null
        try { unregisterReceiver(noisy) } catch (e: Throwable) { }
        session.isActive = false
        session.release()
        io.shutdownNow()
        super.onDestroy()
    }

    fun shutdown() {
        foreground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun action(name: String, icon: Int, label: String): Notification.Action {
        val pi = PendingIntent.getService(this, name.hashCode(), Intent(this, PlaybackService::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi).build()
    }

    private fun startFg(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NID, n)
        foreground = true
    }

    fun apply(st: JSONObject) {
        val playing = st.optString("state") == "playing"
        val title = st.optString("title").ifBlank { "Lumen Player" }
        val artist = st.optString("artist")
        val album = st.optString("album")
        val durMs = (st.optDouble("dur", 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0) * 1000
        val posMs = (st.optDouble("pos", 0.0).takeIf { it.isFinite() } ?: 0.0) * 1000
        val rate = st.optDouble("rate", 1.0).toFloat()

        // Cover nachladen (lokaler Lumen-Server oder YouTube-Vorschaubild)
        val url = st.optString("art")
        if (url != artUrl) {
            artUrl = url; art = null
            if (url.startsWith("http")) io.execute {
                val b = loadBitmap(url)
                main.post { if (artUrl == url && b != null) { art = b; last?.let { apply(it) } } }
            }
        }

        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durMs.toLong())
            .apply { art?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
            .build())
        var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (durMs > 0) actions = actions or PlaybackState.ACTION_SEEK_TO
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(actions)
            .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, posMs.toLong(),
                if (playing) rate else 0f, SystemClock.elapsedRealtime())
            .build())

        val n = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat_lumen)
            .setContentTitle(title)
            .setContentText(listOf(artist, album).filter { it.isNotBlank() }.joinToString(" · "))
            .setLargeIcon(art)
            .setContentIntent(openApp())
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .addAction(action("prev", R.drawable.ic_n_prev, "Zurück"))
            .addAction(if (playing) action("pause", R.drawable.ic_n_pause, "Pause") else action("play", R.drawable.ic_n_play, "Abspielen"))
            .addAction(action("next", R.drawable.ic_n_next, "Weiter"))
            .addAction(action("close", R.drawable.ic_n_close, "Schliessen"))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
        startFg(n)
    }

    private fun loadBitmap(url: String): Bitmap? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000
        val bytes = c.inputStream.use { it.readBytes() }
        c.disconnect()
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / sample > 768) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (e: Throwable) { null }
}
