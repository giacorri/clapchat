package app.clapchat.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackProvider
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.image.ImageDecoder
import androidx.media3.exoplayer.image.ImageRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import app.clapchat.shared.model.Retimed
import java.nio.ByteBuffer
import kotlin.math.abs

/** The preview's renderers: Media3's own, with [FreshDecoderVideoRenderer] for the picture; both kinds of picture tell [pictures] their clip. */
@OptIn(UnstableApi::class)
internal class PreviewRenderersFactory(
    context: Context,
    private val pictures: PreviewPictures = PreviewPictures(),
    private val speeds: PreviewSpeeds = PreviewSpeeds(),
) : DefaultRenderersFactory(context) {
    /**
     * Android starts a track once its buffer, a third of a second, is full. Near the end of a fast clip less sound than that
     * is left, and the next clip's comes only when the picture has read this one to its end, which it does as it plays:
     * with the default the preview would stand still for good.
     */
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
        DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
            .setAudioTrackProvider { config, attributes, session, trackContext ->
                DefaultAudioTrackProvider().getAudioTrack(config, attributes, session, trackContext).also {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) it.setStartThresholdInFrames((it.sampleRate * SOUND_START_S).toInt())
                }
            }
            .build()

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        out += RetimedSoundRenderer(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink, speeds)
    }

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        out += FreshDecoderVideoRenderer(
            MediaCodecVideoRenderer.Builder(context)
                .setCodecAdapterFactory(codecAdapterFactory)
                .setMediaCodecSelector(mediaCodecSelector)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY),
            pictures,
            speeds,
        )
    }

    override fun buildImageRenderers(context: Context, out: ArrayList<Renderer>) {
        out += PhotoRenderer(getImageDecoderFactory(context), pictures)
    }

    private companion object {
        const val SOUND_START_S = 0.02
    }
}

/** What plays at which speed, by clip or sound id: written with every change of the timeline, read on the playback thread. */
internal class PreviewSpeeds {
    @Volatile var byId: Map<String, Retimed> = emptyMap()
}

/**
 * Sets the speed of each piece of sound as it is queued. A speed given to the player reaches the sound only after what is
 * already queued, a few tenths of a second later: along a speed curve the picture, which follows the sound's clock, ran up
 * to 0.8 s away from the export. Here the change sits on the very sample the curve puts it on.
 */
@OptIn(UnstableApi::class)
private class RetimedSoundRenderer(
    context: Context,
    codecs: MediaCodecAdapter.Factory,
    selector: MediaCodecSelector,
    decoderFallback: Boolean,
    handler: Handler,
    listener: AudioRendererEventListener,
    private val sink: AudioSink,
    private val speeds: PreviewSpeeds,
) : MediaCodecAudioRenderer(context, codecs, selector, decoderFallback, handler, listener, sink) {
    private val streams = StreamClips()
    /** Where each stream starts in the renderer's time, with its offset. */
    private val starts = ArrayList<Pair<Long, Long>>()
    private var heard = PlaybackParameters.DEFAULT

    override fun onStreamChanged(formats: Array<Format>, startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
        streams.add(offsetUs, mediaPeriodId, timeline)
        starts += startPositionUs to offsetUs
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun onDisabled() {
        super.onDisabled()
        streams.clear()
        starts.clear()
    }

    /**
     * The speed being heard, not the one being queued: the player's position between updates and the pace of the picture
     * go by it.
     */
    override fun getPlaybackParameters(): PlaybackParameters {
        val at = positionUs
        val offset = (starts.lastOrNull { it.first <= at } ?: starts.firstOrNull())?.second
        val r = offset?.let { streams[it] }?.let { speeds.byId[it.clipId] } ?: return super.getPlaybackParameters()
        val now = r.speedAtSource(at - offset)
        if (abs(now / heard.speed - 1) > (if (r.speedCurve == null) 0f else SPEED_STEP)) heard = PlaybackParameters(now)
        return heard
    }

    private fun queued(): Retimed? = streams[outputStreamOffsetUs]?.let { speeds.byId[it.clipId] }

    /** The player's own speed counts only for what this renderer does not know. */
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        if (queued() == null) super.setPlaybackParameters(playbackParameters)
    }

    override fun processOutputBuffer(
        positionUs: Long, elapsedRealtimeUs: Long, codec: MediaCodecAdapter?, buffer: ByteBuffer?, bufferIndex: Int, bufferFlags: Int,
        sampleCount: Int, bufferPresentationTimeUs: Long, isDecodeOnlyBuffer: Boolean, isLastBuffer: Boolean, format: Format,
    ): Boolean {
        val r = queued()
        val decodeOnly = isDecodeOnlyBuffer || r?.beforeCut(bufferPresentationTimeUs - outputStreamOffsetUs) == true
        if (r != null && !decodeOnly) {
            val wanted = r.speedAtSource(bufferPresentationTimeUs - outputStreamOffsetUs)
            // Each change restarts the sound's time stretcher, so the smallest ones wait for the next.
            val step = if (r.speedCurve == null) 0f else SPEED_STEP
            if (abs(wanted / sink.playbackParameters.speed - 1) > step) sink.playbackParameters = PlaybackParameters(wanted)
        }
        return super.processOutputBuffer(positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags, sampleCount, bufferPresentationTimeUs, decodeOnly, isLastBuffer, format)
    }

    private fun Retimed.speedAtSource(sourceUs: Long) = speedAt(localAt(sourceUs.coerceIn(sourceInUs, sourceOutUs)).coerceIn(0, durationUs)).toFloat()

    private companion object {
        const val SPEED_STEP = 0.04f
    }
}

