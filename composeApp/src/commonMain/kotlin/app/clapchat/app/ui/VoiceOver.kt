package app.clapchat.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.clapchat.app.AppModel
import app.clapchat.app.EditorModel
import app.clapchat.app.PreviewPlayer
import app.clapchat.app.VoiceRecorder
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.api.Waveform
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.TimelineOps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import kotlin.time.TimeSource

/** How loud the rest of the project plays while a take is recorded: silent, or low enough not to drown the voice. */
enum class ProjectSound(val level: Float) { Off(0f), Low(0.2f) }

/**
 * Voice-over recording, free of layout: tap, a 3-2-1 countdown, then the video plays from the playhead while
 * the microphone records; tap again (or reach the end of the video) and the take becomes a voice sound at the
 * point where it started. Each take is its own undo step and the next one can follow straight away.
 */
@Stable
class VoiceOverSession(
    private val app: AppModel,
    private val model: EditorModel,
    private val player: PreviewPlayer,
    private val scope: CoroutineScope,
    /** A take was kept: its asset id and the levels heard while recording, to draw it before the server has. */
    private val onTake: (assetId: String, levels: ByteArray) -> Unit,
) {
    sealed interface Phase {
        data object Idle : Phase
        data class Counting(val n: Int) : Phase
        data object Recording : Phase
        data object Denied : Phase
        data object Failed : Phase
        data object TooShort : Phase
    }

    var phase by mutableStateOf<Phase>(Phase.Idle)
        private set
    /** The take's levels so far, one per 1/[Waveform.PER_SECOND] s. */
    val levels = mutableStateListOf<Float>()
    /** Tenths of a second recorded: the timers read this, so they redraw ten times a second, not at every level. */
    var tenths by mutableIntStateOf(0)
        private set
    /** The voice's loudness, rising at once and falling gently, for the button to breathe with; read only while drawing. */
    var loudness by mutableFloatStateOf(0f)
        private set
    var startUs by mutableLongStateOf(0L)
        private set
    var takes by mutableIntStateOf(0)
        private set
    /** The last choice is remembered between takes and visits. */
    var projectSound by mutableStateOf(ProjectSound.entries.firstOrNull { it.name == app.platform.readFile(PREF)?.trim() } ?: ProjectSound.Off)
        private set
    private var job: Job? = null

    val live: LiveTake? get() = if (phase == Phase.Recording) LiveTake(startUs, levels) else null
    val busy: Boolean get() = phase == Phase.Recording || phase is Phase.Counting

    fun choose(sound: ProjectSound) {
        projectSound = sound
        app.platform.writeFile(PREF, sound.name)
    }

    /** The big button: record, stop, or call off a countdown. */
    fun tap() = when (phase) {
        Phase.Recording -> finish()
        is Phase.Counting -> cancel()
        else -> begin()
    }

    private fun begin() {
        val recorder = app.platform.voice ?: run { phase = Phase.Failed; return }
        recorder.allowMicrophone { ok -> if (ok) countdown(recorder) else phase = Phase.Denied }
    }

    private fun countdown(recorder: VoiceRecorder) {
        job?.cancel()
        job = scope.launch {
            player.pause()
            val total = TimelineOps.totalDurationUs(model.project)
            // At the very end there is nothing to talk over: start from the top.
            if (player.positionUs.value >= total - Limits.MIN_CLIP_US) player.seekTo(0)
            for (n in COUNT downTo 1) { phase = Phase.Counting(n); delay(COUNT_STEP_MS) }
            record(recorder, total)
        }
    }

    private suspend fun record(recorder: VoiceRecorder, total: Long) {
        player.setProjectLevel(projectSound.level)
        player.play()
        withTimeoutOrNull(START_WAIT_MS) { player.isPlaying.first { it } }
        if (!recorder.startTake()) { restorePlayer(); phase = Phase.Failed; return }
        // The take starts on the picture showing when the microphone opened.
        startUs = player.positionUs.value
        levels.clear()
        tenths = 0
        phase = Phase.Recording
        val began = TimeSource.Monotonic.markNow()
        while (scope.isActive && phase == Phase.Recording) {
            // The level is asked of the recorder 25 times a second and kept at 50 a second, like the server's.
            delay(LEVEL_POLL_MS)
            val ms = began.elapsedNow().inWholeMilliseconds
            val level = recorder.level()
            while (levels.size < ms * Waveform.PER_SECOND / 1000) levels += level
            loudness = if (level > loudness) level else loudness * 0.8f + level * 0.2f
            if (ms / 100 != tenths.toLong()) tenths = (ms / 100).toInt()
            val atEnd = player.positionUs.value >= total - END_SLACK_US || !player.isPlaying.value
            if (atEnd || ms * 1000 >= Limits.VOICE_OVER_US) { finish(); return }
        }
    }

    /** Stops the take and keeps it; a take shorter than a clip can be is dropped with a word. */
    fun finish() {
        if (phase != Phase.Recording) return
        val take = app.platform.voice?.stopTake()
        val at = startUs
        val bytes = ByteArray(levels.size) { (levels[it] * 255).toInt().coerceIn(0, 255).toByte() }
        job?.cancel()
        restorePlayer()
        if (take == null || take.durationUs < Limits.MIN_CLIP_US) { phase = Phase.TooShort; return }
        val assetId = model.addVoiceTake(take, at)
        onTake(assetId, bytes)
        takes++
        phase = Phase.Idle
    }

    fun cancel() {
        job?.cancel()
        if (phase == Phase.Recording) app.platform.voice?.cancel()
        restorePlayer()
        levels.clear()
        phase = Phase.Idle
    }

    /** Leaving voice-over: a countdown or a take under way is dropped, nothing half-made stays. */
    fun close() {
        if (busy) cancel()
        if (phase != Phase.Idle) phase = Phase.Idle
    }

    private fun restorePlayer() {
        player.pause()
        player.setProjectLevel(1f)
    }

    companion object {
        const val COUNT = 3
        const val COUNT_STEP_MS = 800L
        private const val START_WAIT_MS = 2_000L
        private const val LEVEL_POLL_MS = 40L
        /** A take stops this close to the end, before the player itself stops. */
        private const val END_SLACK_US = 40_000L
        private const val PREF = "voice-over-sound.txt"
    }
}

