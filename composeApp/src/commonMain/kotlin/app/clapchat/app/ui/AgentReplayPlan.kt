package app.clapchat.app.ui

import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.Change
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectDiff
import app.clapchat.shared.model.ProjectDiff.ChangeGroup
import app.clapchat.shared.model.ProjectDiff.GroupKind
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TimelineOps
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The numbers of docs/AGENT-VISUALS.md §2.1, in milliseconds. */
object ReplayBudget {
    const val MOTION_MS = Motion.LONG
    const val MIN_MOTION_MS = Motion.SHORT
    const val WAVE_STEP_MS = 30
    const val WAVE_MAX_MS = 360
    const val MAX_ANIMATED = 40
    /** The next beat starts at this share of the previous one. */
    const val BEAT_OVERLAP = 0.6
    const val CAMERA_MS = 280
    const val GHOST_MS = 240
    const val MAX_BEATS = 6
    const val MAX_HAPTICS = 3
    const val CAP_ONE_GROUP_MS = 1_000
    const val CAP_THREE_GROUPS_MS = 1_800
    const val CAP_ANY_MS = 3_000
    const val SKIP_MS = 120
    /** With the replay off, the changed tiles keep an accent border this long. */
    const val HIGHLIGHT_MS = 1_200
    /** Margin around the affected range when the camera frames it. */
    const val CAMERA_MARGIN = 0.1

    fun capFor(groups: Int): Int = when {
        groups <= 1 -> CAP_ONE_GROUP_MS
        groups <= 3 -> CAP_THREE_GROUPS_MS
        else -> CAP_ANY_MS
    }
}

/** How a change looks on the timeline (§3.2); one per row of the catalogue the timeline draws. */
enum class ReplayMotif { Trim, Split, Cut, Delete, Insert, Duplicate, Freeze, Move, Speed, Volume, Transition, Look, Mark, Keyframes, Media, Text, Captions, Music, Overlay, Format, Other }

fun motifOf(c: Change): ReplayMotif = when (c) {
    is Change.Trimmed -> ReplayMotif.Trim
    is Change.Split -> ReplayMotif.Split
    is Change.CutRanges, is Change.CaptionsRippled -> ReplayMotif.Cut
    is Change.Deleted -> ReplayMotif.Delete
    is Change.Inserted -> ReplayMotif.Insert
    is Change.Duplicated -> ReplayMotif.Duplicate
    is Change.FreezeInserted -> ReplayMotif.Freeze
    is Change.Moved -> ReplayMotif.Move
    is Change.SpeedChanged -> ReplayMotif.Speed
    is Change.VolumeChanged, is Change.Muted, is Change.TrackMuted -> if (c is Change.VolumeChanged && c.music) ReplayMotif.Music else ReplayMotif.Volume
    is Change.TransitionSet -> ReplayMotif.Transition
    is Change.LookChanged -> ReplayMotif.Look
    is Change.Cropped, is Change.Rotated, is Change.Placed, is Change.BlurFill, is Change.Reframed -> ReplayMotif.Mark
    is Change.KeyframesChanged -> ReplayMotif.Keyframes
    is Change.MediaReplaced -> ReplayMotif.Media
    is Change.TextAdded, is Change.TextRemoved, is Change.TextEdited, is Change.TextTimed, is Change.TextPlaced, is Change.TextStyled -> ReplayMotif.Text
    is Change.CaptionsAdded, is Change.CaptionsRemoved, is Change.CaptionsRestyled, is Change.CaptionsReplaced -> ReplayMotif.Captions
    is Change.MusicAdded, is Change.MusicRemoved, is Change.MusicReplaced, is Change.MusicTimed,
    is Change.SoundAdded, is Change.SoundRemoved, is Change.SoundTimed -> ReplayMotif.Music
    is Change.OverlayAdded, is Change.OverlayRemoved, is Change.OverlayTimed -> ReplayMotif.Overlay
    is Change.FormatChanged, is Change.FpsChanged, is Change.Renamed -> ReplayMotif.Format
    is Change.TrackHidden, is Change.Other -> ReplayMotif.Other
}

/** What the timeline shows when the replay starts: the playhead, the visible span, and the widest span (minimum zoom). */
data class ReplayView(val playheadUs: Long, val spanUs: Long, val maxSpanUs: Long)

/** One item of a beat's wave: when its motion starts and how long it lasts. */
data class ReplayItem(val id: String, val startMs: Int, val motionMs: Int)

