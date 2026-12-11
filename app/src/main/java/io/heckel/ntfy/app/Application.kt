package io.heckel.ntfy.app

import io.heckel.ntfy.BuildConfig

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.google.android.material.color.DynamicColors
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.service.SubscriberServiceManager
import io.heckel.ntfy.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class Application : Application() {
    val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val repository by lazy {
        val repository = Repository.getInstance(applicationContext)
        if (repository.getRecordLogs()) {
            Log.setRecord(true)
        }
        repository
    }

    override fun onCreate() {
        super.onCreate()
        if (repository.getDynamicColorsEnabled()) {
            DynamicColors.applyToActivitiesIfAvailable(this)
        }
        registerNetworkCallback()
        io.heckel.ntfy.msg.SpeechStopOverlay.install(this)
        // own53 could hide the pill by accident (a swipe down that began on it); bring it back once.
        // Every update brings the pill back on (the owner, 2026-12-08: "talk pill is disabled by default every time
        // the app is reinstalled"); only the Settings switch turns it off for good, and only until the next update.
        getSharedPreferences("talk", MODE_PRIVATE).let { p -> if (p.getInt("shown_version", 0) != BuildConfig.VERSION_CODE) p.edit().putBoolean("shown", true).putInt("shown_version", BuildConfig.VERSION_CODE).apply() }
        io.heckel.ntfy.talk.TalkOverlay.show(this)
        // Once more a moment later: a process started by an update or a push can come up before the window
        // system will take its overlay (own54: the pill was missing after the update).
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ io.heckel.ntfy.talk.TalkOverlay.show(this) }, 3000)
        registerTalkOverlayReceiver()
        // Pebble build (-pebble-own7): nothing stale outlives a day, whatever happens to a delete (the owner,
        // 2026-11-21). Set once over his old setting; he can still change it in Settings afterwards.
        ioScope.launch {
            val prefs = getSharedPreferences(Repository.SHARED_PREFS_ID, MODE_PRIVATE)
            repository.hideCommandNotifications()
            if (!prefs.getBoolean("PebbleAutoDeleteOneDay", false)) {
                repository.setAutoDeleteSeconds(Repository.AUTO_DELETE_ONE_DAY_SECONDS)
                prefs.edit().putBoolean("PebbleAutoDeleteOneDay", true).apply()
            }
        }
    }

    private fun registerNetworkCallback() {
        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            // If there's already a default network at registration time, registerDefaultNetworkCallback
            // will deliver an initial onAvailable for it. That's not a real transition, so skip the
            // first onAvailable in that case to avoid a spurious reconnect on every cold start.
            private var skipInitialAvailable = connectivityManager.activeNetwork != null

            override fun onAvailable(network: Network) {
                if (skipInitialAvailable) {
                    skipInitialAvailable = false
                    Log.d(TAG, "Skipping initial onAvailable for pre-existing default network ($network)")
                    return
                }
                // Force reconnect of all WebSocket/JSON connections so they're rebound to the new
                // default network. This catches Wi-Fi <-> cellular handoffs and similar transitions
                // where the underlying socket is bound to a network that's no longer the default.
                // Without this, broken connections would only be detected via the (potentially
                // long) ping/pong timeout.
                Log.i(TAG, "Default network available ($network); forcing reconnect of all connections")
                ioScope.launch {
                    repository.getSubscriptions()
                        .map { it.baseUrl }
                        .distinct()
                        .forEach { repository.incrementConnectionForceReconnectVersion(it) }
                    SubscriberServiceManager.refresh(this@Application)
                }
            }
            override fun onLost(network: Network) {
                // Once we've observed a loss, any subsequent onAvailable is a real transition.
                skipInitialAvailable = false
                Log.i(TAG, "Default network lost ($network); refreshing subscriber service")
                SubscriberServiceManager.refresh(this@Application)
            }
        })
    }

    private fun registerTalkOverlayReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> io.heckel.ntfy.talk.TalkOverlay.dismiss()
                    Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON -> io.heckel.ntfy.talk.TalkOverlay.show(context)
                }
            }
        }
        ContextCompat.registerReceiver(this, receiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    companion object {
        private const val TAG = "NtfyApplication"
    }
}
