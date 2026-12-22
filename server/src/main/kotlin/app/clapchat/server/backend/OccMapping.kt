package app.clapchat.server.backend

import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.model.AudioFadeEffect
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.Easing
import app.clapchat.shared.model.Effect
import app.clapchat.shared.model.FadeEffect
import app.clapchat.shared.model.Geometry
import app.clapchat.shared.model.KeyframeTrack
import app.clapchat.shared.model.Looks
import app.clapchat.shared.model.TextColors
import app.clapchat.shared.model.TextFonts
import app.clapchat.shared.model.TextMetrics
import app.clapchat.shared.model.TextStyle
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Transform
import app.clapchat.shared.model.VideoFxLook
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure translation of Clapchat's look (transform, crop, keyframes, colour, fades) into OpenChatCut
 * `edit_item` fields. Kept apart from the MCP calls so the geometry is unit-tested.
 *
 * The timeline is set to "contain": OpenChatCut fits every clip inside the canvas, `transform.scale`
 * multiplies that size and `x`/`y` move the clip's centre in percent of the canvas. (With "cover" it
 * crops every clip, overlays included, to the canvas shape, which picture-in-picture cannot use.)
 */
class OccMapping(private val canvasW: Int, private val canvasH: Int, private val fps: Int) {

    fun frames(us: Long): Int = (us * fps / 1_000_000.0).roundToInt()

    /** The source as it is displayed (rotation metadata applied); 0 when unknown. */
    data class Source(val width: Int, val height: Int)

    /** Where and how big the clip is drawn, in OpenChatCut units. */
    data class Placement(val x: Double, val y: Double, val scale: Double, val rotation: Double, val opacity: Double)

    /**
     * The placement that shows [t] of a source: the crop region is zoomed to fill the canvas and
     * centred on the item's position; a quarter turn re-covers the canvas with the swapped sides.
     * [contain] fits the item inside the canvas at scale 1 (overlays, clips on a blurred canvas);
     * otherwise it covers the canvas like the main track does.
     */
    fun place(t: Transform, crop: Crop?, src: Source, contain: Boolean = false): Placement {
        if (src.width <= 0 || src.height <= 0) return Placement(pct(t.x), pct(t.y), t.scale, t.rotation, t.opacity)
        val (w, h) = canvas
        val sw = src.width.toDouble(); val sh = src.height.toDouble()
        val g = geometry(t, crop, src, contain)
        return Placement((g.centerX / w - 0.5) * 100, (g.centerY / h - 0.5) * 100, g.scaleOverContained(w, h, sw, sh), g.rotation, g.opacity)
    }

    val canvas: Pair<Double, Double> get() = canvasW.toDouble() to canvasH.toDouble()

    /** Where [t] puts a source of known size, in canvas pixels. */
    fun geometry(t: Transform, crop: Crop?, src: Source, contain: Boolean = false): Geometry.Placed =
        Geometry.place(canvasW.toDouble(), canvasH.toDouble(), src.width.toDouble(), src.height.toDouble(), t, crop, contain)

    private fun pct(v: Double) = (v - 0.5) * 100

    /**
     * A clip as the blurred canvas behind itself, close to what OpenChatCut's `backgroundFill` of [strength] draws under
     * clips on the main track (the only place it draws one). Its blur is measured before the scale, and stops at 30 px.
     */
    fun backdrop(out: JsonObjectBuilder, src: Source, strength: Int, opacity: List<KeyframeTrack>, effects: List<Effect>) {
        val blur = min(canvasW, canvasH) * (0.005 + 0.0006 * strength)
        val scale = 1 + 4 * blur / min(canvasW, canvasH)
        val cover = place(Transform(), null, src).scale
        visual(out, Transform(scale = scale), null, opacity, src, 0, null, emptyList())
        val c = Looks.combined(effects).color
        out.putJsonObject("filters") {
            put("brightness", round(c.brightness * (0.85 - 0.0022 * strength))); put("contrast", round(c.contrast))
            put("saturate", round(c.saturation * (1 - 0.0016 * strength))); put("blur", round(min(MAX_FILTER_BLUR, blur / cover)))
        }
    }