/**
 * One beat: one group (or, for the sixth, all the rest), its wave of at most [ReplayBudget.MAX_ANIMATED]
 * items, and every change it accounts for. Items not in [animated] reach their end state with the
 * whole beat, as one block.
 */
data class ReplayBeat(
    val label: String,
    val kind: GroupKind,
    val startMs: Int,
    val motionMs: Int,
    val waveMs: Int,
    val changes: List<Change>,
    /** Every item the beat touches, left to right: what the chip's counter counts. */
    val itemIds: List<String>,
    val animated: List<ReplayItem>,
    val ghostMs: Int = 0,
) {
    val lengthMs: Int get() = motionMs + waveMs
    val endMs: Int get() = startMs + lengthMs
    private val byId by lazy { animated.associateBy { it.id } }
    fun timing(id: String): Pair<Int, Int> = byId[id]?.let { it.startMs to it.motionMs } ?: (startMs to lengthMs)
    /** The chip's counter at [t]: how many of the wave's items have started, scaled to the whole group. */
    fun counted(t: Float): Int {
        if (t < startMs) return 0
        if (t >= endMs || waveMs == 0) return itemIds.size
        return (itemIds.size * ((t - startMs) / waveMs).coerceIn(0f, 1f)).roundToInt().coerceIn(1, itemIds.size)
    }
}

/** A haptic at [atMs]: a cut landing ([confirm] false, SegmentTick) or a tool's end (Confirm). */
data class ReplayHaptic(val atMs: Int, val confirm: Boolean)

/** The replay's own view (§3.4): it frames the affected range without moving the playhead. */
data class CameraMove(val centerUs: Long, val spanUs: Long, val leftCount: Int, val rightCount: Int)

enum class SlotRole { Clip, Sliver, Leaving }

/**
 * A tile of the main track in duration space (§3.1): its width tweens from [fromUs] to [toUs]; the
 * tiles' x positions are the running sum of the widths, so the track never overlaps or leaves a hole.
 */
data class TrackSlot(val key: String, val clip: Clip, val role: SlotRole, val fromUs: Long, val toUs: Long, val startMs: Int = 0, val motionMs: Int = 0) {
    fun progress(t: Float): Float = if (motionMs <= 0) (if (t >= startMs) 1f else 0f) else ((t - startMs) / motionMs).coerceIn(0f, 1f)
    fun widthAt(t: Float): Long = if (fromUs == toUs) toUs else fromUs + ((toUs - fromUs) * ReplayEasing.geometry(progress(t))).roundToLong()
}

enum class ReplayLane { Overlay, Text, Caption, Music, Sound, Sticker, Effect }

/** An item of a secondary lane: start and end tween directly (§3.1); one that enters grows from its start. */
data class LaneSlot(
    val id: String, val lane: ReplayLane, val label: String, val oldLabel: String,
    val fromStart: Long, val fromEnd: Long, val toStart: Long, val toEnd: Long,
    val entering: Boolean, val leaving: Boolean, val touched: Boolean,
    val startMs: Int = 0, val motionMs: Int = 0,
) {
    fun progress(t: Float): Float = if (motionMs <= 0) (if (t >= startMs) 1f else 0f) else ((t - startMs) / motionMs).coerceIn(0f, 1f)
}

/** The ghost agent (§3.3): it travels to [itemId] in the [ReplayBudget.GHOST_MS] before its beat. */
data class ReplayGhost(val beat: Int, val itemId: String, val startMs: Int)

/**
 * Everything a replay draws, as times in milliseconds: pure, deterministic, tested against the budget
 * (`AgentReplayPlanTest`). [totalMs] is the replay; the camera's way back ([returnMs]) comes after it,
 * with the timeline already live, like the end chip.
 */
