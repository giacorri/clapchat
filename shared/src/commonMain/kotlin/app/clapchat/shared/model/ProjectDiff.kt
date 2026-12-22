package app.clapchat.shared.model

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * What the server knows about a change beyond the two snapshots. Hints only group and name changes;
 * they never decide what changed, so a diff without them (any agent, any server) is still complete.
 */
data class DiffHints(
    /** The server tool that made the change, when one did. */
    val tool: ToolKind? = null,
    /** The source ranges the tool cut, per clip id (silences, filler words). */
    val cuts: Map<String, List<SourceRange>> = emptyMap(),
    /** The tool's own line, e.g. "Removed 14 s of silence in 9 places". */
    val summary: String? = null,
)

enum class TrimSide { Start, End, Both }

enum class LookKind { Filter, Colour, Fade, AudioFade, Unknown }

/**
 * One semantic difference between two projects. [oldIds] name items of the old project (what went
 * away), [newIds] items of the new one.
 */
sealed class Change {
    open val oldIds: List<String> get() = emptyList()
    open val newIds: List<String> get() = emptyList()

    // --- main track ---
    data class Split(val clipId: String, val leftId: String, val rightId: String, val atSourceUs: Long) : Change() {
        override val newIds get() = listOf(clipId, leftId, rightId).distinct()
    }
    /** Source ranges taken out of a clip; [pieces] are what is left of it, [removedUs] the timeline time gone. */
    data class CutRanges(val clipId: String, val ranges: List<SourceRange>, val removedUs: Long, val pieces: List<String>, val wholeClip: Boolean = false) : Change() {
        override val oldIds get() = if (wholeClip) listOf(clipId) else emptyList()
        override val newIds get() = if (wholeClip) emptyList() else (listOf(clipId) + pieces).distinct()
    }
    /** [splitIds] are the two halves of the clip the still was put into, when it split one. */
    data class FreezeInserted(val clipId: String, val nextToId: String?, val splitIds: List<String> = emptyList()) : Change() {
        override val newIds get() = listOf(clipId) + splitIds
    }
    data class Duplicated(val clipId: String, val ofId: String) : Change() { override val newIds get() = listOf(clipId, ofId) }
    data class Inserted(val clipId: String, val newAsset: Boolean) : Change() { override val newIds get() = listOf(clipId) }
    data class Deleted(val clipId: String) : Change() { override val oldIds get() = listOf(clipId) }
    data class Moved(val clipId: String, val fromIndex: Int, val toIndex: Int) : Change() { override val newIds get() = listOf(clipId) }

    // --- fields of clips and layers ---
    data class Trimmed(val itemId: String, val side: TrimSide, val fromUs: Long, val toUs: Long) : Change() { override val newIds get() = listOf(itemId) }
    data class SpeedChanged(val itemId: String, val from: Double, val to: Double, val curve: Boolean = false) : Change() { override val newIds get() = listOf(itemId) }
    data class VolumeChanged(val itemId: String, val from: Double, val to: Double, val music: Boolean = false) : Change() { override val newIds get() = listOf(itemId) }
    data class Muted(val itemId: String, val on: Boolean) : Change() { override val newIds get() = listOf(itemId) }
    data class TransitionSet(val clipId: String, val from: Transition?, val to: Transition?) : Change() { override val newIds get() = listOf(clipId) }
    data class MediaReplaced(val itemId: String, val tool: ToolKind?) : Change() { override val newIds get() = listOf(itemId) }
    data class LookChanged(val itemId: String, val look: LookKind, val from: Effect?, val to: Effect?) : Change() { override val newIds get() = listOf(itemId) }
    data class Cropped(val itemId: String, val from: Crop?, val to: Crop?) : Change() { override val newIds get() = listOf(itemId) }
    data class Rotated(val itemId: String, val from: Double, val to: Double) : Change() { override val newIds get() = listOf(itemId) }
    data class Placed(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }
    data class BlurFill(val itemId: String, val from: Int, val to: Int) : Change() { override val newIds get() = listOf(itemId) }
    data class KeyframesChanged(val itemId: String, val property: AnimatedProperty, val added: Int, val removed: Int, val moved: Int) : Change() { override val newIds get() = listOf(itemId) }
    data class Reframed(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }

    // --- text ---
    data class TextAdded(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }
    data class TextRemoved(val itemId: String) : Change() { override val oldIds get() = listOf(itemId) }
    data class TextEdited(val itemId: String, val from: String, val to: String) : Change() { override val newIds get() = listOf(itemId) }
    data class TextTimed(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }
    data class TextPlaced(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }
    data class TextStyled(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }

    // --- captions, compared as a whole ---
    data class CaptionsAdded(val ids: List<String>) : Change() { override val newIds get() = ids }
    data class CaptionsRemoved(val ids: List<String>) : Change() { override val oldIds get() = ids }
    data class CaptionsRestyled(val ids: List<String>) : Change() { override val newIds get() = ids }
    data class CaptionsReplaced(val removed: List<String>, val added: List<String>) : Change() {
        override val oldIds get() = removed
        override val newIds get() = added
    }
    /** Captions that only moved with a cut: part of that cut, never a group of their own. */
    data class CaptionsRippled(val moved: List<String>, val dropped: List<String>) : Change() {
        override val oldIds get() = dropped
        override val newIds get() = moved
    }

    // --- music ---
    data class MusicAdded(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }
    data class MusicRemoved(val itemId: String) : Change() { override val oldIds get() = listOf(itemId) }
    data class MusicReplaced(val itemId: String, val previousId: String) : Change() {
        override val oldIds get() = listOf(previousId)
        override val newIds get() = listOf(itemId)
    }
    data class MusicTimed(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }

    // --- sounds: voice-overs and sound taken out of clips ---
    data class SoundAdded(val itemId: String, val role: AudioRole) : Change() { override val newIds get() = listOf(itemId) }
    data class SoundRemoved(val itemId: String) : Change() { override val oldIds get() = listOf(itemId) }
    data class SoundTimed(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }

    // --- overlays ---
    data class OverlayAdded(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }
    data class OverlayRemoved(val itemId: String) : Change() { override val oldIds get() = listOf(itemId) }
    data class OverlayTimed(val itemId: String) : Change() { override val newIds get() = listOf(itemId) }

