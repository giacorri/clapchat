package app.clapchat.shared.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * The project document, schema version [Project.SCHEMA]. One JSON shape is shared by the app, the
 * companion server and its MCP endpoint; it is the only thing a backend needs to render.
 *
 * Times are microseconds of *timeline* time unless the name says `source`.
 * The design leaves room for later features without a rewrite: any number of tracks of each kind
 * (layers), keyframes on every visual item, and effects as a typed list that keeps unknown kinds.
 */
@Serializable
data class Project(
    val schema: Int = SCHEMA,
    val id: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
    /** Bumped by the server on every accepted write; the app sends it back to detect conflicts. */
    val revision: Long = 0,
    val format: AspectFormat = AspectFormat.Portrait,
    val fps: Int = 30,
    /** Bottom-up: the first video track is the main, magnetic one. */
    val tracks: List<Track> = listOf(Track(id = MAIN_TRACK_ID, kind = TrackKind.Video)),
    val assets: List<AssetRef> = emptyList(),
) {
    companion object {
        /**
         * 2: crop, canvas blur, overlays, text styles, derived assets, filter and audio-fade effects.
         * 3: a font per text ([TextStyle.fontFamily]).
         * 4: voice-overs and audio taken out of clips on `sound-N` tracks ([AudioItem.role], [AudioItem.speed]).
         * 5: a `sound-N` track is a row that holds any number of sounds that do not overlap (older documents had one
         *    sound per track and are packed into rows on reading); sound effects ([AudioRole.Effect]) and music that
         *    steps down under a voice ([AudioItem.duckUnderVoice]).
         * 6: stickers ([StickerItem] on the `stickers` track) and video effects over a stretch of time ([VideoFxItem] on
         *    the `fx` track).
         * 7: picture fixes baked into a file ([AssetOrigin.fix]: stabilization, background removed).
         * 8: a stabilization that holds a picked subject still ([PictureFix.subject]).
         * 9: the 3:4 format ([AspectFormat.ThreeFour]).
         * 10: speed curves ([Clip.speedCurve], [AudioItem.speedCurve]).
         * 11: a removed background that keeps what stands still ([PictureFix.keep]).
         */
        const val SCHEMA = 11
        const val MAIN_TRACK_ID = "main"
    }
}

@Serializable
enum class AspectFormat(val ratioWidth: Int, val ratioHeight: Int, val label: String) {
    @SerialName("9:16") Portrait(9, 16, "9:16"),
    @SerialName("3:4") ThreeFour(3, 4, "3:4"),
    @SerialName("16:9") Landscape(16, 9, "16:9"),
    @SerialName("1:1") Square(1, 1, "1:1");

    /** Output size whose short side is [shortSide]. */
    fun size(shortSide: Int): Pair<Int, Int> = when {
        ratioWidth < ratioHeight -> shortSide to shortSide * ratioHeight / ratioWidth
        ratioWidth > ratioHeight -> shortSide * ratioWidth / ratioHeight to shortSide
        else -> shortSide to shortSide
    }
}

@Serializable
enum class TrackKind { @SerialName("video") Video, @SerialName("text") Text, @SerialName("audio") Audio }

@Serializable
data class Track(
    val id: String,
    val kind: TrackKind,
    val items: List<Item> = emptyList(),
    val muted: Boolean = false,
    val hidden: Boolean = false,
)

/** What the project knows about a media file; the server owns the full [app.clapchat.shared.api.Asset]. */
@Serializable
data class AssetRef(
    val id: String,
    val name: String,
    val kind: MediaKind,
    /** Source length; 0 for still images, which can be stretched freely. */
    val durationUs: Long,
    val width: Int = 0,
    val height: Int = 0,
    val hasAudio: Boolean = false,
    /** Set when the server made this file from another asset (reversed, flipped, cleaned, slowed down). */
    val origin: AssetOrigin? = null,
)

/**
 * How a derived asset was made. Derived files are ordinary assets: the clip that uses one simply
 * points at it, so undo is a plain timeline edit and every backend renders them without knowing.
 */
