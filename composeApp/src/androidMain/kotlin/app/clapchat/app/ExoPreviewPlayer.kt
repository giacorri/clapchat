package app.clapchat.app

import android.content.Context
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.media3.ui.PlayerView
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * Preview with Media3: the clips become a playlist with clipping (no encoding on the phone). Speed and
 * volume are applied per clip as playback moves from one to the next; music plays on a second player
 * kept in step with the timeline.
 */
@OptIn(UnstableApi::class)
class ExoPreviewPlayer(private val context: Context) : PreviewPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val headers = HashMap<String, String>()

    private fun sourceFactory() = DefaultMediaSourceFactory(
        DefaultDataSource.Factory(context, DefaultHttpDataSource.Factory().setDefaultRequestProperties(HashMap(headers))),
    )

    private val video: ExoPlayer = ExoPlayer.Builder(context).build().apply { repeatMode = Player.REPEAT_MODE_OFF }
    private val music: ExoPlayer = ExoPlayer.Builder(context).build()

    private val _position = MutableStateFlow(0L)
    override val positionUs: StateFlow<Long> = _position
    private val _playing = MutableStateFlow(false)
    override val isPlaying: StateFlow<Boolean> = _playing

    private var project: Project? = null
    /** Clips that made it into the playlist, in playlist order, with their timeline start. */
    private var entries: List<Pair<Clip, Long>> = emptyList()
    private var signature: List<Any?> = emptyList()
    private var musicSignature: Any? = null
    private var ticker: Job? = null

    init {
        video.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = applyClipParams()
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _playing.value = isPlaying || (video.playWhenReady && video.playbackState == Player.STATE_BUFFERING)
                if (!video.playWhenReady) music.pause()
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) { video.playWhenReady = false; music.pause(); _playing.value = false }
            }
        })
    }

    override fun setTimeline(project: Project, sources: (String) -> MediaSource?) {
        this.project = project
        val clips = TimelineOps.clips(project)
        var t = 0L
        val withStarts = clips.map { c -> (c to t).also { t += c.durationUs } }
        val resolved = withStarts.map { (c, start) -> Triple(c, start, sources(c.assetId)) }.filter { it.third != null }
        resolved.firstOrNull { it.third!!.headers.isNotEmpty() }?.third?.headers?.let { headers.putAll(it) }
        val sig = resolved.map { (c, _, s) -> listOf(c.id, c.sourceInUs, c.sourceOutUs, s!!.uri, if (s.isImage) c.durationUs else 0) }
        if (sig != signature) {
            val keep = _position.value
            signature = sig
            entries = resolved.map { it.first to it.second }
            val factory = sourceFactory()
            video.setMediaSources(resolved.map { (c, _, s) ->
                val item = MediaItem.Builder().setUri(s!!.uri).setMediaId(c.id)
                if (s.isImage) item.setImageDurationMs(c.durationUs / 1000)
                else item.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder().setStartPositionMs(c.sourceInUs / 1000).setEndPositionMs(c.sourceOutUs / 1000).build(),
                )
                factory.createMediaSource(item.build())
            })
            video.prepare()
            seekTo(keep)
        } else {
            // Same clips: refresh starts (speed changes them) and the per-clip parameters.
            entries = resolved.map { it.first to it.second }
            applyClipParams()
        }

        val m = TimelineOps.music(project)
        val mSource = m?.let { sources(it.assetId) }
        val mSig = m?.let { listOf(it.assetId, it.sourceInUs, it.sourceOutUs, mSource?.uri) }
        if (mSig != musicSignature) {
            musicSignature = mSig
            if (m != null && mSource != null) {
                music.setMediaSource(sourceFactory().createMediaSource(MediaItem.Builder().setUri(mSource.uri)
                    .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(m.sourceInUs / 1000).setEndPositionMs(m.sourceOutUs / 1000).build()).build()))
                music.prepare()
            } else music.clearMediaItems()
        }
        music.volume = if (m == null || m.muted) 0f else min(1.0, m.volume).toFloat()
    }

    private fun applyClipParams() {
        val i = video.currentMediaItemIndex
        val (c, _) = entries.getOrNull(i) ?: return
        video.playbackParameters = PlaybackParameters(c.speed.toFloat())
        video.volume = if (c.muted) 0f else min(1.0, c.volume).toFloat()
    }

    private fun timelinePosition(): Long {
        val (c, start) = entries.getOrNull(video.currentMediaItemIndex) ?: return _position.value
        return start + (video.currentPosition * 1000 / c.speed).toLong()
    }

    override fun play() {
        if (entries.isEmpty()) return
        video.playWhenReady = true
        syncMusic(true)
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                _position.value = timelinePosition()
                delay(16)
            }
        }
    }

    override fun pause() {
        video.playWhenReady = false
        music.pause()
        ticker?.cancel()
        _position.value = timelinePosition()
        _playing.value = false
    }

    override fun seekTo(timelineUs: Long) {
        _position.value = timelineUs
        // The clip under the playhead, or the next one that can play.
        val idx = entries.indexOfFirst { (c, s) -> timelineUs < s + c.durationUs }.let { if (it < 0) entries.lastIndex else it }
        if (idx < 0) return
        val (c, start) = entries[idx]
        val offsetMs = ((timelineUs - start).coerceAtLeast(0) * c.speed / 1000).toLong()
        video.seekTo(idx, offsetMs.coerceAtMost(c.sourceDurationUs / 1000))
        applyClipParams()
        syncMusic(video.playWhenReady)
    }

    private fun syncMusic(play: Boolean) {
        val m = project?.let { TimelineOps.music(it) } ?: return
        if (music.mediaItemCount == 0) return
        val at = (_position.value - m.startUs).coerceAtLeast(0)
        if (at >= m.durationUs) { music.pause(); return }
        music.seekTo(at / 1000)
        music.playWhenReady = play
    }

    override fun release() {
        scope.cancel()
        video.release()
        music.release()
    }

    @Composable
    override fun Surface(modifier: Modifier, colorMatrix: FloatArray?) {
        // The caller sizes this box to the placed picture (Geometry), so the video fills it exactly.
        val effect = if (colorMatrix != null && android.os.Build.VERSION.SDK_INT >= 31) {
            android.graphics.RenderEffect.createColorFilterEffect(android.graphics.ColorMatrixColorFilter(colorMatrix)).asComposeRenderEffect()
        } else null
        AndroidView(
            factory = { ctx ->
                (android.view.LayoutInflater.from(ctx).inflate(app.clapchat.R.layout.preview_player, null) as PlayerView).apply { player = video }
            },
            modifier = modifier.graphicsLayer { renderEffect = effect },
        )
    }
}
