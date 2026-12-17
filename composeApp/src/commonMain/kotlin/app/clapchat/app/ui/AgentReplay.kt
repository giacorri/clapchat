package app.clapchat.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import app.clapchat.app.AgentReplay
import app.clapchat.shared.model.Change
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectDiff
import kotlinx.coroutines.flow.StateFlow

/** One way a change shows on an item: the motif and the slot it runs in. */
data class ReplayMark(val motif: ReplayMotif, val change: Change, val startMs: Int, val motionMs: Int) {
    fun progress(t: Float): Float = if (motionMs <= 0) (if (t >= startMs) 1f else 0f) else ((t - startMs) / motionMs).coerceIn(0f, 1f)
    fun active(t: Float): Boolean = t >= startMs && t <= startMs + motionMs
}

/** Every mark of a plan by item id, built once per plan: the timeline looks them up on every frame. */
fun ReplayPlan.marks(): Map<String, List<ReplayMark>> {
    val m = mutableMapOf<String, MutableList<ReplayMark>>()
    for (b in beats) for (c in b.changes) {
        val ids = c.newIds + c.oldIds + (if (c is Change.CaptionsRippled) c.moved + c.dropped else emptyList())
        for (id in ids.distinct()) {
            val (s, len) = b.timing(id)
            m.getOrPut(id) { mutableListOf() } += ReplayMark(motifOf(c), c, s, len)
        }
    }
    return m
}

/**
 * The replay layer's state, shared by the screen (which runs the clock) and the timeline (which draws
 * from it). Nothing here changes the project: skipping changes only pixels (§ rule 1).
 */
@Stable
class AgentReplayState {
    /** The plan being played, null when the timeline draws the project itself. */
    var plan by mutableStateOf<ReplayPlan?>(null)
        private set
    var marks: Map<String, List<ReplayMark>> = emptyMap()
        private set
    /** What the preview and the player keep showing until the replay ends or is skipped. */
    var before by mutableStateOf<Project?>(null)
        private set
    /** Milliseconds into [plan]; read while drawing, so a frame redraws without recomposing. */
    val time = mutableFloatStateOf(0f)

    /** With the replay off: the items that changed, bordered with the accent for [ReplayBudget.HIGHLIGHT_MS]. */
    var highlight by mutableStateOf<Set<String>>(emptySet())
        internal set
    val highlightTime = mutableFloatStateOf(0f)

    /** What the timeline shows, written by it as it draws: the planner frames the camera from it. */
    var viewport: ReplayView? = null

    internal var skipRequested = false
    val running: Boolean get() = plan != null

    /** The last request played, skipped or shown at once; a newer one is still being planned. */
    var doneSeq by mutableStateOf(0)
        internal set

    /**
     * What the screen keeps showing while [req] is planned (a few frames): the project before it, so the
     * new one never flashes on screen before its replay starts. Null when nothing is pending.
     */
    fun holding(req: AgentReplay?, enabled: Boolean): Project? =
        req?.takeIf { enabled && !it.fromChat && it.seq > doneSeq && plan == null }?.before

    /** Finishes the replay: everything reaches its end state in [ReplayBudget.SKIP_MS] (§2.4). */
    fun skip() { if (plan != null) skipRequested = true }

    internal fun start(p: ReplayPlan, m: Map<String, List<ReplayMark>>, shownBefore: Project?) {
        marks = m
        time.floatValue = 0f
        skipRequested = false
        before = shownBefore
        plan = p
    }

    internal fun releasePreview() { before = null }

    internal fun finish() {
        plan = null
        before = null
        marks = emptyMap()
        skipRequested = false
    }
}

/**
 * Plays every agent batch the model asks for, one at a time: a batch that arrives during a replay
 * waits, and when several wait they play as one diff from what is displayed (§2.3). [onPlayhead] gets
 * where the playhead goes to stay on the same picture, at the replay's end or skip.
 */
