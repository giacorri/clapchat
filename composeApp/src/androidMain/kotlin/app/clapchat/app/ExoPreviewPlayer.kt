package app.clapchat.app

import android.content.Context
import android.os.Bundle
import androidx.activity.compose.LocalActivity
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.ui.PlayerView
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryOwner
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.preview_reconnecting
import app.clapchat.app.generated.preview_stopped
import app.clapchat.app.ui.Motion
import app.clapchat.app.ui.Palette
import app.clapchat.app.ui.Type
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.SoundMix
import app.clapchat.shared.model.Retimed
import kotlinx.coroutines.CoroutineDispatcher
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
import org.jetbrains.compose.resources.stringResource
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Preview with Media3: the clips become a playlist with clipping (no encoding on the phone). Speed and
 * volume are applied per clip as playback moves from one to the next; music plays on a second player
 * kept in step with the timeline, and each sound (voice-over, sound taken out of a clip) on a player of its
 * own that starts and stops as the playhead crosses it.
 */
@OptIn(UnstableApi::class)
class ExoPreviewPlayer internal constructor(
    private val context: Context,
    private val video: ExoPlayer,
    private val music: ExoPlayer,
    dispatcher: CoroutineDispatcher,
    /** Filled by [video]'s own renderers ([PreviewRenderersFactory]). */
    private val pictures: PreviewPictures = PreviewPictures(),
    /** What the renderers play at which speed. */
    private val speeds: PreviewSpeeds = PreviewSpeeds(),
    /** Where the server's files are kept on the phone; null plays them straight from the network. */
    private val proxies: ProxyCache? = null,
    newLayerPlayer: () -> ExoPlayer = { ExoPlayer.Builder(context, PreviewRenderersFactory(context)).build() },
    private val newSoundPlayer: () -> ExoPlayer = { ExoPlayer.Builder(context, PreviewRenderersFactory(context, speeds = speeds)).build() },
) : PreviewPlayer {
    constructor(context: Context) : this(context, PreviewPictures(), PreviewSpeeds())

    private constructor(context: Context, pictures: PreviewPictures, speeds: PreviewSpeeds) : this(
        context,
        ExoPlayer.Builder(context, PreviewRenderersFactory(context, pictures, speeds)).build(),
        ExoPlayer.Builder(context).build(),
        Dispatchers.Main,
        pictures,
        speeds,
        ProxyCache.of(context),
    )

    override val picture: PreviewPicture? get() = pictures.onScreen

    /** A sound's own player; [prepared] stays false until the playhead comes near, so far sounds hold no decoder. */
    private class SoundSlot(val player: ExoPlayer, var item: AudioItem, var signature: Any?, var prepared: Boolean = false)
    private val sounds = LinkedHashMap<String, SoundSlot>()
    /** The videos laid over the main track. */
    private val layers = LayerPlayers(newLayerPlayer)
    /** The project's sound level while recording a voice-over: 1, ducked or 0. */
    private var projectLevel = 1f

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val headers = HashMap<String, String>()

    private fun http() = DefaultHttpDataSource.Factory().setDefaultRequestProperties(HashMap(headers))
    private fun sourceFactory() = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, proxies?.over(http()) ?: http()))

    private var fetching: Job? = null
    private var remote: List<Pair<String, Long>> = emptyList()

    /** Brings the clips' files to the phone, the nearest to the playhead first, so scrubbing never waits for the network. */
    private fun fetchProxies() {
        fetching?.cancel()
        val at = _position.value
        fetching = proxies?.takeIf { remote.isNotEmpty() && !inBackground }
            ?.fetch(scope, remote.sortedBy { (_, start) -> kotlin.math.abs(start - at) }.map { it.first }, http())
    }

    private val _position = MutableStateFlow(0L)
    override val positionUs: StateFlow<Long> = _position
    private val _playing = MutableStateFlow(false)
    override val isPlaying: StateFlow<Boolean> = _playing
    private val _reconnecting = MutableStateFlow(false)
    internal val isReconnecting: StateFlow<Boolean> = _reconnecting
    private val _stopped = MutableStateFlow(false)
    /** Playback stopped on an error that retrying cannot fix; play prepares again. */
    internal val isStopped: StateFlow<Boolean> = _stopped

    private var project: Project? = null
    /** Clips that made it into the playlist, in playlist order, with their timeline start. */
    private var entries: List<Pair<Clip, Long>> = emptyList()
    private var timelineClips: List<Pair<Clip, Long>> = emptyList()
    private var signature: List<Any?> = emptyList()
    private var musicSignature: Any? = null
    private var ticker: Job? = null
    private var pendingSeekUs: Long? = null
    private var retry: Job? = null
    private var retryDelayMs = FIRST_RETRY_MS
    private var playbackRegistry: SavedStateRegistry? = null
    private var playbackStateKey: String? = null
    private var lifecycle: Lifecycle? = null
    private val lifecycleObserver = LifecycleEventObserver { source, event ->
        when (event) {
            Lifecycle.Event.ON_STOP -> onBackground(rotating = (source as? android.app.Activity)?.isChangingConfigurations == true)
            Lifecycle.Event.ON_START -> onForeground()
            else -> Unit
        }
    }
    /** Stopped while the screen is hidden; the decoders come back when it shows again. */
    private var inBackground = false
    /** Stopped for a rotation while playing: the recreated editor plays on. */
    private var playOnRecreate = false

    init {
        video.repeatMode = Player.REPEAT_MODE_OFF
        video.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = applyClipParams()

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                applyClipParams(newPosition.mediaItemIndex)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    updatePosition()
                    syncMusic(true)
                    syncSounds(true, reseek = true)
                    layers.sync(_position.value, play = true, reseek = true)
                    startTicker()
                } else {
                    stopTicker()
                    music.pause()
                    pauseSounds()
                    layers.pause()
                }
                updatePlaying()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = updatePlaying()

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        resetRetry()
                        _stopped.value = false
                    }
                    Player.STATE_ENDED -> {
                        stopTicker()
                        updatePosition()
                        video.playWhenReady = false
                        music.pause()
                        pauseSounds()
                    }
                }
                updatePlaying()
            }

            override fun onPlayerError(error: PlaybackException) {
                stopTicker()
                updatePosition()
                music.pause()
                pauseSounds()
                if (entries.isNotEmpty() && error.isRetryable()) {
                    scheduleRetry()
                } else {
                    resetRetry()
                    _stopped.value = true
                    video.playWhenReady = false
                }
                updatePlaying()
            }
        })
    }

    private fun PlaybackException.isRetryable(): Boolean = when (errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> true
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> (cause as? InvalidResponseCodeException)?.responseCode in 500..599
        else -> false
    }

    private fun scheduleRetry() {
        _reconnecting.value = true
        retry?.cancel()
        val waitMs = retryDelayMs
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_RETRY_MS)
        retry = scope.launch {
            delay(waitMs)
            // Media3 retains the current media item and position in IDLE, including seeks made while offline.
            video.prepare()
            prepareMusicIfIdle()
        }
    }

    /** The music player fails with the video on a network drop and, unlike it, has no listener to recover. */
    private fun prepareMusicIfIdle() {
        if (music.mediaItemCount > 0 && music.playbackState == Player.STATE_IDLE) music.prepare()
    }

    private fun resetRetry() {
        retry?.cancel()
        retry = null
        retryDelayMs = FIRST_RETRY_MS
        _reconnecting.value = false
    }

    private fun updatePlaying() {
        _playing.value = video.playWhenReady &&
            (video.isPlaying || video.playbackState == Player.STATE_BUFFERING || _reconnecting.value)
    }

    override fun setTimeline(project: Project, sources: (String) -> MediaSource?) {
        this.project = project
        bindPlaybackState()
        val clips = TimelineOps.clips(project)
        var t = 0L
        speeds.byId = (clips + TimelineOps.sounds(project)).associateBy { it.id }
        timelineClips = clips.map { c -> (c to t).also { t += c.durationUs } }
        val resolved = timelineClips.map { (c, start) -> Triple(c, start, sources(c.assetId)) }.filter { it.third != null }
        resolved.firstOrNull { it.third!!.headers.isNotEmpty() }?.third?.headers?.let { headers.putAll(it) }
        val sig = resolved.map { (c, _, s) -> listOf(c.id, c.sourceInUs, c.sourceOutUs, s!!.uri, if (s.isImage) c.durationUs else 0, c.muted) }
        if (sig != signature) {
            val keep = pendingSeekUs ?: _position.value
            retry?.cancel()
            retry = null
            signature = sig
            scrubbedTo = null
            entries = resolved.map { it.first to it.second }
            val factory = sourceFactory()
            video.setMediaSources(resolved.map { (c, _, s) -> clipSource(factory, c, s!!) })
            if (entries.isEmpty()) resetRetry()
            seekTo(keep)
            if (!inBackground) video.prepare()
            remote = resolved.filter { it.third!!.uri.startsWith("http") }.map { it.third!!.uri to it.second }
            fetchProxies()
        } else {
            // Same clips: refresh starts (speed changes them) and the per-clip parameters.
            val timing = { entries.map { (c, start) -> listOf(start, c.speed, c.speedCurve) } }
            val before = timing()
            entries = resolved.map { it.first to it.second }
            applyClipParams()
            // Paused, the playhead stays at its time, which may now be another moment of the file.
            val moved = !video.playWhenReady && timing() != before
            if (entries.isNotEmpty()) (pendingSeekUs ?: _position.value.takeIf { moved })?.let(::seekTo)
        }

        val m = TimelineOps.music(project)
        val mSource = m?.let { sources(it.assetId) }
        val mSig = m?.let { listOf(it.assetId, it.sourceInUs, it.sourceOutUs, mSource?.uri) }
        if (mSig != musicSignature) {
            musicSignature = mSig
            if (m != null && mSource != null) {
                music.setMediaSource(sourceFactory().createMediaSource(MediaItem.Builder().setUri(mSource.uri)
                    .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(m.sourceInUs / 1000).setEndPositionMs(m.sourceOutUs / 1000).build()).build()))
                if (!inBackground) music.prepare()
                syncMusic(video.isPlaying)
            } else music.clearMediaItems()
        }
        curves = (listOfNotNull(m) + TimelineOps.sounds(project)).associate { it.id to SoundMix.duckCurve(project, it) }
        applyLevels()
        setSounds(project, sources)
        layers.set(TimelineOps.overlays(project), ::sourceFactory, { o -> sources(o.assetId)?.let { s -> s.layer ?: s } }, { o -> TimelineOps.asset(project, o.assetId)?.hasAudio == true })
        layers.setLevel(projectLevel)
        if (!inBackground) layers.sync(_position.value, video.isPlaying, reseek = true)
    }

    /**
     * A clip as a playlist item. Where a clip starts between two keyframes Media3 would restart every decoder and the audio
     * output, to decode the frames before the cut without showing them: on the phone that froze the picture for about a
     * third of a second at each such cut. So every clip of a file with regular keyframes says it starts on one and plays
     * straight on, and the renderers leave out what comes before the cut ([PreviewRenderersFactory]). A muted clip brings
     * no sound track, so where it does restart only the picture waits.
     */
    internal fun clipSource(factory: DefaultMediaSourceFactory, c: Clip, s: MediaSource): androidx.media3.exoplayer.source.MediaSource {
        val item = MediaItem.Builder().setUri(s.uri).setMediaId(c.id).setTag(PreviewPicture(c.id, c.assetId))
        if (s.isImage) return factory.createMediaSource(item.setImageDurationMs(c.durationUs / 1000).build())
        item.setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder().setStartPositionMs(c.sourceInUs / 1000).setEndPositionMs(c.sourceOutUs / 1000)
                .setStartsAtKeyFrame(s.keyframeEveryUs > 0).build(),
        )
        val source = factory.createMediaSource(item.build())
        return if (c.muted) FilteringMediaSource(source, C.TRACK_TYPE_VIDEO) else source
    }

    /** Each sound's steps under voices, worked out once per timeline ([SoundMix.duckCurve]). */
    private var curves: Map<String, List<Pair<Long, Double>>> = emptyMap()

    /**
     * Volume, fades and steps under voices at the playhead, the same curve the export renders ([SoundMix.gainAt]);
     * set at every tick, so a fade glides instead of jumping. A player stops at 1, so a sound above 100% plays at 100%.
     */
    private fun applyLevels() {
        val at = _position.value
        project?.let { TimelineOps.music(it) }?.let { m -> music.volume = level(m, at - m.startUs) } ?: run { music.volume = 0f }
        sounds.values.forEach { it.player.volume = level(it.item, at - it.item.startUs) }
    }

    private fun level(a: AudioItem, localUs: Long): Float =
        min(1.0, SoundMix.gainAt(a, curves[a.id].orEmpty(), localUs.coerceIn(0, a.durationUs))).toFloat() * projectLevel

    private fun setSounds(project: Project, sources: (String) -> MediaSource?) {
        val items = TimelineOps.sounds(project).associateBy { it.id }
        sounds.keys.filter { it !in items }.forEach { id -> sounds.remove(id)?.player?.release() }
        for ((id, s) in items) {
            val source = sources(s.assetId)
            val sig = listOf(s.assetId, s.sourceInUs, s.sourceOutUs, source?.uri)
            val slot = sounds.getOrPut(id) { SoundSlot(newSoundPlayer(), s, null) }
            slot.item = s
            if (slot.signature != sig) {
                slot.signature = sig
                slot.prepared = false
                if (source == null) slot.player.clearMediaItems()
                else {
                    // A sound taken out of a clip plays the clip's video file: only its sound is decoded.
                    slot.player.trackSelectionParameters = slot.player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
                    slot.player.setMediaSource(sourceFactory().createMediaSource(MediaItem.Builder().setUri(source.uri).setTag(PreviewPicture(id, s.assetId))
                        .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(s.sourceInUs / 1000).setEndPositionMs(s.sourceOutUs / 1000).build()).build()))
                }
            }
            slot.player.volume = level(s, _position.value - s.startUs)
            slot.player.setSpeed(s, _position.value - s.startUs)
        }
        syncSounds(video.isPlaying, reseek = true)
    }

    override fun setProjectLevel(level: Float) {
        projectLevel = level.coerceIn(0f, 1f)
        applyClipParams()
        applyLevels()
        layers.setLevel(projectLevel)
    }

    /**
     * Starts the sounds under the playhead, stops the others, and readies the ones about to come. [reseek] puts
     * each playing sound exactly where the playhead is (after a seek or a start); otherwise one only moves when
     * it has drifted audibly.
     */
    private fun syncSounds(play: Boolean, reseek: Boolean = false, checkDrift: Boolean = true) {
        if (inBackground) return
        val at = _position.value
        for (slot in sounds.values) {
            val s = slot.item
            val p = slot.player
            if (p.mediaItemCount == 0) continue
            val local = at - s.startUs
            val inside = local >= 0 && local < s.durationUs
            val target = (s.sourceAt(local.coerceAtLeast(0)) - s.sourceInUs) / 1000
            if (local >= -SOUND_READY_US && local < s.durationUs && !slot.prepared) { p.prepare(); p.seekTo(target); slot.prepared = true }
            else if (slot.prepared && (local < -SOUND_RELEASE_US || local > s.durationUs + SOUND_RELEASE_US)) { p.stop(); slot.prepared = false; continue }
            if (play && inside) {
                if (p.playbackState == Player.STATE_IDLE) p.prepare()
                // A player still loading is behind by nature: seeking it again would only restart the load.
                val drifted = checkDrift && p.playbackState == Player.STATE_READY && kotlin.math.abs(p.currentPosition - target) > SOUND_DRIFT_MS
                if (reseek || !p.playWhenReady || drifted) p.seekTo(target)
                p.playWhenReady = true
            } else if (p.playWhenReady) p.pause()
        }
    }

    private fun pauseSounds() = sounds.values.forEach { it.player.pause() }

    private fun applyClipParams(index: Int = video.currentMediaItemIndex) {
        val (c, _) = entries.getOrNull(index) ?: return
        video.setSpeed(c, sourceOf(c) - c.sourceInUs, fromSource = true)
        video.volume = if (c.muted) 0f else min(1.0, c.volume).toFloat() * projectLevel
    }

    /** The source time of [c] on screen, when it is the clip playing. */
    private fun sourceOf(c: Clip) = c.sourceInUs + video.currentPosition * 1000

    /**
     * The speed of [r] [atUs] after its start (of source time when [fromSource]), at every tick along a curve. It drives a
     * picture without sound; with sound, the renderer sets the speed of each sample itself ([PreviewSpeeds]).
     */
    private fun ExoPlayer.setSpeed(r: Retimed, atUs: Long, fromSource: Boolean = false) {
        val local = if (fromSource) r.localAt(r.sourceInUs + atUs) else atUs
        // The speed half a step ahead: over the step it holds, the player then covers what the curve does.
        val wanted = (if (r.speedCurve == null) r.speed else r.speedAt((local + SPEED_AHEAD_US).coerceIn(0, r.durationUs))).toFloat()
        val now = playbackParameters.speed
        if (r.speedCurve == null || kotlin.math.abs(wanted / now - 1) > SPEED_STEP) playbackParameters = PlaybackParameters(wanted)
    }

    private fun timelinePosition(): Long {
        val (c, start) = entries.getOrNull(video.currentMediaItemIndex) ?: return _position.value
        return start + c.localAt(sourceOf(c))
    }

    private fun updatePosition() {
        if (pendingSeekUs == null) _position.value = timelinePosition()
    }

    internal fun usePlaybackStateRegistry(registry: SavedStateRegistry) {
        if (playbackRegistry === registry) return
        playbackStateKey?.let { playbackRegistry?.unregisterSavedStateProvider(it) }
        playbackStateKey = null
        playbackRegistry = registry
        bindPlaybackState()
    }

    private fun bindPlaybackState() {
        val registry = playbackRegistry ?: return
        val projectId = project?.id ?: return
        val key = "app.clapchat.preview.$projectId"
        if (playbackStateKey == key) return
        playbackStateKey?.let(registry::unregisterSavedStateProvider)
        playbackStateKey = key
        registry.consumeRestoredStateForKey(key)?.let { saved ->
            seekTo(saved.getLong("positionUs"))
            video.playWhenReady = saved.getBoolean("playWhenReady")
        }
        registry.registerSavedStateProvider(key) {
            Bundle().apply {
                putLong("positionUs", pendingSeekUs ?: timelinePosition())
                putBoolean("playWhenReady", video.playWhenReady || playOnRecreate)
            }
        }
    }

    override fun play() {
        if (entries.isEmpty() || inBackground) return
        setScrubbing(false)
        video.playWhenReady = true
        _stopped.value = false
        if (video.playbackState == Player.STATE_IDLE && !_reconnecting.value) video.prepare()
        prepareMusicIfIdle()
    }

    /**
     * Follows [lifecycle]: every player lets go of its decoders while the screen is hidden. A hardware decoder runs in
     * another process and keeps asking this one for picture buffers; once Android freezes the app in the background
     * those calls fail, and on some Codec2 decoders (Qualcomm on Android 16) the output queue never recovers: the
     * preview shows green and black blocks until the editor is reopened, or the system kills the app.
     */
    fun followLifecycle(lifecycle: Lifecycle) {
        this.lifecycle?.removeObserver(lifecycleObserver)
        this.lifecycle = lifecycle
        lifecycle.addObserver(lifecycleObserver)
    }

    internal fun onBackground(rotating: Boolean = false) {
        if (inBackground) return
        playOnRecreate = rotating && video.playWhenReady
        pause()
        resetRetry()
        inBackground = true
        fetching?.cancel()
        // stop() releases the codecs and keeps the playlist and position; prepare() picks up from there.
        video.stop()
        music.stop()
        sounds.values.forEach { it.player.stop(); it.prepared = false }
        layers.stop()
    }

    internal fun onForeground() {
        if (!inBackground) return
        inBackground = false
        playOnRecreate = false
        fetchProxies()
        if (entries.isNotEmpty()) {
            seekTo(pendingSeekUs ?: _position.value)
            video.prepare()
        }
        prepareMusicIfIdle()
        layers.sync(_position.value, play = false, reseek = true)
    }

    private fun startTicker() {
        stopTicker()
        ticker = scope.launch {
            var tick = 0
            while (isActive) {
                updatePosition()
                entries.getOrNull(video.currentMediaItemIndex)?.first?.let { c ->
                    if (c.speedCurve != null && (c.muted || project?.let { TimelineOps.asset(it, c.assetId) }?.hasAudio == false)) applyClipParams()
                }
                // Sounds start and stop on time at every tick; drift is checked a few times a second.
                syncSounds(true, checkDrift = tick++ % SOUND_DRIFT_EVERY == 0)
                layers.sync(_position.value, play = true, reseek = false)
                applyLevels()
                delay(16)
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    override fun pause() {
        video.playWhenReady = false
        music.pause()
        pauseSounds()
        stopTicker()
        updatePosition()
        layers.pause()
        _playing.value = false
    }

    override fun seekTo(timelineUs: Long) {
        aim(_position.value, timelineUs)
        _position.value = timelineUs
        val target = timelineClips.firstOrNull { (clip, start) -> timelineUs < start + clip.durationUs }
            ?: timelineClips.lastOrNull()
        val idx = entries.indexOfFirst { it.first.id == target?.first?.id }
        if (idx < 0) {
            pendingSeekUs = timelineUs
            if (!inBackground) layers.sync(timelineUs, play = false, reseek = true)
            return
        }
        pendingSeekUs = null
        val (c, start) = entries[idx]
        val sourceUs = c.sourceAt((timelineUs - start).coerceAtLeast(0))
        val offsetMs = ((sourceUs - c.sourceInUs) / 1000).coerceAtMost(c.sourceDurationUs / 1000)
        // A finger pulling past the end, or resting: the player would answer such a jump with no picture.
        val spot = Triple(idx, offsetMs, roughSeek)
        if (video.isScrubbingModeEnabled && spot == scrubbedTo) return
        if (!inBackground) layers.sync(timelineUs, video.isPlaying, reseek = true)
        // The exact jump after a rough one to the same instant may find its picture already up, and bring none.
        val samePlace = scrubbedTo?.let { it.first == idx && it.second == offsetMs } == true
        scrubbedTo = spot
        if (!samePlace || pictures.waiting) standIn(c, sourceUs)
        video.seekTo(idx, offsetMs)
        applyClipParams()
        syncMusic(video.isPlaying)
        syncSounds(video.isPlaying, reseek = true)
        applyLevels()
    }

    override fun setScrubbing(on: Boolean) {
        if (video.isScrubbingModeEnabled == on) return
        video.setScrubbingModeEnabled(on)
        layers.setScrubbing(on)
        scrubbedTo = null
        pictures.askAnew()
        if (!on && roughSeek) seekTo(_position.value)
    }

    override var stills: ((assetId: String, sourceUs: Long) -> Still?)? = null
    /** Where the last jump of this scrub went. */
    private var scrubbedTo: Triple<Int, Long, Boolean>? = null

    /** The finger is at [sourceUs] of [clip] and no picture has come for a while (its file is still on the way): a small one takes over. */
    private fun standIn(clip: Clip, sourceUs: Long) {
        if (!video.isScrubbingModeEnabled || pictures.asked() < LATE_MS) return
        // A photo on screen is already whole wherever the finger is on it.
        if (pictures.onScreen?.clipId == clip.id && project?.let { TimelineOps.asset(it, clip.assetId) }?.kind == MediaKind.Image) return
        stills?.invoke(clip.assetId, sourceUs)?.let { pictures.standIn(it, PreviewPicture(clip.id, clip.assetId)) }
    }

    /** The last seek landed on the keyframe nearest to it, not on its own picture. */
    private var roughSeek = false

    /**
     * Under a finger that covers a keyframe's step at every event, the keyframe itself is as close as the eye can tell and
     * comes without decoding the pictures before it; anything slower, and where the finger stops, gets the exact one.
     */
    private fun aim(fromUs: Long, toUs: Long) {
        val rough = video.isScrubbingModeEnabled && kotlin.math.abs(toUs - fromUs) > ROUGH_STEP_US
        if (rough != roughSeek) video.setSeekParameters(if (rough) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
        roughSeek = rough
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
        lifecycle?.removeObserver(lifecycleObserver)
        lifecycle = null
        playbackStateKey?.let { playbackRegistry?.unregisterSavedStateProvider(it) }
        scope.cancel()
        video.release()
        music.release()
        sounds.values.forEach { it.player.release() }
        sounds.clear()
        layers.release()
    }

    override fun layerShows(itemId: String): Boolean = layers.slot(itemId)?.shows == true

    @Composable
    override fun Layer(itemId: String, modifier: Modifier, colorMatrix: FloatArray?) {
        val slot = layers.slot(itemId) ?: return
        val effect = colorMatrix.effect()
        key(slot, slot.stacked) {
            AndroidView(
                factory = { ctx -> LayerView(ctx, slot.stacked, onSurface = { layers.show(slot, it) }, onPicture = { slot.shows = true }) },
                modifier = modifier.graphicsLayer { renderEffect = effect },
            )
        }
    }

    private fun FloatArray?.effect() = if (this != null && android.os.Build.VERSION.SDK_INT >= 31) {
        android.graphics.RenderEffect.createColorFilterEffect(android.graphics.ColorMatrixColorFilter(this)).asComposeRenderEffect()
    } else null

    @Composable
    override fun Surface(modifier: Modifier, colorMatrix: FloatArray?) {
        // The caller sizes this box to the placed [picture] (Geometry), so the video fills it exactly.
        val effect = colorMatrix.effect()
        val registry = (LocalActivity.current as? SavedStateRegistryOwner)?.savedStateRegistry
        if (registry != null) SideEffect { usePlaybackStateRegistry(registry) }
        val reconnecting by isReconnecting.collectAsState()
        val stopped by isStopped.collectAsState()
        Box(modifier) {
            AndroidView(
                factory = { ctx ->
                    PictureFrame(ctx, pictures).apply {
                        hold((android.view.LayoutInflater.from(ctx).inflate(app.clapchat.R.layout.preview_player, this, false) as PlayerView).apply { player = video })
                    }
                },
                modifier = Modifier.matchParentSize().graphicsLayer { renderEffect = effect },
                onRelease = { (it.getChildAt(0) as PlayerView).player = null },
            )
            pictures.still?.let { s ->
                Canvas(Modifier.matchParentSize().graphicsLayer { renderEffect = effect }) {
                    drawImage(s.image, s.src.topLeft, s.src.size, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
                }
            }
            val notice = when {
                reconnecting -> Res.string.preview_reconnecting
                stopped -> Res.string.preview_stopped
                else -> null
            }
            AnimatedContent(
                notice,
                modifier = Modifier.align(Alignment.TopCenter).padding(8.dp),
                transitionSpec = { fadeIn(tween(Motion.MEDIUM)) togetherWith fadeOut(tween(Motion.SHORT)) },
                label = "previewNotice",
            ) { res ->
                if (res != null) Text(
                    stringResource(res),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        .background(Palette.surface, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 6.dp),
                    color = Palette.text,
                    style = Type.label,
                )
            }
        }
    }

    private companion object {
        const val FIRST_RETRY_MS = 500L
        const val MAX_RETRY_MS = 8_000L
        /** A sound this close ahead of the playhead is loaded, so it starts on time. */
        const val SOUND_READY_US = 1_500_000L
        /** A sound this far from the playhead lets go of its decoder. */
        const val SOUND_RELEASE_US = 6_000_000L
        /** A playing sound further than this from the picture is put back in step. */
        const val SOUND_DRIFT_MS = 120L
        private const val SOUND_DRIFT_EVERY = 12
        /** A change of speed smaller than this waits for the next ones. */
        private const val SPEED_STEP = 0.04f
        private const val SPEED_AHEAD_US = 16_000L
        /** Longer than any wait for a picture that is on the phone (`PreviewScrubTest`). */
        private const val LATE_MS = 200L
        /** Half the proxies' keyframe step. */
        private const val ROUGH_STEP_US = app.clapchat.shared.model.Limits.PROXY_KEYFRAME_US / 2
    }
}
