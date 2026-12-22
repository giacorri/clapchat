package app.clapchat.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Which clip's picture the preview shows. Pictures reach the screen on their own schedule, a little before the player's
 * position enters their clip or well after it (a new decoder, a jump), so the position cannot tell. The renderers say
 * whose picture they send ([sending], [image]) and [PictureFrame] says when it is about to be drawn.
 */
internal class PreviewPictures {
    /** Snapshot state, written on the main thread before the frame that first draws the picture. */
    var onScreen by mutableStateOf<PreviewPicture?>(null)
        private set

    /** The clip of the last video picture sent, and of the one the surface holds. */
    @Volatile private var video: PreviewPicture? = null
    private var onSurface: PreviewPicture? = null

    /** The last photo sent and its clip: the view is known to hold it once it has this very bitmap. */
    @Volatile var image: Pair<Bitmap, PreviewPicture?>? = null
        set(value) {
            field = value
            sent++
        }

    /** Drawn over the video while [onScreen]'s own picture is late; snapshot state, main thread. */
    var still by mutableStateOf<Still?>(null)
        private set
    /** Since when a picture has been waited for, on [SystemClock.uptimeMillis]'s clock; null when the last jump has its own. */
    private var askedAtMs: Long? = null

    /** Pictures sent so far, and those there were at the last look: a view also redraws for other reasons. */
    @Volatile private var sent = 0
    private var seen = 0

    private val main = Handler(Looper.getMainLooper())

    val waiting get() = askedAtMs != null

    /** The player was sent somewhere new; for how long, in ms, no jump has been answered. */
    fun asked(): Long {
        val now = SystemClock.uptimeMillis()
        return now - (askedAtMs ?: now.also { askedAtMs = it })
    }

    /** A new scrub starts: what was asked before it does not count. */
    fun askAnew() { askedAtMs = null }

    /** Shows [still] of [picture] until the player's own next picture. */
    fun standIn(still: Still, picture: PreviewPicture) {
        this.still = still
        onScreen = picture
    }

    /** On the playback thread, just before a video picture goes to the surface. */
    fun sending(picture: PreviewPicture?) {
        sent++
        if (picture == video) return
        // A surface draws its newest picture. Sent while the last one still waits to be drawn, this one would take its
        // place in a frame already laid out for the other clip.
        if (video != null) awaitDrawn()
        video = picture
    }

    private fun awaitDrawn() {
        val drawn = CountDownLatch(1)
        // The message after a frame's callbacks runs once that frame has been handed over for drawing.
        main.post { Choreographer.getInstance().postFrameCallback { main.post(drawn::countDown) } }
        // The main thread may itself be waiting for the player (a release, a surface going away).
        drawn.await(DRAW_WAIT_MS, TimeUnit.MILLISECONDS)
    }

    /** On the main thread: the view shows [photo], or the video when null; [videoArrived] when a new picture is on the surface. */
    fun show(photo: Bitmap?, videoArrived: Boolean) {
        if (videoArrived) onSurface = video
        if (sent != seen) {
            seen = sent
            askedAtMs = null
            still = null
        } else if (still != null) return
        val shown = if (photo != null) image?.takeIf { it.first === photo }?.second else onSurface
        if (shown == null || shown == onScreen) return
        onScreen = shown
        // Without this the change could wait for the frame after the one that draws the picture.
        Snapshot.sendApplyNotifications()
    }

    private companion object {
        const val DRAW_WAIT_MS = 60L
    }
}

/**
 * Holds the [PlayerView] and tells [pictures] what it is about to draw: a TextureView invalidates itself on the main
 * thread when a picture arrives, always before the frame that draws it.
 */
@OptIn(UnstableApi::class)
internal class PictureFrame(context: Context, private val pictures: PreviewPictures) : FrameLayout(context) {
    private var surface: View? = null
    private var photo: ImageView? = null
    private val main = Handler(Looper.getMainLooper())
    private var lookingAgain = false

    fun hold(player: PlayerView) {
        surface = player.videoSurfaceView
        photo = player.findViewById(androidx.media3.ui.R.id.exo_image)
        addView(player)
    }

    override fun onDescendantInvalidated(child: View, target: View) {
        super.onDescendantInvalidated(child, target)
        look(videoArrived = target === surface)
        // The player uncovers the video and then hides the photo; the second change is not announced, as its parent is
        // already marked for drawing. Look again right after this message, ahead of the frame it asked for.
        if (photo?.visibility == VISIBLE && !lookingAgain) {
            lookingAgain = true
            main.sendMessageAtFrontOfQueue(Message.obtain(main) { lookingAgain = false; look(videoArrived = false) }.apply { isAsynchronous = true })
        }
    }

    private fun look(videoArrived: Boolean) {
        val bitmap = photo?.takeIf { it.visibility == VISIBLE }?.drawable as? BitmapDrawable
        pictures.show(bitmap?.bitmap, videoArrived)
    }
}