    // --- project ---
    data class FormatChanged(val from: AspectFormat, val to: AspectFormat) : Change()
    data class FpsChanged(val from: Int, val to: Int) : Change()
    data class Renamed(val from: String, val to: String) : Change()
    data class TrackMuted(val trackId: String, val on: Boolean) : Change()
    data class TrackHidden(val trackId: String, val on: Boolean) : Change()

    /** A difference no rule recognises: the diff stays total when the model grows. */
    data class Other(val itemId: String?, val path: String, val removed: Boolean = false) : Change() {
        override val oldIds get() = if (removed && itemId != null) listOf(itemId) else emptyList()
        override val newIds get() = if (!removed && itemId != null) listOf(itemId) else emptyList()
    }
}

/**
 * The semantic diff between two project snapshots (docs/AGENT-VISUALS.md §1). Pure: the app uses it
 * to show what an agent did, the server to write a turn's one-line summary.
 */
object ProjectDiff {

    fun diff(old: Project, new: Project, hints: DiffHints = DiffHints()): List<Change> {
        val out = mutableListOf<Change>()
        projectFields(old, new, out)
        mainTrack(old, new, hints, out)
        lanes(old, new, hints, out)
        completeness(old, new, out)
        return out
    }

    // --- project ------------------------------------------------------------------------------

    private fun projectFields(old: Project, new: Project, out: MutableList<Change>) {
        if (old.format != new.format) out += Change.FormatChanged(old.format, new.format)
        if (old.fps != new.fps) out += Change.FpsChanged(old.fps, new.fps)
        if (old.name != new.name) out += Change.Renamed(old.name, new.name)
        val oldTracks = old.tracks.associateBy { it.id }
        for (t in new.tracks) {
            val o = oldTracks[t.id] ?: continue
            if (o.muted != t.muted) out += Change.TrackMuted(t.id, t.muted)
            if (o.hidden != t.hidden) out += Change.TrackHidden(t.id, t.hidden)
        }
    }

    // --- main track ---------------------------------------------------------------------------

    private fun mainTrack(old: Project, new: Project, hints: DiffHints, out: MutableList<Change>) {
        val oc = TimelineOps.clips(old)
        val nc = TimelineOps.clips(new)
        val oById = oc.associateBy { it.id }
        val nById = nc.associateBy { it.id }
        val survivors = nc.filter { it.id in oById }.map { it.id }.toSet()
        val added = nc.filter { it.id !in oById }

        // Families: added clips that are pieces of a survivor's old source window (splits, cut ranges).
        val pieces = linkedMapOf<String, MutableList<Clip>>()
        fun overlaps(list: List<Clip>, c: Clip) = list.any { c.sourceInUs < it.sourceOutUs && it.sourceInUs < c.sourceOutUs }
        fun contains(p: Clip, c: Clip) = p.assetId == c.assetId && sameSpeed(p, c) && p.sourceInUs <= c.sourceInUs && c.sourceOutUs <= p.sourceOutUs
        val inFamily = mutableSetOf<String>()
        for (n in added) {
            val parent = oc.firstOrNull { p ->
                if (p.id !in survivors || !contains(p, n)) return@firstOrNull false
                val list = pieces.getOrPut(p.id) { nById.getValue(p.id).let { s -> if (contains(p, s)) mutableListOf(s) else mutableListOf() } }
                !overlaps(list, n)
            } ?: continue
            pieces.getValue(parent.id) += n
            inFamily += n.id
        }
        // A parent counts as a family only when it actually gained a piece.
        val families = pieces.filterValues { list -> list.any { it.id in inFamily } }
        for ((parentId, list) in families) {
            inFamily += parentId
            val p = oById.getValue(parentId)
            val sorted = list.sortedBy { it.sourceInUs }
            val gaps = mutableListOf<SourceRange>()
            var cursor = p.sourceInUs
            sorted.forEachIndexed { i, piece ->
                if (piece.sourceInUs > cursor) gaps += SourceRange(cursor, piece.sourceInUs)
                else if (i > 0) out += Change.Split(parentId, sorted[i - 1].id, piece.id, piece.sourceInUs)
                cursor = piece.sourceOutUs
            }
            if (cursor < p.sourceOutUs) gaps += SourceRange(cursor, p.sourceOutUs)
            if (gaps.isNotEmpty()) {
                val removed = gaps.sumOf { p.localAt(it.endUs) - p.localAt(it.startUs) }
                out += Change.CutRanges(parentId, gaps, removed, sorted.map { it.id })
            }
        }

        // Freeze frames, duplicates and inserts among the added clips left.
        val oldAssets = old.assets.map { it.id }.toSet()
        for (n in added) {
            if (n.id in inFamily) continue
            val idx = nc.indexOf(n)
            val prev = nc.getOrNull(idx - 1)
            val origin = TimelineOps.asset(new, n.assetId)?.origin
            when {
                origin?.tool == ToolKind.Freeze -> {
                    val next = nc.getOrNull(idx + 1)
                    val source = listOfNotNull(prev, next).firstOrNull { it.assetId == origin.sourceAssetId }
                    // The split a freeze makes to fit in is part of the freeze, not its own change.
                    val split = out.firstOrNull { it is Change.Split && it.leftId == prev?.id && it.rightId == next?.id } as Change.Split?
                    if (split != null) out.remove(split)
                    out += Change.FreezeInserted(n.id, source?.id, listOfNotNull(split?.leftId, split?.rightId))
                }
                prev != null && sameMedia(prev, n) -> out += Change.Duplicated(n.id, prev.id)
                else -> out += Change.Inserted(n.id, newAsset = n.assetId !in oldAssets)
            }
        }

        // Deletes, unless the hints show the whole clip went in a cut.
        for (r in oc) {
            if (r.id in nById) continue
            val ranges = hints.cuts[r.id].orEmpty()
            if (ranges.isNotEmpty() && covers(ranges, r.sourceInUs, r.sourceOutUs)) {
                out += Change.CutRanges(r.id, ranges.map { SourceRange(maxOf(it.startUs, r.sourceInUs), minOf(it.endUs, r.sourceOutUs)) }.filter { it.endUs > it.startUs },
                    r.durationUs, emptyList(), wholeClip = true)
            } else out += Change.Deleted(r.id)
        }

        // Moves: the fewest moves that turn the survivors' old order into the new one.
        val oldOrder = oc.filter { it.id in survivors }.map { it.id }
        val oldIndex = oldOrder.withIndex().associate { (i, id) -> id to i }
        val newOrder = nc.filter { it.id in survivors }.map { it.id }
        val kept = longestIncreasing(newOrder.map { oldIndex.getValue(it) }).map { newOrder[it] }.toSet()
        for (id in newOrder) if (id !in kept) {
            out += Change.Moved(id, oc.indexOfFirst { it.id == id }, nc.indexOfFirst { it.id == id })
        }

        // Fields of survivors, and of new pieces against the clip they came from.
        for (id in newOrder) {
            val o = oById.getValue(id)
            val n = nById.getValue(id)
            if (o == n) continue
            clipFields(old, new, o, n, family = id in inFamily, hints, out, next = nc.getOrNull(nc.indexOf(n) + 1))
        }
        for ((parentId, list) in families) {
            val p = oById.getValue(parentId)
            for (piece in list) if (piece.id != parentId) clipFields(old, new, p.copy(id = piece.id), piece, family = true, hints, out)
        }
    }

