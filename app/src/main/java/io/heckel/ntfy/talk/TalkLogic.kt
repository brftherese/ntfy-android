package io.heckel.ntfy.talk

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What the speaker has actually played, for the server's echo filter: each microphone frame carries the
 * samples that sounded during it. Until own68 the reference was taken as samples were *written* to the
 * speaker, whose half-second buffer put it ~0.5 s ahead of the sound, past the filter's 0.26 s of history:
 * it removed nothing (0.03 dB), and on his Pixel 11 (2026-12-08) her "Let me check." came back as his turn.
 * Indexes are speaker frames, as playbackHeadPosition counts them.
 */
class PlayedReference(private val size: Int = 48_000, private val lead: Int = 1_536) {
    private val ring = ShortArray(size)
    private var written = 0L
    private var taken = 0L
    @Synchronized fun wrote(at: Long, samples: ShortArray) {
        samples.forEachIndexed { i, v -> ring[((at + i) % size).toInt()] = v }
        written = at + samples.size
    }
    /** Whatever was written past [at] will not play (flushed). */
    @Synchronized fun clear(at: Long) { written = at }
    /** The [out].size samples that end [lead] past the play head; it follows the head when it jumps or stalls.
     *  The lead (64 ms): as each of her lines started, the head lagged the sound and the first 60 ms of echo got
     *  through, enough for her to stop herself (own68, 2026-12-08). The filter keeps 256 ms, so early is safe. */
    @Synchronized fun take(head: Long, out: ShortArray) {
        val target = head - out.size + lead
        if (kotlin.math.abs(taken - target) > out.size * 2) taken = target
        for (i in out.indices) {
            val at = taken + i
            out[i] = if (at >= 0 && at < written && at >= written - size) ring[(at % size).toInt()] else 0
        }
        taken += out.size
    }
}

/** Protocol-only code kept free of Android networking/audio details. */
object TalkFrame {
    const val MIC_SAMPLES = 512
    const val BYTES = MIC_SAMPLES * 2 * 2