    /**
     * `transform` and `keyframes` for an item. Position, scale and rotation keyframes are sampled at
     * the union of their times so the crop compensation stays exact while they animate.
     */
    fun visual(
        out: JsonObjectBuilder,
        t: Transform, crop: Crop?, keyframes: List<KeyframeTrack>, src: Source, lengthUs: Long,
        volume: Double?, effects: List<Effect>, contain: Boolean = false,
    ) {
        val p = place(t, crop, src, contain)
        out.putJsonObject("transform") {
            put("x", round(p.x)); put("y", round(p.y)); put("scale", round(p.scale.coerceIn(0.05, 16.0)))
            if (p.rotation != 0.0) put("rotation", round(p.rotation))
            if (p.opacity != 1.0) put("opacity", round(p.opacity))
        }
        val geometric = setOf(AnimatedProperty.X, AnimatedProperty.Y, AnimatedProperty.Scale, AnimatedProperty.Rotation)
        val times = keyframes.filter { it.property in geometric }.flatMap { k -> k.keyframes.map { it.atUs } }.distinct().sorted()
        // Each sampled series leaves a time with its own property's curve; one that is not keyed there takes
        // the curve of the geometry keyed there (x and y follow the zoom while a crop is compensated).
        fun easingAt(prop: AnimatedProperty, at: Long): Easing? =
            keyframes.firstOrNull { it.property == prop }?.keyframes?.firstOrNull { it.atUs == at }?.easing
                ?: keyframes.filter { it.property in geometric }.firstNotNullOfOrNull { k -> k.keyframes.firstOrNull { it.atUs == at }?.easing }
        val volumeKeys = volumeKeyframes(keyframes, volume, effects, lengthUs)
        val opacity = keyframes.firstOrNull { it.property == AnimatedProperty.Opacity }?.keyframes.orEmpty()
        if (times.isEmpty() && volumeKeys.isEmpty() && opacity.isEmpty()) return
        out.putJsonObject("keyframes") {
            if (times.isNotEmpty()) {
                val placed = times.map { at -> at to place(TimelineOps.transformAt(t, keyframes, at), crop, src, contain) }
                fun series(prop: AnimatedProperty, v: (Placement) -> Double) = put(prop.name.lowercase(), buildJsonArray {
                    placed.forEach { (at, pl) -> add(buildJsonObject { put("frame", frames(at)); put("value", round(v(pl))); put("easing", easing(easingAt(prop, at))) }) }
                })
                series(AnimatedProperty.X) { it.x }; series(AnimatedProperty.Y) { it.y }; series(AnimatedProperty.Scale) { it.scale.coerceIn(0.05, 16.0) }
                if (keyframes.any { it.property == AnimatedProperty.Rotation }) series(AnimatedProperty.Rotation) { it.rotation }
            }
            if (opacity.isNotEmpty()) put("opacity", buildJsonArray {
                opacity.forEach { k -> add(buildJsonObject { put("frame", frames(k.atUs)); put("value", round(k.value.coerceIn(0.0, 1.0))); put("easing", easing(k.easing)) }) }
            })
            if (volumeKeys.isNotEmpty()) put("volume", buildJsonArray {
                volumeKeys.forEach { (at, v) -> add(buildJsonObject { put("frame", frames(at)); put("value", round(v)); put("easing", "linear") }) }
            })
        }
    }

    /**
     * `keyframes` for a text. Its own transform's scale is already in the font size, so a scale key is sent
     * relative to it; position is the offset from the centre in percent, as for the text's `transform`.
     */
    fun textKeyframes(out: JsonObjectBuilder, t: Transform, keyframes: List<KeyframeTrack>) {
        val kept = keyframes.filter { it.property != AnimatedProperty.Volume && it.keyframes.isNotEmpty() }
        if (kept.isEmpty()) return
        val base = if (t.scale > 0) t.scale else 1.0
        out.putJsonObject("keyframes") {
            kept.forEach { track ->
                val value: (Double) -> Double = when (track.property) {
                    AnimatedProperty.X, AnimatedProperty.Y -> ::pct
                    AnimatedProperty.Scale -> { v -> (v / base).coerceIn(0.05, 16.0) }
                    AnimatedProperty.Opacity -> { v -> v.coerceIn(0.0, 1.0) }
                    else -> { v -> v }
                }
                put(track.property.name.lowercase(), buildJsonArray {
                    track.keyframes.forEach { k -> add(buildJsonObject { put("frame", frames(k.atUs)); put("value", round(value(k.value))); put("easing", easing(k.easing)) }) }
                })
            }
        }
    }

