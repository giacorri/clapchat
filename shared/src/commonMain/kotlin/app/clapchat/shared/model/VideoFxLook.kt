package app.clapchat.shared.model

import kotlin.math.max
import kotlin.math.min

/**
 * What each [VideoFx] looks like, as numbers both renderers read: the shader passes with their parameters (the
 * export renderer's own shaders, which the app runs too), the zoom of a pulse and the white of a flash.
 *
 * The export applies a shader to each piece of the main track: clips are cut where an effect starts or ends, and a
 * shader's clock starts at the start of its piece. [timeUs] gives the same clock to the preview.
 */
object VideoFxLook {
    const val DEFAULT_INTENSITY = 0.6
    const val DEFAULT_US = 2_000_000L
    const val FLASH_DEFAULT_US = 600_000L
    const val MIN_US = 100_000L

    /** The effects offered, in the order they are shown. */
    val ALL = listOf(VideoFx.Shake, VideoFx.ZoomPulse, VideoFx.Glitch, VideoFx.RgbSplit, VideoFx.Vhs,
        VideoFx.Blur, VideoFx.LightLeak, VideoFx.Flash)

    /** A shader of the export renderer; [param] names are its uniforms without the `u_` prefix. */
    enum class Shader { Shake, Glitch, RgbSplit, SoftBlur, Crt, LightLeak }

    data class Pass(val shader: Shader, val params: Map<String, Double>)

    /** What the app, the timeline and the agent call each effect. */
    fun label(kind: VideoFx): String = when (kind) {
        VideoFx.Shake -> "Shake"
        VideoFx.ZoomPulse -> "Pulse"
        VideoFx.Glitch -> "Glitch"
        VideoFx.RgbSplit -> "RGB split"
        VideoFx.Vhs -> "VHS"
        VideoFx.Blur -> "Blur"
        VideoFx.LightLeak -> "Light leak"
        VideoFx.Flash -> "Flash"
    }

    fun defaultLength(kind: VideoFx) = if (kind == VideoFx.Flash) FLASH_DEFAULT_US else DEFAULT_US

    /** The shader passes of [kind] at [intensity], in the order they run; none for a pulse or a flash. */
    fun passes(kind: VideoFx, intensity: Double): List<Pass> {
        val i = intensity.coerceIn(0.0, 1.0)
        return when (kind) {
            // The zoom stays ahead of the largest shift (0.025 * strength) and turn, so no edge of the picture shows.
            VideoFx.Shake -> listOf(Pass(Shader.Shake, mapOf("strength" to 0.3 + 2.2 * i, "speed" to 1.8 + 2.0 * i,
                "zoom" to 1.06 + 0.07 * (0.3 + 2.2 * i), "rotation" to 1.4 * i, "breathe" to 0.7)))
            VideoFx.Glitch -> listOf(Pass(Shader.Glitch, mapOf("intensity" to 0.25 + 1.25 * i, "blockSize" to 28.0)))
            VideoFx.RgbSplit -> listOf(Pass(Shader.RgbSplit, mapOf("amount" to 0.002 + 0.016 * i, "angle" to 0.0)))
            VideoFx.Vhs -> listOf(Pass(Shader.Crt, mapOf("scanlineIntensity" to 0.0, "curvature" to 0.0, "noiseAmount" to 0.03 + 0.12 * i,
                "rgbShift" to 0.0015 + 0.0055 * i, "brightness" to 1.05)))
            // Two light passes read as one soft blur; one wide pass would show its seven taps.
            VideoFx.Blur -> List(2) { Pass(Shader.SoftBlur, mapOf("amount" to 1.5 + 5.0 * i)) }
            VideoFx.LightLeak -> listOf(Pass(Shader.LightLeak, mapOf("intensity" to 0.25 + 0.85 * i, "angle" to 0.7, "spread" to 0.35,
                "tintR" to 1.0, "tintG" to 0.45, "tintB" to 0.2)))
            VideoFx.ZoomPulse, VideoFx.Flash -> emptyList()
        }
    }

    /** Length of one beat of a zoom pulse. */
    const val PULSE_US = 600_000L

    /** How much a zoom pulse enlarges the picture at effect-local [atUs] (1 = not at all). */
    fun zoom(fx: VideoFxItem, atUs: Long): Double {
        if (fx.kind != VideoFx.ZoomPulse || atUs < 0 || atUs > fx.durationUs) return 1.0
        val peak = 0.06 + 0.24 * fx.intensity.coerceIn(0.0, 1.0)
        val phase = (atUs % PULSE_US).toDouble() / PULSE_US
        // A quick push on the beat, then an easy return before the next one.
        val env = if (phase < 0.25) KeyframeCurves.ease(phase / 0.25, Easing.EaseOut) else 1 - KeyframeCurves.ease((phase - 0.25) / 0.75, Easing.EaseInOut)
        return 1 + peak * env
    }