    fun sameSpeed(a: Retimed, b: Retimed) = a.speed == b.speed && a.speedCurve == b.speedCurve

    private fun sameMedia(a: Clip, b: Clip) = a.assetId == b.assetId && a.sourceInUs == b.sourceInUs && a.sourceOutUs == b.sourceOutUs &&
        sameSpeed(a, b) && a.effects == b.effects && a.transform == b.transform && a.crop == b.crop && a.blurFill == b.blurFill

    private fun covers(ranges: List<SourceRange>, from: Long, to: Long): Boolean {
        var at = from
        for (r in ranges.sortedBy { it.startUs }) {
            if (r.startUs > at) break
            at = maxOf(at, r.endUs)
        }
        return at >= to
    }

    /** Indices (into [seq]) of one longest strictly increasing subsequence. */
    private fun longestIncreasing(seq: List<Int>): List<Int> {
        if (seq.isEmpty()) return emptyList()
        val tails = mutableListOf<Int>() // index into seq of the smallest tail of each length
        val prev = IntArray(seq.size) { -1 }
        for (i in seq.indices) {
            var lo = 0; var hi = tails.size
            while (lo < hi) { val mid = (lo + hi) / 2; if (seq[tails[mid]] < seq[i]) lo = mid + 1 else hi = mid }
            if (lo > 0) prev[i] = tails[lo - 1]
            if (lo == tails.size) tails += i else tails[lo] = i
        }
        val result = mutableListOf<Int>()
        var k = tails.last()
        while (k >= 0) { result += k; k = prev[k] }
        return result.reversed()
    }

    /** [family] clips had their window and timing changed by a split or cut, which already names them. */
    private fun clipFields(old: Project, new: Project, o: Clip, n: Clip, family: Boolean, hints: DiffHints, out: MutableList<Change>, next: Clip? = null) {
        val id = n.id
        if (o.assetId != n.assetId) {
            out += Change.MediaReplaced(id, replacedBy(old, new, o.assetId, n.assetId))
        } else if (!family) {
            val windowChanged = o.sourceInUs != n.sourceInUs || o.sourceOutUs != n.sourceOutUs
            // setSpeed may push the out-point to keep the clip long enough: that is the speed change.
            val speedClamp = !sameSpeed(o, n) && o.sourceInUs == n.sourceInUs && n.sourceOutUs > o.sourceOutUs
            val cutHint = hints.cuts[id].orEmpty()
            if (windowChanged && !speedClamp) {
                if (cutHint.isNotEmpty() && n.sourceInUs >= o.sourceInUs && n.sourceOutUs <= o.sourceOutUs) {
                    val ranges = listOfNotNull(
                        SourceRange(o.sourceInUs, n.sourceInUs).takeIf { it.endUs > it.startUs },
                        SourceRange(n.sourceOutUs, o.sourceOutUs).takeIf { it.endUs > it.startUs },
                    )
                    out += Change.CutRanges(id, ranges, o.durationUs - n.durationUs, listOf(id))
                } else {
                    val side = when {
                        o.sourceInUs != n.sourceInUs && o.sourceOutUs != n.sourceOutUs -> TrimSide.Both
                        o.sourceInUs != n.sourceInUs -> TrimSide.Start
                        else -> TrimSide.End
                    }
                    out += Change.Trimmed(id, side, o.durationUs, n.durationUs)
                }
            }
            if (!sameSpeed(o, n)) out += Change.SpeedChanged(id, o.averageSpeed, n.averageSpeed, curve = n.speedCurve != null)
        }
        if (o.volume != n.volume) out += Change.VolumeChanged(id, o.volume, n.volume)
        if (o.muted != n.muted) out += Change.Muted(id, n.muted)
        val from = cutOf(o.transitionOut); val to = cutOf(n.transitionOut)
        if (!family && from != to && !(o.durationUs != n.durationUs && fitOnly(from, to, n, next))) out += Change.TransitionSet(id, from, to)
        looks(id, o.effects, n.effects, out)
        if (o.crop != n.crop) out += Change.Cropped(id, o.crop, n.crop)
        if (o.blurFill != n.blurFill) out += Change.BlurFill(id, o.blurFill, n.blurFill)
        val before = out.size
        transform(id, o.transform, n.transform, out)
        // Cut pieces drop keyframes that belonged to the original timing.
        if (!family) keyframes(id, o.keyframes, n.keyframes, out)
        foldReframe(id, out, before, hints, n.keyframes)
    }

    private fun cutOf(t: Transition?): Transition? = t?.takeIf { it.kind != TransitionKind.Cut }

    /**
     * True when [to] is [from] refitted by TimelineOps.normalize to [clip] and [next] as they are now: a
     * consequence of a trim or speed change, not a change of the transition itself.
     */
    internal fun fitOnly(from: Transition?, to: Transition?, clip: Clip, next: Clip?): Boolean {
        if (from == null || next == null || from.kind != to?.kind) return to == null && from != null && next != null && fitsNothing(clip, next)
        val maxLen = minOf(clip.durationUs, next.durationUs) / 2
        return to.durationUs == from.durationUs.coerceIn(minOf(Transition.MIN_DURATION_US, maxLen), minOf(Transition.MAX_DURATION_US, maxLen))
    }

    private fun fitsNothing(clip: Clip, next: Clip) = minOf(clip.durationUs, next.durationUs) / 2 <= 0