@Composable
fun AgentReplayRunner(
    state: AgentReplayState,
    replays: StateFlow<AgentReplay?>,
    enabled: Boolean,
    playheadUs: () -> Long,
    current: () -> Project,
    onPlayhead: (Long) -> Unit,
    /** Where diffing and planning run: the app's background dispatcher, off the main thread. */
    work: CoroutineContext = Dispatchers.Default,
) {
    val haptics = LocalHapticFeedback.current
    val on by rememberUpdatedState(enabled)
    val playhead by rememberUpdatedState(playheadUs)
    val now by rememberUpdatedState(current)
    val moveTo by rememberUpdatedState(onPlayhead)
    LaunchedEffect(state, replays) {
        var last: AgentReplay? = null

        suspend fun play(req: AgentReplay) {
            val before = if (!req.fromChat && last != null && !last!!.fromChat && req.seq > last!!.seq + 1) last!!.after else req.before
            last = req
            val start = playhead()
            if (!on) {
                if (!req.fromChat) moveTo(ReplayPlanner.mapPlayhead(before, req.after, start))
                state.highlight = withContext(work) { ProjectDiff.diff(before, req.after).flatMap { it.newIds }.toSet() }
                val t0 = withFrameMillis { it }
                while (true) {
                    val t = withFrameMillis { it } - t0
                    state.highlightTime.floatValue = t.toFloat()
                    if (t >= ReplayBudget.HIGHLIGHT_MS) break
                }
                state.highlight = emptySet()
                return
            }
            val view = (state.viewport ?: ReplayView(start, 5_000_000, 30_000_000)).copy(playheadUs = start)
            // Diffing and planning a thousand changes is not a frame's work: off the main thread.
            val (plan, marks) = withContext(work) { ReplayPlanner.plan(before, req.after, view, req.fromChat).let { it to it.marks() } }
            if (plan.beats.isEmpty()) return
            state.start(plan, marks, before)
            val target = req.after
            val t0 = withFrameMillis { it }
            var skipAt = -1L
            var skipFrom = 0f
            var fired = 0
            var released = false
            fun release() {
                if (released) return
                released = true
                if (!req.fromChat) moveTo(plan.playheadAfterUs)
                state.releasePreview()
            }
            while (true) {
                val frame = withFrameMillis { it }
                // The project moved on without an agent (an undo, a local edit): the drawing must not lag behind it.
                if (!req.fromChat && !same(now(), target) && replays.value?.seq == req.seq) { release(); break }
                if (state.skipRequested && skipAt < 0) { skipAt = frame; skipFrom = state.time.floatValue; release() }
                val t = if (skipAt >= 0) skipFrom + (plan.endMs - skipFrom) * ((frame - skipAt).toFloat() / ReplayBudget.SKIP_MS).coerceIn(0f, 1f)
                    else (frame - t0).toFloat()
                if (skipAt < 0) while (fired < plan.haptics.size && plan.haptics[fired].atMs <= t) {
                    haptics.performHapticFeedback(if (plan.haptics[fired].confirm) HapticFeedbackType.Confirm else HapticFeedbackType.SegmentTick)
                    fired++
                }
                state.time.floatValue = t
                if (t >= plan.endMs) break
            }
            // The player rebuilds its playlist for the new project: done once nothing on screen moves.
            release()
            state.finish()
        }

        // A StateFlow hands a busy collector only the latest request: the backlog plays once.
        replays.collect { req ->
            if (req == null || req.seq == last?.seq) return@collect
            try { play(req) } finally { state.doneSeq = maxOf(state.doneSeq, req.seq) }
        }
    }
}

private fun same(a: Project, b: Project) = a === b || a.copy(revision = 0, updatedAt = 0) == b.copy(revision = 0, updatedAt = 0)

/** A touch on the timeline or the preview finishes a running replay first; the touch itself goes on. */
fun Modifier.skipsReplay(state: AgentReplayState): Modifier = pointerInput(state) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        state.skip()
    }
}

/**
 * The chip while a replay runs (§3.5): each beat's label, its number counting up with the wave, rolling
 * to the next beat's in 150 ms. A tap skips.
 */
@Composable
fun AgentReplayChip(state: AgentReplayState, prefix: (String) -> String, modifier: Modifier = Modifier) {
    val plan = state.plan ?: return
    // Recomposes only when the words change (a new beat, the counter's next number), never per frame.
    val shown by remember(plan) {
        derivedStateOf {
            val t = state.time.floatValue
            val i = plan.beatAt(t)
            val b = plan.beats[i]
            i to counting(b.label, b.itemIds.size, b.counted(t).coerceAtLeast(1))
        }
    }
    val roll = remember(plan) { ChipRoll() }
    if (shown.first != roll.beat) {
        if (roll.beat >= 0) { roll.previous = roll.current; roll.from = state.time.floatValue }
        roll.beat = shown.first
    }
    roll.current = shown.second
    val previous = roll.previous
    val current = roll.current
    val rollFrom = roll.from
    Row(
        modifier.testTag(TestTags.AGENT_CHIP).clip(RoundedCornerShape(12.dp)).background(Palette.accent.copy(alpha = 0.14f))
            .clickable { state.skip() }.padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Chat, null, tint = Palette.accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        // Each beat's label rolls up over the last in 150 ms, drawn in the layer so no frame recomposes.
        Box(Modifier.weight(1f).clipToBounds()) {
            fun roll() = if (rollFrom < 0) 1f else ((state.time.floatValue - rollFrom) / Motion.SHORT).coerceIn(0f, 1f)
            if (previous.isNotEmpty()) Text(prefix(previous), style = Type.caption.copy(color = Palette.text, fontFeatureSettings = "tnum"), maxLines = 1,
                modifier = Modifier.graphicsLayer { val r = roll(); translationY = -r * size.height; alpha = 1f - r })
            Text(prefix(current), style = Type.caption.copy(color = Palette.text, fontFeatureSettings = "tnum"), maxLines = 1,
                modifier = Modifier.graphicsLayer { val r = roll(); translationY = (1f - r) * size.height; alpha = r })
        }
    }
}

/** What the chip rolls from and to; plain fields, updated only when the chip recomposes. */
private class ChipRoll { var beat = -1; var previous = ""; var current = ""; var from = -1f }

/** The label with its count replaced by the running one ("Shortened 12 clips" counting 1…12), in tabular digits. */
internal fun counting(label: String, total: Int, now: Int): String {
    if (total <= 1 || now >= total) return label
    val m = Regex("""(?<![\d.])$total(?![\d.])""").find(label) ?: return label
    return label.replaceRange(m.range, now.toString())
}