@Serializable
data class AssetOrigin(
    val sourceAssetId: String,
    val tool: ToolKind,
    /** The part of the source the file was made from; 0..0 means the whole file. */
    val sourceInUs: Long = 0,
    val sourceOutUs: Long = 0,
    /** Tool parameter, e.g. the slow-motion factor. */
    val factor: Double = 1.0,
    /** The recipe of a [PictureFixes.TOOLS] file, always made from [sourceAssetId] as it was uploaded or made by another tool. */
    val fix: PictureFix? = null,
)

/** Server tools. Each one ends as a normal, undoable timeline edit. */
@Serializable
enum class ToolKind {
    @SerialName("reverse") Reverse,
    @SerialName("flip-h") FlipH,
    @SerialName("flip-v") FlipV,
    @SerialName("freeze") Freeze,
    @SerialName("denoise") Denoise,
    @SerialName("slowmo") SlowMotion,
    @SerialName("silences") CutSilences,
    @SerialName("captions") Captions,
    @SerialName("reframe") Reframe,
    @SerialName("stabilize") Stabilize,
    @SerialName("remove-bg") RemoveBackground,
}

@Serializable
enum class MediaKind { @SerialName("video") Video, @SerialName("image") Image, @SerialName("audio") Audio }

@Serializable
sealed interface Item {
    val id: String
    val effects: List<Effect>
}

/** A clip on the main track: placed one after the other, so its start is derived, not stored. */
@Serializable
@SerialName("clip")
data class Clip(
    override val id: String,
    val assetId: String,
    override val sourceInUs: Long,
    override val sourceOutUs: Long,
    override val speed: Double = 1.0,
    val volume: Double = 1.0,
    val muted: Boolean = false,
    /** The transition into the next clip on the same track; null or [TransitionKind.Cut] is a hard cut. */
    val transitionOut: Transition? = null,
    val transform: Transform = Transform(),
    val keyframes: List<KeyframeTrack> = emptyList(),
    override val effects: List<Effect> = emptyList(),
    /** Part of the source frame to keep, zoomed to fill the output; null keeps the whole frame. */
    val crop: Crop? = null,
    /** Fill the empty canvas around the clip with a blurred copy of it, 0 (off) to 100. */
    val blurFill: Int = 0,
    /** A speed that changes along the clip, in place of [speed]. */
    override val speedCurve: SpeedCurve? = null,
) : Item, Retimed

/** A picture-in-picture layer: video or image placed freely in time above the main track. */
@Serializable
@SerialName("overlay")
data class OverlayItem(
    override val id: String,
    val assetId: String,
    val startUs: Long,
    val sourceInUs: Long,
    val sourceOutUs: Long,
    val volume: Double = 1.0,
    val muted: Boolean = false,
    val transform: Transform = Transform(x = 0.7, y = 0.3, scale = 0.4),
    val keyframes: List<KeyframeTrack> = emptyList(),
    override val effects: List<Effect> = emptyList(),
    val crop: Crop? = null,
) : Item {
    val durationUs: Long get() = sourceOutUs - sourceInUs
}

/** Edges as fractions of the source frame: left < right and top < bottom, all in 0..1. */
@Serializable
data class Crop(val left: Double = 0.0, val top: Double = 0.0, val right: Double = 1.0, val bottom: Double = 1.0) {
    val width: Double get() = right - left
    val height: Double get() = bottom - top
    val isFull: Boolean get() = left <= 0.0 && top <= 0.0 && right >= 1.0 && bottom >= 1.0
}

/** A text layer, freely placed in time. */
@Serializable
@SerialName("text")
data class TextItem(
    override val id: String,
    val text: String,
    val startUs: Long,
    val durationUs: Long,
    val style: TextStyle = TextStyle(),
    val transform: Transform = Transform(),
    val keyframes: List<KeyframeTrack> = emptyList(),
    override val effects: List<Effect> = emptyList(),
    /** Spoken words inside this text with their times relative to [startUs]; set on automatic captions. */
    val words: List<Word> = emptyList(),
) : Item