data class ReplayPlan(
    val beats: List<ReplayBeat>,
    val cameraMs: Int,
    val camera: CameraMove?,
    val slots: List<TrackSlot>,
    val lanes: List<LaneSlot>,
    val ghost: ReplayGhost?,
    val haptics: List<ReplayHaptic>,
    val groupCount: Int,
    val totalMs: Int,
    /** Where the playhead's picture is when the replay starts, in [slots] (key) and its offset there. */
    val anchor: Anchor?,
    val playheadBeforeUs: Long,
    val playheadAfterUs: Long,
    val view: ReplayView,
) {
    data class Anchor(val key: String, val offsetFromUs: Long, val offsetToUs: Long)

    val returnMs: Int get() = if (camera != null) ReplayBudget.CAMERA_MS else 0
    val endMs: Int get() = totalMs + returnMs
    val changeCount: Int get() = beats.sumOf { it.changes.size }

    /** The widths of the main track at [t], in drawing order. */
    fun widthsAt(t: Float): List<Long> = slots.map { it.widthAt(t) }
    fun totalAt(t: Float): Long = slots.sumOf { it.widthAt(t) }

    fun beatAt(t: Float): Int = beats.indexOfLast { t >= it.startMs - it.ghostMs }.coerceAtLeast(0)

    /** The playhead's picture, carried by its tile as the track morphs. */
    fun playheadAt(t: Float): Long {
        val a = anchor ?: return playheadBeforeUs + ((playheadAfterUs - playheadBeforeUs) * (t / max(1, totalMs)).coerceIn(0f, 1f)).roundToLong()
        var start = 0L
        for (s in slots) {
            if (s.key == a.key) return start + a.offsetFromUs + ((a.offsetToUs - a.offsetFromUs) * ReplayEasing.geometry(s.progress(t))).roundToLong()
            start += s.widthAt(t)
        }
        return playheadAfterUs
    }

    /** How far the camera is from the playhead's view to its own framing: 0 → 1 at the start, back to 0 after [totalMs]. */
    fun cameraAt(t: Float): Float {
        if (camera == null) return 0f
        return when {
            t < cameraMs -> ReplayEasing.geometry(t / cameraMs)
            t <= totalMs -> 1f
            else -> 1f - ReplayEasing.geometry(((t - totalMs) / returnMs).coerceIn(0f, 1f))
        }
    }

    fun centerAt(t: Float): Long {
        val follow = playheadAt(t)
        val c = camera ?: return follow
        return follow + ((c.centerUs - follow) * cameraAt(t)).roundToLong()
    }

    fun spanAt(t: Float): Long {
        val c = camera ?: return view.spanUs
        return view.spanUs + ((c.spanUs - view.spanUs) * cameraAt(t)).roundToLong()
    }
}

/** The curves of §3.1. Springs are tuned to settle in their slot and snap to the end value at its end. */
object ReplayEasing {
    /** The emphasised decelerate curve, cubic-bezier(0.2, 0, 0, 1). */
    fun geometry(p: Float): Float = cubic(p.coerceIn(0f, 1f), 0.2f, 0f, 0f, 1f)

    /** A spring with a little overshoot, landing exactly on 1 at the end of its slot. */
    fun bouncy(p: Float): Float = if (p >= 1f) 1f else if (p <= 0f) 0f else (1f - exp(-4f * p) * cos(6f * p)).let { v -> v + (1f - v) * p * p * p }

    private fun cubic(x: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        // Solve the curve's x(s) = x for s by bisection: monotonic, exact enough for drawing, no allocation.
        var lo = 0f; var hi = 1f; var s = x
        repeat(24) {
            val cx = bez(s, x1, x2)
            if (abs(cx - x) < 1e-5f) return bez(s, y1, y2)
            if (cx < x) lo = s else hi = s
            s = (lo + hi) / 2
        }
        return bez(s, y1, y2)
    }

    private fun bez(s: Float, a: Float, b: Float): Float { val u = 1 - s; return 3 * u * u * s * a + 3 * u * s * s * b + s * s * s }
}

/**
 * Turns the groups of one agent batch into a [ReplayPlan] that fits the budget of §2, whatever the
 * number of changes.
 */
object ReplayPlanner {
    private val ghostKinds = setOf(GroupKind.Split, GroupKind.Moved, GroupKind.Deleted, GroupKind.TextAdded)
    private val durationKinds = setOf(ReplayMotif.Trim, ReplayMotif.Speed, ReplayMotif.Cut, ReplayMotif.Delete, ReplayMotif.Insert,
        ReplayMotif.Duplicate, ReplayMotif.Freeze, ReplayMotif.Move, ReplayMotif.Media)

    fun plan(old: Project, new: Project, view: ReplayView, fromChat: Boolean = false): ReplayPlan =
        plan(ProjectDiff.group(ProjectDiff.diff(old, new), new, old), old, new, view, fromChat)

