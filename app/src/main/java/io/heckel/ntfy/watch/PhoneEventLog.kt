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
 *
 * From own76 the change itself is also sent straight to infinity (POST /phone/event over HTTPS, with Talk's key), with
 * what it is: which Bluetooth device, screen on or off, charger, battery, call state, ElevenReader's player, a Voice
 * notification, and (own77) the Wi-Fi network's name, thermal status and each location fix Android computes anyway. infinity acts on it at once, without the loop's look, and it arrives even while the phone's SSH
 * tunnel is down (leaving home, as the car connects). The log line stays: it wakes the loop for what only it reads.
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
    private class ReaderCallback(val mc: android.media.session.MediaController) : android.media.session.MediaController.Callback() {
        private var state = -1; private var pos = 0L; private var at = 0L; private var speed = 1f
        override fun onMetadataChanged(metadata: android.media.MediaMetadata?) { media(mc) }
        override fun onPlaybackStateChanged(s: android.media.session.PlaybackState?) {
            if (s == null) return
            val expected = if (state == android.media.session.PlaybackState.STATE_PLAYING) pos + ((s.lastPositionUpdateTime - at) * speed).toLong() else pos
            val jumped = Math.abs(s.position - expected) > 3_000
            if (s.state != state || jumped) media(mc)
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
            val cb = ReaderCallback(mc); mc.registerCallback(cb, android.os.Handler(android.os.Looper.getMainLooper()))
            readerControllers[mc.sessionToken] = mc; readerCallbacks[mc.sessionToken] = cb; media(mc)
        }
    }

    fun note(kind: String) { Log.i(TAG, kind) }

    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** One change, sent to infinity: {kind, data, at}. Retried briefly; the log line and the loop's look are the fallback. */
    fun send(kind: String, data: org.json.JSONObject) {
        val c = registered ?: return
        val base = io.heckel.ntfy.talk.TalkPrefs.url(c)?.replaceFirst("wss://", "https://")?.replaceFirst("ws://", "http://")?.substringBefore("/voice/") ?: return
        val secret = io.heckel.ntfy.talk.TalkPrefs.secret(c) ?: return
        val body = org.json.JSONObject().put("kind", kind).put("data", data).put("at", System.currentTimeMillis()).toString()
        sender.execute {
            for (delay in longArrayOf(0, 1_000, 3_000, 10_000)) {
                if (delay > 0) try { Thread.sleep(delay) } catch (_: InterruptedException) { return@execute }
                try {
                    val conn = java.net.URL("$base/phone/event").openConnection() as java.net.HttpURLConnection
                    conn.requestMethod = "POST"; conn.connectTimeout = 8_000; conn.readTimeout = 8_000; conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json"); conn.setRequestProperty("Authorization", "Bearer $secret")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    val status = conn.responseCode; conn.disconnect()
                    if (status in 200..299 || status in 400..499) return@execute
                } catch (e: Exception) { Log.w(TAG, "send $kind: ${e.javaClass.simpleName}") }
            }
        }
    }

    /** ElevenReader's player as infinity's reader guard reads it (the same fields as ExternalMedia's EXT_STATE). */
    private fun readerJson(mc: android.media.session.MediaController): org.json.JSONObject {
        val s = mc.playbackState; val m = mc.metadata
        val pos = s?.let { st -> if (st.state == android.media.session.PlaybackState.STATE_PLAYING && st.lastPositionUpdateTime > 0)
            st.position + ((android.os.SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong() else st.position }
        return org.json.JSONObject().put("state", s?.state ?: -1).put("position_ms", pos ?: -1).put("speed", s?.playbackSpeed ?: 0f)
            .put("actions", s?.actions ?: 0L).put("repeat_mode", -1).put("shuffle_mode", -1)
            .put("duration_ms", m?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: -1)
            .put("title", m?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) ?: "")
            .put("artist", m?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST) ?: "")
            .put("album", m?.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM) ?: "")
            .put("media_id", m?.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID) ?: "")
            .put("uptime_ms", android.os.SystemClock.elapsedRealtime())
            .put("clock", java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date()))
    }
    private fun media(mc: android.media.session.MediaController) { note("media"); runCatching { send("media", readerJson(mc)) } }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF -> { note("screen"); send("screen", org.json.JSONObject().put("on", i.action == Intent.ACTION_SCREEN_ON)) }
                Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED -> { note("power"); send("power", org.json.JSONObject().put("plugged", i.action == Intent.ACTION_POWER_CONNECTED)) }
                BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    note("bt")
                    // The last two bytes of the address, as infinity's watch keeps devices ("09:9C"), and its name.
                    val d: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    val address = runCatching { d?.address }.getOrNull()
                    if (address != null) send("bt", org.json.JSONObject().put("suffix", address.takeLast(5).uppercase()).put("name", runCatching { d?.name }.getOrNull() ?: org.json.JSONObject.NULL).put("connected", i.action == BluetoothDevice.ACTION_ACL_CONNECTED).put("transport", i.getIntExtra("android.bluetooth.device.extra.TRANSPORT", -1)))
                }
                Intent.ACTION_BATTERY_CHANGED -> {
                    // Android sends this every few seconds while charging: only a new level, or a whole degree.
                    val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val tenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
                    if (level != lastLevel || Math.abs(tenths - lastTenths) >= 10) {
                        val first = lastLevel == -1
                        lastLevel = level; lastTenths = tenths
                        if (!first) { note("battery"); send("battery", org.json.JSONObject().put("level", level).put("temperatureC", tenths / 10.0)) }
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
            // With location info (own77): the Wi-Fi network's name, as `cmd wifi status` gives it to the watch loop.
            val flags = if (Build.VERSION.SDK_INT >= 31) ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO else 0
            val cb = object : ConnectivityManager.NetworkCallback(flags) {
                override fun onAvailable(network: Network) { note("network") }
                override fun onLost(network: Network) { lastTransport = ""; note("network"); wifi(null, true) }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val t = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) "wifi" else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) "cell" else "other"
                    if (t != lastTransport) { lastTransport = t; note("network") }
                    if (t == "wifi") {
                        val known = { x: String? -> x?.takeIf { it.isNotBlank() && it != android.net.wifi.WifiManager.UNKNOWN_SSID } }
                        // The callback's own copy, else Wi-Fi's (the callback's came back hidden on his Pixel, 2026-12-10).
                        val ssid = known((if (Build.VERSION.SDK_INT >= 29) caps.transportInfo as? android.net.wifi.WifiInfo else null)?.ssid)
                            ?: known(runCatching { @Suppress("DEPRECATION") app.getSystemService(android.net.wifi.WifiManager::class.java).connectionInfo.ssid }.getOrNull())
                        if (ssid != null) wifi(ssid.removeSurrounding("\""), true) else Log.i(TAG, "wifi name hidden")
                    } else wifi(null, true)
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }.onFailure { Log.w(TAG, "network: ${it.message}") }
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val pm = app.getSystemService(PowerManager::class.java)
                val l = PowerManager.OnThermalStatusChangedListener { status -> note("thermal"); send("thermal", org.json.JSONObject().put("status", status)) }
                pm.addThermalStatusListener(app.mainExecutor, l)
                thermalListener = l
            }
        }.onFailure { Log.w(TAG, "thermal: ${it.message}") }
        // Calls need READ_PHONE_STATE (granted by grant-permissions.sh); without it the backstop look still sees them.
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val tm = app.getSystemService(TelephonyManager::class.java)
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener, TelephonyCallback.ServiceStateListener {
                    // The cell service (own80): in or out of service, sent only when that changes; infinity's cell watch reads.
                    private var lastService = -1
                    override fun onServiceStateChanged(ss: android.telephony.ServiceState) {
                        if (ss.state == lastService) return
                        lastService = ss.state
                        note("cell")
                        send("cell", org.json.JSONObject().put("inService", ss.state == android.telephony.ServiceState.STATE_IN_SERVICE).put("state", ss.state))
                    }
                    override fun onCallStateChanged(state: Int) {
                        note("call")
                        send("call", org.json.JSONObject().put("state", when (state) { TelephonyManager.CALL_STATE_RINGING -> "ringing"; TelephonyManager.CALL_STATE_OFFHOOK -> "offhook"; else -> "idle" }))
                    }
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
        // Every fix Android works out for any app (Maps, the Pixel's own services), as it comes: no fix of our own, so
        // no extra GPS. Sent at most every 30 s unless he moved 150 m, and only fixes within 500 m.
        runCatching {
            val lm = app.getSystemService(android.location.LocationManager::class.java)
            val l = android.location.LocationListener { loc -> location(loc) }
            lm.requestLocationUpdates(android.location.LocationManager.PASSIVE_PROVIDER, 0L, 0f, l, android.os.Looper.getMainLooper())
            locationListener = l
        }.onFailure { Log.w(TAG, "location: ${it.message}") }
        // own84: this app was updated (or first started at this build): infinity is told by the app itself, since its
        // phone watch can miss the install (its loop ended during own83's, so the new build went unnoticed).
        runCatching {
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
            val prefs = app.getSharedPreferences("infinity_phone_events", Context.MODE_PRIVATE)
            if (prefs.getLong("reported_version", -1L) != code) {
                send("update", org.json.JSONObject().put("package", app.packageName).put("version_code", code).put("version_name", info.versionName ?: ""))
                prefs.edit().putLong("reported_version", code).apply()
            }
        }.onFailure { Log.w(TAG, "update: ${it.message}") }
        note("ready")
    }

    private var lastWifi: String? = "unset"
    private fun wifi(ssid: String?, changed: Boolean) {
        if (!changed || ssid == lastWifi) return
        lastWifi = ssid
        send("wifi", org.json.JSONObject().put("ssid", ssid ?: org.json.JSONObject.NULL))
    }
    private var locationListener: android.location.LocationListener? = null
    private var lastSent: android.location.Location? = null
    private fun location(loc: android.location.Location) {
        if (!loc.hasAccuracy() || loc.accuracy > 500) return
        val prev = lastSent
        if (prev != null && loc.time - prev.time < 30_000 && loc.distanceTo(prev) < 150) return
        lastSent = loc
        send("location", org.json.JSONObject().put("lat", loc.latitude).put("lon", loc.longitude).put("acc", loc.accuracy.toDouble())
            .put("spd", if (loc.hasSpeed()) loc.speed.toDouble() else org.json.JSONObject.NULL).put("provider", loc.provider ?: "").put("time", loc.time))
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
        locationListener?.let { l -> runCatching { app.getSystemService(android.location.LocationManager::class.java).removeUpdates(l) } }
        locationListener = null; lastWifi = "unset"; lastSent = null
        sessionsListener?.let { l -> runCatching { app.getSystemService(android.media.session.MediaSessionManager::class.java).removeOnActiveSessionsChangedListener(l) } }
        sessionsListener = null
        for ((token, mc) in readerControllers) readerCallbacks[token]?.let { runCatching { mc.unregisterCallback(it) } }
        readerControllers.clear(); readerCallbacks.clear()
    }
}