    /** The tool that made [newAsset] from [oldAsset], or that undid one (a second reverse points back). */
    private fun replacedBy(old: Project, new: Project, oldAsset: String, newAsset: String): ToolKind? {
        val made = TimelineOps.asset(new, newAsset)?.origin
        if (made != null && made.sourceAssetId == oldAsset) return made.tool
        val undone = TimelineOps.asset(old, oldAsset)?.origin
        if (undone != null && undone.sourceAssetId == newAsset) return undone.tool
        // One picture fix swapped for another, both made from the same file.
        if (made != null && made.tool in PictureFixes.TOOLS && undone?.tool in PictureFixes.TOOLS && made.sourceAssetId == undone?.sourceAssetId) return made.tool
        return null
    }

    private fun looks(id: String, o: List<Effect>, n: List<Effect>, out: MutableList<Change>) {
        if (o == n) return
        fun key(e: Effect): Pair<LookKind, String?> = when (e) {
            is FilterEffect -> LookKind.Filter to null
            is ColorEffect -> LookKind.Colour to null
            is FadeEffect -> LookKind.Fade to null
            is AudioFadeEffect -> LookKind.AudioFade to null
            is UnknownEffect -> LookKind.Unknown to e.type
        }
        val ob = o.groupBy(::key)
        val nb = n.groupBy(::key)
        for (k in (ob.keys + nb.keys).distinct()) {
            val a = ob[k].orEmpty(); val b = nb[k].orEmpty()
            if (a != b) out += Change.LookChanged(id, k.first, a.firstOrNull(), b.firstOrNull())
        }
        // Same effects in another order: still a change of look, whose order matters to the render.
        if (out.none { it is Change.LookChanged && it.itemId == id }) out += Change.Other(id, "effects")
    }

    private fun transform(id: String, o: Transform, n: Transform, out: MutableList<Change>) {
        if (o.rotation != n.rotation) out += Change.Rotated(id, o.rotation, n.rotation)
        if (o.x != n.x || o.y != n.y || o.scale != n.scale || o.opacity != n.opacity) out += Change.Placed(id)
    }

    private fun keyframes(id: String, o: List<KeyframeTrack>, n: List<KeyframeTrack>, out: MutableList<Change>) {
        if (o == n) return
        var any = false
        for (prop in AnimatedProperty.entries) {
            val a = o.firstOrNull { it.property == prop }?.keyframes.orEmpty()
            val b = n.firstOrNull { it.property == prop }?.keyframes.orEmpty()
            if (a == b) continue
            val unmatched = a.toMutableList()
            var added = 0; var moved = 0
            for (k in b) {
                val match = unmatched.firstOrNull { abs(it.atUs - k.atUs) < TimelineOps.KEYFRAME_SNAP_US }
                if (match == null) added++ else { unmatched.remove(match); if (match != k) moved++ }
            }
            out += Change.KeyframesChanged(id, prop, added, unmatched.size, moved)
            any = true
        }
        // Several tracks of one property, or a reorder: nothing per property differs, the list does.
        if (!any) out += Change.Other(id, "keyframes")
    }

    /** A reframe sets the scale and a path along one axis in one go: one change, not two. */
    private fun foldReframe(id: String, out: MutableList<Change>, from: Int, hints: DiffHints, keys: List<KeyframeTrack>) {
        val mine = out.subList(from, out.size)
        val path = mine.firstOrNull { it is Change.KeyframesChanged && (it.property == AnimatedProperty.X || it.property == AnimatedProperty.Y) } ?: return
        val scaled = mine.any { it is Change.Placed }
        val xKeys = keys.firstOrNull { it.property == AnimatedProperty.X }?.keyframes?.size ?: 0
        if (hints.tool != ToolKind.Reframe && !(scaled && xKeys >= 3)) return
        if (hints.tool == ToolKind.Reframe) mine.removeAll { it is Change.KeyframesChanged } else mine.remove(path)
        mine.removeAll { it is Change.Placed }
        mine += Change.Reframed(id)
    }

    // --- layers -------------------------------------------------------------------------------

    private data class Placed(val trackId: String, val item: Item)

    private fun layerItems(p: Project): Map<String, Placed> {
        val map = linkedMapOf<String, Placed>()
        for (t in p.tracks) {
            if (t.id == TimelineOps.CAPTIONS_TRACK_ID) continue
            for (item in t.items) {
                if (t.id == Project.MAIN_TRACK_ID && item is Clip) continue
                map.getOrPut(item.id) { Placed(t.id, item) }
            }
        }
        return map
    }

    private fun lanes(old: Project, new: Project, hints: DiffHints, out: MutableList<Change>) {
        val o = layerItems(old)
        val n = layerItems(new)
        fun isSound(pl: Placed) = pl.trackId.startsWith(TimelineOps.SOUND_TRACK_PREFIX)
        val removedMusic = o.filter { (id, pl) -> id !in n && pl.item is AudioItem && !isSound(pl) }.keys.toMutableList()
        for ((id, pl) in n) {
            val before = o[id]
            val item = pl.item
            if (before == null) {
                when {
                    item is TextItem -> out += Change.TextAdded(id)
                    item is OverlayItem -> out += Change.OverlayAdded(id)
                    item is AudioItem && isSound(pl) -> out += Change.SoundAdded(id, item.role)
                    item is AudioItem -> {
                        val previous = removedMusic.firstOrNull { o.getValue(it).trackId == pl.trackId }
                        if (previous != null) { removedMusic.remove(previous); out += Change.MusicReplaced(id, previous) }
                        else out += Change.MusicAdded(id)
                    }
                    else -> out += Change.Other(id, "item")
                }
                continue
            }
            // A sound changing row is part of moving it, not a change of its own.
            if (before.trackId != pl.trackId && !(isSound(before) && isSound(pl))) out += Change.Other(id, "track")
            val prev = before.item
            when {
                prev is TextItem && item is TextItem -> textFields(prev, item, out)
                prev is OverlayItem && item is OverlayItem -> overlayFields(old, new, prev, item, hints, out)
                prev is AudioItem && item is AudioItem && isSound(pl) -> soundFields(prev, item, out, rowChanged = before.trackId != pl.trackId)
                prev is AudioItem && item is AudioItem -> musicFields(prev, item, out)
                prev != item -> out += Change.Other(id, "item")
            }
        }
        for ((id, pl) in o) {
            if (id in n) continue
            when (pl.item) {
                is TextItem -> out += Change.TextRemoved(id)
                is OverlayItem -> out += Change.OverlayRemoved(id)
                is AudioItem -> if (isSound(pl)) out += Change.SoundRemoved(id) else if (id in removedMusic) out += Change.MusicRemoved(id)
                else -> out += Change.Other(id, "item", removed = true)
            }
        }
        captions(old, new, out)
    }