    /** [capMs] replaces the budget's cap, for tests of what the planner gives up first. */
    fun plan(groups: List<ChangeGroup>, old: Project, new: Project, view: ReplayView, fromChat: Boolean = false, capMs: Int? = null): ReplayPlan {
        val oldPos = positions(old)
        val newPos = positions(new)
        fun rangeOf(id: String): LongRange? {
            val a = oldPos[id]; val b = newPos[id]
            return when {
                a != null && b != null -> min(a.first, b.first)..max(a.last, b.last)
                else -> a ?: b
            }
        }

        // Beats: at most six, the sixth taking every group left (§2.1).
        val beatGroups: List<ChangeGroup> = if (groups.size <= ReplayBudget.MAX_BEATS) groups else {
            val rest = groups.drop(ReplayBudget.MAX_BEATS - 1)
            val n = rest.sumOf { it.changes.size }
            groups.take(ReplayBudget.MAX_BEATS - 1) + ChangeGroup(rest.last().kind, rest.flatMap { it.changes }, if (n == 1) "and 1 more change" else "and $n more changes")
        }
        val itemsPerBeat = beatGroups.map { g -> g.changes.flatMap { c -> c.newIds + c.oldIds + layerIds(c) }.distinct().ifEmpty { listOf("project") } }

        // Camera: frame every affected range when it is not all on screen.
        val ranges = itemsPerBeat.flatten().mapNotNull { rangeOf(it) }
        val visible = (view.playheadUs - view.spanUs / 2)..(view.playheadUs + view.spanUs / 2)
        val camera = if (ranges.isEmpty()) null else {
            val lo = ranges.minOf { it.first }; val hi = ranges.maxOf { it.last }
            if (lo >= visible.first && hi <= visible.last) null else {
                val need = ((hi - lo) / (1 - 2 * ReplayBudget.CAMERA_MARGIN)).toLong()
                val span = need.coerceIn(view.spanUs, max(view.spanUs, view.maxSpanUs))
                val center = if (need <= span) (lo + hi) / 2 else lo - (span * ReplayBudget.CAMERA_MARGIN).toLong() + span / 2
                val shown = (center - span / 2)..(center + span / 2)
                val ids = itemsPerBeat.flatten().distinct()
                CameraMove(center, span,
                    ids.count { id -> rangeOf(id)?.let { it.last < shown.first } == true },
                    ids.count { id -> rangeOf(id)?.let { it.first > shown.last } == true })
            }
        }
        val shown = camera?.let { (it.centerUs - it.spanUs / 2)..(it.centerUs + it.spanUs / 2) } ?: visible
        val centre = camera?.centerUs ?: view.playheadUs

        // Each beat's wave: the on-screen items nearest the centre, at most 40, run left to right.
        fun waveOf(ids: List<String>): List<String> {
            val on = ids.filter { id -> rangeOf(id)?.let { it.last >= shown.first && it.first <= shown.last } ?: true }
            val pick = on.sortedBy { id -> rangeOf(id)?.let { abs((it.first + it.last) / 2 - centre) } ?: 0L }.take(ReplayBudget.MAX_ANIMATED).toSet()
            return ids.filter { it in pick }
        }
        val waves = itemsPerBeat.map(::waveOf)
        val ghostAllowed = groups.size <= 2
        val ghosts = beatGroups.map { g -> ghostAllowed && g.changes.size == 1 && g.kind in ghostKinds }

        fun layout(withGhosts: Boolean, scale: Double, beatsIn: List<Int>): List<ReplayBeat> {
            val motion = max(ReplayBudget.MIN_MOTION_MS, (ReplayBudget.MOTION_MS * scale).roundToInt())
            var cursor = (if (camera != null) ReplayBudget.CAMERA_MS else 0) * scale
            var prevStart = -1.0; var prevLen = 0.0
            return beatsIn.map { i ->
                val wave = waves[i]
                val n = wave.size
                val w = if (n <= 1) 0 else min(ReplayBudget.WAVE_MAX_MS, ReplayBudget.WAVE_STEP_MS * (n - 1))
                val waveMs = (w * scale).roundToInt()
                val ghostMs = if (withGhosts && ghosts[i]) (ReplayBudget.GHOST_MS * scale).roundToInt() else 0
                val start = (if (prevStart < 0) cursor else prevStart + prevLen * ReplayBudget.BEAT_OVERLAP) + ghostMs
                prevStart = start; prevLen = (motion + waveMs).toDouble()
                val s = start.roundToInt()
                val step = if (n <= 1) 0.0 else waveMs.toDouble() / (n - 1)
                ReplayBeat(beatGroups[i].label, beatGroups[i].kind, s, motion, waveMs, beatGroups[i].changes, itemsPerBeat[i],
                    wave.mapIndexed { k, id -> ReplayItem(id, s + (k * step).roundToInt(), motion) }, ghostMs)
            }
        }
        val cap = capMs ?: ReplayBudget.capFor(groups.size)
        var order = beatGroups.indices.toList()
        var beats = layout(true, 1.0, order)
        fun total(b: List<ReplayBeat>) = b.maxOfOrNull { it.endMs } ?: 0
        // Over the cap: drop the ghosts, then scale every slot, then merge the last beats (§2.1).
        if (total(beats) > cap) beats = layout(false, 1.0, order)
        if (total(beats) > cap) beats = layout(false, cap.toDouble() / total(beats), order)
        while (total(beats) > cap && beats.size > 1) {
            val last = beats[beats.size - 2]; val tail = beats.last()
            val merged = last.copy(label = last.label, changes = last.changes + tail.changes, itemIds = (last.itemIds + tail.itemIds).distinct(),
                animated = (last.animated + tail.animated.map { it.copy(startMs = last.startMs) }).distinctBy { it.id }.take(ReplayBudget.MAX_ANIMATED))
            beats = beats.dropLast(2) + merged
            order = order.dropLast(1)
        }
        val totalMs = total(beats)

        val ghostBeat = beats.indexOfFirst { it.ghostMs > 0 }
        val ghost = if (ghostBeat < 0) null else ReplayGhost(ghostBeat, beats[ghostBeat].itemIds.first(), beats[ghostBeat].startMs - beats[ghostBeat].ghostMs)

        val haptics = if (fromChat) emptyList() else beats.flatMap { b ->
            when (b.kind) {
                GroupKind.Split -> b.animated.take(ReplayBudget.MAX_HAPTICS).map { ReplayHaptic(it.startMs + (it.motionMs * 0.3).toInt(), false) }
                GroupKind.Cut, GroupKind.Freeze -> listOf(ReplayHaptic(b.endMs, false))
                GroupKind.CaptionsAdded, GroupKind.Format, GroupKind.Reframe -> listOf(ReplayHaptic(b.endMs, true))
                GroupKind.Tool -> listOf(ReplayHaptic(b.endMs, true))
                else -> emptyList()
            }
        }.sortedBy { it.atMs }.take(ReplayBudget.MAX_HAPTICS)

        val timing = mutableMapOf<String, Pair<Int, Int>>()
        val laneTiming = mutableMapOf<String, Pair<Int, Int>>()
        for (b in beats) for (c in b.changes) {
            val motif = motifOf(c)
            for (id in c.newIds + c.oldIds + layerIds(c)) {
                if (motif in durationKinds) timing.getOrPut(id) { b.timing(id) }
                laneTiming.getOrPut(id) { b.timing(id) }
            }
        }
        // A tile whose length changed without a length change of its own (a family's rounding) moves with its first beat.
        for (b in beats) for (id in b.itemIds) timing.getOrPut(id) { b.timing(id) }
        val slots = track(old, new) { key -> timing[key] ?: timing[key.removePrefix("from:")] ?: (0 to max(1, totalMs)) }
        val lanes = lanes(old, new) { id -> laneTiming[id] ?: (0 to max(1, totalMs)) }

        val after = mapPlayhead(old, new, view.playheadUs)
        val anchor = anchorOf(slots, view.playheadUs, after, totalMs)
        return ReplayPlan(beats, if (camera != null) ReplayBudget.CAMERA_MS else 0, camera, slots, lanes, ghost, haptics, groups.size, totalMs,
            anchor, view.playheadUs, after, view)
    }

