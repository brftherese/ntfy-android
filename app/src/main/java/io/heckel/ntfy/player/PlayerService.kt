package io.heckel.ntfy.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.AssHandlerConfig
import io.github.peerless2012.ass.media.kt.withAssMkvSupport
import io.github.peerless2012.ass.media.kt.withAssSupport
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import android.os.Bundle
import android.os.PowerManager
import android.app.KeyguardManager
import io.heckel.ntfy.R
import io.heckel.ntfy.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The app's own player (own10, 2026-11-21: the owner wanted "a real player", used whenever ntfy plays
 * something). Recordings infinity sends (a push tagged `player`, or a shell command through Shizuku, see
 * PlayerCommandReceiver) play here with a media session: lock screen, shade, car, headset and watch get
 * play/pause, back/forward 30 s and a seek bar. Streams at once and caches the whole file, so a dead zone
 * doesn't stop it. Remembers the place per item, and reports where it is to infinity.
 *
 * Everything that touches the player runs on the main thread: ExoPlayer refuses calls from any other.
 */
@UnstableApi
class PlayerService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private val loads = MediaLoadControl.create()
    private lateinit var session: MediaSession
    private lateinit var cache: SimpleCache
    private lateinit var prefetch: MediaPrefetch
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()
    private var item: PlayerRequest? = null
    private var lastReport = 0L
    private var subtitlesChosenFor: String? = null
    private var cuesFor: String? = null
    private var playerCues = 0
    private var pausedForSpeech = false
    // A queue (music, own24): the playlist infinity sent, played gapless; near its end infinity is asked for more.
    private var queueMode = false
    private var queueMore = false
    private var fetchingMore = false
    private var failedInARow = 0
    private var pauseReason: String? = null
    private lateinit var buttons: List<CommandButton>
    private val prefs by lazy { getSharedPreferences("player", MODE_PRIVATE) }
    private var videoWaiting = false
    private val videoUnlockReceiver = object : BroadcastReceiver() {
        // Only the video that was asked for while the phone was locked opens on unlock, and only once.
        override fun onReceive(context: Context, intent: Intent) {
            if (videoWaiting && item?.video == true && player.playWhenReady) { videoWaiting = false; maybeShowVideo() }
        }
    }
    private val ticker = object : Runnable {
        override fun run() { if (player.isPlaying) { report("playing", force = false); save(); markPlaying(true) }; main.postDelayed(this, 15_000) }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        cache = SimpleCache(File(cacheDir, "player-cache"), LeastRecentlyUsedCacheEvictor(300L * 1024 * 1024), StandaloneDatabaseProvider(this))
        val cached = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(DefaultDataSource.Factory(this))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // Videos and music tracks are saved whole in their own store while they play (own45, MediaPrefetch); the
        // 300 MB cache stays for recordings, which a film would only push out.
        prefetch = MediaPrefetch(this, scope)
        prefetch.sweep()
        val dataSource = MediaRouteDataSource.Factory(cached, prefetch)
        // libass (own39): ASS/SSA subtitles drawn as their makers styled them (fonts from the MKV, signs where they
        // belong, the karaoke), over the video screen's subtitle area (VideoActivity attaches it). Media3 alone drew
        // nothing from Apothecary Diaries S2E24's track (2026-11-28). The same pieces as the library's
        // buildWithAssSupport, kept here so the handler reaches the screen and our own data source stays.
        val ass = AssHandler(AssRenderType.OVERLAY_OPEN_GL, AssHandlerConfig(maxRenderPixels = 1920 * 1080))
        assHandler = ass
        val assParsers = AssSubtitleParserFactory(ass)
        val mediaSources = DefaultMediaSourceFactory(dataSource, DefaultExtractorsFactory().withAssMkvSupport(assParsers, ass))
            .setSubtitleParserFactory(assParsers)
        // Read ahead (2026-11-26): audio up to 3 minutes or 48 MB and 10 s after a stall; video more (MediaLoadControl).
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSources)
            .setRenderersFactory(DefaultRenderersFactory(this).withAssSupport(ass))
            // Read ahead: Media3's default holds ~13 MB of audio (about 20 s of hi-res) and plays again after 2 s,
            // so a slow connection stalled every 6 s (2026-11-26, VOCES8 in hi-res). Up to 3 minutes or 48 MB ahead,
            // and after a stall it waits for 10 s of audio (30 s was too long a silence, the owner), not stutter.
            // Quality stays as he chose ("buffering instead of just dropping the quality").
            .setLoadControl(loads)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(SKIP_MS).setSeekForwardIncrementMs(SKIP_MS)
            .build()
        ass.init(player)
        player.addListener(object : Player.Listener {
            // Paused not by his tap: his car or headphones went away, or another app took the audio for good. infinity
            // then gives the ring's clicks back at once (a click after leaving the car must not start the phone's speaker).
            // (Set before onIsPlayingChanged reports the pause, which carries it.)
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                pauseReason = if (playWhenReady) null else when (reason) {
                    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "noisy"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "focus"
                    else -> null
                }
                if (!playWhenReady && pauseReason != null && !player.isPlaying) { report("paused"); save() } // already not playing: no other report comes
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying && player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) return
                markPlaying(isPlaying)
                if (!isPlaying && (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED)) return // reported as stopped/ended
                report(if (isPlaying) "playing" else "paused"); save()
            }
            // A video whose original language isn't English plays in that language with full English subtitles
            // (own36: Apothecary Diaries played in Japanese with its English track off). own37: the original is the
            // file's first audio track. Media3 had picked the English dub by the phone's language, so own36 saw
            // English audio and left the subtitles off (2026-11-28, S2E24; he had chosen Japanese himself at 17:25).
            // An English original, or no English subtitles, leaves the audio as it is. Chosen once per video, so
            // his own track changes stand.
            override fun onTracksChanged(tracks: Tracks) {
                val r = item ?: return
                if (!r.video || subtitlesChosenFor == r.id) return
                val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                if (audioGroups.none { it.isSelected }) return
                subtitlesChosenFor = r.id
                val original = audioGroups.firstOrNull { it.isSupported } ?: return
                val originalTrack = (0 until original.length).first { original.isTrackSupported(it) }
                val originalLang = original.getTrackFormat(originalTrack).language
                if (originalLang == null || originalLang.startsWith("en") || originalLang == "und") return
                val english = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }.flatMap { g -> (0 until g.length).map { g to it } }
                    .filter { (g, i) -> g.isTrackSupported(i) && g.getTrackFormat(i).language?.startsWith("en") == true }
                // The file's own full ASS track first: libass draws it as made (own39); then any other English
                // track; signs-only tracks last.
                val pick = english.minByOrNull { (g, i) ->
                    val f = g.getTrackFormat(i)
                    val signs = (f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0 || f.label?.contains("sign", true) == true
                    val styled = f.sampleMimeType == MimeTypes.TEXT_SSA || f.codecs == MimeTypes.TEXT_SSA
                    (if (signs) 8 else 0) + (if (styled) 0 else 2) +
                        (if ((f.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) 0 else 1)
                } ?: return
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                    .setOverrideForType(TrackSelectionOverride(original.mediaTrackGroup, originalTrack))
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second)).build()
            }
            // The player hears of its surface only through the MediaController, as a bare Surface of unknown size
            // (-1): that would undo the size the video screen gave libass (setVideoViewSize). Runs after libass's own
            // listener (added first, by ass.init), so the real size stands.
            override fun onSurfaceSizeChanged(width: Int, height: Int) {
                if (width > 0 && height > 0) return
                val size = videoViewSize ?: return
                if (width == 0 && height == 0) return // the screen let go of its surface: nothing to draw on
                assHandler?.onSurfaceSizeChanged(size.first, size.second)
            }
            // Subtitle lines the player itself produced for this video (own37, reported as `text`).
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                val id = item?.id ?: return
                if (cuesFor != id) { cuesFor = id; playerCues = 0 }
                if (cueGroup.cues.isNotEmpty()) playerCues++
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_BUFFERING) report("buffering")
                if (state == Player.STATE_ENDED) { report("ended"); item?.let { prefs.edit().remove("pos_${it.id}").apply(); if (it.video) prefetch.forget(Uri.parse(it.url)) }; finish() }
            }
            // A seek from the lock screen, the car or Now Playing: infinity hears the new place at once.
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) { report(if (player.playWhenReady) "playing" else "paused"); save() }
            }
            // Gapless to the next track of a queue, or next/previous from the lock screen or the car.
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // A recording that comes round again (repeat switched on from outside) has ended: never a second time
                // from the top (2026-11-27: Midday Prayer looped in his car with no end ever reported, so own30's
                // unload never ran).
                if (!queueMode && reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                    player.pause(); report("ended"); item?.let { prefs.edit().remove("pos_${it.id}").apply() }; finish(); return
                }
                if (!queueMode || mediaItem == null) return
                // A track that played to its end is deleted from the phone; the next ones are being saved (own45).
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) queueUri?.let { prefetch.forget(it) }
                saveQueueAhead()
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) main.postDelayed({ if (player.isPlaying) failedInARow = 0 }, 5_000)
                item = item?.copy(id = mediaItem.mediaId, title = mediaItem.mediaMetadata.title?.toString() ?: "")
                prefs.edit().putString("last_id", mediaItem.mediaId).putString("last_title", item?.title).apply()
                report(if (player.playWhenReady) "playing" else "paused")
                moreIfNearEnd()
            }
            override fun onRepeatModeChanged(repeatMode: Int) { if (repeatMode != Player.REPEAT_MODE_OFF) player.repeatMode = Player.REPEAT_MODE_OFF }
            override fun onShuffleModeEnabledChanged(enabled: Boolean) { if (enabled) player.shuffleModeEnabled = false }
            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Playback failed", error); report("error", codecError(error))
                // A queue skips a track that won't play (Qobuz refused it, or the network gave out on it) and goes on,
                // giving up after three in a row; a recording stops as before.
                if (queueMode && player.hasNextMediaItem() && failedInARow < 3) {
                    failedInARow++
                    player.seekToNextMediaItem(); player.prepare(); player.playWhenReady = true
                } else { failedInARow = 0; stopPlayback() }
            }
        })
        val openNowPlaying = PendingIntent.getActivity(this, 0, Intent(this, NowPlayingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        // Back 30 and forward 30 (⏪ ⏩: the circular 30-second arrows looked like two rewinds, the owner
        // 2026-11-21: "why only rewind buttons?") in the lock screen's and shade's back and forward slots. They must be
        // custom session commands (Android's media controls show only those as extra buttons), and
        // previous/next are withheld so those slots go to them (one recording has no other track).
        val back = CommandButton.Builder(CommandButton.ICON_REWIND).setDisplayName("Back 30 seconds")
            .setSessionCommand(BACK_30).setSlots(CommandButton.SLOT_BACK).build()
        val forward = CommandButton.Builder(CommandButton.ICON_FAST_FORWARD).setDisplayName("Forward 30 seconds")
            .setSessionCommand(FORWARD_30).setSlots(CommandButton.SLOT_FORWARD).build()
        buttons = listOf(back, forward)
        session = MediaSession.Builder(this, player)
            .setSessionActivity(openNowPlaying)
            .setMediaButtonPreferences(buttons)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
                    MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(BACK_30).add(FORWARD_30).build())
                        .setAvailablePlayerCommands(playerCommands())
                        .setMediaButtonPreferences(if (queueMode) emptyList() else buttons)
                        .build()
                override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                    when (customCommand.customAction) { BACK_30.customAction -> player.seekBack(); FORWARD_30.customAction -> player.seekForward() }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                // Nothing may switch repeat or shuffle on: refused, and the app that asked is reported to infinity.
                @Deprecated("Media3 still calls it")
                override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
                    if (playerCommand == Player.COMMAND_SET_REPEAT_MODE || playerCommand == Player.COMMAND_SET_SHUFFLE_MODE) {
                        val what = if (playerCommand == Player.COMMAND_SET_REPEAT_MODE) "repeat" else "shuffle"
                        Log.w(TAG, "Refused $what from ${controller.packageName}")
                        report(if (player.isPlaying) "playing" else "paused", refused = "$what from ${controller.packageName}")
                        return SessionResult.RESULT_ERROR_PERMISSION_DENIED
                    }
                    return SessionResult.RESULT_SUCCESS
                }
                // The car's, headset's or watch's next/previous (and fast-forward/rewind) skip 30 s.
                override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val key = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    val forwardKey = when (key.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD, KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> true
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD, KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> false
                        else -> return false
                    }
                    if (key.action != KeyEvent.ACTION_DOWN || key.repeatCount != 0) return true
                    // In a queue the track keys change track; fast-forward and rewind still skip 30 s.
                    val trackKey = key.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT || key.keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    if (queueMode && trackKey) { if (forwardKey) player.seekToNextMediaItem() else player.seekToPreviousMediaItem() }
                    else if (forwardKey) player.seekForward() else player.seekBack()
                    return true
                }
            })
            .build()
        // Started by a push or a command, no controller binds, so the session is handed to Media3's
        // notification manager here: without it the media notification (its controls, the lock-screen
        // buttons) never appears and only the start-up placeholder shows.
        addSession(session)
        registerReceiver(videoUnlockReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SCREEN_ON)
        })
        main.postDelayed(ticker, 15_000)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Started with startForegroundService (a push, or PLAY/RESUME/TOGGLE): Android needs a foreground
        // notification within seconds or it kills the whole app, ntfy included. Media3 replaces this
        // placeholder (same id) with the media notification once it plays.
        if (intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true) goForeground()
        if (intent?.action?.startsWith(ACTION_PREFIX) != true) {
            // Media3's own starts (media buttons, or its notification manager restarting the service with an empty
            // intent through startForegroundService) owe Android a foreground notification too. After a STOP the
            // player is idle and Media3 posts none, so Android killed the whole app 30 s later and its listener
            // came back unsubscribed (2026-11-26 08:25: the ring's "Office stop", then no pushes at all). Go
            // foreground at once, let Media3 handle the intent, and drop it again if nothing is loaded.
            val idle = player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED
            if (idle) goForeground() // loaded, Media3 posts its own media notification
            val result = super.onStartCommand(intent, flags, startId)
            if (idle) main.post { stopIfIdle() }
            return result
        }
        handle(intent)
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID, "Now playing", NotificationManager.IMPORTANCE_LOW))
        }
        val n: Notification = NotificationCompat.Builder(this, DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle(prefs.getString("last_title", null) ?: "Starting…")
            .setOngoing(true).setSilent(true).build()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, n)
        }.onFailure { Log.w(TAG, "Could not go foreground", it) }
    }

    private fun handle(i: Intent) {
        when (i.action) {
            ACTION_PLAY -> {
                val url = i.getStringExtra("url"); val id = i.getStringExtra("id")
                if (url == null || id == null) { Log.w(TAG, "PLAY without url or id"); stopIfIdle(); return }
                play(PlayerRequest(url, i.getStringExtra("title") ?: "", id, if (i.hasExtra("start")) i.getIntExtra("start", 0) else null,
                    i.getBooleanExtra("queue", false), i.getIntExtra("video", 0) == 1))
            }
            ACTION_NEXT -> if (ensureItem(autoplay = false)) player.seekToNextMediaItem()
            ACTION_PREVIOUS -> if (ensureItem(autoplay = false)) player.seekToPreviousMediaItem()
            ACTION_PAUSE -> player.pause()
            ACTION_RESUME -> if (ensureItem()) player.play() else stopIfIdle()
            ACTION_TOGGLE -> if (ensureItem()) { if (player.isPlaying) player.pause() else player.play() } else stopIfIdle()
            ACTION_STOP -> stopPlayback()
            ACTION_SEEK -> if (ensureItem(autoplay = false)) player.seekTo(i.getIntExtra("to", 0).coerceAtLeast(0) * 1000L)
            ACTION_SKIP -> if (ensureItem(autoplay = false)) player.seekTo((player.currentPosition + i.getIntExtra("by", 0) * 1000L).coerceAtLeast(0))
        }
    }

    private fun play(request: PlayerRequest, autoplay: Boolean = true) {
        if (!PlayerLogic.allowedUrl(request.url)) { Log.w(TAG, "Refused player URL ${request.url}"); stopIfIdle(); return }
        save()
        if (request.queue) { playQueue(request, autoplay); return }
        setQueueMode(false); item = request; loads.video = request.video
        player.repeatMode = Player.REPEAT_MODE_OFF; player.shuffleModeEnabled = false
        prefs.edit().putString("last_url", request.url).putString("last_title", request.title).putString("last_id", request.id)
            .putBoolean("last_queue", false).putBoolean("last_video", request.video).apply()
        player.setMediaItem(MediaItem.Builder().setMediaId(request.id).setUri(request.url)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(request.title).setArtist("infinity").build()).build())
        player.prepare()
        val savedAt = prefs.getLong("at_${request.id}", 0)
        val saved = if (System.currentTimeMillis() - savedAt < KEEP_MS) prefs.getLong("pos_${request.id}", 0) else 0
        val position = request.start?.times(1000L) ?: PlayerLogic.resumePosition(saved, prefs.getLong("dur_${request.id}", 0))
        if (position > 0) player.seekTo(position)
        player.playWhenReady = autoplay
        // A video is saved whole on the phone as it plays, from where he starts, even on cellular (own45, the owner:
        // "even on mobile"); it is deleted once watched.
        if (request.video) { prefetch.play(Uri.parse(request.url)); maybeShowVideo(); return }
        prefetch.none()
        val spec = DataSpec(Uri.parse(request.url))
        scope.launch { runCatching { CacheWriter(CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(DefaultDataSource.Factory(this@PlayerService)).createDataSource(), spec, null, null).cache() } }
    }

    /** A queue from infinity: fetched (off the main thread), then played as one playlist from its current track. */
    private fun playQueue(request: PlayerRequest, autoplay: Boolean) {
        item = request; loads.video = false
        prefs.edit().putString("last_url", request.url).putString("last_title", request.title).putString("last_id", request.id).putBoolean("last_queue", true).putBoolean("last_video", false).remove("last_subs").apply() // last_subs: own38's, gone
        scope.launch {
            val json = runCatching { fetchJson(request.url) }.getOrElse { Log.w(TAG, "Queue fetch failed", it); null }
            main.post {
                if (item?.url != request.url) return@post // something else was played meanwhile
                if (json == null) { report("error", "queue not reachable"); stopIfIdle(); return@post }
                val items = mediaItems(json)
                if (items.isEmpty()) { report("error", "empty queue"); stopIfIdle(); return@post }
                setQueueMode(true)
                queueMore = json.optBoolean("more", false)
                val start = json.optInt("start", 0).coerceIn(0, items.size - 1)
                val id = items[start].mediaId
                item = request.copy(id = id, title = items[start].mediaMetadata.title?.toString() ?: request.title)
                val savedAt = prefs.getLong("at_$id", 0)
                val saved = if (System.currentTimeMillis() - savedAt < KEEP_MS) prefs.getLong("pos_$id", 0) else 0
                val position = request.start?.times(1000L) ?: PlayerLogic.resumePosition(saved, prefs.getLong("dur_$id", 0))
                player.setMediaItems(items, start, position)
                player.prepare()
                player.playWhenReady = autoplay
                saveQueueAhead()
                moreIfNearEnd()
            }
        }
    }

    private fun mediaItems(json: JSONObject): List<MediaItem> {
        val arr = json.optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { k ->
            val o = arr.optJSONObject(k) ?: return@mapNotNull null
            val url = o.optString("url"); val id = o.optString("id")
            if (!PlayerLogic.allowedUrl(url) || id.isEmpty()) return@mapNotNull null
            MediaItem.Builder().setMediaId(id).setUri(url).setMediaMetadata(MediaMetadata.Builder()
                .setTitle(o.optString("title")).setArtist(o.optString("artist").ifEmpty { "infinity" }).setAlbumTitle(o.optString("album"))
                // The album cover (Qobuz's static images) on the lock screen, in the car and in Now Playing.
                .apply { o.optString("art").takeIf { it.startsWith("https://") }?.let { setArtworkUri(Uri.parse(it)) } }.build()).build()
        }
    }

    private fun fetchJson(url: String): JSONObject {
        val client = http.newBuilder().readTimeout(20, TimeUnit.SECONDS).connectTimeout(10, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("queue answered ${r.code}")
            return JSONObject(r.body?.string() ?: "{}")
        }
    }

    /** A station (more = true) near its last two tracks asks infinity for the next ones. */
    private fun moreIfNearEnd() {
        val r = item ?: return
        if (!queueMode || !queueMore || fetchingMore || player.currentMediaItemIndex < player.mediaItemCount - 2) return
        fetchingMore = true
        val page = PlayerLogic.queuePage(r.url, player.mediaItemCount)
        scope.launch {
            val json = runCatching { fetchJson(page) }.getOrNull()
            main.post {
                fetchingMore = false
                if (json == null || item?.url != r.url) return@post
                queueMore = json.optBoolean("more", false)
                val items = mediaItems(json)
                if (items.isNotEmpty()) { player.addMediaItems(items); saveQueueAhead() }
            }
        }
    }

    /** Music (own45): the track playing and the next three are saved whole on the phone, one after another. */
    private var queueUri: Uri? = null
    private fun saveQueueAhead() {
        if (!queueMode || player.mediaItemCount == 0) return
        val i = player.currentMediaItemIndex
        fun uri(k: Int) = player.getMediaItemAt(k).localConfiguration?.uri
        val now = uri(i) ?: return
        queueUri = now
        prefetch.play(now, (i + 1 until minOf(i + 4, player.mediaItemCount)).mapNotNull { uri(it) })
    }

    /** A video stopped 90% of the way through or more counts as watched: its saved copy goes. */
    private fun forgetIfWatched() {
        val r = item ?: return
        if (r.video && PlayerLogic.watched(player.currentPosition, player.duration)) prefetch.forget(Uri.parse(r.url))
    }

    /** A queue gets the track buttons (previous/next) and music's audio; a recording keeps back/forward 30 s. */
    private fun setQueueMode(on: Boolean) {
        if (queueMode == on) return
        queueMode = on; queueMore = false
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(if (on) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
        session.setMediaButtonPreferences(if (on) emptyList() else buttons)
        val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(BACK_30).add(FORWARD_30).build()
        for (c in session.connectedControllers) session.setAvailableCommands(c, sessionCommands, playerCommands())
    }

    private fun playerCommands(): Player.Commands {
        // Repeat and shuffle stay offered only so an attempt reaches onPlayerCommandRequest, which refuses it and names
        // the app that tried (2026-11-27: a recording repeated forever; the owner: "it has to be done by something else").
        val all = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
        return if (queueMode) all.build() else all.removeAll(Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM).build()
    }

    /** The current item, or the last one from where it was left (after STOP or the process died). */
    private fun ensureItem(autoplay: Boolean = true): Boolean {
        if (item != null && player.playbackState != Player.STATE_IDLE) return true
        val request = item ?: prefs.getString("last_url", null)?.let { url -> prefs.getString("last_id", null)?.let { id -> PlayerRequest(url, prefs.getString("last_title", "") ?: "", id, null,
            prefs.getBoolean("last_queue", false), prefs.getBoolean("last_video", false)) } }
        if (request == null || !PlayerLogic.allowedUrl(request.url)) return false
        play(request.copy(start = null), autoplay = autoplay)
        return true
    }

    /** Stopped, not finished: the place is kept for RESUME. */
    private fun stopPlayback() {
        save(); forgetIfWatched(); prefetch.none()
        val ended = player.playbackState == Player.STATE_ENDED
        player.stop()
        if (!ended && item != null) report("stopped")
        stopIfIdle()
    }

    /** Played to its end: unloaded and forgotten, so nothing but a new play from infinity starts it again. A car or
     *  headset sending PLAY as it connects, a spoken push handing the audio back, RESUME or Now Playing had
     *  started a finished Office over from the top (2026-11-26 13:56: Midday Prayer again and again). */
    private fun finish() {
        prefetch.none()
        player.stop()
        player.clearMediaItems()
        item = null
        setQueueMode(false)
        prefs.edit().remove("last_url").remove("last_title").remove("last_id").remove("last_queue").remove("last_video").apply()
        markPlaying(false)
        stopIfIdle()
    }

    /** Nothing loaded: drop the notification (the placeholder too) and end the service. A pause keeps both. */
    private fun stopIfIdle() {
        if (player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED) return
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun maybeShowVideo() {
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (power?.isInteractive != true || keyguard?.isKeyguardLocked == true) { videoWaiting = true; return }
        videoWaiting = false
        startActivity(Intent(this, VideoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    private fun codecError(error: PlaybackException): String {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause::class.java.simpleName.contains("DecoderInitializationException")) {
                val decoder = runCatching { cause::class.java.getField("decoderName").get(cause) as? String }.getOrNull()
                return "codec ${decoder ?: cause::class.java.simpleName}: ${error.message ?: "decode failed"}"
            }
            cause = cause.cause
        }
        return error.message ?: error.errorCodeName
    }

    /** When it last played (kept current every 15 s while playing, cleared on pause or stop): an update or a crash
     *  that kills the app mid-recording leaves it set, so the new app knows to carry on (resumeAfterUpdate). */
    private fun markPlaying(playing: Boolean) {
        if (playing) prefs.edit().putLong("playing_at", System.currentTimeMillis()).apply() else prefs.edit().remove("playing_at").apply()
    }

    private fun save() {
        val r = item ?: return
        if (player.playbackState == Player.STATE_IDLE) return
        prefs.edit().putLong("pos_${r.id}", player.currentPosition).putLong("dur_${r.id}", player.duration.coerceAtLeast(0))
            .putLong("at_${r.id}", System.currentTimeMillis()).apply()
    }

    private fun report(state: String, error: String? = null, force: Boolean = true, reason: String? = null, refused: String? = null, direct: Boolean = false) {
        val r = item ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastReport < 14_000) return
        lastReport = now
        val json = JSONObject().put("id", r.id).put("title", r.title).put("state", state)
            .put("position_s", player.currentPosition / 1000).put("duration_s", if (player.duration > 0) player.duration / 1000 else 0)
            .put("at_ms", now).apply { if (r.video) put("text", textSummary(r.id)); if (error != null) put("error", error); if (refused != null) put("refused", refused); (reason ?: pauseReason.takeIf { state == "paused" })?.let { put("reason", it) } }.toString()
        // A pause, stop or end carries his place (to Nuvio too): one that can't be sent now is kept by Android and
        // sent once the phone is online again (own47, PlayerReportWorker). Closing, it goes to Android at once.
        val keep = state == "paused" || state == "stopped" || state == "ended"
        val url = "$REPORT_URL${r.id}"
        if (direct && keep) { runCatching { PlayerReportWorker.enqueue(this, r.id, url, json) }; return }
        val later = { if (keep) runCatching { PlayerReportWorker.enqueue(this, r.id, url, json) } }
        val callback = object : Callback {
            override fun onFailure(c: Call, e: java.io.IOException) { later() }
            override fun onResponse(c: Call, x: Response) { if (x.code >= 500) later(); x.close() }
        }
        if (direct) { runCatching { http.newCall(Request.Builder().url(url).post(json.toRequestBody("application/json".toMediaType())).build()).enqueue(callback) }; return }
        scope.launch {
            runCatching { File(getExternalFilesDir(null), "player-state.json").writeText(json) }
            runCatching { http.newCall(Request.Builder().url(url).post(json.toRequestBody("application/json".toMediaType())).build()).enqueue(callback) }
                .onFailure { later() }
        }
    }

    /** For a video: audio language, the subtitle track on (or off), and how many subtitle lines reached the player and
     *  the video screen. Subtitles selected but never seen (2026-11-28) are traced from this. */
    private fun textSummary(id: String): String {
        val tracks = player.currentTracks
        fun on(type: Int) = tracks.groups.filter { it.type == type }.firstNotNullOfOrNull { g ->
            (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it) }
        }
        val audio = on(C.TRACK_TYPE_AUDIO)?.let { "${it.language}/${it.sampleMimeType?.substringAfter('/')}" } ?: "none"
        val text = on(C.TRACK_TYPE_TEXT)?.let { "${it.language} ${it.label ?: ""} (${it.sampleMimeType}/${it.codecs ?: ""})".trim() } ?: "off"
        val offered = tracks.groups.count { it.type == C.TRACK_TYPE_TEXT }
        val unsupported = tracks.groups.count { it.type == C.TRACK_TYPE_TEXT && !it.isSupported }
        val libass = assHandler?.let { if (it.track != null) "drawing" else if (it.hasTracks()) "idle" else "none" } ?: "off"
        return "audio $audio; subtitles $text; libass $libass; $offered offered, $unsupported unsupported; lines: player ${if (cuesFor == id) playerCues else 0}, screen ${VideoActivity.screenCues(id)}"
    }

    override fun onTaskRemoved(rootIntent: Intent?) { if (!player.playWhenReady) stopSelf() }

    override fun onDestroy() {
        // Closing the player tells infinity where it stopped (own36): the report's coroutine dies with the scope, so
        // this one is sent straight away.
        if (item != null && player.playbackState != Player.STATE_ENDED) report("stopped", direct = true)
        main.removeCallbacks(ticker); runCatching { unregisterReceiver(videoUnlockReceiver) }; instance = null; save()
        item?.takeIf { it.video && PlayerLogic.watched(player.currentPosition, player.duration) }?.let { prefetch.forgetNow(Uri.parse(it.url)) }
        scope.cancel(); session.release(); player.release(); cache.release(); prefetch.release()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_PREFIX = "io.heckel.ntfy.player."
        const val ACTION_PLAY = "io.heckel.ntfy.player.PLAY"
        const val ACTION_PAUSE = "io.heckel.ntfy.player.PAUSE"
        const val ACTION_RESUME = "io.heckel.ntfy.player.RESUME"
        const val ACTION_TOGGLE = "io.heckel.ntfy.player.TOGGLE"
        const val ACTION_STOP = "io.heckel.ntfy.player.STOP"
        const val ACTION_SEEK = "io.heckel.ntfy.player.SEEK"
        const val ACTION_SKIP = "io.heckel.ntfy.player.SKIP"
        const val ACTION_NEXT = "io.heckel.ntfy.player.NEXT"
        const val ACTION_PREVIOUS = "io.heckel.ntfy.player.PREVIOUS"
        const val EXTRA_FOREGROUND = "io.heckel.ntfy.player.FOREGROUND"
        /** libass's handler for the running player; the video screen attaches its subtitle view to it. */
        @Volatile var assHandler: AssHandler? = null
        /** The video surface's size on screen, which the player itself never learns (own48); main thread. */
        @Volatile var videoViewSize: Pair<Int, Int>? = null
        fun setVideoViewSize(width: Int, height: Int) {
            if (width <= 0 || height <= 0) return
            videoViewSize = width to height
            assHandler?.onSurfaceSizeChanged(width, height)
        }
        private const val TAG = "NtfyPlayer"
        private val BACK_30 = SessionCommand("io.heckel.ntfy.player.BACK_30", Bundle.EMPTY)
        private val FORWARD_30 = SessionCommand("io.heckel.ntfy.player.FORWARD_30", Bundle.EMPTY)
        private const val SKIP_MS = 30_000L
        private const val KEEP_MS = 24 * 3_600_000L
        private const val REPORT_URL = "https://infinity.frft.org/player/state/"
        private val main = Handler(Looper.getMainLooper())
        @Volatile private var instance: PlayerService? = null

        /** Starts or controls the player. PLAY, RESUME and TOGGLE may start playback, so they come up in the foreground. */
        fun send(c: Context, action: String, extras: Intent? = null) {
            val starts = action == ACTION_PLAY || action == ACTION_RESUME || action == ACTION_TOGGLE
            if (!starts && instance == null && action != ACTION_SEEK && action != ACTION_NEXT && action != ACTION_PREVIOUS) return // nothing loaded: a pause or stop has nothing to do
            val intent = Intent(c, PlayerService::class.java).setAction(action).apply { extras?.extras?.let { putExtras(it) } }
            if (starts || instance == null) intent.putExtra(EXTRA_FOREGROUND, true)
            runCatching { if (intent.getBooleanExtra(EXTRA_FOREGROUND, false)) ContextCompat.startForegroundService(c, intent) else c.startService(intent) }
                .onFailure { Log.w(TAG, "Could not reach the player for $action", it) }
        }

        fun startFromPush(c: Context, r: PlayerRequest) {
            send(c, ACTION_PLAY, Intent().putExtra("url", r.url).putExtra("title", r.title).putExtra("id", r.id).putExtra("queue", r.queue).putExtra("video", if (r.video) 1 else 0).apply { r.start?.let { putExtra("start", it) } })
        }

        fun isVideoLoaded(c: Context): Boolean = c.getSharedPreferences("player", Context.MODE_PRIVATE).getBoolean("last_video", false)

        /** Now Playing opened with nothing loaded (the app was killed, 2026-11-26: "there is no now playing when the
         *  app has been killed"): the last recording comes back paused at its saved place, ready for Play. */
        fun loadLast() { main.post { instance?.let { if (it.item == null || it.player.playbackState == Player.STATE_IDLE) it.ensureItem(autoplay = false) } } }

        /** After an update installed over the top (infinity through Shizuku), what was playing a moment before carries on. */
        fun resumeAfterUpdate(c: Context) {
            val at = c.getSharedPreferences("player", Context.MODE_PRIVATE).getLong("playing_at", 0)
            if (at > 0 && System.currentTimeMillis() - at < 60_000) send(c, ACTION_RESUME)
        }

        // Speech runs on its own thread; the player only on the main one.
        fun pauseForSpeech() { main.post { instance?.let { if (it.player.isPlaying || (it.player.playWhenReady && it.player.playbackState == Player.STATE_BUFFERING)) { it.pausedForSpeech = true; it.player.pause() } } } }
        /** From speech's own thread: pauses the player if it is playing, waiting for the main thread; true if it was. */
        fun pauseForSpeechNow(): Boolean {
            val svc = instance ?: return false
            val done = java.util.concurrent.CountDownLatch(1)
            var paused = false
            main.post {
                runCatching { if (svc.player.isPlaying || (svc.player.playWhenReady && svc.player.playbackState == Player.STATE_BUFFERING)) { svc.pausedForSpeech = true; svc.player.pause(); paused = true } }
                done.countDown()
            }
            done.await(1, TimeUnit.SECONDS)
            return paused
        }
        fun resumeAfterSpeech() { main.post { instance?.let { if (it.pausedForSpeech) { it.pausedForSpeech = false; it.player.play() } } } }
    }
}

