package app.lumen.player

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Lokaler HTTP-Zwischenserver für YouTube-Streams.
 * YouTube blockt grosse oder offene Bereichsanfragen. Wie yt-dlp holt dieser Server
 * die Daten deshalb in Stücken von höchstens 10 MB und gibt sie an VLC weiter.
 * Läuft nur auf 127.0.0.1.
 */
class RangeProxy {
    private class Entry(val url: String, val headers: Map<String, String>, val chunk: Long) {
        @Volatile var size: Long = -1
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    private var server: ServerSocket? = null
    var port = 0
        private set

    fun start() {
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        port = s.localPort
        thread(isDaemon = true, name = "lumen-proxy") {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { break }
                thread(isDaemon = true, name = "lumen-proxy-conn") { handle(c) }
            }
        }
    }

    fun stop() {
        try { server?.close() } catch (e: IOException) { }
    }

    fun register(url: String, headers: Map<String, String>, chunk: Long): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        val e = Entry(url, headers, if (chunk in 1_048_576L..10_485_760L) chunk else 10_485_760L)
        Regex("[?&]clen=(\\d+)").find(url)?.let { e.size = it.groupValues[1].toLong() }
        entries[token] = e
        if (entries.size > 300) entries.keys.firstOrNull()?.let { entries.remove(it) }
        return "http://127.0.0.1:$port/p/$token"
    }

    /** Für den Verbindungstest: liest die ersten ~200 KB. */
    fun test(localUrl: String): Boolean {
        val token = localUrl.substringAfter("/p/", "").substringBefore("?")
        val e = entries[token] ?: return false
        return try {
            val c = fetch(e, 0, 199_999)
            var n = 0
            c.inputStream.use { ins ->
                val buf = ByteArray(32768)
                while (true) { val r = ins.read(buf); if (r <= 0) break; n += r }
            }
            c.disconnect()
            n > 100_000
        } catch (ex: Exception) { false }
    }

    private fun handle(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 60_000
            val input = BufferedInputStream(sock.getInputStream())
            val out = BufferedOutputStream(sock.getOutputStream(), 65536)
            val requestLine = readLine(input) ?: return
            var range: String? = null
            while (true) {
                val l = readLine(input) ?: break
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0 && l.substring(0, i).trim().equals("range", ignoreCase = true)) range = l.substring(i + 1).trim()
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val head = parts[0].equals("HEAD", ignoreCase = true)
            val token = parts[1].removePrefix("/p/").substringBefore("?")
            val e = entries[token]
            if (e == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val m = range?.let { Regex("bytes=(\\d*)-(\\d*)").find(it) }
            val start = m?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val endReq = m?.groupValues?.get(2)?.toLongOrNull()
            try {
                var first: HttpURLConnection? = null
                if (e.size < 0) {
                    first = fetch(e, start, start + e.chunk - 1)
                    first.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()?.let { e.size = it }
                }
                val size = e.size
                if (size >= 0 && start >= size) {
                    out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    first?.disconnect()
                    return
                }
                val end: Long = when {
                    endReq != null -> if (size >= 0) minOf(endReq, size - 1) else endReq
                    size >= 0 -> size - 1
                    else -> -1L
                }
                val sb = StringBuilder()
                if (size >= 0) {
                    sb.append(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                    sb.append("Content-Length: ").append(end - start + 1).append("\r\n")
                    if (range != null) sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n")
                } else {
                    sb.append("HTTP/1.1 200 OK\r\n")
                }
                sb.append("Accept-Ranges: bytes\r\nContent-Type: application/octet-stream\r\nConnection: close\r\n\r\n")
                out.write(sb.toString().toByteArray())
                out.flush()
                if (head) { first?.disconnect(); return }

                var pos = start
                val buf = ByteArray(65536)
                while (end < 0 || pos <= end) {
                    val b = if (end < 0) pos + e.chunk - 1 else minOf(end, pos + e.chunk - 1)
                    val conn = first ?: fetch(e, pos, b)
                    first = null
                    var got = 0L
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
                    conn.disconnect()
                    if (got == 0L) break
                    pos += got
                    if (end < 0 && got < b - (pos - got) + 1) break
                }
                out.flush()
            } catch (ex: Exception) {
                // Verbindung vom Player beendet (Spulen, Stopp) – kein Fehler
            }
        }
    }

    private fun fetch(e: Entry, a: Long, b: Long): HttpURLConnection {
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