    /** Items of the lanes a change names without carrying them as ids (captions that ride a cut). */
    private fun layerIds(c: Change): List<String> = when (c) {
        is Change.CaptionsRippled -> c.moved + c.dropped
        else -> emptyList()
    }

    /** Every item's time range: clips by the running sum, lane items by their own start. */
    private fun positions(p: Project): Map<String, LongRange> {
        val m = mutableMapOf<String, LongRange>()
        var t = 0L
        for (c in TimelineOps.clips(p)) { m[c.id] = t..(t + c.durationUs); t += c.durationUs }
        for (track in p.tracks) for (item in track.items) when (item) {
            is TextItem -> m[item.id] = item.startUs..(item.startUs + item.durationUs)
            is OverlayItem -> m[item.id] = item.startUs..(item.startUs + item.durationUs)
            is AudioItem -> m[item.id] = item.startUs..(item.startUs + item.durationUs)
            else -> {}
        }
        return m
    }

    /**
     * The main track of the replay in drawing order: the new order, with what left the track (deleted
     * clips, a moved clip's old slot, the source ranges a cut removed) kept where it was until it closes.
     */
    fun track(old: Project, new: Project, timing: (String) -> Pair<Int, Int> = { 0 to 0 }): List<TrackSlot> {
        val oc = TimelineOps.clips(old)
        val nc = TimelineOps.clips(new)
        val oById = oc.associateBy { it.id }
        val nById = nc.associateBy { it.id }
        fun contains(p: Clip, c: Clip) = p.assetId == c.assetId && p.speed == c.speed && p.sourceInUs <= c.sourceInUs && c.sourceOutUs <= p.sourceOutUs

        // Families: new clips that are pieces of a surviving clip's old window (split, cut, a freeze's halves).
        // Pieces sit next to their family in the new order (a freeze may stand between two halves), so the
        // parent is looked for on the left: many clips can share one window (copies), only the neighbour is it.
        val familyOf = mutableMapOf<String, String>()
        fun overlaps(a: Clip, b: Clip) = a.sourceInUs < b.sourceOutUs && b.sourceInUs < a.sourceOutUs
        nc.forEachIndexed { i, n ->
            if (n.id in oById) return@forEachIndexed
            var j = i - 1
            var root: String? = null
            while (j >= 0) {
                val c = nc[j]
                root = familyOf[c.id] ?: c.id.takeIf { it in oById }
                if (root != null) break
                j--
            }
            val p = root?.let { oById[it] } ?: return@forEachIndexed
            val kept = nById.getValue(p.id)
            // A copy overlaps what the parent kept: that is a duplicate, not a piece.
            if (!contains(p, n) || (contains(p, kept) && overlaps(kept, n)) || nc.any { o -> familyOf[o.id] == p.id && overlaps(o, n) }) return@forEachIndexed
            familyOf[n.id] = p.id
        }
        val roots = familyOf.values.toSet()
        for (r in roots) if (contains(oById.getValue(r), nById.getValue(r))) familyOf[r] = r

        // Moves: the same fewest moves as the diff, so a move lifts out of its old slot.
        val survivors = nc.filter { it.id in oById }.map { it.id }
        val oldIndex = oc.withIndex().associate { (i, c) -> c.id to i }
        val keptOrder = longestIncreasing(survivors.map { oldIndex.getValue(it) }).map { survivors[it] }.toSet()
        val moved = survivors.filter { it !in keptOrder }.toSet()

        // What left the track waits after the nearest earlier clip that stayed in place.
        val leaving = mutableMapOf<String?, MutableList<TrackSlot>>()
        var anchor: String? = null
        for (o in oc) {
            val gone = o.id !in nById
            if (gone || o.id in moved) {
                val key = if (gone) o.id else "from:${o.id}"
                val (s, m) = timing(key)
                leaving.getOrPut(anchor) { mutableListOf() } += TrackSlot(key, o, SlotRole.Leaving, o.durationUs, 0, s, m)
            } else anchor = familyOf[o.id] ?: o.id
        }

        // The source ranges a family lost, as slivers between its pieces.
        val slivers = mutableMapOf<String, MutableList<TrackSlot>>() // piece id → slivers right after it; "<root" before the first
        val residual = mutableMapOf<String, Long>()
        for (root in roots) {
            val p = oById.getValue(root)
            val pieces = nc.filter { familyOf[it.id] == root }.sortedBy { it.sourceInUs }
            var cursor = p.sourceInUs
            var after: String? = null
            var sum = 0L
            val (s, m) = timing(root)
            for (piece in pieces) {
                if (piece.sourceInUs > cursor) {
                    val w = ((piece.sourceInUs - cursor) / p.speed).toLong()
                    slivers.getOrPut(after ?: "<$root") { mutableListOf() } += TrackSlot("cut:$root:$cursor", p.copy(sourceInUs = cursor, sourceOutUs = piece.sourceInUs), SlotRole.Sliver, w, 0, s, m)
                    sum += w
                }
                sum += piece.durationUs
                cursor = max(cursor, piece.sourceOutUs)
                after = piece.id
            }
            if (cursor < p.sourceOutUs) {
                val w = ((p.sourceOutUs - cursor) / p.speed).toLong()
                slivers.getOrPut(after ?: "<$root") { mutableListOf() } += TrackSlot("cut:$root:$cursor", p.copy(sourceInUs = cursor, sourceOutUs = p.sourceOutUs), SlotRole.Sliver, w, 0, s, m)
                sum += w
            }
            // Rounding of the pieces: the root carries it so the track starts exactly at the old length.
            residual[root] = p.durationUs - sum
        }

        val out = mutableListOf<TrackSlot>()
        leaving[null]?.let { out += it }
        nc.forEachIndexed { i, n ->
            val root = familyOf[n.id]
            if (root != null && (i == 0 || familyOf[nc[i - 1].id] != root)) slivers["<$root"]?.let { out += it }
            val o = oById[n.id]
            val (s, m) = timing(n.id)
            out += when {
                n.id in moved -> TrackSlot(n.id, n, SlotRole.Clip, 0, n.durationUs, s, m)
                root != null -> TrackSlot(n.id, n, SlotRole.Clip, n.durationUs + (if (n.id == root) residual[root] ?: 0 else 0), n.durationUs, s, m)
                o != null -> TrackSlot(n.id, n, SlotRole.Clip, o.durationUs, n.durationUs, s, m)
                else -> TrackSlot(n.id, n, SlotRole.Clip, 0, n.durationUs, s, m)
            }
            slivers[n.id]?.let { out += it }
            val lastOfFamily = root == null || i == nc.lastIndex || familyOf[nc[i + 1].id] != root
            if (n.id in oById && n.id !in moved && lastOfFamily) leaving[root ?: n.id]?.let { out += it }
        }
        // A family whose root moved or was trimmed outside its old window: the first tile carries the difference,
        // so the track still starts at exactly the old length.
        val haveOld = out.sumOf { it.fromUs }
        val wantOld = oc.sumOf { it.durationUs }
        if (haveOld != wantOld) out.indexOfFirst { it.role == SlotRole.Clip && it.fromUs > 0 }.takeIf { it >= 0 }?.let { i ->
            out[i] = out[i].copy(fromUs = out[i].fromUs + (wantOld - haveOld)).let { if (it.fromUs < 0) it.copy(fromUs = 0) else it }
        }
        return out
    }