/** Commands from infinity through Shizuku (`am broadcast`, as the shell: the DUMP permission keeps other apps out). */
@UnstableApi
class PlayerCommandReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (ExternalMedia.handles(i.action)) { resultData = runCatching { ExternalMedia.handle(c, i) }.getOrElse { JSONObject().put("error", it.message ?: "failed").toString() }; return }
        PlayerService.send(c, i.action ?: return, i)
    }
}

/**
 * Another app's player, for infinity (2026-11-26: ElevenReader loses his place, loops, and starts a finished Office
 * over; infinity keeps the place and puts it right). Through Android's own media controls, which this app may use
 * because its Messages listener has notification access: EXT_STATE answers the package's player state as the
 * broadcast's result (JSON, with its repeat and shuffle modes); EXT_SEEK {to_ms}, EXT_PAUSE and EXT_PLAY act on it, and
 * EXT_NO_REPEAT turns its repeat and shuffle off (2026-11-27: his car's Bluetooth sets repeat, and ElevenReader loops). Only from infinity through Shizuku
 * (the receiver requires DUMP, as for the own player's commands).
 */
object ExternalMedia {
    const val ACTION_STATE = "io.heckel.ntfy.player.EXT_STATE"
    const val ACTION_SEEK = "io.heckel.ntfy.player.EXT_SEEK"
    const val ACTION_PAUSE = "io.heckel.ntfy.player.EXT_PAUSE"
    const val ACTION_PLAY = "io.heckel.ntfy.player.EXT_PLAY"
    const val ACTION_NO_REPEAT = "io.heckel.ntfy.player.EXT_NO_REPEAT"
    fun handles(action: String?) = action == ACTION_STATE || action == ACTION_SEEK || action == ACTION_PAUSE || action == ACTION_PLAY || action == ACTION_NO_REPEAT