    /**
     * Volume over the item: its own volume keyframes, or a ramp from an audio fade. OpenChatCut fades
     * a video item's picture, not its sound, so sound fades become volume keyframes.
     */
    fun volumeKeyframes(keyframes: List<KeyframeTrack>, volume: Double?, effects: List<Effect>, lengthUs: Long): List<Pair<Long, Double>> {
        keyframes.firstOrNull { it.property == AnimatedProperty.Volume }?.keyframes?.takeIf { it.isNotEmpty() }?.let { ks ->
            return ks.map { it.atUs to it.value.coerceIn(0.0, 2.0) }
        }
        val fade = effects.filterIsInstance<AudioFadeEffect>().firstOrNull() ?: return emptyList()
        val v = volume ?: return emptyList()
        val fin = min(fade.inUs, lengthUs / 2); val fout = min(fade.outUs, lengthUs / 2)
        val keys = mutableListOf<Pair<Long, Double>>()
        if (fin > 0) { keys += 0L to 0.0; keys += fin to v } else keys += 0L to v
        if (fout > 0) { keys += (lengthUs - fout) to v; keys += lengthUs to 0.0 } else keys += lengthUs to v
        return keys.distinctBy { it.first }
    }

    /** `filters` and picture fades. Returns the library looks to add as effects. */
    fun colour(out: JsonObjectBuilder, effects: List<Effect>): List<String> {
        val look = Looks.combined(effects)
        val c = look.color
        if (!c.isNeutral) out.putJsonObject("filters") {
            put("brightness", round(c.brightness)); put("contrast", round(c.contrast)); put("saturate", round(c.saturation))
        }
        effects.filterIsInstance<FadeEffect>().firstOrNull()?.let { f ->
            if (f.inUs > 0) out.put("fadeInSeconds", round(f.inUs / 1e6))
            if (f.outUs > 0) out.put("fadeOutSeconds", round(f.outUs / 1e6))
        }
        return libraryLooks(look)
    }

    /** OpenChatCut library effects that give the stylised part of a look; small amounts are left out. */
    fun libraryLooks(look: Looks.Look): List<String> = buildList {
        if (look.color.temperature >= LOOK_THRESHOLD) add("builtin:look-warm")
        if (look.color.temperature <= -LOOK_THRESHOLD) add("builtin:look-cool")
        if (look.sepia >= LOOK_THRESHOLD) add("builtin:fx-sepia")
        if (look.vignette >= LOOK_THRESHOLD) add("builtin:fx-vignette")
        if (look.grain >= LOOK_THRESHOLD) add("builtin:fx-film-grain")
    }

    /**
     * A solid box behind a text, as an `edit_item` update body: OpenChatCut draws text with a soft
     * shadow but no box, so the box is a cropped solid on the track below. Width is estimated from
     * the characters (sans-serif averages about 0.56 em, bold a little more).
     */
    /**
     * The look of a text as OpenChatCut text props: its font (one OpenChatCut's catalog loads, else
     * the default), the outline as rings of hard shadows, the soft shadow, and the box behind it,
     * all sized from the font size as [TextMetrics] says, the way the preview draws them.
     */
    fun textProps(out: JsonObjectBuilder, style: TextStyle, scale: Double) {
        val size = fontSize(style, scale).toDouble()
        out.put("fontFamily", TextFonts.resolve(style.fontFamily).family)
        out.put("lineHeight", TextMetrics.LINE_HEIGHT)
        val shadows = mutableListOf<String>()
        style.outline?.let { o ->
            val c = css(o)
            // Two rings of 16 and 8 copies cover the letters' edge like a stroke of that width would.
            listOf(TextMetrics.OUTLINE to 16, TextMetrics.OUTLINE / 2 to 8).forEach { (k, n) ->
                val r = size * k
                repeat(n) { i ->
                    val a = 2 * PI * i / n
                    shadows += "${round(r * cos(a))}px ${round(r * sin(a))}px 0 $c"
                }
            }
        }
        if (style.background == null) {
            shadows += "0 ${round(size * TextMetrics.SHADOW_Y)}px ${round(size * TextMetrics.SHADOW_BLUR)}px rgba(0,0,0,${TextMetrics.SHADOW_ALPHA})"
        }
        out.put("textShadow", shadows.joinToString(", "))
        val bg = style.background
        out.put("bgEnabled", bg != null)
        if (bg != null) {
            out.put("bgColor", css(bg))
            out.put("bgRadius", round(size * TextMetrics.BOX_RADIUS))
            out.put("bgPaddingX", round(size * TextMetrics.BOX_PAD_X))
            out.put("bgPaddingY", round(size * TextMetrics.BOX_PAD_Y))
            out.put("bgBlur", 0); out.put("bgBorder", "none"); out.put("bgShadow", "none")
        }
    }