    private fun textFields(o: TextItem, n: TextItem, out: MutableList<Change>) {
        val id = n.id
        if (o.text != n.text) out += Change.TextEdited(id, o.text, n.text)
        if (o.startUs != n.startUs || o.durationUs != n.durationUs) out += Change.TextTimed(id)
        if (o.transform != n.transform) out += Change.TextPlaced(id)
        if (o.style != n.style) out += Change.TextStyled(id)
        if (o.words != n.words) out += Change.Other(id, "words")
        looks(id, o.effects, n.effects, out)
        keyframes(id, o.keyframes, n.keyframes, out)
    }

    private fun overlayFields(old: Project, new: Project, o: OverlayItem, n: OverlayItem, hints: DiffHints, out: MutableList<Change>) {
        val id = n.id
        if (o.assetId != n.assetId) out += Change.MediaReplaced(id, replacedBy(old, new, o.assetId, n.assetId))
        else if (o.startUs != n.startUs || o.sourceInUs != n.sourceInUs || o.sourceOutUs != n.sourceOutUs) out += Change.OverlayTimed(id)
        if (o.volume != n.volume) out += Change.VolumeChanged(id, o.volume, n.volume)
        if (o.muted != n.muted) out += Change.Muted(id, n.muted)
        looks(id, o.effects, n.effects, out)
        if (o.crop != n.crop) out += Change.Cropped(id, o.crop, n.crop)
        val before = out.size
        transform(id, o.transform, n.transform, out)
        keyframes(id, o.keyframes, n.keyframes, out)
        foldReframe(id, out, before, hints, n.keyframes)
    }

    private fun soundFields(o: AudioItem, n: AudioItem, out: MutableList<Change>, rowChanged: Boolean) {
        val id = n.id
        if (rowChanged || o.assetId != n.assetId || o.startUs != n.startUs || o.sourceInUs != n.sourceInUs || o.sourceOutUs != n.sourceOutUs || !sameSpeed(o, n)) out += Change.SoundTimed(id)
        if (o.duckUnderVoice != n.duckUnderVoice) out += Change.Other(id, "ducking")
        if (o.volume != n.volume) out += Change.VolumeChanged(id, o.volume, n.volume)
        if (o.muted != n.muted) out += Change.Muted(id, n.muted)
        looks(id, o.effects, n.effects, out)
    }

    private fun musicFields(o: AudioItem, n: AudioItem, out: MutableList<Change>) {
        val id = n.id
        if (o.assetId != n.assetId) out += Change.MusicReplaced(id, id)
        else if (o.startUs != n.startUs || o.sourceInUs != n.sourceInUs || o.sourceOutUs != n.sourceOutUs) out += Change.MusicTimed(id)
        if (o.volume != n.volume) out += Change.VolumeChanged(id, o.volume, n.volume, music = true)
        if (o.muted != n.muted) out += Change.Muted(id, n.muted)
        if (o.duckUnderVoice != n.duckUnderVoice) out += Change.Other(id, "ducking")
        looks(id, o.effects, n.effects, out)
    }

    private fun captions(old: Project, new: Project, out: MutableList<Change>) {
        val o = TimelineOps.captions(old)
        val n = TimelineOps.captions(new)
        if (o == n) return
        val ids = { l: List<TextItem> -> l.map { it.id } }
        when {
            o.isEmpty() -> out += Change.CaptionsAdded(ids(n))
            n.isEmpty() -> out += Change.CaptionsRemoved(ids(o))
            ids(o) == ids(n) && o.zip(n).all { (a, b) -> a.copy(style = b.style) == b && a.style != b.style } -> out += Change.CaptionsRestyled(ids(n))
            rippled(o, n, out) -> {
                val kept = ids(n).toSet()
                out += Change.CaptionsRippled(ids(n).filter { id -> o.first { it.id == id } != n.first { it.id == id } }, ids(o).filter { it !in kept })
            }
            else -> out += Change.CaptionsReplaced(ids(o).filter { id -> n.none { it.id == id } || o.first { it.id == id } != n.first { it.id == id } }, ids(n))
        }
    }

    /** True when the captions only moved earlier (or went) with a cut that this diff also reports. */
    private fun rippled(o: List<TextItem>, n: List<TextItem>, out: List<Change>): Boolean {
        if (out.none { it is Change.CutRanges || it is Change.Trimmed }) return false
        val before = o.associateBy { it.id }
        return n.all { c ->
            val was = before[c.id] ?: return@all false
            c.startUs <= was.startUs && c.copy(startUs = was.startUs, durationUs = was.durationUs, words = was.words) == was && c.words.map { it.text } == was.words.map { it.text }
        }
    }

    // --- completeness -------------------------------------------------------------------------

    private fun allItems(p: Project): Map<String, Item> = p.tracks.flatMap { it.items }.associateBy { it.id }

    /** Every item that differs is named by some change; any other difference is "Other". */
    private fun completeness(old: Project, new: Project, out: MutableList<Change>) {
        val named = out.flatMap { it.oldIds + it.newIds }.toSet()
        val o = allItems(old)
        val n = allItems(new)
        for (id in (o.keys + n.keys).distinct()) {
            if (id in named || o[id] == n[id]) continue
            out += Change.Other(id, "item", removed = id !in n)
        }
        if (out.isEmpty() && canonical(old) != canonical(new)) {
            out += Change.Other(null, if (old.assets != new.assets) "assets" else if (old.tracks != new.tracks) "tracks" else "project")
        }
    }

    /** Revision and updatedAt are bookkeeping; item order inside a layer does not show. */
    private fun canonical(p: Project): Project = p.copy(revision = 0, updatedAt = 0, tracks = p.tracks.map { t ->
        if (t.id == Project.MAIN_TRACK_ID) t else t.copy(items = t.items.sortedBy { it.id })
    })

    // --- grouping and words -------------------------------------------------------------------