/**
 * Whether a picture or piece of sound [atUs] into the file comes before the clip starts: it is there only because decoding
 * begins at the key frame before the cut ([ExoPreviewPlayer.clipSource]). In whole milliseconds, as the player clips.
 */
private fun Retimed.beforeCut(atUs: Long) = atUs < sourceInUs / 1000 * 1000

/** The clip each stream of a renderer plays, by the stream's offset: what a renderer knows about a picture it puts out. */
@OptIn(UnstableApi::class)
private class StreamClips {
    private val clips = HashMap<Long, PreviewPicture?>()

    fun add(offsetUs: Long, id: MediaSource.MediaPeriodId, timeline: Timeline) {
        val index = timeline.getIndexOfPeriod(id.periodUid)
        clips[offsetUs] = if (index == C.INDEX_UNSET) null else {
            val window = timeline.getPeriod(index, Timeline.Period()).windowIndex
            timeline.getWindow(window, Timeline.Window()).mediaItem.localConfiguration?.tag as? PreviewPicture
        }
    }

    operator fun get(offsetUs: Long) = clips[offsetUs]
    fun clear() = clips.clear()
}

/** Media3's photo renderer, telling [pictures] whose photo it hands over. */
@OptIn(UnstableApi::class)
private class PhotoRenderer(decoders: ImageDecoder.Factory, private val pictures: PreviewPictures) : ImageRenderer(decoders, null) {
    private val streams = StreamClips()

    override fun onStreamChanged(formats: Array<Format>, startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
        streams.add(offsetUs, mediaPeriodId, timeline)
    }

    override fun onDisabled() {
        super.onDisabled()
        streams.clear()
    }

    override fun processOutputBuffer(positionUs: Long, elapsedRealtimeUs: Long, outputBitmap: Bitmap, bufferPresentationTimeUs: Long): Boolean {
        // A photo is its stream's only sample, at time 0: its time is the stream's offset.
        pictures.image = outputBitmap to streams[bufferPresentationTimeUs]
        return super.processOutputBuffer(positionUs, elapsedRealtimeUs, outputBitmap, bufferPresentationTimeUs)
    }
}

/**
 * Starts a new decoder, instead of flushing it, when the playhead jumps before the decoder has put out its first picture.
 *
 * An H.264 file from the server keeps its parameter sets (SPS/PPS) only in the decoder's configuration, which the decoder
 * reads with its first input. Qualcomm's Codec2 decoder (c2.qti.avc.decoder, Android 16) loses them when it is flushed
 * before that: from then on it decodes every frame against a 128x128 default picture, and the preview stays grey with
 * smears and a block of colour noise in its top-left corner until the decoder is replaced. Scrubbing across clips does
 * exactly that: each clip boundary brings a new decoder and the next drag event, a few milliseconds later, flushes it.
 * Media3 has the same workaround for other decoders (`codecNeedsSosFlushWorkaround`), not for this one.
 */
@OptIn(UnstableApi::class)
internal class FreshDecoderVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val pictures: PreviewPictures,
    private val speeds: PreviewSpeeds = PreviewSpeeds(),
) : MediaCodecVideoRenderer(builder) {
    private var decoderHasOutput = false
    /** A picture has come since the last jump. */
    @Volatile private var shownSinceReset = false
    private val streams = StreamClips()

    /** How many times a decoder was replaced rather than flushed. */
    internal var replacedBeforeFirstPicture = 0
        private set

    override fun onCodecInitialized(
        name: String,
        configuration: MediaCodecAdapter.Configuration,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        decoderHasOutput = false
        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
    }

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        decoderHasOutput = true
        super.onOutputFormatChanged(format, mediaFormat)
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        // With no decoder left, the reset below flushes nothing and the next render() makes a new one.
        if (codec != null && !decoderHasOutput) {
            releaseCodec()
            replacedBeforeFirstPicture++
        }
        shownSinceReset = false
        super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
    }

    override fun onStreamChanged(formats: Array<Format>, startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
        streams.add(offsetUs, mediaPeriodId, timeline)
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun onDisabled() {
        super.onDisabled()
        streams.clear()
    }

    /**
     * Media3 hands a picture to the screen up to 50 ms ahead, timed at the speed of the moment. Where a curve brakes from
     * 4x to a quarter, those 50 ms become most of a second and the picture shows far too soon: it waits here until it is
     * that close along the curve. The first picture after a jump never waits: the player does not move on before it is up.
     */
    override fun processOutputBuffer(
        positionUs: Long, elapsedRealtimeUs: Long, codec: MediaCodecAdapter?, buffer: ByteBuffer?, bufferIndex: Int, bufferFlags: Int,
        sampleCount: Int, bufferPresentationTimeUs: Long, isDecodeOnlyBuffer: Boolean, isLastBuffer: Boolean, format: Format,
    ): Boolean {
        val r = streams[outputStreamOffsetUs]?.let { speeds.byId[it.clipId] }
        val at = positionUs - outputStreamOffsetUs
        val decodeOnly = isDecodeOnlyBuffer || r?.beforeCut(bufferPresentationTimeUs - outputStreamOffsetUs) == true
        if (shownSinceReset && r?.speedCurve != null && !decodeOnly && at >= r.sourceInUs &&
            r.localAt(bufferPresentationTimeUs - outputStreamOffsetUs) - r.localAt(at) > PICTURE_AHEAD_US) return false
        return super.processOutputBuffer(positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags, sampleCount, bufferPresentationTimeUs, decodeOnly, isLastBuffer, format)
    }

    private companion object {
        const val PICTURE_AHEAD_US = 30_000L
    }

    override fun renderOutputBufferV21(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long, releaseTimeNs: Long) {
        pictures.sending(streams[outputStreamOffsetUs])
        super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs)
        shownSinceReset = true
    }
}
