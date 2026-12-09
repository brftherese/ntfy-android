package io.heckel.ntfy.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import io.heckel.ntfy.player.PlayerService
import io.heckel.ntfy.msg.SpeechPlayer
import io.heckel.ntfy.util.Log

/** The communication route used by ListenActivity and Talk. */
class CommunicationDeviceSession(private val context: Context) {
    private var changed = false
    private var oldMode = AudioManager.MODE_NORMAL
    /** Whether a Bluetooth call device is ours now. */
    val routed get() = changed

    fun start(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "phone"
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val device = audio.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == 26
        } ?: return "phone"
        return runCatching {
            oldMode = audio.mode
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            changed = audio.setCommunicationDevice(device)
            if (!changed) { audio.mode = oldMode; "phone" }
            else device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth"
        }.getOrElse { audio.mode = oldMode; "phone" }
    }

    fun release() {
        if (!changed || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        changed = false
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // Only our own change is undone: a phone call that began meanwhile keeps its audio.
        runCatching { audio.clearCommunicationDevice(); if (audio.mode == AudioManager.MODE_IN_COMMUNICATION && !SpeechPlayer.ringingOrInCall(context)) audio.mode = oldMode }
            .onFailure { Log.w("CommunicationDevice", "Could not give the call device back", it) }
    }
}

/** Pauses media which ignores transient audio focus, and resumes only what it paused. */
object AudioPauseController {
    private var pausedOtherMedia = false

    @Synchronized fun pause(context: Context): Boolean {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // infinity's own player first, directly (2026-11-26: the pause key went to it, so it never knew speech had
        // paused it, and the play key afterwards went nowhere). The key is then only for another app still playing.
        var paused = PlayerService.pauseForSpeechNow()
        if (paused) Thread.sleep(250)
        if (audio.isMusicActive) {
            mediaKey(audio, KeyEvent.KEYCODE_MEDIA_PAUSE)
            pausedOtherMedia = true
            paused = true
        }
        return paused
    }

    @Synchronized fun resume(context: Context) {
        PlayerService.resumeAfterSpeech()
        if (!pausedOtherMedia) return
        pausedOtherMedia = false
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (!audio.isMusicActive && !SpeechPlayer.inCall(context)) mediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY)
    }

    private fun mediaKey(audio: AudioManager, code: Int) {
        runCatching {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }.onFailure { Log.w("AudioPause", "Media key $code not sent", it) }
    }
}
