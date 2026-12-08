package io.heckel.ntfy.talk

import android.app.Activity
import android.os.Bundle
import android.widget.*
import okhttp3.*
import com.google.gson.JsonParser

class TalkHistoryActivity : Activity() {
    override fun onCreate(state: Bundle?) { super.onCreate(state); title="Talk"; val list=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(24,16,24,16) }; setContentView(ScrollView(this).apply { addView(list) }); load(list) }
    private fun load(list: LinearLayout) { val base=TalkPrefs.url(this)?.replaceFirst("wss://","https://")?.replaceFirst("ws://","http://") ?: return; val url=base.removeSuffix("/voice/owner")+"/voice/owner/history?limit=20"; OkHttpClient().newCall(Request.Builder().url(url).addHeader("Authorization","Bearer ${TalkPrefs.secret(this)}").build()).enqueue(object:Callback { override fun onFailure(c:Call,e:java.io.IOException) { runOnUiThread { list.addView(TextView(this@TalkHistoryActivity).apply { setText("Could not load Talk history") }) } }; override fun onResponse(c:Call,r:Response) { val bodyText=r.body?.string().orEmpty(); runOnUiThread { runCatching { JsonParser.parseString(bodyText).asJsonArray.forEach { item -> list.addView(TextView(this@TalkHistoryActivity).apply { setPadding(0,12,0,12); setText(item.toString()) }) } }.onFailure { list.addView(TextView(this@TalkHistoryActivity).apply { setText("Could not read Talk history") }) } } } }) }
}
