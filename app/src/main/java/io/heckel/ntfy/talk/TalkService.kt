package io.heckel.ntfy.talk

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.os.*
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.heckel.ntfy.audio.AudioPauseController
import io.heckel.ntfy.audio.CommunicationDeviceSession
import okhttp3.*
import okio.ByteString
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

class TalkService : Service() {
    @Volatile private var socket: WebSocket? = null
    @Volatile private var running = false
    /** When the connection dropped, while it is being got back (0 = connected). */
    private var droppedAt = 0L
    private var attempt = 0
    private val playback = LinkedBlockingQueue<ByteArray>()
    private var recordThread: Thread? = null
    private var playThread: Thread? = null
    private var audio: AudioManager? = null
    private var focus: AudioFocusRequest? = null
    private var pausedPlayer = false
    /** The card he is answering (its ntfy sequence id), told to infinity with the first words (own66). */
    private var answering: String? = null
    /** Started right after a card was read: what the reading paused is Talk's to resume. */
    private var resumeAfterTalk = false
    private var recorder: AudioRecord? = null
    private lateinit var communicationDevice: CommunicationDeviceSession

    override fun onCreate() {
        super.onCreate()
        instance = this
        communicationDevice = CommunicationDeviceSession(this)
        createChannel()
        startForeground(NOTIFICATION_ID, notification("Connecting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        if (!running && intent != null) {
            answering = intent.getStringExtra(EXTRA_ANSWERING)?.takeIf { it.isNotBlank() }
            resumeAfterTalk = intent.getBooleanExtra(EXTRA_RESUME_AFTER, false)
        }
        if (intent?.action == STOP) stopTalk()
        else if (intent?.action == START && !running) startTalk()
        else if (intent?.action == TOGGLE && running) stopTalk()
        else if (!running) startTalk()
        return START_NOT_STICKY
    }

    private fun startTalk() {
        val url = TalkPrefs.url(this) ?: return stopTalk()
        val secret = TalkPrefs.secret(this) ?: return stopTalk()
        session = java.util.UUID.randomUUID().toString().replace("-", "")
        chimed = false
        running = true; active = true; TalkPolicy.live = true; TalkOverlay.update(TalkUiState(TalkState.CONNECTING))
        // In the car (own65): her voice through the car stereo, his through the phone's own microphone. The car's
        // hands-free link carries only telephone-band audio, which the recognizer misheard ("Office of Readings" as
        // "The greetings", 2026-12-08). A headset keeps its call link.
        car = carName()
        if (car == null) communicationDevice.start()
        pausedPlayer = AudioPauseController.pause(this) || resumeAfterTalk
        resumeAfterTalk = false
        requestFocus()
        // The card's reading kept its focus so his book stayed paused; Talk holds it now.
        io.heckel.ntfy.msg.ListenActivity.releaseFocus()
        watchPlayback()
        watchDevices()
        droppedAt = 0L; attempt = 0
        connect(url, secret)
    }

    /**
     * The car (or a headset) connecting mid-Talk takes her voice and his microphone; its going drops back to
     * the phone. Until own60 the route was chosen once, at the start.
     */
    /** The car's name while Talk uses the car stereo and the phone's microphone, else null. */
    @Volatile private var car: String? = null
    private fun carName(): String? = (getSystemService(AUDIO_SERVICE) as AudioManager).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .firstOrNull { TalkPolicy.callDevice(it.type) && TalkPolicy.isCar(it.productName?.toString()) }?.productName?.toString()
    private fun route() = when { car != null -> "car"; communicationDevice.routed -> "headset"; else -> "phone" }
    private var deviceWatch: AudioDeviceCallback? = null
    private fun watchDevices() {
        val manager = getSystemService(AUDIO_SERVICE) as AudioManager
        deviceWatch = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
                if (!running) return
                if (car == null && added.any { TalkPolicy.callDevice(it.type) && TalkPolicy.isCar(it.productName?.toString()) }) {
                    // Into the car mid-Talk: the stereo takes her voice by itself; the microphone stays the phone's.
                    car = carName(); if (communicationDevice.routed) communicationDevice.release(); preferPhoneMic()
                } else if (car == null && !communicationDevice.routed && added.any { TalkPolicy.callDevice(it.type) }) communicationDevice.start()
            }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                if (running && car != null && removed.any { TalkPolicy.isCar(it.productName?.toString()) }) car = carName()
                if (running && communicationDevice.routed && removed.any { TalkPolicy.callDevice(it.type) }) { communicationDevice.release(); communicationDevice.start() }
            }
        }.also { manager.registerAudioDeviceCallback(it, Handler(Looper.getMainLooper())) }
    }
    private fun unwatchDevices() {
        deviceWatch?.let { runCatching { (getSystemService(AUDIO_SERVICE) as AudioManager).unregisterAudioDeviceCallback(it) } }
        deviceWatch = null
    }

    /**
     * Music, a book or the Office starting in any app ends the Talk, which gives up the car's Bluetooth call
     * channel so it plays at full quality (the owner, 2026-12-08: "when she starts playing music she needs to hang
     * up on Bluetooth"). infinity's own player already ends it on its push; this covers ElevenReader and the rest.
     * Whatever Talk paused stays paused: the new audio takes over.
     */
    private var playbackWatch: AudioManager.AudioPlaybackCallback? = null
    private var watchFrom = 0L
    private fun watchPlayback() {
        val manager = getSystemService(AUDIO_SERVICE) as AudioManager
        watchFrom = SystemClock.elapsedRealtime() + 1_500  // what Talk itself just paused may still be stopping
        playbackWatch = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                if (!running || SystemClock.elapsedRealtime() < watchFrom) return
                if (configs.any { TalkPolicy.endsTalk(it.audioAttributes.usage) }) stopTalk {}
            }
        }.also { manager.registerAudioPlaybackCallback(it, Handler(Looper.getMainLooper())) }
    }
    private fun unwatchPlayback() {
        playbackWatch?.let { runCatching { (getSystemService(AUDIO_SERVICE) as AudioManager).unregisterAudioPlaybackCallback(it) } }
        playbackWatch = null
    }

    private fun connect(url: String, secret: String) {
        val request = Request.Builder().url(url).addHeader("Authorization", "Bearer $secret").build()
        socket = OkHttpClient.Builder().build().newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== socket) { ws.close(1000, "stale"); return }
                if (droppedAt != 0L) { TalkOverlay.notice("Back"); updateNotification("Connected") }
                droppedAt = 0L; attempt = 0
                ws.send(org.json.JSONObject().put("audio_format", "duplex16").put("client", "ntfy-talk/${io.heckel.ntfy.BuildConfig.VERSION_NAME}").put("session", session).put("route", route()).also { m -> answering?.let { m.put("answering", it) }; answering = null }.toString())
                startAudio(ws); updateNotification("Connected")
            }
            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== socket) return
                val event = TalkEventParser.parse(text) ?: return
                machine.event(event); TalkOverlay.update(machine.ui)
                // Ready to listen: the rising chime, once a Talk (a reconnect stays quiet), ahead of anything she says.
                // It goes on Talk's own voice channel, which silent mode doesn't mute, after a lead-in: the first moments
                // of a just-opened call channel are lost, and a car's Bluetooth call link needs about a second to open.
                // Until own61 it was the first sound written and he never heard it (2026-12-08).
                if (event is TalkEvent.Text && event.type == "config" && !chimed) {
                    chimed = true
                    val lead = if (communicationDevice.routed) 1_500 else 800  // own61's 300 ms was still lost on the speaker
                    playback.offer(ByteArray(lead * 24 * 2))  // silence that keeps the channel playing while it opens
                    playback.offer(TalkChime.ready()); android.util.Log.i("Talk", "ready chime queued after $lead ms")
                }
                if (machine.ended) stopTalk()
                            }
            override fun onMessage(ws: WebSocket, bytes: ByteString) { if (ws === socket) playback.offer(bytes.toByteArray()) }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== socket || !running) return
                // Refused (unpaired or revoked): retrying can't help.
                if (response?.code == 401 || response?.code == 403) { TalkOverlay.notice("Talk isn't paired"); stopTalk(); return }
                dropped(url, secret)
            }
            // A plain close from the server comes after its hangup; anything else (a restart) is a drop.
            override fun onClosed(ws: WebSocket, code: Int, reason: String) { if (ws === socket && running) { if (code == 1000) stopTalk() else dropped(url, secret) } }
        })
        Handler(Looper.getMainLooper()).postDelayed({ if (running && socket != null && !audioStarted) { TalkOverlay.notice("Could not connect"); stopTalk() } }, 10_000)
    }

    /**
     * The connection went (an infinity deploy restart, the network changing, a tunnel blip): try again for up to
     * TalkPolicy.RECONNECT_MS, backing off, keeping the same conversation. Until own60 it tried once, after 0.3 s,
     * so a restart during a long Talk ended it.
     */
    private fun dropped(url: String, secret: String) {
        val now = SystemClock.elapsedRealtime()
        if (droppedAt == 0L) { droppedAt = now; flushPlayback(); TalkOverlay.notice("Reconnecting…"); updateNotification("Reconnecting…") }
        val delay = TalkPolicy.reconnectDelay(attempt++, now - droppedAt) ?: run { TalkOverlay.notice("Connection lost"); stopTalk(); return }
        socket = null
        Handler(Looper.getMainLooper()).postDelayed({ if (running && socket == null) connect(url, secret) }, delay)
    }

    private var audioStarted = false
    @Volatile private var framesWritten = 0
    @Volatile private var speakingAt = 0L
    /** The phone's own microphone for the car (the car's hands-free microphone is telephone-band). */
    private fun preferPhoneMic() {
        val builtIn = (getSystemService(AUDIO_SERVICE) as AudioManager).getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        recorder?.let { r -> builtIn?.let { runCatching { r.setPreferredDevice(it) } } }
    }
    /** stopTalk asks the speaker thread for the falling chime before it lets the track go. */
    @Volatile private var endChime = false
    private var chimed = false
    @Volatile private var speaker: AudioTrack? = null
    /** One conversation for the whole Talk, kept across a reconnect so she remembers what he just said. */
    private var session = ""
    // What the speaker played, 768 samples (32 ms at 24 kHz) per microphone frame, by its play head (own68).
    private val reference = PlayedReference()
    /** He talked over her: drop what is queued, what the speaker still holds, and its echo reference. */
    private fun flushPlayback() {
        playback.clear()
        speaker?.let { runCatching { it.pause(); it.flush(); it.play(); framesWritten = it.playbackHeadPosition } }
        reference.clear(framesWritten.toLong())
    }
    private val machine = TalkMachine { flushPlayback() }
    private fun startAudio(ws: WebSocket) {
        if (audioStarted) return
        audioStarted = true
        // On the phone itself, the plain speech-recognition microphone (own71): the processed call microphone's gain
        // and noise suppression change her echo from moment to moment, so the server's filter left traces of it
        // (measured 2026-12-08: 61 dB in, peaks of 12 out); plain, it takes her out completely (34 in, 0 out) and keeps
        // his voice clearer when he talks over her. The car and headsets keep the call microphone.
        val source = if (car == null && !communicationDevice.routed) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.VOICE_COMMUNICATION
        val rec = AudioRecord(source, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2)
        recorder = rec
        if (car != null) preferPhoneMic()
        endChime = false; framesWritten = 0; speakingAt = 0L
        // On the car or a headset: the call channel (the car's call link and volume). On the phone itself: the assistant
        // channel, which follows his media volume; the call channel played through the quiet speakerphone path at the
        // call volume (the owner, 2026-12-08: "Volume is really low in general"), and the call sound "isn't as nice"
        // (own70, the same night). The server's echo filter takes the reference from these frames either way.
        val usage = if (communicationDevice.routed) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT
        val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(24_000).build()
        speaker = track
        rec.startRecording(); track.play()
        recordThread = thread(name = "talk-mic") {
            val mic = ShortArray(512); val played = ShortArray(768)
            while (running) {
                if (rec.read(mic, 0, mic.size) == mic.size) {
                    // In the car the phone's microphone hears her from the stereo: it listens only once she has stopped
                    // (and the car's ~0.3 s Bluetooth delay has passed). He talks after her, or single-clicks.
                    val pending = framesWritten - (speaker?.playbackHeadPosition ?: framesWritten)
                    if (pending > 0) speakingAt = SystemClock.elapsedRealtime()
                    if (TalkPolicy.carMuted(car != null, SystemClock.elapsedRealtime() - speakingAt)) mic.fill(0)
                    reference.take((speaker?.playbackHeadPosition ?: framesWritten).toLong(), played)
                    socket?.send(ByteString.of(*TalkFrame.pack(mic, played)))  // the live socket: after a reconnect, the new one
                }
            }
            runCatching { rec.release() }
            if (recorder === rec) recorder = null
        }
        playThread = thread(name = "talk-speaker") {
            while (running) playback.takeOrNull()?.let { bytes ->
                val shorts = ShortArray(bytes.size / 2) { (bytes[it * 2].toInt() and 255 or (bytes[it * 2 + 1].toInt() shl 8)).toShort() }
                reference.wrote(framesWritten.toLong(), shorts)  // before it can play
                track.write(bytes, 0, bytes.size); framesWritten += bytes.size / 2
            }
            speaker = null
            // The falling chime, on this same voice channel (silent mode muted the system sound it used until own61):
            // what was still queued is dropped, the chime sounds, then the track goes.
            if (endChime) runCatching {
                track.pause(); track.flush(); track.play()
                val pcm = TalkChime.ended()
                track.write(pcm, 0, pcm.size); android.util.Log.i("Talk", "end chime written")
                SystemClock.sleep(pcm.size / 2 * 1000L / TalkChime.RATE + 150)
            }
            track.stop(); track.release()
        }
    }

    private fun requestFocus() {
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attrs).setOnAudioFocusChangeListener {
            // A phone call ringing or answered ends the Talk (it would go on listening and speaking over the call).
            if (it == AudioManager.AUDIOFOCUS_LOSS || (it == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT && io.heckel.ntfy.msg.SpeechPlayer.ringingOrInCall(this))) stopTalk()
        }.build()
        audio?.requestAudioFocus(focus!!)
    }
    @Synchronized private fun stopTalk(after: (() -> Unit)? = null) {
        active = false
        if (!running && socket == null) { after?.invoke(); stopSelf(); return }
        running = false
        TalkPolicy.live = false
        audioStarted = false
        socket?.close(1000, "stop"); socket = null
        runCatching { recorder?.stop() }
        // The falling chime (the speaker thread plays it), unless music is taking over (it would sound over it)
        // or a phone call is ringing.
        val chime = chimed && after == null && speaker != null && !io.heckel.ntfy.msg.SpeechPlayer.ringingOrInCall(this)
        endChime = chime
        playback.clear()
        recordThread?.interrupt(); playThread?.interrupt()
        unwatchPlayback()
        unwatchDevices()
        focus?.let { audio?.abandonAudioFocusRequest(it) }
        // The car keeps the call channel until the chime has sounded.
        if (chime) Handler(Looper.getMainLooper()).postDelayed({ if (!running) communicationDevice.release() }, 700) else communicationDevice.release()
        // Ended for a player push: what Talk paused stays paused, since the new playback takes over.
        if (pausedPlayer) { pausedPlayer = false; if (after == null) AudioPauseController.resume(this) }
        val main = Handler(Looper.getMainLooper())
        main.post {
            TalkOverlay.update(TalkUiState())
            TalkOverlay.show(this)
            after?.invoke()
        }
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    override fun onDestroy() { stopTalk(); instance = null; super.onDestroy() }
    override fun onBind(intent: Intent?) = null
    private fun updateNotification(text: String) { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text)) }
    /**
     * Shown as an ongoing call (own64): the call chip in the status bar, always there, and on the lock screen a call
     * notification with a red Hang up, where he ends any call. The pill hides while the phone is locked, and in the
     * car he could find neither it nor the old low notification, so he force-stopped the app (the owner, 2026-12-08).
     */
    private fun notification(text: String): Notification {
        val hangUp = PendingIntent.getService(this, 1, Intent(this, TalkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, TalkHistoryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        val her = androidx.core.app.Person.Builder().setName("infinity").setImportant(true).build()
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(io.heckel.ntfy.R.drawable.ic_talk_mic).setContentText(text)
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(her, hangUp)).setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true).setContentIntent(open).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setSilent(true).build()
    }
    private fun createChannel() {
        // A new channel: the old "talk" one was created low, and a channel's importance can't be raised afterwards.
        val manager = getSystemService(NotificationManager::class.java)
        runCatching { manager.deleteNotificationChannel("talk") }
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Talk", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null); enableVibration(false); lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
    }
    companion object { const val START = "io.heckel.ntfy.talk.START"; const val STOP = "io.heckel.ntfy.talk.STOP"; const val TOGGLE = "io.heckel.ntfy.talk.TOGGLE"; private const val CHANNEL = "talk-call"; private const val NOTIFICATION_ID = 91053
        @Volatile private var active = false
        @Volatile private var instance: TalkService? = null
        fun isRunning() = active
        const val EXTRA_ANSWERING = "answering"
        const val EXTRA_RESUME_AFTER = "resume_after"
        fun startExplicit(context: android.content.Context, answering: String? = null, resumeAfter: Boolean = false) { try { ContextCompat.startForegroundService(context, Intent(context, TalkService::class.java).setAction(START).putExtra(EXTRA_ANSWERING, answering).putExtra(EXTRA_RESUME_AFTER, resumeAfter)) } catch (e: Exception) { Toast.makeText(context, "Talk could not start", Toast.LENGTH_SHORT).show() } }
        fun stop(context: android.content.Context) { context.stopService(Intent(context, TalkService::class.java)) }
        fun start(context: android.content.Context) { try { ContextCompat.startForegroundService(context, Intent(context, TalkService::class.java).setAction(TOGGLE)) } catch (e: Exception) { Toast.makeText(context, "Talk could not start", Toast.LENGTH_SHORT).show() } }
        fun stopForPlayer(context: android.content.Context, after: () -> Unit) {
            val service = instance
            if (service == null) { TalkPolicy.live = false; active = false; after(); return }
            service.stopTalk(after)
        }
    }
}

private fun <T> LinkedBlockingQueue<T>.takeOrNull(): T? = try { take() } catch (_: InterruptedException) { null }
