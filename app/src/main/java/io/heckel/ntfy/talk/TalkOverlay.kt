package io.heckel.ntfy.talk

import android.app.*
import android.content.*
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.widget.*
import kotlin.math.abs

object TalkOverlay {
    private var window: WindowManager? = null
    private var pill: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var target: TextView? = null
    private var downX = 0f; private var downY = 0f; private var moved = false
    private var state = TalkUiState()
    fun show(context: Context) {
        if (!TalkPrefs.paired(context) || !TalkPrefs.shown(context)) return
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (keyguard.isKeyguardLocked || pill != null) return
        window = context.getSystemService(WindowManager::class.java)
        val p = context.getSharedPreferences("talk", Context.MODE_PRIVATE)
        params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, -3).apply { gravity = Gravity.TOP or Gravity.START; x = p.getInt("x", 12); y = p.getInt("y", 180) }
        pill = TextView(context).apply { setTextColor(Color.WHITE); textSize = 14f; setPadding(22, 12, 22, 12); background = rounded(0xff303030.toInt()); text = state.text(); setOnLongClickListener { context.startActivity(Intent(context, TalkHistoryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } }
        pill!!.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX=e.rawX; downY=e.rawY; moved=false; true }
                MotionEvent.ACTION_MOVE -> { val dx=(e.rawX-downX).toInt(); val dy=(e.rawY-downY).toInt(); if(abs(dx)+abs(dy)>12)moved=true; params?.x=(params?.x?:0)+dx; params?.y=(params?.y?:0)+dy; downX=e.rawX;downY=e.rawY; window?.updateViewLayout(pill,params); if (moved && target == null) { target=TextView(context).apply { text="×"; textSize=28f; setTextColor(Color.WHITE); gravity=Gravity.CENTER; background=rounded(0xffb71c1c.toInt()) }; val tp=WindowManager.LayoutParams(100,100,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,-3).apply { gravity=Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y=24 }; window?.addView(target,tp) }; true }
                MotionEvent.ACTION_UP -> { if (!moved) TalkService.start(context); else if (e.rawY > (context.resources.displayMetrics.heightPixels - 180)) hide(context) else p.edit().putInt("x",params?.x?:0).putInt("y",params?.y?:0).apply(); target?.let { runCatching { window?.removeView(it) } }; target=null; true }
                else -> true
            }
        }
        runCatching { window?.addView(pill, params) }
    }
    fun update(value: TalkUiState) { state=value; pill?.post { pill?.text=value.text(); pill?.background=rounded(if(value.state==TalkState.IDLE)0xff303030.toInt() else 0xff1565c0.toInt()) } }
    fun notice(text: String) { pill?.post { pill?.text=text } }
    fun hide(context: Context) { TalkPrefs.setShown(context,false); dismiss() }
    fun dismiss() { target?.let { runCatching { window?.removeView(it) } }; target=null; pill?.let { runCatching { window?.removeView(it) } }; pill=null }
    private fun rounded(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius=100f }
}

class TalkPairReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val p=context.getSharedPreferences("talk", Context.MODE_PRIVATE)
        if (intent.getBooleanExtra("revoke",false)) { p.edit().clear().apply(); TalkOverlay.hide(context); setResultData("ok"); return }
        val url=intent.getStringExtra("url"); val secret=intent.getStringExtra("secret")
        if (url.isNullOrBlank() || secret.isNullOrBlank() || !(url.startsWith("wss://") || url.startsWith("ws://"))) { setResultData("rejected"); return }
        p.edit().putString("url",url).putString("secret",secret).putBoolean("shown",true).apply()
        TalkOverlay.show(context); setResultData("ok")
    }
}
