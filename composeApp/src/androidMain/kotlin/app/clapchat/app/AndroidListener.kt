package app.clapchat.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Library sounds heard in the Audio panel: one ExoPlayer, made on the first listen and kept for the next. */
@OptIn(UnstableApi::class)
class AndroidListener(private val context: Context) : Listener {
    private val _playing = MutableStateFlow<String?>(null)
    override val playing: StateFlow<String?> = _playing
    private val _progress = MutableStateFlow(0f)
    override val progress: StateFlow<Float> = _progress
    private var player: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (p.duration > 0) _progress.value = (p.currentPosition.toFloat() / p.duration).coerceIn(0f, 1f)
            if (_playing.value != null) handler.postDelayed(this, 50)
        }
    }

    override fun play(id: String, source: MediaSource) {
        val p = player ?: ExoPlayer.Builder(context).build().also { made ->
            made.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) finished() }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) = finished()
            })
            player = made
        }
        val factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, DefaultHttpDataSource.Factory().setDefaultRequestProperties(HashMap(source.headers))))
        p.setMediaSource(factory.createMediaSource(MediaItem.fromUri(source.uri)))
        p.prepare()
        p.play()
        _progress.value = 0f
        _playing.value = id
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    private fun finished() {
        handler.removeCallbacks(tick)
        _playing.value = null
        _progress.value = 0f
    }

    override fun stop() {
        player?.stop()
        finished()
    }

    override fun release() {
        finished()
        player?.release()
        player = null
    }
}
