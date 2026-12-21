package app.clapchat.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaFormat
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.image.ImageDecoder
import androidx.media3.exoplayer.image.ImageRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/** The preview's renderers: Media3's own, with [FreshDecoderVideoRenderer] for the picture; both kinds of picture tell [pictures] their clip. */
@OptIn(UnstableApi::class)
internal class PreviewRenderersFactory(context: Context, private val pictures: PreviewPictures = PreviewPictures()) : DefaultRenderersFactory(context) {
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
        )
    }

    override fun buildImageRenderers(context: Context, out: ArrayList<Renderer>) {
        out += PhotoRenderer(getImageDecoderFactory(context), pictures)
    }
}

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
) : MediaCodecVideoRenderer(builder) {
    private var decoderHasOutput = false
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

    override fun onPositionReset(positionUs: Long, joining: Boolean) {
        // With no decoder left, the reset below flushes nothing and the next render() makes a new one.
        if (codec != null && !decoderHasOutput) {
            releaseCodec()
            replacedBeforeFirstPicture++
        }
        super.onPositionReset(positionUs, joining)
    }

    override fun onStreamChanged(formats: Array<Format>, startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
        streams.add(offsetUs, mediaPeriodId, timeline)
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun onDisabled() {
        super.onDisabled()
        streams.clear()
    }

    override fun renderOutputBufferV21(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long, releaseTimeNs: Long) {
        pictures.sending(streams[outputStreamOffsetUs])
        super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs)
    }
}
