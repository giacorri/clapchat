package app.clapchat.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.ChatModel
import app.clapchat.app.ChatSessions
import app.clapchat.app.ChatUi
import app.clapchat.app.VoiceStart
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.api.ChatLine
import app.clapchat.shared.api.ChatRole
import app.clapchat.shared.api.TurnState
import app.clapchat.shared.model.Limits
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

object ChatTags {
    const val LIST = "chat-list"
    const val INPUT = "chat-input"
    const val MIC = "chat-mic"
    const val LIVE = "chat-live"
    fun replay(turnId: String) = "chat-replay-$turnId"
}

/** A press shorter than this is a tap, not a voice message: it shows how to hold instead. */
private const val MIN_HOLD_MS = 350L

/**
 * The agent's chat: what you asked, what it answered and how many changes each answer made, a live line
 * while it works, and text or hold-to-talk input. [onReplay] plays a turn's changes again on the editor.
 */
@Composable
fun ChatPanel(app: AppModel, projectId: String, onReplay: (turnId: String) -> Unit, modifier: Modifier = Modifier) {
    val chat = remember(projectId) { ChatSessions.open(app, projectId) }
    LaunchedEffect(chat) { chat.refresh() }
    val ui by chat.state.collectAsState()
    val settings by app.settings.collectAsState()

    Column(modifier.fillMaxWidth().imePadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(14.dp)).background(Palette.surface), contentAlignment = Alignment.Center) {
                AgentAvatar(size = 28.dp, working = ui.live != null, asleep = ui.status?.ready == false)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(Res.string.chat_title), style = Type.heading)
                ui.status?.takeIf { it.ready }?.let { Text(it.detail, style = Type.caption, maxLines = 1) }
            }
        }
        Spacer(Modifier.height(12.dp))

        val status = ui.status
        when {
            status == null && !ui.offline -> Text(stringResource(Res.string.chat_connecting), style = Type.caption, modifier = Modifier.padding(vertical = 12.dp))
            status == null && ui.lines.isEmpty() -> EmptyArt(Art.Offline, Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp), width = 150.dp)
            status != null && !status.ready && ui.lines.isEmpty() -> NotSetUp(status.detail, "${settings.url}/mcp")
            ui.lines.isEmpty() && ui.live == null -> Suggestions(enabled = !ui.busy) { chat.send(it) }
            else -> Messages(ui, onReplay)
        }

        AnimatedVisibility(ui.offline || ui.problem != null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
            if (ui.offline) Banner(stringResource(Res.string.chat_offline), Modifier.fillMaxWidth().padding(top = 8.dp), color = Palette.danger, icon = Icons.Offline,
                action = stringResource(Res.string.chat_retry), actionIcon = Icons.Replay, onAction = { chat.refresh() })
            else Banner(ui.problem ?: "", Modifier.fillMaxWidth().padding(top = 8.dp))
        }
        Spacer(Modifier.height(12.dp))
        Input(app, chat, ui, enabled = status?.ready == true)
    }
}

@Composable
private fun NotSetUp(detail: String, mcpUrl: String) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Palette.surface).padding(14.dp)) {
        EmptyArt(Art.NotSetUp, Modifier.align(Alignment.CenterHorizontally), width = 140.dp)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(Res.string.chat_not_set_up), style = Type.label)
        Spacer(Modifier.height(6.dp))
        Text(detail, style = Type.caption.copy(color = Palette.text))
        Spacer(Modifier.height(10.dp))
        Text(stringResource(Res.string.chat_now), style = Type.caption)
        Spacer(Modifier.height(6.dp))
        Text(mcpUrl, style = Type.timecode, modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Palette.background).padding(8.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Suggestions(enabled: Boolean, onPick: (String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        EmptyArt(Art.ChatEmpty, Modifier.align(Alignment.CenterHorizontally), width = 132.dp)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(Res.string.chat_hint), style = Type.caption)
        Spacer(Modifier.height(12.dp))
        Text(stringResource(Res.string.chat_try), style = Type.label.copy(color = Palette.textSecondary))
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Each request shows the tool it would use, so the chips read at a glance.
            listOf(
                Res.string.chat_suggest_speed to Icons.Speed,
                Res.string.chat_suggest_crossfade to Icons.Transition,
                Res.string.chat_suggest_title to Icons.Text,
            ).forEach { (res, icon) ->
                val text = stringResource(res)
                PressScale({ onPick(text) }, enabled = enabled) { m ->
                    Row(m.clip(RoundedCornerShape(12.dp)).background(Palette.control).padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, tint = Palette.accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(text, style = Type.caption.copy(color = Palette.text))
                    }
                }
            }
        }
    }
}

