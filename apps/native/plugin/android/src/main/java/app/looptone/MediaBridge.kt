// Between the page's player and Android's media controls. The page tells Android what plays
// (window.LooptoneAndroid.update); the notification and lock screen buttons, and unplugged
// headphones, reach the page's player through window.looptoneMedia (apps/ui/src/player/androidMedia.ts).
// The page also says when it shows, which ends the splash screen (Splash.kt).
package app.looptone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

object MediaBridge {
    private val main = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var context: Context? = null
    private var pendingAction: Triple<String, String?, Long>? = null

    /** Called once the app's webview exists: from then on its pages can reach Android. */
    fun attach(view: WebView) {
        webView = view
        context = view.context.applicationContext
        view.addJavascriptInterface(PageSide(), "LooptoneAndroid")
        val pending = pendingAction
        pendingAction = null
        if (pending != null && System.currentTimeMillis() - pending.third < ACTION_TTL_MS) {
            deliver(pending.first, pending.second, ACTION_RETRIES)
        }
    }

    /** Hand a media control or selected catalog item to the page's player. */
    fun send(action: String, mediaId: String? = null) {
        main.post {
            if (webView == null) {
                pendingAction = Triple(action, mediaId, System.currentTimeMillis())
            } else {
                deliver(action, mediaId, ACTION_RETRIES)
            }
        }
    }

    private fun deliver(action: String, mediaId: String?, retries: Int) {
        val view = webView ?: return
        val args = listOfNotNull(JSONObject.quote(action), mediaId?.let { JSONObject.quote(it) })
            .joinToString(",")
        val script =
            "(function(){if(typeof window.looptoneMedia!=='function')return false;" +
                "window.looptoneMedia($args);return true;})()"
        view.evaluateJavascript(script) { result ->
            if (result != "true" && retries > 0) {
                main.postDelayed({ deliver(action, mediaId, retries - 1) }, ACTION_RETRY_MS)
            }
        }
    }

    /** What the page calls. Its methods run on a background thread of the webview's. */
    private class PageSide {
        /** The page's first screen is there: the splash screen may go. */
        @JavascriptInterface
        fun shown() {
            main.post { Splash.end() }
        }

        @JavascriptInterface
        fun update(json: String) {
            val state = JSONObject(json)
            val context = context ?: return
            main.post {
                if (!state.optBoolean("hasTrack")) {
                    PlaybackService.stop(context)
                    return@post
                }
                PlaybackService.show(
                    context,
                    NowPlaying(
                        id = state.optString("id"),
                        title = state.optString("title"),
                        artist = state.optString("artist"),
                        album = state.optString("album"),
                        artworkUrl = state.optString("artworkUrl"),
                        durationMs = state.optLong("durationMs"),
                        positionMs = state.optLong("positionMs"),
                        playing = state.optBoolean("playing"),
                    ),
                )
            }

            private const val ACTION_RETRIES = 20
            private const val ACTION_RETRY_MS = 250L
            private const val ACTION_TTL_MS = 15_000L
        }
    }
}