    private fun lanes(old: Project, new: Project, timing: (String) -> Pair<Int, Int>): List<LaneSlot> {
        fun items(p: Project): LinkedHashMap<String, Triple<ReplayLane, Pair<Long, Long>, String>> {
            val m = linkedMapOf<String, Triple<ReplayLane, Pair<Long, Long>, String>>()
            TimelineOps.overlays(p).forEach { m[it.id] = Triple(ReplayLane.Overlay, it.startUs to it.startUs + it.durationUs, TimelineOps.asset(p, it.assetId)?.name ?: "Overlay") }
            TimelineOps.textItems(p).forEach { m[it.id] = Triple(ReplayLane.Text, it.startUs to it.startUs + it.durationUs, it.text) }
            TimelineOps.captions(p).forEach { m[it.id] = Triple(ReplayLane.Caption, it.startUs to it.startUs + it.durationUs, it.text) }
            TimelineOps.stickers(p).forEach { m[it.id] = Triple(ReplayLane.Sticker, it.startUs to it.startUs + it.durationUs, it.name.ifBlank { "Sticker" }) }
            TimelineOps.fxItems(p).forEach { m[it.id] = Triple(ReplayLane.Effect, it.startUs to it.startUs + it.durationUs, app.clapchat.shared.model.VideoFxLook.label(it.kind)) }
            TimelineOps.sounds(p).forEach { so ->
                val name = TimelineOps.asset(p, so.assetId)?.name?.substringBeforeLast('.') ?: "Sound"
                m[so.id] = Triple(ReplayLane.Sound, so.startUs to so.startUs + so.durationUs, if (so.muted) "$name · muted" else "$name · ${(so.volume * 100).roundToInt()}%")
            }
            TimelineOps.music(p)?.let { mu ->
                val name = TimelineOps.asset(p, mu.assetId)?.name ?: "Music"
                m[mu.id] = Triple(ReplayLane.Music, mu.startUs to mu.startUs + mu.durationUs, if (mu.muted) "$name · muted" else "$name · ${(mu.volume * 100).roundToInt()}%")
            }
            return m
        }
        val o = items(old); val n = items(new)
        val oldItems = old.tracks.flatMap { it.items }.associateBy { it.id }
        val newItems = new.tracks.flatMap { it.items }.associateBy { it.id }
        return (n.keys + o.keys).distinct().map { id ->
            val a = o[id]; val b = n[id]
            val (s, m) = timing(id)
            when {
                a == null -> LaneSlot(id, b!!.first, b.third, b.third, b.second.first, b.second.first, b.second.first, b.second.second, true, false, true, s, m)
                b == null -> LaneSlot(id, a.first, a.third, a.third, a.second.first, a.second.second, a.second.first, a.second.first, false, true, true, s, m)
                else -> LaneSlot(id, b.first, b.third, a.third, a.second.first, a.second.second, b.second.first, b.second.second, false, false,
                    oldItems[id] != newItems[id], s, m)
            }
        }
    }