@Composable
private fun Messages(ui: ChatUi, onReplay: (String) -> Unit) {
    val list = rememberLazyListState()
    val count = ui.lines.size + (if (ui.live != null) 1 else 0)
    // Follow the conversation: a new line or more live text scrolls to the end.
    LaunchedEffect(count, ui.live?.text?.length) { if (count > 0) list.animateScrollToItem(count - 1) }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp).testTag(ChatTags.LIST), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(ui.lines, key = { it.id }) { line ->
            Box(Modifier.animateItem()) { if (line.role == ChatRole.User) UserLine(line) else WithAvatar { AgentLine(line, onReplay) } }
        }
        ui.live?.let { live -> item(key = "live") { Box(Modifier.animateItem()) { WithAvatar(working = true) { LiveLine(live, ui.doing) } } } }
    }
}

/** The agent's face at the foot of its bubble, like a sender in a chat; it bobs while the answer is written. */
@Composable
private fun WithAvatar(working: Boolean = false, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
        AgentAvatar(Modifier.padding(bottom = 2.dp), size = 24.dp, working = working)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) { content() }
    }
}

@Composable
private fun UserLine(line: ChatLine) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(line.text, style = Type.body,
            modifier = Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                .background(Palette.accent.copy(alpha = 0.2f)).padding(horizontal = 12.dp, vertical = 9.dp))
    }
}

@Composable
private fun AgentLine(line: ChatLine, onReplay: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp)).background(Palette.surface).padding(horizontal = 12.dp, vertical = 9.dp)) {
        if (line.text.isNotBlank()) Text(line.text, style = Type.body)
        if (line.state == TurnState.Failed || line.state == TurnState.Stopped) {
            if (line.text.isNotBlank()) Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.Top) {
                Icon(Icons.Warning, null, tint = Palette.warning, modifier = Modifier.size(16.dp).padding(top = 1.dp))
                Spacer(Modifier.width(6.dp))
                Text(line.error ?: "", style = Type.caption.copy(color = Palette.text))
            }
        }
        if (line.edits > 0 && line.turnId != null) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(changes(line.edits), style = Type.caption, modifier = Modifier.weight(1f))
                val replay = stringResource(Res.string.chat_replay)
                PressScale({ onReplay(line.turnId!!) }, Modifier.testTag(ChatTags.replay(line.turnId!!))) { m ->
                    Row(m.heightIn(min = 36.dp).clip(RoundedCornerShape(10.dp)).background(Palette.control).padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Replay, null, tint = Palette.accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(replay, style = Type.label)
                    }
                }
            }
        }
    }
}

@Composable
private fun changes(n: Int) = if (n == 1) stringResource(Res.string.chat_change_one) else stringResource(Res.string.chat_changes, n)

