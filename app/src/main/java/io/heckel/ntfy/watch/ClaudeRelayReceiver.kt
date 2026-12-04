package io.heckel.ntfy.watch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * claude.ai for infinity (2026-12-03). Cloudflare turns away claude.ai requests from his server, so infinity asks
 * this app to make them from his phone, signed in here by his own hands (ClaudeSignInActivity). Only infinity's
 * Shizuku shell can send this broadcast (DUMP). It carries a one-time infinity URL: the app reads the request
 * there (a claude.ai path only), adds his sessionKey, and posts claude.ai's answer back to the same URL.
 */
class ClaudeRelayReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val url = intent.getStringExtra("url")
        val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (uri == null || uri.scheme != "https" || uri.host != "infinity.frft.org" || !uri.path.orEmpty().startsWith("/claude-relay/")) {
            setResultData("rejected")
            return
        }
        val pending = goAsync()
        val app = context.applicationContext
        Thread {
            try { relay(app, url) } catch (e: Exception) { Log.w(TAG, "relay failed", e) } finally { pending.finish() }
        }.start()
        setResultData("ok")
    }

    private fun relay(context: Context, url: String) {
        val spec = client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return
            JSONObject(r.body?.string().orEmpty())
        }
        val answer = JSONObject()
        val session = ClaudeSignInActivity.session(context)
        val path = spec.optString("path")
        if (session == null) {
            answer.put("error", "no_session")
        } else if (!path.startsWith("/") || path.startsWith("//") || path.contains("@") || path.contains("\\")) {
            answer.put("error", "refused path")
        } else {
            try {
                val method = spec.optString("method", "GET").uppercase()
                val org = spec.optString("org").takeIf { it.isNotEmpty() && it != "null" }
                val builder = Request.Builder().url("https://claude.ai$path")
                val headers = spec.optJSONObject("headers")
                headers?.keys()?.forEach { name ->
                    if (name.lowercase() in ALLOWED_HEADERS) builder.header(name, headers.optString(name))
                }
                builder.header("Cookie", "sessionKey=$session" + (org?.let { "; lastActiveOrg=$it" } ?: ""))
                val body = spec.optString("body").takeIf { it.isNotEmpty() && it != "null" }
                if (method == "GET") builder.get()
                else builder.method(method, (body ?: "").toRequestBody("application/json; charset=utf-8".toMediaType()))
                client.newCall(builder.build()).execute().use { r ->
                    val text = r.body?.string().orEmpty()
                    answer.put("status", r.code)
                    answer.put("contentType", r.header("content-type").orEmpty())
                    answer.put("body", if (text.length > MAX_BODY) text.substring(0, MAX_BODY) else text)
                }
            } catch (e: Exception) {
                answer.put("error", e.javaClass.simpleName + ": " + (e.message ?: ""))
            }
        }
        client.newCall(Request.Builder().url(url).post(answer.toString().toRequestBody("application/json".toMediaType())).build()).execute().close()
    }

    companion object {
        private const val TAG = "NtfyClaudeRelay"
        private const val MAX_BODY = 2_500_000
        private val ALLOWED_HEADERS = setOf("accept", "content-type", "origin", "referer", "anthropic-version", "anthropic-beta",
            "anthropic-client-feature", "anthropic-client-platform", "anthropic-client-app", "x-organization-uuid")
        private val client = OkHttpClient.Builder().callTimeout(40, TimeUnit.SECONDS).build()
    }
}