    /** Where a flash peaks, as a share of its length. */
    const val FLASH_PEAK = 0.15

    /** The white of a flash over its length: (item-local time, opacity, curve to the next). */
    fun flashKeys(fx: VideoFxItem): List<Keyframe> {
        val peak = 0.5 + 0.5 * fx.intensity.coerceIn(0.0, 1.0)
        val top = (fx.durationUs * FLASH_PEAK).toLong()
        return listOf(Keyframe(0, 0.0, Easing.EaseOut), Keyframe(top, peak, Easing.EaseIn), Keyframe(fx.durationUs, 0.0, Easing.Linear))
    }

    /** The opacity of a flash's white at effect-local [atUs]. */
    fun flash(fx: VideoFxItem, atUs: Long): Double =
        if (fx.kind != VideoFx.Flash || atUs < 0 || atUs > fx.durationUs) 0.0
        else TimelineOps.valueAt(listOf(KeyframeTrack(AnimatedProperty.Opacity, flashKeys(fx))), AnimatedProperty.Opacity, atUs, 0.0)

    /** The effects playing at timeline [atUs], in the order they were added. */
    fun active(p: Project, atUs: Long): List<VideoFxItem> = TimelineOps.fxItems(p).filter { atUs >= it.startUs && atUs < it.startUs + it.durationUs }

    /** The times where the export cuts the main track because an effect starts or ends there. */
    fun cuts(p: Project): List<Long> {
        val total = TimelineOps.totalDurationUs(p)
        return TimelineOps.fxItems(p).filter { VideoFxLook.passes(it.kind, it.intensity).isNotEmpty() || it.kind == VideoFx.ZoomPulse }
            .flatMap { listOf(it.startUs, it.startUs + it.durationUs) }.filter { it in 1 until total }.distinct().sorted()
    }

    /** One stretch of the main track the export draws as one item: a clip, or the part of it between two cuts. */
    data class Piece(val clip: Clip, val startUs: Long, val offsetUs: Long, val fx: List<VideoFxItem>)

    /**
     * The main track cut at [cuts]: each piece keeps its clip's look, with keyframes re-timed to the piece, a picture
     * fade only at the clip's own edges, the transition only on the clip's last piece, and the effects that cover it.
     */
    fun pieces(p: Project): List<Piece> {
        var start = 0L
        return pieces(p, TimelineOps.clips(p).map { c -> (c to start).also { start += c.durationUs } })
    }

    /** The same for [clips] that start where they are told, e.g. ones that overlap in a crossfade. */
    fun pieces(p: Project, clips: List<Pair<Clip, Long>>): List<Piece> {
        val cuts = cuts(p)
        val fx = TimelineOps.fxItems(p)
        return clips.flatMap { (c, start) ->
            val end = start + c.durationUs
            val inside = cuts.filter { it - start >= MIN_PIECE_US && end - it >= MIN_PIECE_US }
            val bounds = listOf(start) + inside + listOf(end)
            bounds.zipWithNext().mapIndexed { k, (a, b) ->
                val offset = a - start
                val last = k == bounds.size - 2
                val piece = if (bounds.size == 2) c else slice(c, offset, b - a, k, last)
                Piece(piece, a, offset, fx.filter { it.startUs <= a && it.startUs + it.durationUs >= b })
            }
        }
    }

    /** Pieces shorter than this are not cut off; the effect then starts or ends with the clip next to it. */
    const val MIN_PIECE_US = 100_000L

    private fun slice(c: Clip, offsetUs: Long, lengthUs: Long, index: Int, last: Boolean): Clip {
        val sourceIn = c.sourceInUs + (offsetUs * c.speed).toLong()
        val sourceOut = if (last) c.sourceOutUs else c.sourceInUs + ((offsetUs + lengthUs) * c.speed).toLong()
        val effects = c.effects.mapNotNull { e ->
            when (e) {
                is FadeEffect -> FadeEffect(if (offsetUs == 0L) e.inUs else 0, if (last) e.outUs else 0).takeIf { it.inUs > 0 || it.outUs > 0 }
                is AudioFadeEffect -> AudioFadeEffect(if (offsetUs == 0L) e.inUs else 0, if (last) e.outUs else 0).takeIf { it.inUs > 0 || it.outUs > 0 }
                else -> e
            }
        }
        return c.copy(id = "${c.id}#$index", sourceInUs = sourceIn, sourceOutUs = sourceOut,
            transitionOut = if (last) c.transitionOut else null, effects = effects,
            keyframes = sliceKeyframes(c.keyframes, offsetUs, lengthUs))
    }

