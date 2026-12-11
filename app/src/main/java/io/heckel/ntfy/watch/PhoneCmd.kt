package io.heckel.ntfy.watch

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.telephony.ServiceState
import android.telephony.TelephonyManager
import android.util.Log
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.util.splitTags
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Pebble build -pebble-own82: infinity's phone commands while its SSH link to the phone is down (it drops as he
 * leaves home's Wi-Fi) or Shizuku has stopped. infinity sends a hidden push tagged phone-cmd whose message is the
 * command it would have sent over the link ({id, t, ...}, src/lib/phone/commands.js); this app does what Android lets
 * an ordinary app do and POSTs {id, ok, result | error} to infinity's /phone/result with Talk's key. Acted on only
 * from his own server, never shown. Activities start from the background with the display-over-other-apps grant.
 *
 * Commands: url, navigate, intent, open, media, volume, info, torch, locate; and from own85 sh, a shell command with
 * Shizuku's access (the app holds its own Shizuku permission), which carries infinity's screen reads, taps, typing and
 * settings when the link is down (src/lib/phone/ssh.js › viaApp). shizuku-permission asks Shizuku for it once.
 *
 * Every command is signed (own85): the message is {p: payload, s: [HMAC-SHA256 of p]} keyed with the SHA-256 (hex) of
 * Talk's device secret, which only infinity (its stored hash) and this app know: the ntfy token alone, which several
 * of infinity's services hold, can't make one. A payload older than 5 minutes, or seen before, is refused.
 */
object PhoneCmd {
    private const val TAG = "InfinityPhoneCmd"
    const val TAG_CMD = "phone-cmd"
    private val worker = Executors.newSingleThreadExecutor()

    fun handles(subscription: Subscription, notification: Notification): Boolean =
        splitTags(notification.tags).contains(TAG_CMD) &&
            (Uri.parse(subscription.baseUrl).host ?: "").let { it == "frft.org" || it.endsWith(".frft.org") }