    /**
     * Where the playhead goes so it stays on the same picture (§3.4): the same clip and source time if
     * it survives (or the piece of it holding that time), else the start of the next surviving clip,
     * clamped to the new length.
     */
    fun mapPlayhead(old: Project, new: Project, playheadUs: Long): Long {
        val total = TimelineOps.totalDurationUs(new)
        val oc = TimelineOps.clips(old)
        val nc = TimelineOps.clips(new)
        val (clip, local) = TimelineOps.clipAt(old, playheadUs) ?: return playheadUs.coerceIn(0, total)
        val sourceUs = clip.sourceInUs + (local * clip.speed).toLong()
        val starts = mutableMapOf<String, Long>()
        var t = 0L
        for (c in nc) { starts[c.id] = t; t += c.durationUs }
        fun at(c: Clip, src: Long) = starts.getValue(c.id) + ((src - c.sourceInUs) / c.speed).toLong().coerceIn(0, max(0, c.durationUs - 1))
        nc.firstOrNull { it.id == clip.id && sourceUs in it.sourceInUs until it.sourceOutUs }?.let { return at(it, sourceUs).coerceIn(0, total) }
        val pieces = nc.filter { it.assetId == clip.assetId && it.speed == clip.speed && it.sourceInUs >= clip.sourceInUs && it.sourceOutUs <= clip.sourceOutUs }
        pieces.firstOrNull { sourceUs in it.sourceInUs until it.sourceOutUs }?.let { return at(it, sourceUs).coerceIn(0, total) }
        nc.firstOrNull { it.id == clip.id }?.let { c -> return at(c, sourceUs.coerceIn(c.sourceInUs, c.sourceOutUs)).coerceIn(0, total) }
        pieces.filter { it.sourceInUs > sourceUs }.minByOrNull { it.sourceInUs }?.let { return starts.getValue(it.id).coerceIn(0, total) }
        val next = oc.drop(oc.indexOfFirst { it.id == clip.id } + 1).firstOrNull { it.id in starts }
        return (next?.let { starts.getValue(it.id) } ?: total).coerceIn(0, total)
    }