    private val compats = mutableMapOf<String, Pair<android.media.session.MediaSession.Token, android.support.v4.media.session.MediaControllerCompat>>()

    private fun controller(c: Context, pkg: String): android.media.session.MediaController? {
        val msm = c.getSystemService(android.media.session.MediaSessionManager::class.java) ?: return null
        val listener = android.content.ComponentName(c, io.heckel.ntfy.watch.MessagesListener::class.java)
        return runCatching { msm.getActiveSessions(listener) }.getOrNull()?.firstOrNull { it.packageName == pkg }
    }

    fun handle(c: Context, i: Intent): String {
        val pkg = i.getStringExtra("pkg")?.takeIf { Regex("[A-Za-z0-9_.]{3,100}").matches(it) } ?: return JSONObject().put("error", "no package").toString()
        val mc = controller(c, pkg) ?: return JSONObject().put("error", "no session").toString()
        when (i.action) {
            ACTION_SEEK -> mc.transportControls.seekTo(i.getLongExtra("to_ms", i.getIntExtra("to_ms", 0).toLong()).coerceAtLeast(0))
            ACTION_PAUSE -> mc.transportControls.pause()
            ACTION_PLAY -> mc.transportControls.play()
        }
        // Android's own controller has no repeat or shuffle; the compat one carries them over the same session.
        // Kept between calls: it learns the modes only once the session answers (a moment after it is made), so the
        // first read can be -1. Turning them off needs no answer and is harmless when they are already off.
        val compat = runCatching {
            compats[pkg]?.takeIf { it.first == mc.sessionToken }?.second
                ?: android.support.v4.media.session.MediaControllerCompat(c.applicationContext, android.support.v4.media.session.MediaSessionCompat.Token.fromToken(mc.sessionToken))
                    .also { compats[pkg] = mc.sessionToken to it }
        }.getOrNull()
        if (i.action == ACTION_NO_REPEAT && compat != null) {
            compat.transportControls.setRepeatMode(android.support.v4.media.session.PlaybackStateCompat.REPEAT_MODE_NONE)
            compat.transportControls.setShuffleMode(android.support.v4.media.session.PlaybackStateCompat.SHUFFLE_MODE_NONE)
        }
        val s = mc.playbackState
        val m = mc.metadata
        // Where it is now: the position Android was told, carried forward while playing.
        val pos = s?.let { st -> if (st.state == android.media.session.PlaybackState.STATE_PLAYING && st.lastPositionUpdateTime > 0)
            st.position + ((android.os.SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong() else st.position }
        return JSONObject().put("state", s?.state ?: -1).put("position_ms", pos ?: -1).put("speed", s?.playbackSpeed ?: 0f)
            .put("actions", s?.actions ?: 0L).put("repeat_mode", compat?.repeatMode ?: -1).put("shuffle_mode", compat?.shuffleMode ?: -1).put("duration_ms", m?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: -1)
            .put("title", m?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) ?: "")
            .put("artist", m?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST) ?: "")
            .put("album", m?.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM) ?: "")
            .put("media_id", m?.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID) ?: "").toString()
    }
}
