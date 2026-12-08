package io.heckel.ntfy.talk

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import androidx.core.view.WindowCompat
import java.util.Locale

class TalkStartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setLayout(1, 1)

        if (!TalkPrefs.paired(this)) {
            Toast.makeText(this, "Talk is not paired", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val action = intent.getStringExtra(EXTRA_ACTION)?.lowercase(Locale.ROOT) ?: ACTION_TOGGLE
        when (action) {
            ACTION_START -> if (!TalkService.isRunning()) TalkService.startExplicit(this)
            ACTION_STOP -> if (TalkService.isRunning()) TalkService.stop(this)
            else -> if (TalkService.isRunning()) TalkService.stop(this) else TalkService.startExplicit(this)
        }
        finish()
    }

    companion object {
        const val EXTRA_ACTION = "action"
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_TOGGLE = "toggle"
    }
}
