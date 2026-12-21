package app.clapchat.app

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/** The preview's renderers: Media3's own, with [FreshDecoderVideoRenderer] for the picture. */
@OptIn(UnstableApi::class)
internal class PreviewRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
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
        )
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
internal class FreshDecoderVideoRenderer(builder: MediaCodecVideoRenderer.Builder) : MediaCodecVideoRenderer(builder) {
    private var decoderHasOutput = false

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
}
