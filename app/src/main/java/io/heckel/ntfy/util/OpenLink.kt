package io.heckel.ntfy.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri

/**
 * An ACTION_VIEW intent for a link on a card. A mail.google.com link goes to the Gmail app (infinity, 2026-12-09):
 * on his Pixel only Chrome answers such a link unnamed, and Chrome shows Gmail's home page, never the message.
 * Named, Gmail takes it itself (its InterceptedAppLinkAlias). Gmail missing: the link opens as before.
 */
fun viewIntent(context: Context, url: String): Intent = viewIntent(context, url.toUri())

fun viewIntent(context: Context, uri: Uri): Intent {
    val intent = Intent(Intent.ACTION_VIEW, uri)
    if (uri.host.equals("mail.google.com", ignoreCase = true)) {
        val gmail = Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.gm")
        if (gmail.resolveActivity(context.packageManager) != null) return gmail
    }
    return intent
}
