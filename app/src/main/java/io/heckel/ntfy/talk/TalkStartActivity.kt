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
            ACTION_START -> if (!TalkService.isRunning()) TalkService.startExplicit(this, intent.getStringExtra(EXTRA_ANSWERING), intent.getBooleanExtra(EXTRA_RESUME_AFTER, false))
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
        const val EXTRA_ANSWERING = TalkService.EXTRA_ANSWERING
        const val EXTRA_RESUME_AFTER = TalkService.EXTRA_RESUME_AFTER

        /**
         * A card read aloud that waits on his answer opens Talk, not the full listening screen (the owner, 2026-12-08:
         * "conversation mode still starts a whole page on my phone"). Talk is told which card he is answering. False
         * when Talk can't take it (not paired, already live, or no overlay permission): the listening screen does.
         */
        fun answer(context: android.content.Context, sequence: String): Boolean {
            if (!TalkPrefs.paired(context) || TalkService.isRunning()) return false
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && !android.provider.Settings.canDrawOverlays(context)) return false
            context.startActivity(android.content.Intent(context, TalkStartActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_HISTORY or android.content.Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                .putExtra(EXTRA_ACTION, ACTION_START).putExtra(EXTRA_ANSWERING, sequence).putExtra(EXTRA_RESUME_AFTER, true))
            return true
        }
    }
}
