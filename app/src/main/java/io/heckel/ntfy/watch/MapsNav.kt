package io.heckel.ntfy.watch

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.util.splitTags

/**
 * Pebble build -pebble-own81: the car connected while infinity's SSH link to the phone was down (it drops as he
 * leaves home's Wi-Fi, just as the car connects), so infinity can't start Maps over the link. It sends a hidden push
 * tagged maps-navigate whose message is the destination, and this app starts Google Maps' navigation to it. Acted
 * on only from his own server, never shown. Starting an activity from the background uses the app's display-over-
 * other-apps grant (grant-permissions.sh).
 */
object MapsNav {
    private const val TAG = "InfinityMapsNav"
    const val TAG_NAVIGATE = "maps-navigate"

    fun handles(subscription: Subscription, notification: Notification): Boolean =
        splitTags(notification.tags).contains(TAG_NAVIGATE) &&
            (Uri.parse(subscription.baseUrl).host ?: "").let { it == "frft.org" || it.endsWith(".frft.org") }

    fun navigate(context: Context, destination: String) {
        val q = destination.trim().take(300)
        if (q.isEmpty()) return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${Uri.encode(q)}&mode=d")).apply {
            setPackage("com.google.android.apps.maps")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
            Log.i(TAG, "navigation started")
        } catch (e: Exception) {
            Log.w(TAG, "Could not start navigation: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