/**
 * The voice-over controls in place of the tool row: the round record button in the middle (a red dot that
 * becomes a square while recording and breathes with the voice), the way back on the left, the choice to
 * mute the video on the right, one line under it that says what happens or what to do.
 */
@Composable
fun VoiceOverBar(session: VoiceOverSession, app: AppModel, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val phase = session.phase
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(phase) {
        if (phase is VoiceOverSession.Phase.Counting || phase == VoiceOverSession.Phase.Recording) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
    }
    Column(modifier.fillMaxWidth().testTag(TestTags.VOICE_OVER).padding(horizontal = 8.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (phase == VoiceOverSession.Phase.Denied) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                EmptyArt(Art.NoMicrophone, width = 96.dp)
                Spacer(Modifier.width(12.dp))
                Text(stringResource(Res.string.voice_mic_denied), style = Type.caption.copy(color = Palette.text), modifier = Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                CloseVoiceOver(onClose)
                Spacer(Modifier.weight(1f))
                SecondaryButton(stringResource(Res.string.voice_open_settings), { app.platform.openAppSettings() }, icon = Icons.Settings)
            }
            return@Column
        }
        // The record button sits in the middle of the screen, whatever the widths on either side.
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(Modifier.align(Alignment.CenterStart)) { CloseVoiceOver({ session.close(); onClose() }) }
            RecordButton(session)
            Chip(
                stringResource(Res.string.voice_mute_video), selected = session.projectSound == ProjectSound.Off,
                onClick = { session.choose(if (session.projectSound == ProjectSound.Off) ProjectSound.Low else ProjectSound.Off) },
                icon = if (session.projectSound == ProjectSound.Off) Icons.Mute else Icons.Volume, keepIcon = true,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
        val line = when {
            phase == VoiceOverSession.Phase.Recording -> null
            phase is VoiceOverSession.Phase.Counting -> stringResource(Res.string.voice_get_ready)
            phase == VoiceOverSession.Phase.Failed -> stringResource(Res.string.voice_mic_failed)
            phase == VoiceOverSession.Phase.TooShort -> stringResource(Res.string.voice_too_short)
            session.takes > 0 -> stringResource(Res.string.voice_take_added)
            else -> stringResource(Res.string.voice_help)
        }
        AnimatedContent(line, transitionSpec = { fadeIn(tween(Motion.MEDIUM)) togetherWith fadeOut(tween(Motion.SHORT)) }, label = "voiceLine") { text ->
            if (text == null) {
                Text(formatTime(session.tenths * 100_000L), style = Type.label.copy(fontFeatureSettings = "tnum"), color = Palette.voiceLane, modifier = Modifier.padding(top = 4.dp))
            } else Text(text, style = Type.caption, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun CloseVoiceOver(onClick: () -> Unit) {
    PressScale(onClick) { m ->
        Box(m.size(48.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(Palette.surfaceRaised), contentAlignment = Alignment.Center) {
                Icon(Icons.Back, stringResource(Res.string.voice_close), tint = Palette.text, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** 72 dp: a red dot in a white ring; while recording it becomes a square and its halo breathes with the voice. */
@Composable
private fun RecordButton(session: VoiceOverSession) {
    val phase = session.phase
    val recording = phase == VoiceOverSession.Phase.Recording
    val core by animateDpAsState(if (recording) 26.dp else 54.dp, Motion.snappy(), label = "recordCore")
    val corner by animateDpAsState(if (recording) 7.dp else 27.dp, Motion.snappy(), label = "recordCorner")
    val breath = rememberInfiniteTransition(label = "recordBreath").animateFloat(0f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "breath")
    val description = stringResource(
        when {
            recording -> Res.string.voice_stop
            phase is VoiceOverSession.Phase.Counting -> Res.string.voice_cancel
            else -> Res.string.voice_record
        },
    )
    PressScale({ session.tap() }, Modifier.testTag(TestTags.RECORD).semantics { contentDescription = description }) { m ->
        Box(m.size(84.dp), contentAlignment = Alignment.Center) {
            // The halo is read in the layer: the voice moves it without recomposing the bar.
            Box(Modifier.size(72.dp).graphicsLayer {
                val on = if (recording) 1f else 0f
                val s = 1f + on * (0.06f * breath.value + 0.22f * session.loudness)
                scaleX = s; scaleY = s; alpha = on * 0.35f
            }.clip(CircleShape).background(Palette.danger))
            Box(Modifier.size(72.dp).border(3.dp, Palette.text, CircleShape))
            Box(Modifier.size(core).clip(RoundedCornerShape(corner)).background(Palette.danger), contentAlignment = Alignment.Center) {
                AnimatedContent(
                    (phase as? VoiceOverSession.Phase.Counting)?.n,
                    transitionSpec = { (scaleIn(initialScale = 1.6f) + fadeIn(tween(Motion.SHORT))) togetherWith (scaleOut(targetScale = 0.6f) + fadeOut(tween(Motion.SHORT))) },
                    label = "count",
                ) { n ->
                    if (n != null) Text("$n", color = Palette.text, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/** Over the preview: the countdown, big, then a red dot and the take's time while it records. */
@Composable
fun VoiceOverPreviewOverlay(session: VoiceOverSession, modifier: Modifier = Modifier) {
    val phase = session.phase
    Box(modifier) {
        AnimatedContent(
            (phase as? VoiceOverSession.Phase.Counting)?.n, Modifier.align(Alignment.Center),
            transitionSpec = { (scaleIn(initialScale = 1.8f) + fadeIn(tween(Motion.MEDIUM))) togetherWith (scaleOut(targetScale = 0.5f) + fadeOut(tween(Motion.SHORT))) },
            label = "previewCount",
        ) { n ->
            if (n != null) Box(Modifier.size(96.dp).clip(CircleShape).background(Palette.background.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                Text("$n", color = Palette.text, fontSize = 52.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        androidx.compose.animation.AnimatedVisibility(phase == VoiceOverSession.Phase.Recording, Modifier.align(Alignment.TopStart).padding(10.dp), enter = fadeIn(), exit = fadeOut()) {
            val blink = rememberInfiniteTransition(label = "recDot").animateFloat(1f, 0.35f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "dot")
            Row(Modifier.clip(RoundedCornerShape(10.dp)).background(Palette.background.copy(alpha = 0.6f)).padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(8.dp).graphicsLayer { alpha = blink.value }.clip(CircleShape).background(Palette.danger))
                Text(formatTime(session.tenths * 100_000L), style = Type.label.copy(fontFeatureSettings = "tnum"), color = Palette.text)
            }
        }
    }
}