    private val seen = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    /** The payload, if infinity signed it for this phone and it is fresh and new. */
    private fun verified(c: Context, message: String): JSONObject? {
        val m = runCatching { JSONObject(message) }.getOrNull() ?: return null
        val p = m.optString("p").ifEmpty { return null }
        val sigs = m.optJSONArray("s") ?: return null
        val secret = io.heckel.ntfy.talk.TalkPrefs.secret(c) ?: return null
        val key = java.security.MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256")) }
        val mine = mac.doFinal(p.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        if ((0 until sigs.length()).none { java.security.MessageDigest.isEqual(sigs.optString(it).toByteArray(), mine.toByteArray()) }) { Log.w(TAG, "unsigned command refused"); return null }
        val c2 = runCatching { JSONObject(p) }.getOrNull() ?: return null
        if (Math.abs(System.currentTimeMillis() - c2.optLong("at")) > 5 * 60_000) { Log.w(TAG, "stale command refused"); return null }
        val id = c2.optString("id")
        synchronized(seen) {
            if (!seen.add(id)) return null
            while (seen.size > 500) seen.remove(seen.first())
        }
        return c2
    }

    fun run(context: Context, message: String) {
        val app = context.applicationContext
        val c = verified(app, message) ?: return
        val id = c.optString("id", "")
        worker.execute {
            val out = try {
                JSONObject().put("ok", true).put("result", perform(app, c))
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
            }
            Log.i(TAG, "${c.optString("t")}: ${if (out.optBoolean("ok")) "done" else out.optString("error")}")
            if (id.isNotEmpty()) reply(app, out.put("id", id))
        }
    }

    private fun perform(c: Context, cmd: JSONObject): Any = when (cmd.optString("t")) {
        "url" -> start(c, Intent(Intent.ACTION_VIEW, Uri.parse(need(cmd, "url"))))
        "navigate" -> start(c, Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${Uri.encode(need(cmd, "q").take(300))}&mode=d"))
            .setPackage("com.google.android.apps.maps"))
        "intent" -> intent(c, cmd)
        "open" -> open(c, cmd)
        "media" -> media(c, cmd.optString("action", "toggle"))
        "volume" -> volume(c, cmd)
        "info" -> info(c)
        "torch" -> torch(c, cmd.optString("action", "get"))
        "locate" -> locate(c)
        "sh" -> sh(need(cmd, "cmd"), cmd.optLong("timeoutMs", 30_000))
        "shizuku-permission" -> shizukuPermission()
        else -> throw IllegalArgumentException("the phone app can't do ${cmd.optString("t")} without infinity's link")
    }

    private fun need(cmd: JSONObject, key: String): String =
        cmd.optString(key, "").ifEmpty { throw IllegalArgumentException("$key is missing") }

    private fun start(c: Context, i: Intent): String {
        c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "done"
    }

    private fun intent(c: Context, cmd: JSONObject): String {
        val i = Intent(need(cmd, "action"))
        cmd.optString("data").takeIf { it.isNotEmpty() }?.let { i.data = Uri.parse(it) }
        val pkg = cmd.optString("package")
        val cls = cmd.optString("cls")
        if (pkg.isNotEmpty() && cls.isNotEmpty()) i.component = ComponentName(pkg, cls) else if (pkg.isNotEmpty()) i.setPackage(pkg)
        cmd.optJSONObject("extras")?.let { x ->
            for (k in x.keys()) when (val v = x.get(k)) {
                is Boolean -> i.putExtra(k, v)
                is Int -> i.putExtra(k, v)
                is Long -> i.putExtra(k, v)
                is Double -> i.putExtra(k, v.toFloat())
                else -> i.putExtra(k, v.toString())
            }
        }
        when (cmd.optString("target")) {
            "broadcast" -> c.sendBroadcast(i)
            "service" -> c.startService(i)
            else -> start(c, i)
        }
        return "done"
    }

    // As infinity's matchLauncher (src/lib/phone/direct.js): a package, or the name he says against each app's label.
    private fun squash(s: String) = s.lowercase().replace(Regex("\\bapp\\b"), "").replace(Regex("[^a-z0-9]"), "")
    private fun open(c: Context, cmd: JSONObject): String {
        val pm = c.packageManager
        val names = mutableListOf<String>()
        cmd.optJSONArray("names")?.let { for (n in 0 until it.length()) names += it.optString(n) }
        cmd.optString("app").takeIf { it.isNotEmpty() }?.let { names += it }
        val launchers = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val wanted = names.map { squash(it) }.filter { it.isNotEmpty() }
        val hit = names.firstNotNullOfOrNull { n -> launchers.firstOrNull { it.activityInfo.packageName == n } }
            ?: wanted.firstNotNullOfOrNull { w -> launchers.firstOrNull { squash(it.loadLabel(pm).toString()) == w } }
            ?: wanted.firstNotNullOfOrNull { w -> launchers.filter { squash(it.loadLabel(pm).toString()).contains(w) }.singleOrNull() }
            ?: throw IllegalArgumentException("no app called ${names.joinToString(" or ")} on the phone")
        val pkg = hit.activityInfo.packageName
        start(c, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(ComponentName(pkg, hit.activityInfo.name)))
        return "opened:$pkg"
    }

    private fun media(c: Context, action: String): String {
        val msm = c.getSystemService(MediaSessionManager::class.java)
        val sessions = msm.getActiveSessions(ComponentName(c, MessagesListener::class.java))
        val playing = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        val mc: MediaController = playing ?: sessions.firstOrNull() ?: throw IllegalStateException("nothing is playing on the phone")
        val t = mc.transportControls
        when (action) {
            "play" -> t.play()
            "pause" -> t.pause()
            "toggle" -> if (playing != null) t.pause() else t.play()
            "next" -> t.skipToNext()
            "previous" -> t.skipToPrevious()
            "stop" -> t.stop()
            else -> throw IllegalArgumentException("unknown media action $action")
        }
        return "done"
    }

    private val STREAMS = mapOf("media" to AudioManager.STREAM_MUSIC, "ring" to AudioManager.STREAM_RING, "alarm" to AudioManager.STREAM_ALARM)
    private fun volume(c: Context, cmd: JSONObject): JSONObject {
        val stream = cmd.optString("stream", "media")
        val n = STREAMS[stream] ?: throw IllegalArgumentException("unknown stream $stream")
        val am = c.getSystemService(AudioManager::class.java)
        val min = am.getStreamMinVolume(n)
        val max = am.getStreamMaxVolume(n)
        val previous = am.getStreamVolume(n)
        val action = cmd.optString("action", "get")
        val wanted = when (action) {
            "get" -> previous
            "set" -> cmd.optDouble("level", previous.toDouble()).toInt()
            "up", "down" -> {
                val steps = if (cmd.has("steps") && !cmd.isNull("steps")) cmd.optInt("steps") else if (stream == "media") 2 else 1
                previous + if (action == "up") steps else -steps
            }
            "mute" -> min
            "unmute" -> if (cmd.has("level") && !cmd.isNull("level")) cmd.optInt("level") else Math.round(max / 2.0).toInt()
            else -> throw IllegalArgumentException("unknown volume action $action")
        }.coerceIn(min, max)
        if (action != "get") am.setStreamVolume(n, wanted, 0)
        val r = JSONObject().put("stream", stream).put("level", am.getStreamVolume(n)).put("min", min).put("max", max)
        if (action != "get") r.put("previous", previous)
        return r
    }

    // The same fields as infinity's directInfo (src/lib/phone/direct.js).
    private fun info(c: Context): JSONObject {
        val battery = c.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val onWifi = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val bt = runCatching { c.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter?.isEnabled == true }.getOrDefault(false)
        val am = c.getSystemService(AudioManager::class.java)
        val silent = when (am.ringerMode) { AudioManager.RINGER_MODE_SILENT -> "on"; AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "off" }
        val cell = runCatching {
            if (Build.VERSION.SDK_INT >= 26) c.getSystemService(TelephonyManager::class.java).serviceState?.state == ServiceState.STATE_IN_SERVICE else null
        }.getOrNull()
        return JSONObject()
            .put("battery", battery.toString())
            .put("wifi", if (onWifi) "on" else "off")
            .put("bluetooth", if (bt) "on" else "off")
            .put("volume_media", am.getStreamVolume(AudioManager.STREAM_MUSIC).toString())
            .put("volume_ring", am.getStreamVolume(AudioManager.STREAM_RING).toString())
            .put("silent", silent)
            .put("screen", if (c.getSystemService(PowerManager::class.java).isInteractive) "on" else "off")
            .put("cell", when (cell) { true -> "service"; false -> "noservice"; else -> "unknown" })
            .put("time", java.text.SimpleDateFormat("HH.mm", java.util.Locale.US).format(java.util.Date()))
            .put("via", "ntfy app")
    }

    @Volatile private var torchOn: String? = null
    private fun torch(c: Context, action: String): JSONObject {
        val previous = torchOn
        if (action == "on" || action == "off") {
            val cam = c.getSystemService(CameraManager::class.java)
            val id = cam.cameraIdList.firstOrNull { cam.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                ?: throw IllegalStateException("the phone has no flashlight")
            cam.setTorchMode(id, action == "on")
            torchOn = action
        } else if (action != "get") throw IllegalArgumentException("unknown flashlight action $action")
        return JSONObject().put("setting", "flashlight").put("state", torchOn ?: JSONObject.NULL).put("previous", previous ?: JSONObject.NULL)
    }

    // One fresh fix (fused, else GPS), at most 25 s.
    private fun locate(c: Context): JSONObject {
        if (c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) throw IllegalStateException("the app has no location permission")
        if (Build.VERSION.SDK_INT < 30) throw IllegalStateException("Android too old for a one-time fix")
        val lm = c.getSystemService(LocationManager::class.java)
        val provider = if (Build.VERSION.SDK_INT >= 31 && lm.hasProvider(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER
        val done = CountDownLatch(1)
        var fix: android.location.Location? = null
        lm.getCurrentLocation(provider, null, Executors.newSingleThreadExecutor()) { fix = it; done.countDown() }
        done.await(25, TimeUnit.SECONDS)
        val f = fix ?: throw IllegalStateException("no location within 25 s")
        return JSONObject().put("lat", f.latitude).put("lon", f.longitude).put("acc", f.accuracy.toDouble())
            .put("spd", if (f.hasSpeed()) f.speed.toDouble() else JSONObject.NULL).put("age_s", (System.currentTimeMillis() - f.time) / 1000)
    }

    private fun shizukuReady() {
        if (!rikka.shizuku.Shizuku.pingBinder()) {
            val got = CountDownLatch(1)
            val l = rikka.shizuku.Shizuku.OnBinderReceivedListener { got.countDown() }
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(l)
            got.await(3, TimeUnit.SECONDS)
            rikka.shizuku.Shizuku.removeBinderReceivedListener(l)
        }
        if (!rikka.shizuku.Shizuku.pingBinder()) throw IllegalStateException("Shizuku isn't running")
    }

    private fun shizukuPermission(): String {
        shizukuReady()
        if (rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return "granted"
        rikka.shizuku.Shizuku.requestPermission(85)
        return "asked"
    }

    // A shell command with Shizuku's access, as infinity's rish over the link gives: {code, stdout, stderr}.
    private fun sh(command: String, timeoutMs: Long): JSONObject {
        shizukuReady()
        if (rikka.shizuku.Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) throw IllegalStateException("the ntfy app has no Shizuku permission")
        // newProcess is private in API 13 (Shizuku prefers a bound user service); this is the same remote process rish uses.
        val m = rikka.shizuku.Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        val p = m.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
        p.outputStream.close()
        val out = java.io.ByteArrayOutputStream(); val err = java.io.ByteArrayOutputStream()
        val readers = listOf(Thread { p.inputStream.copyTo(out) }, Thread { p.errorStream.copyTo(err) }).onEach { it.start() }
        // Shizuku's remote process answers exitValue() with IllegalStateException while it runs, which Java's timed
        // waitFor doesn't expect (own85: "process hasn't exited" at once): the plain wait, in a thread, with a limit.
        var exit = -1
        val waiter = Thread { exit = runCatching { p.waitFor() }.getOrDefault(-1) }.apply { start() }
        waiter.join(timeoutMs.coerceIn(1_000, 170_000))
        val ended = !waiter.isAlive
        if (!ended) p.destroy()
        readers.forEach { it.join(2_000) }
        val cap = { b: java.io.ByteArrayOutputStream -> b.toString("UTF-8").let { if (it.length > 3_000_000) it.takeLast(3_000_000) else it } }
        return JSONObject().put("code", if (ended) exit else 124).put("stdout", cap(out)).put("stderr", cap(err)).put("uncertain", !ended)
    }

    private fun reply(c: Context, body: JSONObject) {
        val base = io.heckel.ntfy.talk.TalkPrefs.url(c)?.replaceFirst("wss://", "https://")?.replaceFirst("ws://", "http://")?.substringBefore("/voice/") ?: return
        val secret = io.heckel.ntfy.talk.TalkPrefs.secret(c) ?: return
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        for (delay in longArrayOf(0, 1_000, 3_000, 10_000)) {
            if (delay > 0) try { Thread.sleep(delay) } catch (_: InterruptedException) { return }
            try {
                val conn = java.net.URL("$base/phone/result").openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"; conn.connectTimeout = 8_000; conn.readTimeout = 8_000; conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json"); conn.setRequestProperty("Authorization", "Bearer $secret")
                conn.outputStream.use { it.write(bytes) }
                val status = conn.responseCode; conn.disconnect()
                if (status in 200..499) return
            } catch (e: Exception) { Log.w(TAG, "reply: ${e.javaClass.simpleName}") }
        }
    }
}