/** The answer being written: its text so far, and what the agent is doing, with a pulse while it works. */
@Composable
private fun LiveLine(line: ChatLine, doing: String?) {
    Column(Modifier.fillMaxWidth().testTag(ChatTags.LIVE).clip(RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp)).background(Palette.surface)
        .border(1.dp, Palette.accent.copy(alpha = 0.35f), RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp)).padding(horizontal = 12.dp, vertical = 9.dp)) {
        if (line.text.isNotBlank()) { Text(line.text, style = Type.body); Spacer(Modifier.height(6.dp)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dots()
            Spacer(Modifier.width(8.dp))
            AnimatedContent(doing, transitionSpec = { fadeIn(tween(Motion.SHORT)) togetherWith fadeOut(tween(Motion.SHORT)) }, label = "doing") { d ->
                Text(if (d == null) stringResource(Res.string.chat_thinking) else stringResource(doingLabel(d)), style = Type.caption)
            }
            if (line.edits > 0) { Spacer(Modifier.weight(1f)); Text(changes(line.edits), style = Type.caption.copy(color = Palette.accent)) }
        }
    }
}

/** What each Clapchat MCP tool does, in the user's words. */
fun doingLabel(tool: String): StringResource = when (tool) {
    "read_timeline", "list_media" -> Res.string.chat_doing_read
    "list_projects" -> Res.string.chat_doing_projects
    "split_at" -> Res.string.chat_doing_split
    "delete_item" -> Res.string.chat_doing_delete
    "move_clip" -> Res.string.chat_doing_move
    "trim_clip", "set_clip_length" -> Res.string.chat_doing_trim
    "insert_clip" -> Res.string.chat_doing_insert
    "replace_clip" -> Res.string.chat_doing_replace
    "set_clip_speed" -> Res.string.chat_doing_speed
    "set_volume" -> Res.string.chat_doing_volume
    "set_transition" -> Res.string.chat_doing_transition
    "add_text", "update_text" -> Res.string.chat_doing_text
    "set_format" -> Res.string.chat_doing_format
    else -> Res.string.chat_doing_other
}

@Composable
private fun Dots() {
    val t = rememberInfiniteTransition(label = "dots")
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        repeat(3) { i ->
            val a by t.animateFloat(0.25f, 1f, infiniteRepeatable(tween(450, delayMillis = i * 150), RepeatMode.Reverse), label = "dot$i")
            Box(Modifier.size(6.dp).alpha(a).clip(CircleShape).background(Palette.accent))
        }
    }
}

private enum class Mic { Idle, Recording, Hint, Ready, Denied, Failed }

