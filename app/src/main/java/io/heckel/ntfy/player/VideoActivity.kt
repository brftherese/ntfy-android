package io.heckel.ntfy.player

import android.app.PictureInPictureParams
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.kt.withAssSupport
import io.github.peerless2012.ass.media.widget.AssSubtitleView
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors

/** The video face of the same player/session used by the lock screen, car and watch. */
@UnstableApi
class VideoActivity : AppCompatActivity() {
    companion object {
        @Volatile private var cuesFor: String? = null
        @Volatile private var cues = 0
        fun screenCues(id: String) = if (cuesFor == id) cues else 0
    }
    private lateinit var playerView: PlayerView
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.black)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playerView = PlayerView(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            keepScreenOn = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            // The CC button: Media3 hides it unless asked (own36, 2026-11-28: no way to turn subtitles on).
            setShowSubtitleButton(true)
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                if (visibility == View.VISIBLE) bars().show(WindowInsetsCompat.Type.systemBars()) else hideBars()
            })
        }
        setContentView(playerView)
        attachAss()
        // libass sizes what it draws from the video surface's size. This screen drives the player through a
        // MediaController, which hands the player a bare Surface whose size it records as unknown (-1), so libass
        // never got a frame size and drew nothing while reporting "drawing" (own48, 2026-11-29: Apothecary Diaries
        // S3E3, subtitles selected, none shown). The surface's real size is told to it instead.
        playerView.videoSurfaceView?.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> PlayerService.setVideoViewSize(v.width, v.height) }
        watchBars()
        enterImmersive()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { controller?.pause(); finish() }
        })
    }

    // libass (own39) draws styled ASS subtitles in the subtitle area, above Media3's own lines. Attached to the
    // running player's handler, again if the player service was made anew while this screen stayed (own48).
    private var assAttached: AssHandler? = null
    private fun attachAss() {
        val handler = PlayerService.assHandler ?: return
        val view = playerView.subtitleView ?: return
        if (assAttached !== handler) {
            for (i in view.childCount - 1 downTo 0) if (view.getChildAt(i) is AssSubtitleView) view.removeViewAt(i)
            view.withAssSupport(handler)
            assAttached = handler
        }
        playerView.videoSurfaceView?.let { if (it.width > 0 && it.height > 0) PlayerService.setVideoViewSize(it.width, it.height) }
    }

    override fun onStart() {
        super.onStart()
        attachAss()
        future = MediaController.Builder(this, SessionToken(this, android.content.ComponentName(this, PlayerService::class.java))).buildAsync().also { f ->
            f.addListener({
                controller = runCatching { f.get() }.getOrNull()?.also { playerView.player = NamedTracksPlayer(it) }
                updatePip()
                controller?.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) = updatePip()
                    // Subtitle lines that reached this screen (own37), reported beside the player's own count.
                    override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                        val id = controller?.currentMediaItem?.mediaId ?: return
                        if (cuesFor != id) { cuesFor = id; cues = 0 }
                        if (cueGroup.cues.isNotEmpty()) cues++
                    }
                })
            }, MoreExecutors.directExecutor())
        }
        enterImmersive()
    }

    // Android 12+ enters picture-in-picture by itself when he leaves while it plays, but only if that was set
    // beforehand; older versions are asked on the way out.
    private fun updatePip() {
        if (Build.VERSION.SDK_INT >= 31) {
            setPictureInPictureParams(PictureInPictureParams.Builder().setAutoEnterEnabled(controller?.isPlaying == true).build())
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT in 26..30 && controller?.isPlaying == true) {
            enterPictureInPictureMode(PictureInPictureParams.Builder().build())
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        playerView.useController = !isInPictureInPictureMode
        if (isInPictureInPictureMode) playerView.hideController()
    }

    override fun onStop() {
        if (!isInPictureInPictureMode) playerView.player = null
        controller = null
        future?.let { MediaController.releaseFuture(it) }
        future = null
        super.onStop()
    }

    // Full screen with the system bars hidden, the gesture handle too. Swipe-to-reveal ("transient") bars stuck for
    // good on his phone (own39, own41: dumpsys kept mShowingTransientInsetsTypes=navigationBars; its auto-hide never
    // came, 2026-11-28). So the plain behaviour: a swipe really shows the bars and tells this screen, which hides
    // them again 3 s after the player's controls have faded. The bars come and go with the controls, as YouTube's do.
    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        bars().systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        if (!playerView.isControllerFullyVisible) hideBars()
    }

    private fun bars() = WindowCompat.getInsetsController(window, window.decorView)
    private val hideNow = Runnable { if (!playerView.isControllerFullyVisible) bars().hide(WindowInsetsCompat.Type.systemBars()) }
    // A show first ends any swipe-reveal another mode left standing; the hide follows.
    private fun hideBars(afterMs: Long = 150) {
        playerView.removeCallbacks(hideNow)
        bars().show(WindowInsetsCompat.Type.systemBars())
        playerView.postDelayed(hideNow, afterMs)
    }
    private fun watchBars() {
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { v, insets ->
            if (insets.isVisible(WindowInsetsCompat.Type.navigationBars()) && !playerView.isControllerFullyVisible && !isInPictureInPictureMode) {
                playerView.removeCallbacks(hideNow)
                playerView.postDelayed(hideNow, 3_000)
            }
            ViewCompat.onApplyWindowInsets(v, insets)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }
}