    /** 512 mic samples followed by the 512 16-kHz samples represented by 24-kHz playback. */
    fun pack(mic: ShortArray, played24k: ShortArray): ByteArray {
        val out = ByteBuffer.allocate(BYTES).order(ByteOrder.LITTLE_ENDIAN)
        repeat(MIC_SAMPLES) { out.putShort(mic.getOrElse(it) { 0 }) }
        repeat(MIC_SAMPLES) {
            val position = it * 1.5
            val left = position.toInt()
            val fraction = position - left
            val a = played24k.getOrElse(left) { 0 }.toDouble()
            val b = played24k.getOrElse(left + 1) { 0 }.toDouble()
            out.putShort((a + (b - a) * fraction).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        return out.array()
    }
}

enum class TalkState { IDLE, CONNECTING, LISTENING, THINKING, SPEAKING, STOPPED }

data class TalkUiState(val state: TalkState = TalkState.IDLE, val caller: String = "", val agent: String = "", val note: String = "") {
    fun text(): String = when (state) {
        TalkState.IDLE, TalkState.STOPPED -> "Talk"
        TalkState.CONNECTING -> "Connecting…"
        TalkState.LISTENING -> "Listening\n${caller.ifBlank { "…" }}"
        TalkState.THINKING -> "Thinking\n${agent.ifBlank { "…" }}"
        TalkState.SPEAKING -> "Speaking\n${agent.ifBlank { "…" }}"
    }
}

sealed class TalkEvent {
    data class Text(val type: String, val text: String = "") : TalkEvent()
    data object Binary : TalkEvent()
}

object TalkEventParser {
    fun parse(json: String): TalkEvent? = runCatching {
        val o = com.google.gson.JsonParser.parseString(json).asJsonObject
        val type = o.get("type")?.asString ?: return null
        TalkEvent.Text(type, o.get("text")?.asString.orEmpty())
    }.getOrNull()
}

class TalkMachine(private val onFlush: () -> Unit = {}) {
    var ui = TalkUiState(); private set
    var ended = false; private set
    fun event(event: TalkEvent) {
        if (event !is TalkEvent.Text) return
        when (event.type) {
            "config" -> ui = ui.copy(state = TalkState.LISTENING)
            "listening" -> ui = ui.copy(state = TalkState.LISTENING)
            "idle" -> ui = ui.copy(state = TalkState.THINKING)
            "partial", "caller" -> ui = ui.copy(caller = event.text, state = TalkState.LISTENING)
            "agent_live", "agent", "working" -> ui = ui.copy(agent = event.text, state = TalkState.SPEAKING)
            "agent_done" -> ui = ui.copy(state = TalkState.LISTENING)
            "stop" -> onFlush()
            "note" -> ui = ui.copy(note = event.text)
            "hangup" -> { ended = true; ui = ui.copy(state = TalkState.STOPPED) }
        }
    }
}

object TalkPolicy {
    @Volatile var live = false
    fun maySpeakOrListen(): Boolean = !live
    fun mayAlert(priority: Int): Boolean = !live || priority >= 5
    fun shouldEndForPlayer(): Boolean = live
    /** Audio that ends a Talk when it starts: music, books, video and games; never Maps' spoken directions,
     *  notification sounds, ringtones or a call (android.media.AudioAttributes usage numbers). */
    fun endsTalk(usage: Int): Boolean = usage == 1 /* MEDIA */ || usage == 14 /* GAME */
    /** A Bluetooth call device: the car's or a headset's (AudioDeviceInfo TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET). */
    fun callDevice(type: Int): Boolean = type == 7 || type == 26
    /** A car's hands-free (by its Bluetooth name: his is "TOYOTA Corolla"), not earbuds or a headset. */
    private val CAR = Regex("(?i)\\b(toyota|lexus|honda|acura|ford|sync|lincoln|chevrolet|chevy|gmc|cadillac|buick|uconnect|jeep|dodge|chrysler|ram|subaru|mazda|nissan|infiniti|hyundai|kia|genesis|volkswagen|vw|audi|bmw|mini|mercedes|volvo|tesla|car|carplay|android auto|my car)\\b")
    fun isCar(name: String?): Boolean = name != null && CAR.containsMatchIn(name)
    /** In the car the microphone is off while she plays and for CAR_TAIL_MS after (the stereo's Bluetooth delay). */
    const val CAR_TAIL_MS = 600L
    fun carMuted(car: Boolean, sinceSpeaking: Long): Boolean = car && sinceSpeaking < CAR_TAIL_MS
    /** How long a dropped Talk keeps trying: longer than an infinity deploy restart. */
    const val RECONNECT_MS = 90_000L
    /** The wait before reconnect attempt n (0.5, 1, 2, 4, then every 5 s), or null once the window has passed. */
    fun reconnectDelay(attempt: Int, sinceDrop: Long): Long? =
        if (sinceDrop >= RECONNECT_MS) null else minOf(500L shl minOf(attempt, 4), 5_000L)
}

object TalkPrefs {
    private const val FILE = "talk"
    fun paired(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("url", null) != null
    fun url(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("url", null)
    fun secret(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("secret", null)
    fun shown(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("shown", true)
    fun setShown(context: Context, value: Boolean) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("shown", value).apply()
}

/**
 * Talk's chimes, so he knows without looking (the owner, 2026-12-08: "some brief audio signal to let me know when
 * conversation mode is activated in case I'm not looking at my screen when I triple click"): two rising notes when
 * it is ready to listen, two falling when it ends. PCM16LE mono 24 kHz, the rate her voice plays at.
 */
object TalkChime {
    const val RATE = 24_000
    fun ready(): ByteArray = notes(listOf(660.0 to 0.11, 990.0 to 0.17))
    fun ended(): ByteArray = notes(listOf(990.0 to 0.11, 660.0 to 0.17))
    private fun notes(parts: List<Pair<Double, Double>>, level: Double = 0.6): ByteArray {
        val samples = parts.flatMap { (hz, seconds) ->
            val n = (seconds * RATE).toInt(); val fade = (0.012 * RATE).toInt()
            (0 until n).map { i ->
                val env = minOf(1.0, i / fade.toDouble(), (n - 1 - i) / fade.toDouble())
                (kotlin.math.sin(2 * Math.PI * hz * i / RATE) * env * level * Short.MAX_VALUE).toInt().toShort()
            }
        }
        return ByteArray(samples.size * 2).also { out -> samples.forEachIndexed { i, s -> out[i * 2] = (s.toInt() and 255).toByte(); out[i * 2 + 1] = (s.toInt() shr 8).toByte() } }
    }
}
