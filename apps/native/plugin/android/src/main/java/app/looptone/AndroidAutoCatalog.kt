package app.looptone

import android.net.Uri
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.util.Log
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Reads the same library APIs the UI uses, so Android Auto always sees the synced playlist order. */
internal object AndroidAutoCatalog {
    const val SERVER = "http://127.0.0.1:4517"
    const val ROOT = "root"

    fun children(parentId: String): List<MediaBrowserCompat.MediaItem> {
        if (parentId == ROOT) return categories()
        return try {
            when {
                parentId == "root:playlists" -> playlists()
                parentId == "root:liked" -> tracks("liked", "/api/likes", "saved")
                parentId == "root:downloads" -> tracks("downloaded", "/api/downloads", "download")
                parentId == "root:local" -> tracks("local", "/api/local", "local")
                parentId == "root:recent" -> tracks("recent", "/api/recent?limit=100", "track")
                parentId.startsWith("playlist:") -> playlistTracks(parentId)
                else -> emptyList()
            }
        } catch (e: Exception) {
            Log.e("Looptone", "Could not load Android Auto library node $parentId", e)
            emptyList()
        }
    }

    private fun categories(): List<MediaBrowserCompat.MediaItem> = listOf(
        browsable("root:playlists", "Playlists"),
        browsable("root:liked", "Liked songs"),
        browsable("root:downloads", "Downloaded"),
        browsable("root:local", "Local files"),
        browsable("root:recent", "Recently played"),
    )

    private fun playlists(): List<MediaBrowserCompat.MediaItem> {
        val playlists = array("/api/playlists")
        return (0 until playlists.length()).map { index ->
            val playlist = playlists.getJSONObject(index)
            browsable("playlist:${playlist.getString("id")}", playlist.getString("name"))
        }
    }

    private fun playlistTracks(parentId: String): List<MediaBrowserCompat.MediaItem> {
        val id = parentId.removePrefix("playlist:")
        val playlist = objectAt("/api/playlists/${Uri.encode(id)}")
        val tracks = playlist.getJSONArray("tracks")
        return (0 until tracks.length()).map { index ->
            playable(
                "playlist:${playlist.getString("id")}",
                index,
                tracks.getJSONObject(index).getJSONObject("track"),
            )
        }
    }

    private fun tracks(
        collection: String,
        path: String,
        shape: String,
    ): List<MediaBrowserCompat.MediaItem> {
        val result = when (shape) {
            "local" -> objectAt(path).getJSONArray("tracks")
            else -> array(path)
        }
        return (0 until result.length()).map { index ->
            val entry = result.getJSONObject(index)
            val track = if (shape == "track") entry else entry.getJSONObject("track")
            playable(collection, index, track)
        }
    }

    private fun array(path: String): JSONArray = JSONArray(response(path))

    private fun objectAt(path: String): JSONObject = JSONObject(response(path))

    private fun response(path: String): String {
        val connection = URL("$SERVER$path").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 10_000
            connection.requestMethod = "GET"
            CookieManager.getInstance().getCookie("$SERVER/")?.let {
                connection.setRequestProperty("Cookie", it)
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IllegalStateException("GET $path answered HTTP $status")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun browsable(id: String, title: String): MediaBrowserCompat.MediaItem =
        MediaBrowserCompat.MediaItem(
            MediaDescriptionCompat.Builder().setMediaId(id).setTitle(title).build(),
            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE,
        )

    private fun playable(
        collection: String,
        index: Int,
        track: JSONObject,
    ): MediaBrowserCompat.MediaItem {
        val artists = track.optJSONArray("artists")
        val artist = (0 until (artists?.length() ?: 0))
            .mapNotNull { artists?.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
            .joinToString(", ")
        val artwork = track.optString("artworkUrl").takeIf { it.startsWith("https://") }
        val description = MediaDescriptionCompat.Builder()
            .setMediaId("queue|$collection|$index|${track.getString("id")}")
            .setTitle(track.getString("title"))
            .setSubtitle(artist)
            .apply { artwork?.let { setIconUri(Uri.parse(it)) } }
            .build()
        return MediaBrowserCompat.MediaItem(description, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)
    }
}
