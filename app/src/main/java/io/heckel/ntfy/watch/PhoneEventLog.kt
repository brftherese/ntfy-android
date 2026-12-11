package io.heckel.ntfy.watch

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log

/**
 * infinity's phone watch wakes on what Android tells this app, instead of looking every few seconds (the owner,
 * 2026-12-10: "Things should be pushing or hooking, not polling"). Each change is one line in Android's log, tag
 * InfinityEvent, holding only the kind of change ("screen", "power", "notification messaging"): never a name, number
 * or text. The watch loop on the phone (infinity's src/lib/phone/watch.js, WATCH_LOOP) waits on that tag and takes its
 * look the moment a line appears. Hosted by the notification listener, which Android keeps bound.
 */
object PhoneEventLog {
    private const val TAG = "InfinityEvent"
    private var registered: Context? = null
    private var lastLevel = -1
    private var lastTenths = Int.MIN_VALUE
    private var lastTransport = ""
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var callCallback: Any? = null
    private var sessionsListener: android.media.session.MediaSessionManager.OnActiveSessionsChangedListener? = null
    private val readerControllers = mutableMapOf<android.media.session.MediaSession.Token, android.media.session.MediaController>()
    private const val READER = "io.elevenlabs.readerapp"

    // ElevenReader's player (infinity's reader guard, src/lib/books/reader-guard.js): "media" only when something real
    // happened, never on its routine position updates: play/pause, a new item, or a position that doesn't follow the
    // clock (more than 3 s off where it should be: a seek, a jump back, a loop).
    private class ReaderCallback : android.media.session.MediaController.Callback() {
        private var state = -1; private var pos = 0L; private var at = 0L; private var speed = 1f
        override fun onMetadataChanged(metadata: android.media.MediaMetadata?) { note("media") }
        override fun onPlaybackStateChanged(s: android.media.session.PlaybackState?) {
            if (s == null) return
            val expected = if (state == android.media.session.PlaybackState.STATE_PLAYING) pos + ((s.lastPositionUpdateTime - at) * speed).toLong() else pos
            val jumped = Math.abs(s.position - expected) > 3_000
            if (s.state != state || jumped) note("media")
            state = s.state; pos = s.position; at = s.lastPositionUpdateTime; speed = if (s.playbackSpeed > 0f) s.playbackSpeed else 1f
        }
    }
    private val readerCallbacks = mutableMapOf<android.media.session.MediaSession.Token, ReaderCallback>()

    private fun follow(controllers: List<android.media.session.MediaController>?) {
        val now = controllers.orEmpty().filter { it.packageName == READER }
        for ((token, mc) in readerControllers.toMap()) if (now.none { it.sessionToken == token }) {
            readerCallbacks.remove(token)?.let { mc.unregisterCallback(it) }; readerControllers.remove(token)
        }
        for (mc in now) if (mc.sessionToken !in readerControllers) {
            val cb = ReaderCallback(); mc.registerCallback(cb, android.os.Handler(android.os.Looper.getMainLooper()))
            readerControllers[mc.sessionToken] = mc; readerCallbacks[mc.sessionToken] = cb; note("media")
        }
    }

    fun note(kind: String) { Log.i(TAG, kind) }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF -> note("screen")
                Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED -> note("power")
                BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> note("bt")
                Intent.ACTION_BATTERY_CHANGED -> {
                    // Android sends this every few seconds while charging: only a new level, or a whole degree.
                    val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val tenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
                    if (level != lastLevel || Math.abs(tenths - lastTenths) >= 10) {
                        val first = lastLevel == -1
                        lastLevel = level; lastTenths = tenths
                        if (!first) note("battery")
                    }
                }
            }
        }
    }

    fun start(c: Context) {
        if (registered != null) return
        val app = c.applicationContext
        registered = app
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED); addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED) else app.registerReceiver(receiver, filter)
        }.onFailure { Log.w(TAG, "receivers: ${it.message}") }
        // Wi-Fi or cellular, and each new network: the default network's changes.
        runCatching {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { note("network") }
                override fun onLost(network: Network) { lastTransport = ""; note("network") }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val t = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) "wifi" else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) "cell" else "other"
                    if (t != lastTransport) { lastTransport = t; note("network") }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }.onFailure { Log.w(TAG, "network: ${it.message}") }
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val pm = app.getSystemService(PowerManager::class.java)
                val l = PowerManager.OnThermalStatusChangedListener { note("thermal") }
                pm.addThermalStatusListener(app.mainExecutor, l)
                thermalListener = l
            }
        }.onFailure { Log.w(TAG, "thermal: ${it.message}") }
        // Calls need READ_PHONE_STATE (granted by grant-permissions.sh); without it the backstop look still sees them.
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val tm = app.getSystemService(TelephonyManager::class.java)
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) { note("call") }
                }
                tm.registerTelephonyCallback(app.mainExecutor, cb)
                callCallback = cb
            }
        }.onFailure { Log.w(TAG, "calls: ${it.message}") }
        runCatching {
            val msm = app.getSystemService(android.media.session.MediaSessionManager::class.java)
            val component = android.content.ComponentName(app, MessagesListener::class.java)
            val l = android.media.session.MediaSessionManager.OnActiveSessionsChangedListener { follow(it) }
            msm.addOnActiveSessionsChangedListener(l, component)
            sessionsListener = l
            follow(msm.getActiveSessions(component))
        }.onFailure { Log.w(TAG, "media: ${it.message}") }
        note("ready")
    }

    fun stop() {
        val app = registered ?: return
        registered = null
        runCatching { app.unregisterReceiver(receiver) }
        networkCallback?.let { cb -> runCatching { app.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        networkCallback = null
        if (Build.VERSION.SDK_INT >= 29) thermalListener?.let { l -> runCatching { app.getSystemService(PowerManager::class.java).removeThermalStatusListener(l) } }
        thermalListener = null
        if (Build.VERSION.SDK_INT >= 31) (callCallback as? TelephonyCallback)?.let { cb -> runCatching { app.getSystemService(TelephonyManager::class.java).unregisterTelephonyCallback(cb) } }
        callCallback = null
        sessionsListener?.let { l -> runCatching { app.getSystemService(android.media.session.MediaSessionManager::class.java).removeOnActiveSessionsChangedListener(l) } }
        sessionsListener = null
        for ((token, mc) in readerControllers) readerCallbacks[token]?.let { runCatching { mc.unregisterCallback(it) } }
        readerControllers.clear(); readerCallbacks.clear()
    }
}