    private fun anchorOf(slots: List<TrackSlot>, before: Long, after: Long, totalMs: Int): ReplayPlan.Anchor? {
        if (slots.isEmpty()) return null
        val end = totalMs.toFloat() + 1
        var s0 = 0L
        var s1 = 0L
        // The tile that holds the playhead's picture at the end; its start at the beginning gives the old offset.
        val startsAt0 = slots.map { val v = s0; s0 += it.fromUs; v }
        val startsAtEnd = slots.map { val v = s1; s1 += it.widthAt(end); v }
        val i = slots.indices.lastOrNull { k -> slots[k].toUs > 0 && startsAtEnd[k] <= after }
            ?: slots.indices.firstOrNull { slots[it].toUs > 0 } ?: return null
        return ReplayPlan.Anchor(slots[i].key, before - startsAt0[i], after - startsAtEnd[i])
    }

    private fun longestIncreasing(seq: List<Int>): List<Int> {
        if (seq.isEmpty()) return emptyList()
        val tails = mutableListOf<Int>()
        val prev = IntArray(seq.size) { -1 }
        for (i in seq.indices) {
            var lo = 0; var hi = tails.size
            while (lo < hi) { val mid = (lo + hi) / 2; if (seq[tails[mid]] < seq[i]) lo = mid + 1 else hi = mid }
            if (lo > 0) prev[i] = tails[lo - 1]
            if (lo == tails.size) tails += i else tails[lo] = i
        }
        val out = mutableListOf<Int>()
        var k = tails.last()
        while (k >= 0) { out += k; k = prev[k] }
        return out.reversed()
    }
}
