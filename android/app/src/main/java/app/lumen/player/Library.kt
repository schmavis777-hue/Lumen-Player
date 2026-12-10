package app.lumen.player

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Musikbibliothek wie bei Samsung Music: alle Titel aus dem Android-Medienspeicher
 * (MediaStore). Alben, Interpreten und Ordner baut die Oberfläche daraus selbst.
 */
object Library {

    fun songs(ctx: Context): JSONArray {
        val out = JSONArray()
        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val cols = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.ARTIST_ID,
            MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.TRACK, MediaStore.Audio.Media.YEAR,
            MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.DATE_ADDED, "album_artist"
        )
        val sel = "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} >= 5000"
        val c = try {
            ctx.contentResolver.query(uri, cols, sel, null, "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE")
        } catch (e: Exception) {
            // ältere Geräte ohne album_artist-Spalte
            ctx.contentResolver.query(uri, cols.copyOf(cols.size - 1).requireNoNulls(), sel, null, "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE")
        } ?: return out
        c.use {
            val iAA = c.getColumnIndex("album_artist")
            fun s(i: Int) = if (i < 0 || c.isNull(i)) "" else c.getString(i) ?: ""
            fun unknown(x: String) = x.isBlank() || x == "<unknown>"
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = s(9)
                val artist = s(2).let { if (unknown(it)) "" else it }
                val albumArtist = s(iAA).let { if (unknown(it)) "" else it }
                val track = c.getInt(7)
                out.put(JSONObject()
                    .put("id", id)
                    .put("path", ContentUris.withAppendedId(uri, id).toString())
                    .put("title", s(1).ifBlank { name.substringBeforeLast('.') })
                    .put("artist", artist)
                    .put("albumArtist", albumArtist.ifBlank { artist })
                    .put("album", s(3).let { if (unknown(it)) "" else it })
                    .put("albumId", c.getLong(4))
                    .put("artistId", c.getLong(5))
                    .put("dur", c.getLong(6) / 1000.0)
                    .put("track", if (track >= 1000) track % 1000 else track)
                    .put("disc", if (track >= 1000) track / 1000 else 1)
                    .put("year", c.getInt(8))
                    .put("fname", name)
                    .put("size", c.getLong(10))
                    .put("mime", s(11))
                    .put("folder", s(12).trimEnd('/'))
                    .put("added", c.getLong(13)))
            }
        }
        return out
    }
}
