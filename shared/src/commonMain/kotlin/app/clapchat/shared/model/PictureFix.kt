package app.clapchat.shared.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.min

/** How Stabilize holds the picture still; [Off] plays the clip's own file. */
@Serializable
enum class StabilizeLevel {
    @SerialName("off") Off,
    @SerialName("light") Light,
    @SerialName("medium") Medium,
    @SerialName("strong") Strong,
    /** The picked [PictureFix.subject] stays where it is in the frame and everything else moves around it. */
    @SerialName("subject") Subject,
}

/** What [StabilizeLevel.Subject] holds still: a [box] on the clip's own picture, as it is at [atUs] of the source. */
@Serializable
data class Subject(val box: Crop, val atUs: Long) {
    val isValid: Boolean get() = box.left >= 0 && box.top >= 0 && box.right <= 1 && box.bottom <= 1 && box.width >= MIN_SIDE && box.height >= MIN_SIDE

    companion object {
        /** Smallest side of the box, as a share of the picture's: less has too little detail to follow. */
        const val MIN_SIDE = 0.04
    }
}

/** What stays in the picture once the background is removed. */
@Serializable
enum class Keep {
    @SerialName("person") Person,
    /** Whatever does not move, in a shot held still or steadied on a subject, while the rest goes by behind it. */
    @SerialName("still") Still,
}

/** What is behind what is kept once the background is removed; [Original] keeps the background. */
@Serializable
enum class Backdrop {
    @SerialName("original") Original,
    /** Transparent: what is under the clip shows through (black on the main track). */
    @SerialName("clear") Clear,
    /** The clip's own picture, blurred and a little darker. */
    @SerialName("blur") Blur,
    /** A flat colour, [PictureFix.color]. */
    @SerialName("color") Color,
}

/**
 * The picture fixes the server bakes into a new file: stabilization, then the background. One recipe per file, always
 * made from the clip's own file, so changing one fix keeps the other and picking Off for both gives the original back.
 */
@Serializable
data class PictureFix(
    val stabilize: StabilizeLevel = StabilizeLevel.Off,
    val backdrop: Backdrop = Backdrop.Original,
    /** `#RRGGBB` for [Backdrop.Color]. */
    val color: String? = null,
    /** What stays still for [StabilizeLevel.Subject]. */
    val subject: Subject? = null,
    /** What a removed background leaves. */
    val keep: Keep = Keep.Person,
) {
    val isNone: Boolean get() = stabilize == StabilizeLevel.Off && backdrop == Backdrop.Original

    /** The same recipe with what does not apply dropped, so equal recipes compare equal. */
    fun normalized(): PictureFix = copy(
        color = if (backdrop == Backdrop.Color) (color?.takeIf { PictureFixes.isColor(it) } ?: PictureFixes.COLORS.first()).uppercase() else null,
        subject = subject.takeIf { stabilize == StabilizeLevel.Subject },
        keep = if (backdrop == Backdrop.Original) Keep.Person else keep,
    )
}

/** Reading and applying [PictureFix] on clips and overlays; the server makes the files ([ToolKind.Stabilize], [ToolKind.RemoveBackground]). */
object PictureFixes {
    /** The tools whose file carries a [PictureFix]. */
    val TOOLS = setOf(ToolKind.Stabilize, ToolKind.RemoveBackground)

    /** Source time the server keeps on each side of the item's window, so a small trim afterwards still has picture. */
    const val HANDLE_US = 500_000L

    /** Backdrop colours offered, the first one the default. */
    val COLORS = listOf("#000000", "#FFFFFF", "#4FC3F7", "#22C55E", "#FACC15", "#F97316", "#EC4899", "#8B5CF6")

    fun isColor(s: String) = s.length == 7 && s[0] == '#' && s.drop(1).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /** The fix the item's file carries; none for its own file or a file another tool made. */
    fun fixOf(p: Project, itemId: String): PictureFix = source(p, itemId)?.fix ?: PictureFix()

    /** Where an item's picture comes from, before any fix: the clip's own file and the item's window on it. */
    data class Source(val asset: AssetRef, val inUs: Long, val outUs: Long, val fix: PictureFix)

    fun source(p: Project, itemId: String): Source? {
        val (assetId, inUs, outUs) = window(TimelineOps.item(p, itemId) ?: return null) ?: return null
        val a = TimelineOps.asset(p, assetId) ?: return null
        val o = a.origin
        if (o == null || o.tool !in TOOLS || o.fix == null) return Source(a, inUs, outUs, PictureFix())
        val original = TimelineOps.asset(p, o.sourceAssetId) ?: return null
        return Source(original, inUs + o.sourceInUs, outUs + o.sourceInUs, o.fix)
    }

    /**
     * The item on [asset]: a fixed file made from the item's own file, or that file itself. The item's window is read
     * where it is now (it may have been trimmed while the server worked) and moved onto the new file; nothing changes
     * if the item is gone or no longer plays that source.
     */
    fun apply(p: Project, itemId: String, asset: AssetRef): Project {
        val src = source(p, itemId) ?: return p
        val o = asset.origin
        val base = if (o != null && o.tool in TOOLS) o.sourceAssetId else asset.id
        if (base != src.asset.id) return p
        val offset = if (o != null && o.tool in TOOLS) o.sourceInUs else 0
        val maxOut = max(asset.durationUs, Limits.MIN_CLIP_US)
        val inUs = (src.inUs - offset).coerceIn(0, max(0, maxOut - Limits.MIN_CLIP_US))
        val outUs = min(src.outUs - offset, maxOut).coerceAtLeast(inUs + Limits.MIN_CLIP_US)
        val withAsset = p.copy(assets = p.assets.filterNot { it.id == asset.id } + asset)
        return when (TimelineOps.item(p, itemId)) {
            is Clip -> TimelineOps.replaceClipMedia(withAsset, itemId, asset, inUs, outUs)
            is OverlayItem -> TimelineOps.replaceOverlayMedia(withAsset, itemId, asset, inUs, outUs)
            else -> p
        }
    }

    /** The item back on its own file, for Off and for holding to see the original. */
    fun original(p: Project, itemId: String): Project = source(p, itemId)?.let { apply(p, itemId, it.asset) } ?: p

    /** The part of the source the server works on for an item: its window with [HANDLE_US] on each side, within the file. */
    fun workWindow(inUs: Long, outUs: Long, durationUs: Long): Pair<Long, Long> =
        max(0, inUs - HANDLE_US) to (if (durationUs > 0) min(durationUs, outUs + HANDLE_US) else outUs + HANDLE_US)

    private fun window(item: Item): Triple<String, Long, Long>? = when (item) {
        is Clip -> Triple(item.assetId, item.sourceInUs, item.sourceOutUs)
        is OverlayItem -> Triple(item.assetId, item.sourceInUs, item.sourceOutUs)
        else -> null
    }
}