@Serializable
data class Word(val text: String, val startUs: Long, val endUs: Long)

/**
 * A sticker: a still picture with transparency (one of the built-in set, `stk-<id>` assets, or an image from the
 * phone) placed freely in time above the video and the texts. Its [transform] places it like an overlay: scale 1
 * fits it inside the frame.
 */
@Serializable
@SerialName("sticker")
data class StickerItem(
    override val id: String,
    val assetId: String,
    val startUs: Long,
    val durationUs: Long,
    val transform: Transform = Transform(scale = SCALE),
    val keyframes: List<KeyframeTrack> = emptyList(),
    override val effects: List<Effect> = emptyList(),
    /** How it arrives and how it leaves; each takes [StickerMotions.LENGTH_US] at most. */
    val motionIn: StickerMotion = StickerMotion.None,
    val motionOut: StickerMotion = StickerMotion.None,
    /** The built-in sticker it shows, or null for a picture from the phone. */
    val stickerId: String? = null,
    /** What the timeline calls it. */
    val name: String = "",
) : Item {
    companion object {
        /** A new sticker's width, as a share of the frame's. */
        const val SCALE = 0.35
        /** The built-in family drawn edge to edge: its stickers start as wide as the frame. */
        const val FRAMES = "frames"
        fun startScale(category: String?) = if (category == FRAMES) 1.0 else SCALE
    }
}

@Serializable
enum class StickerMotion {
    @SerialName("none") None,
    @SerialName("pop") Pop,
    @SerialName("fade") Fade,
    @SerialName("slide") Slide,
}

/**
 * A video effect over a stretch of time, on the `fx` track: it changes the picture of the video under it (the main
 * track and its overlays' frame stay as they are for texts and stickers). [intensity] 0..1 scales the look that
 * [VideoFxLook] gives the kind.
 */
@Serializable
@SerialName("fx")
data class VideoFxItem(
    override val id: String,
    val kind: VideoFx,
    val startUs: Long,
    val durationUs: Long,
    val intensity: Double = VideoFxLook.DEFAULT_INTENSITY,
    override val effects: List<Effect> = emptyList(),
) : Item

@Serializable
enum class VideoFx {
    @SerialName("shake") Shake,
    @SerialName("zoom-pulse") ZoomPulse,
    @SerialName("glitch") Glitch,
    @SerialName("rgb-split") RgbSplit,
    @SerialName("blur") Blur,
    @SerialName("vhs") Vhs,
    @SerialName("flash") Flash,
    @SerialName("light-leak") LightLeak,
}

/**
 * Music or any other sound placed on an audio track. Its asset may be a video: audio taken out of a clip
 * keeps pointing at the clip's file, so it needs no new upload and renders from the same source.
 */
@Serializable
@SerialName("audio")
data class AudioItem(
    override val id: String,
    val assetId: String,
    val startUs: Long,
    override val sourceInUs: Long,
    override val sourceOutUs: Long,
    val volume: Double = 1.0,
    val muted: Boolean = false,
    override val effects: List<Effect> = emptyList(),
    /** Playback speed; audio taken out of a sped-up clip keeps the clip's speed so it stays in sync. */
    override val speed: Double = 1.0,
    val role: AudioRole = AudioRole.Music,
    /** Steps down to [Limits.DUCK_LEVEL] of its volume while a voice-over plays over it. */
    val duckUnderVoice: Boolean = false,
    /** The curve of the clip this sound was taken out of, in place of [speed]. */
    override val speedCurve: SpeedCurve? = null,
) : Item, Retimed

/** What a sound is to the user; the timeline gives each its own colour and icon. */
@Serializable
enum class AudioRole {
    @SerialName("music") Music,
    @SerialName("voice") Voice,
    @SerialName("extracted") Extracted,
    @SerialName("effect") Effect,
}

