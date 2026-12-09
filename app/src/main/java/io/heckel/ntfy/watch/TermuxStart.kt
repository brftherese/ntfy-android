package io.heckel.ntfy.watch

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.util.splitTags

/**
 * Pebble build -pebble-own72: infinity's link to his phone is Termux holding an SSH tunnel. When Android stops
 * Termux, nothing on the Pixel 11 starts it again (Tasker did that on the old phone), so infinity sends a push
 * tagged termux-start and this app starts Termux's ~/infinity/start.sh through its RUN_COMMAND service. Acted on
 * only from his own server, never shown. Needs com.termux.permission.RUN_COMMAND (granted through Shizuku by
 * infinity's grant-permissions.sh) and allow-external-apps in Termux (set by infinity's setup line).
 */
object TermuxStart {
    private const val TAG = "InfinityTermuxStart"
    const val TAG_START = "termux-start"

    fun handles(subscription: Subscription, notification: Notification): Boolean =
        splitTags(notification.tags).contains(TAG_START) &&
            (Uri.parse(subscription.baseUrl).host ?: "").let { it == "frft.org" || it.endsWith(".frft.org") }

    fun start(context: Context) {
        val intent = Intent("com.termux.RUN_COMMAND").apply {
            setClassName("com.termux", "com.termux.app.RunCommandService")
            putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/home/infinity/start.sh")
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
            Log.i(TAG, "Termux start.sh started")
        } catch (e: Exception) {
            Log.w(TAG, "Could not start Termux: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