    /**
     * Keyframes of [offsetUs]..[offsetUs]+[lengthUs] re-timed to start at 0. The values at both ends are keyed; a
     * curved stretch cut in two is sampled so both pieces follow the original curve.
     */
    fun sliceKeyframes(tracks: List<KeyframeTrack>, offsetUs: Long, lengthUs: Long): List<KeyframeTrack> = tracks.mapNotNull { t ->
        if (t.keyframes.isEmpty()) return@mapNotNull null
        val from = offsetUs; val to = offsetUs + lengthUs
        val times = mutableSetOf(from, to)
        t.keyframes.filter { it.atUs in from..to }.forEach { times += it.atUs }
        // A curved segment crossing an end is drawn as straight lines between samples.
        t.keyframes.zipWithNext().forEach { (a, b) ->
            if (a.easing != Easing.Linear && a.atUs < to && b.atUs > from && (a.atUs < from || b.atUs > to)) {
                var at = max(a.atUs, from)
                while (at < min(b.atUs, to)) { times += at; at += StickerMotions.SAMPLE_US }
            }
        }
        val sampled = { at: Long -> t.keyframes.zipWithNext().any { (a, b) -> a.easing != Easing.Linear && (a.atUs < from || b.atUs > to) && at >= a.atUs && at < b.atUs } }
        KeyframeTrack(t.property, times.sorted().map { at ->
            val own = t.keyframes.firstOrNull { it.atUs == at }
            val easing = when {
                sampled(at) -> Easing.Linear
                own != null -> own.easing
                else -> t.keyframes.lastOrNull { it.atUs <= at }?.easing ?: Easing.Linear
            }
            Keyframe(at - from, TimelineOps.valueAt(listOf(t), t.property, at, 0.0), easing)
        })
    }

    /**
     * The keyframes of a piece with the zoom pulses that play over it worked in, sampled every
     * [StickerMotions.SAMPLE_US]; its own keyframes when none does.
     */
    fun pieceKeyframes(piece: Piece): List<KeyframeTrack> {
        val pulses = piece.fx.filter { it.kind == VideoFx.ZoomPulse }
        if (pulses.isEmpty()) return piece.clip.keyframes
        val c = piece.clip
        val len = c.durationUs
        val times = (0..(len / StickerMotions.SAMPLE_US)).map { it * StickerMotions.SAMPLE_US } + len
        val looks = times.distinct().map { at ->
            val t = TimelineOps.transformAt(c.transform, c.keyframes, at)
            at to t.copy(scale = t.scale * pulses.fold(1.0) { z, fx -> z * zoom(fx, piece.startUs + at - fx.startUs) })
        }
        fun track(p: AnimatedProperty, v: (Transform) -> Double) = KeyframeTrack(p, looks.map { (at, t) -> Keyframe(at, v(t), Easing.Linear) })
        return listOf(track(AnimatedProperty.X) { it.x }, track(AnimatedProperty.Y) { it.y }, track(AnimatedProperty.Scale) { it.scale }) +
            listOfNotNull(c.keyframes.firstOrNull { it.property == AnimatedProperty.Rotation }?.let { track(AnimatedProperty.Rotation) { t -> t.rotation } }) +
            c.keyframes.filter { it.property == AnimatedProperty.Opacity || it.property == AnimatedProperty.Volume }
    }

    /** The shader clock at timeline [atUs]: time since the start of the export piece under it. */
    fun timeUs(p: Project, atUs: Long): Long {
        val piece = pieces(p).lastOrNull { it.startUs <= atUs } ?: return atUs
        // A clip that fades in starts, and with it its shader's clock, where its crossfade does.
        val fadeIn = if (piece.offsetUs > 0) null else Crossfades.windows(p).firstOrNull { it.cutUs == piece.startUs }
        return atUs - (fadeIn?.startUs ?: piece.startUs)
    }

    /** Scale factor of the main picture at timeline [atUs] from the zoom pulses playing there. */
    fun zoomAt(p: Project, atUs: Long): Double = active(p, atUs).fold(1.0) { z, fx -> z * zoom(fx, atUs - fx.startUs) }

    /** The white over the picture at timeline [atUs] from the flashes playing there (0 = none). */
    fun flashAt(p: Project, atUs: Long): Double = active(p, atUs).fold(0.0) { w, fx -> 1 - (1 - w) * (1 - flash(fx, atUs - fx.startUs)) }
}