    /** The group a change joins (one beat, one chip). [beat] is the order the replay tells them in (§1.7). */
    enum class GroupKind(val beat: Int) {
        Format(1), Renamed(1),
        Deleted(2), Cut(2),
        Split(3),
        Trimmed(4), Speed(4),
        Moved(5),
        Inserted(6), Duplicated(6), Freeze(6),
        Media(7),
        Transition(8),
        Filter(9), Colour(9), Fade(9), SoundFade(9), Effect(9),
        Crop(10), Rotate(10), Placed(10), BlurFill(10), Keyframes(10), Reframe(10),
        OverlayAdded(11), OverlayRemoved(11), OverlayTimed(11),
        TextAdded(12), TextRemoved(12), TextEdited(12), TextMoved(12), TextStyled(12),
        CaptionsAdded(13), CaptionsRemoved(13), CaptionsRestyled(13), CaptionsReplaced(13),
        MusicAdded(14), MusicRemoved(14), MusicReplaced(14), MusicTimed(14), SoundAdded(14), SoundRemoved(14), SoundTimed(14), Volume(14), Muted(14), TrackMuted(14),
        TrackHidden(15), Other(15),
        /** All changes one server tool made (§1.7 rule 1). */
        Tool(0),
    }

    data class ChangeGroup(val kind: GroupKind, val changes: List<Change>, val label: String, val tool: ToolKind? = null) {
        val beat: Int get() = if (kind == GroupKind.Tool) toolBeat(tool) else kind.beat
    }

    fun kindOf(c: Change): GroupKind = when (c) {
        is Change.Split -> GroupKind.Split
        is Change.CutRanges -> GroupKind.Cut
        is Change.FreezeInserted -> GroupKind.Freeze
        is Change.Duplicated -> GroupKind.Duplicated
        is Change.Inserted -> GroupKind.Inserted
        is Change.Deleted -> GroupKind.Deleted
        is Change.Moved -> GroupKind.Moved
        is Change.Trimmed -> GroupKind.Trimmed
        is Change.SpeedChanged -> GroupKind.Speed
        is Change.VolumeChanged -> GroupKind.Volume
        is Change.Muted -> GroupKind.Muted
        is Change.TransitionSet -> GroupKind.Transition
        is Change.MediaReplaced -> GroupKind.Media
        is Change.LookChanged -> when (c.look) {
            LookKind.Filter -> GroupKind.Filter
            LookKind.Colour -> GroupKind.Colour
            LookKind.Fade -> GroupKind.Fade
            LookKind.AudioFade -> GroupKind.SoundFade
            LookKind.Unknown -> GroupKind.Effect
        }
        is Change.Cropped -> GroupKind.Crop
        is Change.Rotated -> GroupKind.Rotate
        is Change.Placed -> GroupKind.Placed
        is Change.BlurFill -> GroupKind.BlurFill
        is Change.KeyframesChanged -> GroupKind.Keyframes
        is Change.Reframed -> GroupKind.Reframe
        is Change.TextAdded -> GroupKind.TextAdded
        is Change.TextRemoved -> GroupKind.TextRemoved
        is Change.TextEdited -> GroupKind.TextEdited
        is Change.TextTimed, is Change.TextPlaced -> GroupKind.TextMoved
        is Change.TextStyled -> GroupKind.TextStyled
        is Change.CaptionsAdded -> GroupKind.CaptionsAdded
        is Change.CaptionsRemoved -> GroupKind.CaptionsRemoved
        is Change.CaptionsRestyled -> GroupKind.CaptionsRestyled
        is Change.CaptionsReplaced -> GroupKind.CaptionsReplaced
        is Change.CaptionsRippled -> GroupKind.Cut
        is Change.MusicAdded -> GroupKind.MusicAdded
        is Change.MusicRemoved -> GroupKind.MusicRemoved
        is Change.MusicReplaced -> GroupKind.MusicReplaced
        is Change.MusicTimed -> GroupKind.MusicTimed
        is Change.SoundAdded -> GroupKind.SoundAdded
        is Change.SoundRemoved -> GroupKind.SoundRemoved
        is Change.SoundTimed -> GroupKind.SoundTimed
        is Change.OverlayAdded -> GroupKind.OverlayAdded
        is Change.OverlayRemoved -> GroupKind.OverlayRemoved
        is Change.OverlayTimed -> GroupKind.OverlayTimed
        is Change.FormatChanged, is Change.FpsChanged -> GroupKind.Format
        is Change.Renamed -> GroupKind.Renamed
        is Change.TrackMuted -> GroupKind.TrackMuted
        is Change.TrackHidden -> GroupKind.TrackHidden
        is Change.Other -> GroupKind.Other
    }

    /** What a tool's result looks like in a diff, so its changes form one group named after it. */
    private fun madeBy(tool: ToolKind, c: Change): Boolean = when (tool) {
        ToolKind.CutSilences -> c is Change.CutRanges || c is Change.CaptionsRippled || c is Change.Trimmed || c is Change.Deleted
        ToolKind.Captions -> c is Change.CaptionsAdded || c is Change.CaptionsReplaced || c is Change.CaptionsRestyled
        ToolKind.Reframe -> c is Change.Reframed
        ToolKind.Freeze -> c is Change.FreezeInserted
        ToolKind.Reverse, ToolKind.FlipH, ToolKind.FlipV, ToolKind.Denoise, ToolKind.SlowMotion,
        ToolKind.Stabilize, ToolKind.RemoveBackground -> c is Change.MediaReplaced
    }

    private fun toolBeat(tool: ToolKind?): Int = when (tool) {
        ToolKind.CutSilences -> 2
        ToolKind.Freeze -> 6
        ToolKind.Captions -> 13
        ToolKind.Reframe -> 10
        null -> 15
        else -> 7
    }

    /**
     * Folds [changes] into the groups the user sees, in beat order (§1.7): a tool's result is one group,
     * the rest one group per kind; ties break by the first affected time in [new].
     */
    fun group(changes: List<Change>, new: Project, old: Project? = null, hints: DiffHints = DiffHints()): List<ChangeGroup> {
        val rest = changes.toMutableList()
        val groups = mutableListOf<ChangeGroup>()
        val tool = hints.tool
        if (tool != null) {
            val mine = rest.filter { madeBy(tool, it) }
            if (mine.isNotEmpty()) {
                rest.removeAll(mine)
                groups += ChangeGroup(GroupKind.Tool, ordered(mine, new, old), hints.summary?.takeIf { it.isNotBlank() } ?: toolLabel(tool, mine, new), tool)
            }
        }
        // Captions that only rode along with a cut join the cut's group, or the trim's when the cut left one piece.
        val rippleKind = if (rest.none { it is Change.CutRanges } && rest.any { it is Change.Trimmed }) GroupKind.Trimmed else GroupKind.Cut
        val byKind = rest.groupBy { if (it is Change.CaptionsRippled) rippleKind else kindOf(it) }
        for ((kind, list) in byKind) groups += ChangeGroup(kind, ordered(list, new, old), label(kind, list, new))
        val starts = clipStarts(new) + (old?.let(::clipStarts) ?: emptyMap()).filterKeys { it !in clipStarts(new) }
        return groups.sortedWith(compareBy<ChangeGroup> { it.beat }.thenBy { g -> firstTime(g.changes, starts) })
    }