    /** Opacity keyframes as OpenChatCut's `keyframes` field, e.g. a flash's white. */
    fun opacityKeys(out: JsonObjectBuilder, keys: List<app.clapchat.shared.model.Keyframe>) {
        out.put("opacity", buildJsonArray {
            keys.forEach { k -> add(buildJsonObject { put("frame", frames(k.atUs)); put("value", round(k.value.coerceIn(0.0, 1.0))); put("easing", easing(k.easing)) }) }
        })
    }

    /** A "#RRGGBB" or "#RRGGBBAA" colour as CSS rgba(). */
    fun css(hex: String): String {
        val (r, g, b) = TextColors.rgb(hex)
        return "rgba($r,$g,$b,${round(alpha(hex))})"
    }

    fun rgb(hex: String) = if (hex.length == 9) hex.substring(0, 7) else hex
    fun alpha(hex: String) = if (hex.length == 9) hex.substring(7).toInt(16) / 255.0 else 1.0

    fun fontSize(style: TextStyle, scale: Double): Int = (style.size * scale * canvasH).roundToInt().coerceAtLeast(8)

    private fun easing(e: Easing?) = when (e) {
        Easing.EaseIn -> "easeIn"; Easing.EaseOut -> "easeOut"; Easing.EaseInOut -> "easeInOut"; else -> "linear"
    }

    private fun round(v: Double) = (v * 1000).roundToInt() / 1000.0

    companion object {
        /** OpenChatCut's library shader for each of [VideoFxLook]'s; their uniforms are the passes' parameters. */
        fun shaderAsset(s: VideoFxLook.Shader): String = when (s) {
            VideoFxLook.Shader.Shake -> "builtin:fx-shake"
            VideoFxLook.Shader.Glitch -> "builtin:fx-glitch"
            VideoFxLook.Shader.RgbSplit -> "builtin:fx-rgb-split"
            VideoFxLook.Shader.SoftBlur -> "builtin:fx-soft-blur"
            VideoFxLook.Shader.Crt -> "builtin:fx-crt"
            VideoFxLook.Shader.LightLeak -> "builtin:fx-light-leak"
        }

        /** The canvas every look is tuned on; a larger one has its lengths in pixels scaled to match. */
        const val BASE_SHORT_SIDE = 1080
        private const val MAX_BLUR_PIXELS = 12.0
        private const val MAX_FILTER_BLUR = 30.0

        /** A pass's parameters as `propertyOverrides`; a colour split in `<name>R/G/B` goes as one `[r, g, b]`. */
        fun shaderOverrides(out: JsonObjectBuilder, onBase: VideoFxLook.Pass, canvasShortSide: Int = BASE_SHORT_SIDE) {
            // The soft blur is the only one of these shaders that measures in pixels.
            val pass = if (onBase.shader != VideoFxLook.Shader.SoftBlur) onBase
            else onBase.copy(params = onBase.params.mapValues { (_, v) -> (v * canvasShortSide / BASE_SHORT_SIDE).coerceAtMost(MAX_BLUR_PIXELS) })
            val colours = pass.params.keys.filter { it.endsWith("R") && pass.params.containsKey(it.dropLast(1) + "G") }.map { it.dropLast(1) }
            pass.params.forEach { (k, v) -> if (colours.none { k == it + "R" || k == it + "G" || k == it + "B" }) out.put(k, v) }
            colours.forEach { c -> out.put(c, buildJsonArray { listOf("R", "G", "B").forEach { add(kotlinx.serialization.json.JsonPrimitive(pass.params.getValue(c + it))) } }) }
        }

        const val LOOK_THRESHOLD = 0.2
        fun nearlyEqual(a: Double, b: Double) = abs(a - b) < 1e-6
    }
}
