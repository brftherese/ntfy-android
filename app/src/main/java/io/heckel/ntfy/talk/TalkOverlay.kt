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
        if (!TalkPrefs.paired(context)) { io.heckel.ntfy.util.Log.d("TalkOverlay", "not shown: not paired"); return }
        if (!TalkPrefs.shown(context)) { io.heckel.ntfy.util.Log.d("TalkOverlay", "not shown: hidden by him"); return }
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (keyguard.isKeyguardLocked) { io.heckel.ntfy.util.Log.d("TalkOverlay", "not shown: locked"); return }
        // A pill whose window is gone (its process restarted under it, or the window system dropped it) is put back.
        if (pill?.isAttachedToWindow == true) return
        if (pill != null) dismiss()
        if (!android.provider.Settings.canDrawOverlays(context)) { io.heckel.ntfy.util.Log.w("TalkOverlay", "not shown: no overlay permission"); return }
        window = context.getSystemService(WindowManager::class.java)
        val p = context.getSharedPreferences("talk", Context.MODE_PRIVATE)
        params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, -3).apply { gravity = Gravity.TOP or Gravity.START; val dm = context.resources.displayMetrics; x = p.getInt("x", dm.widthPixels - dp(context, 72)); y = p.getInt("y", (dm.heightPixels * 0.58).toInt()) }
        pill = TextView(context).apply { style(context, this, state); setOnLongClickListener { context.startActivity(Intent(context, TalkHistoryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } }
        pill!!.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX=e.rawX; downY=e.rawY; moved=false; true }
                MotionEvent.ACTION_MOVE -> { val dx=(e.rawX-downX).toInt(); val dy=(e.rawY-downY).toInt(); if(abs(dx)+abs(dy)>12)moved=true; params?.x=(params?.x?:0)+dx; params?.y=(params?.y?:0)+dy; downX=e.rawX;downY=e.rawY; window?.updateViewLayout(pill,params); if (moved && target == null) { target=TextView(context).apply { text="×"; textSize=28f; setTextColor(Color.WHITE); gravity=Gravity.CENTER; background=rounded(0xffb71c1c.toInt()) }; val tp=WindowManager.LayoutParams(dp(context,64),dp(context,64),WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,-3).apply { gravity=Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y=dp(context,32) }; window?.addView(target,tp) }; true }
                MotionEvent.ACTION_UP -> { if (!moved) TalkService.start(context); else if (onTarget(context, e.rawX, e.rawY)) putAway(context) else p.edit().putInt("x",params?.x?:0).putInt("y",params?.y?:0).apply(); target?.let { runCatching { window?.removeView(it) } }; target=null; true }
                else -> true
            }
        }
        runCatching { window?.addView(pill, params) }.onFailure {
            io.heckel.ntfy.util.Log.w("TalkOverlay", "could not add the pill", it)
            pill = null
        }.onSuccess { io.heckel.ntfy.util.Log.d("TalkOverlay", "pill shown") }
    }
    fun update(value: TalkUiState) { state=value; pill?.post { pill?.let { style(it.context, it, value) } } }

    /**
     * Idle: a round mic button, deep violet with a light rim and a shadow, so it reads on light and dark screens
     * alike (the first build's dark-grey chip under the status bar went unseen, 2026-12-08). Talking: it widens to
     * show the state and the words, coloured by state.
     */
    private fun style(context: Context, view: TextView, value: TalkUiState) {
        val idle = value.state == TalkState.IDLE || value.state == TalkState.STOPPED
        val color = when (value.state) {
            TalkState.IDLE, TalkState.STOPPED -> 0xff5e35b1.toInt()
            TalkState.CONNECTING -> 0xff546e7a.toInt()
            TalkState.LISTENING -> 0xff00897b.toInt()
            TalkState.THINKING -> 0xffef6c00.toInt()
            TalkState.SPEAKING -> 0xff1e88e5.toInt()
        }
        val icon = context.getDrawable(io.heckel.ntfy.R.drawable.ic_talk_mic)?.mutate()?.apply { setBounds(0, 0, dp(context, 26), dp(context, 26)) }
        view.setCompoundDrawables(icon, null, null, null)
        view.compoundDrawablePadding = if (idle) 0 else dp(context, 8)
        view.text = if (idle) "" else value.text()
        view.setTextColor(Color.WHITE)
        view.textSize = 14f
        view.maxLines = 2
        view.ellipsize = android.text.TextUtils.TruncateAt.END
        view.maxWidth = (context.resources.displayMetrics.widthPixels * 0.7).toInt()
        view.minWidth = dp(context, 56); view.minHeight = dp(context, 56)
        view.gravity = Gravity.CENTER_VERTICAL or (if (idle) Gravity.CENTER_HORIZONTAL else Gravity.START)
        val padH = if (idle) dp(context, 15) else dp(context, 16)
        view.setPadding(padH, dp(context, 8), padH, dp(context, 8))
        view.background = GradientDrawable().apply { setColor(color); cornerRadius = dp(context, 28).toFloat(); setStroke(dp(context, 2), 0x66ffffff) }
        view.elevation = dp(context, 6).toFloat()
        view.contentDescription = if (idle) "Talk to infinity" else value.text()
    }
    /** Dropped on the red × itself (bottom centre), not just low on the screen: own53 hid the pill when his
     *  swipe down to the quick settings started on it (2026-12-08). */
    private fun onTarget(context: Context, x: Float, y: Float): Boolean {
        val dm = context.resources.displayMetrics
        return y > dm.heightPixels - dp(context, 110) && kotlin.math.abs(x - dm.widthPixels / 2f) < dp(context, 70)
    }
    private fun dp(context: Context, v: Int) = (v * context.resources.displayMetrics.density).toInt()
    fun notice(text: String) { pill?.post { pill?.text=text } }
    fun hide(context: Context) { TalkPrefs.setShown(context,false); dismiss() }
    /** Dropped on the ×: out of the way until he next unlocks the phone, never off for good, since a stray drag
     *  (in the car, or a swipe that began on it) left him without Talk until he found the Settings switch (12-08).
     *  The switch in Settings is the way to turn it off. */
    private fun putAway(context: Context) {
        dismiss()
        Toast.makeText(context, "Talk hidden until you unlock. Settings › Show Talk pill turns it off.", Toast.LENGTH_LONG).show()
    }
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