@Composable
private fun Input(app: AppModel, chat: ChatModel, ui: ChatUi, enabled: Boolean) {
    var text by remember { mutableStateOf("") }
    var mic by remember { mutableStateOf(Mic.Idle) }
    val recorder = app.platform.voice
    val send = { if (text.isNotBlank()) { chat.send(text); text = "" } }

    // A hint about the microphone says its piece, then goes.
    LaunchedEffect(mic) { if (mic == Mic.Hint || mic == Mic.Ready || mic == Mic.Failed) { delay(3_000); mic = Mic.Idle } }

    val note = when {
        ui.listening -> Res.string.chat_listening
        mic == Mic.Recording -> Res.string.chat_recording
        mic == Mic.Hint -> Res.string.chat_hold
        mic == Mic.Ready -> Res.string.chat_mic_ready
        mic == Mic.Failed -> Res.string.chat_mic_failed
        mic == Mic.Denied -> Res.string.chat_mic_denied
        else -> null
    }
    AnimatedVisibility(note != null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (mic == Mic.Recording) { RecordingDot(); Spacer(Modifier.width(8.dp)) }
            Text(note?.let { stringResource(it) } ?: "", style = Type.caption.copy(color = Palette.text), modifier = Modifier.weight(1f))
            if (mic == Mic.Denied) IconLabel(Icons.Settings, stringResource(Res.string.chat_open_settings), Palette.accent,
                modifier = Modifier.padding(4.dp).pointerInput(Unit) { detectTapGestures { app.platform.openAppSettings(); mic = Mic.Idle } })
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.weight(1f).heightIn(min = 46.dp).clip(RoundedCornerShape(22.dp)).background(Palette.surface)
                .border(1.dp, if (mic == Mic.Recording) Palette.danger else Palette.border, RoundedCornerShape(22.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                value = text, onValueChange = { text = it.take(Limits.AGENT_MESSAGE_CHARS) }, enabled = enabled && mic != Mic.Recording,
                textStyle = Type.body, cursorBrush = SolidColor(Palette.accent), maxLines = 5,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { if (!ui.busy) send() }),
                modifier = Modifier.fillMaxWidth().testTag(ChatTags.INPUT),
                decorationBox = { inner ->
                    if (text.isEmpty()) Text(stringResource(Res.string.chat_placeholder), style = Type.body.copy(color = Palette.textSecondary))
                    inner()
                },
            )
        }
        Spacer(Modifier.width(8.dp))
        val action = when {
            ui.busy -> 2
            text.isNotBlank() || recorder == null -> 1
            else -> 0
        }
        AnimatedContent(action, transitionSpec = { fadeIn(tween(Motion.SHORT)) togetherWith fadeOut(tween(Motion.SHORT)) }, label = "action") { a ->
            when (a) {
                2 -> RoundButton(Icons.Stop, stringResource(Res.string.chat_stop), filled = false) { chat.stop() }
                1 -> RoundButton(Icons.Send, stringResource(Res.string.chat_send), filled = true, enabled = enabled && text.isNotBlank()) { send() }
                else -> MicButton(enabled, recording = mic == Mic.Recording, label = stringResource(Res.string.chat_mic),
                    onDown = {
                        recorder?.start { r ->
                            mic = when (r) {
                                VoiceStart.Recording -> Mic.Recording
                                VoiceStart.Asked -> Mic.Ready
                                VoiceStart.Denied -> Mic.Denied
                                VoiceStart.Failed -> Mic.Failed
                            }
                        }
                    },
                    onUp = { released, heldMs ->
                        if (mic == Mic.Recording) {
                            if (!released || heldMs < MIN_HOLD_MS) { recorder?.cancel(); mic = if (released) Mic.Hint else Mic.Idle }
                            else { mic = Mic.Idle; recorder?.stop()?.let { chat.sendVoice(it) } }
                        }
                    })
            }
        }
    }
}


@Composable
private fun RecordingDot() {
    val t = rememberInfiniteTransition(label = "rec")
    val a by t.animateFloat(0.35f, 1f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "recDot")
    Box(Modifier.size(10.dp).alpha(a).clip(CircleShape).background(Palette.danger))
}

@Composable
private fun RoundButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, filled: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    PressScale(onClick, enabled = enabled) { m ->
        Box(m.size(46.dp).clip(CircleShape).background(if (filled) Palette.accent else Palette.control).semantics { contentDescription = label },
            contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = if (filled) Palette.onAccent else Palette.text, modifier = Modifier.size(20.dp))
        }
    }
}

/**
 * Hold to talk: recording runs while the finger is down; [onUp] says whether it was released (false: the
 * gesture was cancelled) and how long it was held, in the touch events' own time.
 */
@Composable
private fun MicButton(enabled: Boolean, recording: Boolean, label: String, onDown: () -> Unit, onUp: (released: Boolean, heldMs: Long) -> Unit) {
    val down by rememberUpdatedState(onDown)
    val up by rememberUpdatedState(onUp)
    val scale by androidx.compose.animation.core.animateFloatAsState(if (recording) 1.18f else 1f, Motion.bouncy(), label = "mic")
    Box(
        Modifier.size(46.dp).testTag(ChatTags.MIC).scale(scale).clip(CircleShape)
            .background(if (recording) Palette.danger else Palette.control).alpha(if (enabled) 1f else 0.38f)
            .semantics { contentDescription = label; role = Role.Button; onClick(label) { false } }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val press = awaitFirstDown()
                    press.consume()
                    down()
                    val release = waitForUpOrCancellation()
                    release?.consume()
                    up(release != null, (release?.uptimeMillis ?: press.uptimeMillis) - press.uptimeMillis)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Mic, null, tint = if (recording) Palette.onAccent else Palette.text, modifier = Modifier.size(20.dp))
    }
}