    /** Diff, group and summarise in one call: the one line a turn shows ("Shortened 47 clips · −22 s"). */
    fun summary(old: Project, new: Project, hints: DiffHints = DiffHints(), maxGroups: Int = 2): String? =
        summary(group(diff(old, new, hints), new, old, hints), maxGroups)

    fun summary(groups: List<ChangeGroup>, maxGroups: Int = 2): String? {
        if (groups.isEmpty()) return null
        val shown = groups.take(maxGroups).map { it.label }
        val more = groups.size - shown.size
        return (shown + listOfNotNull(if (more == 1) "1 more change" else if (more > 1) "$more more changes" else null)).joinToString(" · ")
    }

    private fun clipStarts(p: Project): Map<String, Long> {
        val m = mutableMapOf<String, Long>()
        var t = 0L
        for (c in TimelineOps.clips(p)) { m[c.id] = t; t += c.durationUs }
        for (track in p.tracks) for (item in track.items) when (item) {
            is TextItem -> m[item.id] = item.startUs
            is OverlayItem -> m[item.id] = item.startUs
            is AudioItem -> m[item.id] = item.startUs
            is StickerItem -> m[item.id] = item.startUs
            is VideoFxItem -> m[item.id] = item.startUs
            else -> {}
        }
        return m
    }

    private fun firstTime(list: List<Change>, starts: Map<String, Long>): Long =
        list.flatMap { it.newIds + it.oldIds }.mapNotNull { starts[it] }.minOrNull() ?: Long.MAX_VALUE

    /** Inside a group, left to right on the timeline. */
    private fun ordered(list: List<Change>, new: Project, old: Project?): List<Change> {
        val starts = clipStarts(new) + (old?.let(::clipStarts) ?: emptyMap()).filterKeys { it !in clipStarts(new) }
        return list.sortedBy { firstTime(listOf(it), starts) }
    }

    private fun plural(n: Int, one: String, many: String) = if (n == 1) one else many.replace("#", n.toString())

    /** Seconds as a person says them, signed with a true minus: "−14 s", "+0.5 s". */
    fun signedSeconds(us: Long): String {
        val sign = if (us < 0) "\u2212" else "+"
        val s = abs(us) / 1_000_000.0
        val text = if (s >= 10) s.roundToLong().toString() else ((s * 10).roundToLong() / 10.0).let { v -> if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString() }
        return "$sign$text s"
    }

    fun speedText(s: Double): String {
        val r = (s * 100).roundToLong() / 100.0
        return (if (r == r.toLong().toDouble()) r.toLong().toString() else r.toString()) + "\u00d7"
    }

    private fun percent(v: Double) = "${(v * 100).roundToLong()} %"

    private fun delta(list: List<Change>): String? {
        val us = list.sumOf { c ->
            when (c) {
                is Change.Trimmed -> c.toUs - c.fromUs
                is Change.CutRanges -> -c.removedUs
                else -> 0L
            }
        }
        return if (abs(us) >= 50_000) signedSeconds(us) else null
    }

    private fun withDelta(label: String, list: List<Change>) = delta(list)?.let { "$label · $it" } ?: label

    private fun toolLabel(tool: ToolKind, list: List<Change>, new: Project): String = when (tool) {
        ToolKind.CutSilences -> {
            val n = list.filterIsInstance<Change.CutRanges>().sumOf { it.ranges.size }
            withDelta(plural(n, "Cut 1 silence", "Cut # silences"), list)
        }
        ToolKind.Captions -> list.firstOrNull()?.let { label(kindOf(it), list, new) } ?: "Captions added"
        ToolKind.Reframe -> label(GroupKind.Reframe, list, new)
        ToolKind.Freeze -> label(GroupKind.Freeze, list, new)
        else -> label(GroupKind.Media, list, new)
    }