@Serializable
data class TextStyle(
    /** Font size as a fraction of the output height, so it reads the same at every resolution. */
    val size: Double = 0.05,
    val color: String = "#FFFFFF",
    val bold: Boolean = true,
    val align: TextAlign = TextAlign.Center,
    /** Outline colour, or null for none. */
    val outline: String? = null,
    /** Box behind the text, or null for none (e.g. "#000000AA"). */
    val background: String? = null,
    val uppercase: Boolean = false,
    /** A family from [TextFonts]; null or an unknown name draws [TextFonts.DEFAULT]. */
    val fontFamily: String? = null,
)

@Serializable
enum class TextAlign { @SerialName("start") Start, @SerialName("center") Center, @SerialName("end") End }

/** Position of the item's centre as a fraction of the frame (0.5, 0.5 = centre). */
@Serializable
data class Transform(
    val x: Double = 0.5,
    val y: Double = 0.5,
    val scale: Double = 1.0,
    val rotation: Double = 0.0,
    val opacity: Double = 1.0,
)

@Serializable
data class Transition(
    val kind: TransitionKind,
    val durationUs: Long = DEFAULT_DURATION_US,
) {
    companion object {
        const val DEFAULT_DURATION_US = 500_000L
        const val MIN_DURATION_US = 100_000L
        const val MAX_DURATION_US = 2_000_000L
    }
}

@Serializable
enum class TransitionKind {
    @SerialName("cut") Cut,
    @SerialName("crossfade") Crossfade,
    @SerialName("slide") Slide,
    @SerialName("zoom") Zoom,
}

@Serializable
enum class AnimatedProperty {
    @SerialName("x") X, @SerialName("y") Y, @SerialName("scale") Scale,
    @SerialName("rotation") Rotation, @SerialName("opacity") Opacity, @SerialName("volume") Volume,
}

@Serializable
enum class Easing { @SerialName("linear") Linear, @SerialName("ease-in") EaseIn, @SerialName("ease-out") EaseOut, @SerialName("ease-in-out") EaseInOut }

/**
 * Keyframes of one property at item-local timeline times. Values use the units of [Transform]
 * (x/y fractions of the frame, scale factor, rotation in degrees, opacity 0..1) and volume 0..2.
 */
@Serializable
data class KeyframeTrack(val property: AnimatedProperty, val keyframes: List<Keyframe>)

@Serializable
data class Keyframe(val atUs: Long, val value: Double, val easing: Easing = Easing.Linear)

/**
 * Effects are a typed list. A kind this build does not know is kept verbatim as [UnknownEffect], so an
 * older app never drops what a newer app or agent wrote.
 */
@Serializable(with = EffectSerializer::class)
sealed interface Effect

@Serializable
data class FadeEffect(val inUs: Long = 0, val outUs: Long = 0) : Effect

/** Basic colour adjustments; 1.0 (and 0.0 for temperature) is the original. */
@Serializable
data class ColorEffect(
    val brightness: Double = 1.0,
    val contrast: Double = 1.0,
    val saturation: Double = 1.0,
    /** -1 cool to +1 warm. */
    val temperature: Double = 0.0,
) : Effect {
    val isNeutral: Boolean get() = brightness == 1.0 && contrast == 1.0 && saturation == 1.0 && temperature == 0.0
}

/** A named look from [FilterLook], applied at [intensity] 0..1. */
@Serializable
data class FilterEffect(val look: FilterLook, val intensity: Double = 1.0) : Effect

@Serializable
enum class FilterLook {
    @SerialName("vivid") Vivid,
    @SerialName("warm") Warm,
    @SerialName("cool") Cool,
    @SerialName("mono") Mono,
    @SerialName("vintage") Vintage,
    @SerialName("fade") Fade,
    @SerialName("film") Film,
}

/** Sound fading in and out at the item's edges (the picture is untouched). */
@Serializable
data class AudioFadeEffect(val inUs: Long = 0, val outUs: Long = 0) : Effect

data class UnknownEffect(val type: String, val raw: JsonObject) : Effect
