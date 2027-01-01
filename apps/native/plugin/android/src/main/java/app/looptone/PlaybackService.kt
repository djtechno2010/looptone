// The media browser for Android Auto and the media session for Android's notification, lock screen
// and car controls. Playback itself remains in the page's player; controls travel through MediaBridge.
package app.looptone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaBrowserServiceCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import android.webkit.CookieManager
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** What the page last said about the song: MediaBridge.update. */
data class NowPlaying(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val artworkUrl: String,
    val durationMs: Long,
    val positionMs: Long,
    val playing: Boolean,
)

class PlaybackService : MediaBrowserServiceCompat() {
    companion object {
        private const val CHANNEL = "playback"
        private const val NOTIFICATION = 1
        private const val ACTION = "app.looptone.ACTION"
        private const val BROWSER_REFRESH_MS = 30_000L

        /** Show `now` in the notification, starting the service if it isn't running. */
        fun show(context: Context, now: NowPlaying) {
            latest = now
            current?.let {
                it.refresh()
                return
            }
            if (!now.playing) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
            } catch (e: IllegalStateException) {
                android.util.Log.w("Looptone", "Could not start playback foreground service", e)
            }
        }

        /** Stop the playback notification and release playback-only resources. */
        fun stop(context: Context) {
            latest = null
            current?.let {
                it.refresh()
                return
            }
            context.stopService(Intent(context, PlaybackService::class.java))
        }

        @Volatile
        private var latest: NowPlaying? = null

        /** The running browser service, if any. Touched on the main thread only. */
        private var current: PlaybackService? = null
    }

    private lateinit var session: MediaSessionCompat
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var artwork: Pair<String, Bitmap?>? = null
    private val main = Handler(Looper.getMainLooper())
    private val loadedParents = ConcurrentHashMap.newKeySet<String>()
    private val refreshBrowser = object : Runnable {
        override fun run() {
            loadedParents.forEach(::notifyChildrenChanged)
            main.postDelayed(this, BROWSER_REFRESH_MS)
        }
    }

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (latest?.playing == true) MediaBridge.send("pause")
        }
    }

    override fun onCreate() {
        super.onCreate()
        current = this
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW),
            )
        }
        session = MediaSessionCompat(this, "Looptone").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = MediaBridge.send("play")
                override fun onPause() = MediaBridge.send("pause")
                override fun onSkipToNext() = MediaBridge.send("next")
                override fun onSkipToPrevious() = MediaBridge.send("previous")
                override fun onPlayFromMediaId(mediaId: String, extras: Bundle?) =
                    MediaBridge.send("playMediaId", mediaId)
            })
            isActive = true
        }
        sessionToken = session.sessionToken
        ContextCompat.registerReceiver(
            this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        main.postDelayed(refreshBrowser, BROWSER_REFRESH_MS)
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?,
    ): BrowserRoot = BrowserRoot(AndroidAutoCatalog.ROOT, null)

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>,
    ) = loadChildren(parentId, result, null)

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>,
        options: Bundle,
    ) = loadChildren(parentId, result, options)

    private fun loadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>,
        options: Bundle?,
    ) {
        loadedParents.add(parentId)
        result.detach()
        Thread({
            val all = AndroidAutoCatalog.children(this, parentId)
            val children = if (options == null) all else {
                val page = options.getInt(MediaBrowserCompat.EXTRA_PAGE, 0).coerceAtLeast(0)
                val size = options.getInt(MediaBrowserCompat.EXTRA_PAGE_SIZE, 100).coerceIn(1, 100)
                val start = (page.toLong() * size).coerceAtMost(all.size.toLong()).toInt()
                all.drop(start).take(size)
            }
            result.sendResult(children.toMutableList())
        }, "looptone-media-catalog").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra(ACTION)?.let { MediaBridge.send(it) }
        refresh()
        return START_NOT_STICKY
    }

    /** Show what `latest` says. Android requires startForeground soon after every start. */
    private fun refresh() {
        val now = latest
        if (now == null) {
            session.setMetadata(null)
            session.setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setState(PlaybackStateCompat.STATE_STOPPED, 0, 0f)
                    .build(),
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stayAwake(false)
            stopSelf()
            return
        }
        val notification = notification(now)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION, notification)
        }
        stayAwake(now.playing)
        loadArtwork(now)
    }

    private fun notification(now: NowPlaying): Notification {
        session.setMetadata(metadata(now))
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID,
                )
                .setState(
                    if (now.playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    now.positionMs,
                    1f,
                )
                .build(),
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(now.title)
            .setContentText(now.artist)
            .setLargeIcon(artwork?.takeIf { it.first == artworkUrl(now) }?.second)
            .setContentIntent(open)
            .setOngoing(now.playing)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Previous", button(1, "previous"))
            .addAction(
                if (now.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (now.playing) "Pause" else "Play",
                button(2, if (now.playing) "pause" else "play"),
            )
            .addAction(android.R.drawable.ic_media_next, "Next", button(3, "next"))
            .setStyle(
                MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2),
            )
            .build()
    }

    private fun metadata(now: NowPlaying): MediaMetadataCompat =
        MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, now.id)
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, now.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, now.artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, now.album)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, now.durationMs)
            .apply {
                artwork?.takeIf { it.first == artworkUrl(now) }?.second?.let {
                    putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it)
                }
                if (now.artworkUrl.startsWith("https://")) {
                    putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, now.artworkUrl)
                }
            }
            .build()

    /** A notification button: it starts this service with the action, which hands it to the page. */
    private fun button(code: Int, action: String): PendingIntent =
        PendingIntent.getService(
            this, code,
            Intent(this, PlaybackService::class.java).putExtra(ACTION, action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Fetch the song's picture once, then show the notification again with it. */
    private fun loadArtwork(now: NowPlaying) {
        val url = artworkUrl(now) ?: return
        if (artwork?.first == url) return
        artwork = url to null
        Thread({
            val bitmap = try {
                URL(url).openConnection().apply {
                    CookieManager.getInstance().getCookie(AndroidAutoCatalog.SERVER)?.let {
                        setRequestProperty("Cookie", it)
                    }
                }.getInputStream().use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) {
                android.util.Log.w("Looptone", "Could not load playback artwork", e)
                null
            }
            if (artwork?.first != url || bitmap == null) return@Thread
            artwork = url to bitmap
            main.post {
                latest?.takeIf { artworkUrl(it) == url }?.let {
                    session.setMetadata(metadata(it))
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(it))
                }
            }
        }, "looptone-artwork").start()
    }

    private fun artworkUrl(now: NowPlaying): String? = when {
        now.artworkUrl.startsWith("https://") || now.artworkUrl.startsWith(AndroidAutoCatalog.SERVER) ->
            now.artworkUrl
        now.artworkUrl.startsWith("/") -> AndroidAutoCatalog.SERVER + now.artworkUrl
        else -> null
    }

    /** Hold the CPU and Wi-Fi awake while a song plays, and let them sleep while paused. */
    private fun stayAwake(playing: Boolean) {
        if (playing) {
            if (wakeLock == null) {
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Looptone:playback")
                    .apply { setReferenceCounted(false); acquire() }
            }
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Looptone:playback")
                    .apply { setReferenceCounted(false); acquire() }
            }
        } else {
            wakeLock?.release()
            wakeLock = null
            wifiLock?.release()
            wifiLock = null
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(refreshBrowser)
        if (current === this) current = null
        stayAwake(false)
        unregisterReceiver(noisy)
        session.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)
}