    /** The chip's words for a group (§3.2): verbs, sentence case, values as a person says them. */
    fun label(kind: GroupKind, list: List<Change>, new: Project): String {
        val n = list.size
        return when (kind) {
            GroupKind.Trimmed -> {
                val t = list.filterIsInstance<Change.Trimmed>()
                val base = when {
                    t.size == 1 -> "Trimmed clip"
                    t.all { it.toUs < it.fromUs } -> "Shortened ${t.size} clips"
                    t.all { it.toUs > it.fromUs } -> "Lengthened ${t.size} clips"
                    else -> "Trimmed ${t.size} clips"
                }
                withDelta(base, t)
            }
            GroupKind.Split -> plural(list.filterIsInstance<Change.Split>().map { it.clipId }.distinct().size, "Split clip", "Split # clips")
            GroupKind.Cut -> {
                val cuts = list.filterIsInstance<Change.CutRanges>()
                if (cuts.isEmpty()) "Captions moved"
                else withDelta(plural(cuts.sumOf { it.ranges.size.coerceAtLeast(1) }, "Cut 1 part", "Cut # parts"), cuts)
            }
            GroupKind.Deleted -> plural(n, "Deleted clip", "Deleted # clips")
            GroupKind.Inserted -> plural(n, "Added clip", "Added # clips")
            GroupKind.Duplicated -> plural(n, "Duplicated clip", "Duplicated # clips")
            GroupKind.Freeze -> plural(n, "Freeze frame added", "Added # freeze frames")
            GroupKind.Moved -> plural(n, "Moved clip", "Reordered # clips")
            GroupKind.Speed -> {
                val speeds = list.filterIsInstance<Change.SpeedChanged>()
                val to = speeds.map { it.to }.distinct()
                when {
                    speeds.isNotEmpty() && speeds.all { it.curve } -> plural(n, "Speed curve", "Speed curve on # clips")
                    to.size != 1 -> "Speed changed on $n clips"
                    n == 1 -> "Speed ${speedText(to[0])}"
                    else -> "Speed ${speedText(to[0])} on $n clips"
                }
            }
            GroupKind.Volume -> {
                val v = list.filterIsInstance<Change.VolumeChanged>()
                val to = v.map { it.to }.distinct()
                when {
                    v.all { it.music } && to.size == 1 -> "Music ${percent(to[0])}"
                    to.size != 1 -> "Volume changed on $n items"
                    n == 1 -> "Volume ${percent(to[0])}"
                    else -> "Volume ${percent(to[0])} on $n items"
                }
            }
            GroupKind.Muted -> {
                val m = list.filterIsInstance<Change.Muted>()
                when {
                    m.all { it.on } -> plural(n, "Muted clip", "Muted # items")
                    m.none { it.on } -> plural(n, "Sound back on", "Sound back on # items")
                    else -> "Sound changed on $n items"
                }
            }
            GroupKind.Transition -> {
                val t = list.filterIsInstance<Change.TransitionSet>()
                when {
                    n > 1 -> "Transitions on $n cuts"
                    t[0].to == null -> "Transition removed"
                    t[0].from == null -> "${kindName(t[0].to!!.kind)} added"
                    else -> "Transition changed"
                }
            }
            GroupKind.Media -> {
                val tools = list.filterIsInstance<Change.MediaReplaced>().map { it.tool }.distinct()
                val one = when (tools.singleOrNull()) {
                    ToolKind.Reverse -> "Reversed"
                    ToolKind.FlipH, ToolKind.FlipV -> "Mirrored"
                    ToolKind.SlowMotion -> "Slow motion"
                    ToolKind.Denoise -> "Sound cleaned"
                    ToolKind.Stabilize -> "Stabilized"
                    ToolKind.RemoveBackground -> "Background removed"
                    else -> null
                }
                when {
                    one == null -> plural(n, "Media replaced", "Media replaced on # clips")
                    n == 1 -> one
                    else -> "$one on $n clips"
                }
            }
            GroupKind.Filter -> {
                val to = list.filterIsInstance<Change.LookChanged>().map { (it.to as? FilterEffect)?.look }.distinct()
                val look = to.singleOrNull()
                when {
                    to.size == 1 && look == null -> plural(n, "Filter removed", "Filter removed on # clips")
                    look != null && n == 1 -> "Filter: ${look.name}"
                    look != null -> "Filter: ${look.name} on $n clips"
                    else -> "Filters on $n clips"
                }
            }
            GroupKind.Colour -> plural(n, "Colour adjusted", "Colour adjusted on # clips")
            GroupKind.Fade -> plural(n, "Fade changed", "Fades on # items")
            GroupKind.SoundFade -> plural(n, "Sound fade changed", "Sound fades on # items")
            GroupKind.Effect -> plural(n, "Effect changed", "Effects on # items")
            GroupKind.Crop -> plural(n, "Cropped", "Cropped # items")
            GroupKind.Rotate -> {
                val r = list.filterIsInstance<Change.Rotated>()
                if (n == 1) "Rotated ${(((r[0].to - r[0].from) % 360 + 360) % 360).roundToLong()}°" else "Rotated $n items"
            }
            GroupKind.Placed -> plural(n, "Repositioned", "Repositioned # items")
            GroupKind.BlurFill -> plural(n, "Blur fill changed", "Blur fill on # clips")
            GroupKind.Keyframes -> plural(list.filterIsInstance<Change.KeyframesChanged>().map { it.itemId }.distinct().size, "Keyframes changed", "Keyframes on # items")
            GroupKind.Reframe -> plural(n, "Reframed to ${new.format.label}", "Reframed # clips to ${new.format.label}")
            GroupKind.OverlayAdded -> plural(n, "Overlay added", "Added # overlays")
            GroupKind.OverlayRemoved -> plural(n, "Overlay removed", "Removed # overlays")
            GroupKind.OverlayTimed -> plural(n, "Overlay moved", "Moved # overlays")
            GroupKind.TextAdded -> plural(n, "Text added", "Added # texts")
            GroupKind.TextRemoved -> plural(n, "Text removed", "Removed # texts")
            GroupKind.TextEdited -> plural(n, "Text edited", "Edited # texts")
            GroupKind.TextMoved -> plural(list.flatMap { it.newIds }.distinct().size, "Text moved", "Moved # texts")
            GroupKind.TextStyled -> plural(n, "Text restyled", "Restyled # texts")
            GroupKind.CaptionsAdded -> "Captions added · ${lines(list.sumOf { it.newIds.size })}"
            GroupKind.CaptionsRemoved -> "Captions removed"
            GroupKind.CaptionsRestyled -> "Captions restyled"
            GroupKind.CaptionsReplaced -> "Captions replaced · ${lines(list.sumOf { it.newIds.size })}"
            GroupKind.MusicAdded -> "Music added"
            GroupKind.MusicRemoved -> "Music removed"
            GroupKind.MusicReplaced -> "Music replaced"
            GroupKind.MusicTimed -> "Music adjusted"
            GroupKind.SoundAdded -> list.filterIsInstance<Change.SoundAdded>().let { a ->
                if (a.all { it.role == AudioRole.Voice }) plural(n, "Voice-over added", "Added # voice-overs")
                else if (a.all { it.role == AudioRole.Extracted }) plural(n, "Audio extracted", "Extracted audio from # clips")
                else if (a.all { it.role == AudioRole.Effect }) plural(n, "Sound effect added", "Added # sound effects")
                else if (a.all { it.role == AudioRole.Music }) plural(n, "Music added", "Added # songs")
                else plural(n, "Sound added", "Added # sounds")
            }
            GroupKind.SoundRemoved -> plural(n, "Sound removed", "Removed # sounds")
            GroupKind.SoundTimed -> plural(n, "Sound moved", "Moved # sounds")
            GroupKind.TrackMuted -> if (list.filterIsInstance<Change.TrackMuted>().all { it.on }) "Track muted" else "Track sound on"
            GroupKind.TrackHidden -> if (list.filterIsInstance<Change.TrackHidden>().all { it.on }) "Track hidden" else "Track shown"
            GroupKind.Format -> list.filterIsInstance<Change.FormatChanged>().firstOrNull()?.let { "Format ${it.to.label}" }
                ?: list.filterIsInstance<Change.FpsChanged>().first().let { "${it.to} fps" }
            GroupKind.Renamed -> "Renamed"
            GroupKind.Other -> "Other changes"
            GroupKind.Tool -> "Changes"
        }
    }

    private fun lines(n: Int) = plural(n, "1 line", "# lines")

    private fun kindName(k: TransitionKind) = when (k) {
        TransitionKind.Crossfade -> "Crossfade"
        TransitionKind.Slide -> "Slide"
        TransitionKind.Zoom -> "Zoom"
        TransitionKind.Cut -> "Cut"
    }
}
