package io.heckel.ntfy.watch

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

/**
 * claude.ai sign-in on his phone, by his own hands (2026-12-03), as the Pebble app's Claude plugin signs in:
 * claude.ai's own page in a WebView; once its sessionKey cookie is set, it is kept in this app's private storage
 * for ClaudeRelayReceiver and the page closes. infinity-claude://signout forgets it.
 */
class ClaudeSignInActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.data?.host == "signout") {
            prefs(this).edit().remove(KEY).apply()
            CookieManager.getInstance().setCookie("https://claude.ai", "sessionKey=; Max-Age=0")
            Toast.makeText(this, "infinity: signed out of claude.ai", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // A plain mobile Chrome user agent, without the WebView marker.
        web.settings.userAgentString = web.settings.userAgentString.replace("; wv", "")
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = WebViewClient()
        setContentView(web)
        web.loadUrl("https://claude.ai/login")
        handler.postDelayed(check, 1500)
    }

    private val check = object : Runnable {
        override fun run() {
            val cookies = CookieManager.getInstance().getCookie("https://claude.ai").orEmpty()
            val key = cookies.split(";").map { it.trim() }.firstOrNull { it.startsWith("sessionKey=") }?.removePrefix("sessionKey=")
            val path = runCatching { android.net.Uri.parse(web.url).path.orEmpty() }.getOrDefault("")
            if (!key.isNullOrEmpty() && !path.startsWith("/login") && !path.startsWith("/magic-link")) {
                prefs(this@ClaudeSignInActivity).edit().putString(KEY, key).apply()
                CookieManager.getInstance().flush()
                Toast.makeText(this@ClaudeSignInActivity, "infinity is signed in to claude.ai", Toast.LENGTH_LONG).show()
                finish()
                return
            }
            handler.postDelayed(this, 1500)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(check)
        super.onDestroy()
    }

    companion object {
        private const val KEY = "session"
        private fun prefs(context: Context) = context.getSharedPreferences("infinity_claude", Context.MODE_PRIVATE)
        fun session(context: Context): String? = prefs(context).getString(KEY, null)?.takeIf { it.isNotEmpty() }
    }
}
