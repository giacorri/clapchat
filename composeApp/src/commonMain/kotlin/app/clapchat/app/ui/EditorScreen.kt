package app.clapchat.app.ui

import kotlinx.coroutines.delay
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.Image
import app.clapchat.shared.model.StickerMotion
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.unit.Dp
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.EditorModel
import app.clapchat.app.EditorSessions
import app.clapchat.app.ExportUi
import app.clapchat.app.MediaSource
import app.clapchat.app.SaveState
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.app.plain
import app.clapchat.app.spell
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.StabilizeLevel
import app.clapchat.shared.model.Subject
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.TransitionKind
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import kotlin.math.roundToInt

enum class Sheet { None, Speed, Volume, Text, Music, Transition, Format, Export, Chat, Adjust, Crop, Captions, Silences, SlowMotion, Keyframe, MusicLibrary, SoundEffects, Stickers, StickerMotion, Effects, Stabilize, RemoveBackground, Originals }

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun EditorScreen(app: AppModel, initial: Project, pickOnOpen: Boolean, tr: Transitions, onClose: () -> Unit) {
    // A project opened from the list may be a summary only: fetch the document first.
    var loaded by remember { mutableStateOf(initial.takeIf { it.revision >= 0 }) }
    var loadError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(initial.id) {
        if (loaded == null) {
            runCatching { app.client()!!.project(initial.id) }
                .onSuccess { loaded = it; app.cacheProject(it) }
                .onFailure { e -> app.cachedProject(initial.id)?.let { loaded = it } ?: run { loadError = e.plain() } }
        }
    }
    val project = loaded
    if (project == null) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { IconButton(Icons.Back, stringResource(Res.string.back), onClose) }
            with(tr.shared) {
                Skeleton(Modifier.sharedBounds(rememberSharedContentState("cover-${initial.id}"), tr.visibility).fillMaxWidth().weight(1f).padding(horizontal = 40.dp))
            }
            Spacer(Modifier.height(16.dp))
            loadError?.let { Banner(it, color = Palette.danger) } ?: Skeleton(Modifier.fillMaxWidth().height(140.dp))
        }
        return
    }
    Editor(app, project, pickOnOpen, tr, onClose)
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun Editor(app: AppModel, initial: Project, pickOnOpen: Boolean, tr: Transitions, onClose: () -> Unit) {
    val model = remember(initial.id) { EditorSessions.open(app, initial) }
    val player = remember { app.platform.createPlayer() }
    // Leaving the editor closes it (App.kt); a rotation only rebuilds this screen around the same model.
    DisposableEffect(model) { onDispose { model.flush(); player.release() } }

    val state by model.state.collectAsState()
    val export by model.export.collectAsState()
    val uploads by app.platform.uploads.collectAsState()
    val assets by app.assets.collectAsState()
    val playing by player.isPlaying.collectAsState()
    val position by player.positionUs.collectAsState()
    var scrubbing by remember { mutableStateOf(false) }
    var playhead by remember { mutableLongStateOf(0L) }
    var sheet by remember { mutableStateOf(Sheet.None) }
    val defaultText = stringResource(Res.string.default_text)
    var transitionClip by remember { mutableStateOf<String?>(null) }
    val images = remember { ClipImages() }
    val p = state.project
    val uiScope = rememberCoroutineScope()
    var voiceOver by remember { mutableStateOf(false) }
    // The Audio tools in the bar: music, sound effects, voice-over and extract, until the arrow goes back.
    var audioTools by remember { mutableStateOf(false) }
    val serverWaves = remember { mutableSetOf<String>() }
    val voice = remember(model) { VoiceOverSession(app, model, player, uiScope) { id, levels -> images.waveforms[id] = levels } }
    DisposableEffect(voice) { onDispose { voice.close() } }
    LaunchedEffect(player) { player.stills = { id, at -> TimelineOps.asset(model.project, id)?.let { images.still(it, at) } } }
    val total = TimelineOps.totalDurationUs(p)

    // An agent's edits replay on the timeline over the new state (docs/AGENT-VISUALS.md); the preview and the
    // player keep the picture on screen until the replay ends or is skipped.
    val replay = remember { AgentReplayState() }
    val showAgentActions by app.showAgentActions.collectAsState()
    var pendingSeek by remember { mutableStateOf<Long?>(null) }
    // From the moment an agent's batch arrives until its replay starts (a few frames of planning), the
    // screen keeps the project it showed, so the new one never flashes before its replay.
    val replaysOn = showAgentActions && !app.platform.animationsOff
    val pendingReplay by model.replays.collectAsState()
    val holding = replay.holding(pendingReplay, replaysOn)
    // Held in a picture fix panel: the selected clip plays its own file, to compare.
    var comparing by remember { mutableStateOf(false) }
    // Picking what Stabilize holds still, on the clip's own picture too.
    var subjectBox by remember { mutableStateOf<Crop?>(null) }
    val shown = replay.before ?: holding ?: if (comparing || subjectBox != null) state.selectedId?.let { PictureFixes.original(p, it) } ?: p else p
    val shownTotal = TimelineOps.totalDurationUs(shown)
    AgentReplayRunner(
        replay, model.replays, enabled = replaysOn,
        playheadUs = { playhead }, current = { model.project },
        onPlayhead = { us -> playhead = us; pendingSeek = us },
        work = app.dispatcher,
    )

    if (playing && !scrubbing && replay.before == null) playhead = position.coerceAtMost(total)

    // Preview sources: the server's proxy when ready, the phone's own file until then.
    val assetStates = assets.mapValues { it.value.state }
    fun source(id: String): MediaSource? {
        val local = app.localMedia()[id]
        val image = TimelineOps.asset(shown, id)?.kind == MediaKind.Image
        return when {
            assetStates[id] == AssetState.Ready -> MediaSource(app.proxyUrl(id)!!, app.authHeaders(), isImage = image, keyframeEveryUs = Limits.PROXY_KEYFRAME_US,
                layer = app.layerUrl(id)?.let { MediaSource(it, app.authHeaders(), keyframeEveryUs = Limits.PROXY_KEYFRAME_US, stacked = true) })
            local != null -> MediaSource(local, isImage = image)
            else -> null
        }
    }
    val cutStills = remember { CutStills() }
    LaunchedEffect(shown, assetStates) {
        cutStills.keepAround(shown, { playhead }) { id, atUs -> source(id)?.let { app.platform.frame(it, atUs) } }
    }
    LaunchedEffect(shown, assetStates) {
        player.setTimeline(shown, ::source)
        // The playhead moved to stay on the same picture after an agent's edit: the player follows it there.
        pendingSeek?.let { player.seekTo(it); pendingSeek = null }
    }
    // The shape of each sound on its lane, once the server has the file. A take just recorded shows the levels heard
    // while recording until the server's own arrive.
    val heard = (TimelineOps.sounds(p) + listOfNotNull(TimelineOps.music(p))).map { it.assetId }.toSet() +
        TimelineOps.clips(p).filter { TimelineOps.asset(p, it.assetId)?.hasAudio == true }.map { it.assetId }
    LaunchedEffect(heard, assetStates) {
        for (id in heard) if (assetStates[id] == AssetState.Ready && id !in serverWaves) {
            app.client()?.bytes(ApiPaths.assetWaveform(id))?.let { images.waveforms[id] = it; serverWaves += id }
        }
    }
    LaunchedEffect(p.assets.map { it.id }, assetStates) {
        val local = app.localMedia()
        for (a in p.assets) {
            if (a.kind == MediaKind.Audio) continue
            if (assetStates[a.id] == AssetState.Ready) {
                if (a.id !in images.filmstrips && a.kind == MediaKind.Video) app.images.server(ApiPaths.assetFilmstrip(a.id))?.let { images.filmstrips[a.id] = it }
                if (a.id !in images.thumbnails) app.images.server(ApiPaths.assetThumbnail(a.id))?.let { images.thumbnails[a.id] = it }
            } else if (a.id !in images.thumbnails) {
                local[a.id]?.let { app.images.local(it) }?.let { images.thumbnails[a.id] = it }
            }
        }
    }
    // A video from the server's disks has nothing on the phone to show while its light copy is made, which takes minutes for a
    // long one: the server's first picture of it comes much sooner.
    val preparing = p.assets.filter { it.kind == MediaKind.Video && assetStates[it.id] == AssetState.Processing && it.id !in app.localMedia() }.map { it.id }.toSet()
    LaunchedEffect(preparing) {
        while (true) {
            for (id in preparing) if (id !in images.thumbnails) app.images.server(ApiPaths.assetThumbnail(id))?.let { images.thumbnails[id] = it }
            if (preparing.all { it in images.thumbnails }) break
            delay(1_000)
        }
    }
    LaunchedEffect(Unit) { if (pickOnOpen) app.platform.pickMedia(setOf(MediaKind.Video, MediaKind.Image)) { model.addMedia(it, null) } }

    val selectedClip = TimelineOps.clips(p).firstOrNull { it.id == state.selectedId }
    val selectedText = TimelineOps.textItems(p).firstOrNull { it.id == state.selectedId }
    val selectedMusic = TimelineOps.music(p)?.takeIf { it.id == state.selectedId }
    val selectedOverlay = TimelineOps.overlays(p).firstOrNull { it.id == state.selectedId }
    val selectedCaption = TimelineOps.captions(p).firstOrNull { it.id == state.selectedId }
    val selectedSound = TimelineOps.sounds(p).firstOrNull { it.id == state.selectedId }
    val selectedSticker = TimelineOps.stickers(p).firstOrNull { it.id == state.selectedId }
    val selectedFx = TimelineOps.fxItems(p).firstOrNull { it.id == state.selectedId }
    val info by app.info.collectAsState()
    // Server tools show only when this server can run them.
    val tools = info?.tools?.toSet() ?: emptySet()

    // Overlays preview as a still, so a moment of theirs cannot be picked: only clips offer it.
    val subjectPicker = selectedClip?.takeIf { info?.holdsSubject == true }?.let { c ->
        SubjectPicker(
            box = subjectBox,
            onStart = {
                player.pause()
                if (TimelineOps.clipAt(p, playhead)?.first?.id != c.id) TimelineOps.clipStartUs(p, c.id)?.let { playhead = it; player.seekTo(it) }
                val before = PictureFixes.fixOf(p, c.id).subject
                val at = subjectTimeUs(p, c.id, playhead)
                // The box is right only on the frame it was drawn on.
                subjectBox = before?.takeIf { at != null && kotlin.math.abs(it.atUs - at) < 1_000_000L / p.fps }?.box ?: startBox(p, c, playhead)
            },
            onStop = { subjectBox = null },
            onConfirm = { box ->
                player.pause()
                subjectTimeUs(p, c.id, playhead)?.let { at ->
                    model.picture(c.id, ToolKind.Stabilize, PictureFixes.fixOf(p, c.id).copy(stabilize = StabilizeLevel.Subject, subject = Subject(box, at)))
                }
                subjectBox = null
            },
        )
    }
    // A cancelled panel puts back only what it changed, never an agent's edit made while it was open.
    val cropFrame = remember { mutableStateOf<(@Composable (Modifier) -> Unit)?>(null) }
    fun open(s: Sheet) { if (s.isPanel()) model.beginPanel() else model.endPanel(); sheet = s }
    fun closePanel(keep: Boolean) {
        // ✕ on a fix panel also stops the fix it started; ✓ lets it finish while the editing goes on.
        if (!keep && (sheet == Sheet.Stabilize || sheet == Sheet.RemoveBackground) && (state.tool?.itemId ?: state.ask?.request?.clipId) == state.selectedId) model.cancelTool()
        // ✓ with a box still open confirms it, as its button does.
        if (keep) subjectPicker?.confirm()
        subjectBox = null
        comparing = false
        if (keep) model.endPanel() else model.cancelPanel()
        model.endGesture()
        sheet = Sheet.None
    }
    // System back closes the panel (keeping its changes) or clears the selection before it leaves the editor.
    @OptIn(ExperimentalComposeUiApi::class)
    BackHandler(sheet.isPanel() || state.selectedId != null || voiceOver || audioTools) {
        when {
            subjectBox != null -> subjectBox = null
            sheet.isPanel() -> closePanel(keep = true)
            voiceOver -> { voice.close(); voiceOver = false }
            audioTools && state.selectedId == null -> audioTools = false
            else -> model.select(null)
        }
    }

    val actions = remember(model) {
        object : TimelineActions {
            override fun scrub(us: Long) {
                // Play pressed while the timeline still glides: the glide has no more say.
                if (player.isPlaying.value) return
                playhead = us
                player.seekTo(us)
            }
            override fun scrubStart() { scrubbing = true; player.pause(); player.setScrubbing(true) }
            override fun scrubEnd() { scrubbing = false; player.setScrubbing(false) }
            override fun select(id: String?) = model.select(id)
            override fun trim(clipId: String, sourceInUs: Long, sourceOutUs: Long) = model.edit("trim:$clipId") { TimelineOps.trimClip(it, clipId, sourceInUs, sourceOutUs) }
            override fun moveText(textId: String, startUs: Long, durationUs: Long) = model.edit("text-time:$textId") { pr -> TimelineOps.updateText(pr, textId) { it.copy(startUs = startUs, durationUs = durationUs) } }
            override fun moveOverlay(overlayId: String, startUs: Long, durationUs: Long) = model.edit("overlay-time:$overlayId") { pr ->
                val o = TimelineOps.overlays(pr).firstOrNull { it.id == overlayId } ?: return@edit pr
                TimelineOps.placeOverlay(pr, overlayId, startUs, o.sourceInUs, o.sourceInUs + durationUs)
            }
            override fun moveSound(soundId: String, startUs: Long, durationUs: Long) = model.edit("sound-time:$soundId") { pr ->
                val s = TimelineOps.sounds(pr).firstOrNull { it.id == soundId } ?: return@edit pr
                TimelineOps.placeSound(pr, soundId, startUs, s.sourceInUs, s.sourceAt(durationUs), settle = false)
            }
            override fun dropSound(soundId: String, row: Int?) = model.edit("sound-time:$soundId") { pr ->
                if (row == null) TimelineOps.settleSound(pr, soundId) else TimelineOps.moveSoundToRow(pr, soundId, row)
            }
            override fun moveLayer(itemId: String, startUs: Long, durationUs: Long) = model.edit("layer-time:$itemId") { TimelineOps.placeLayer(it, itemId, startUs, durationUs) }
            override fun gestureEnd() { scrubbing = false; model.endGesture() }
            override fun move(from: Int, to: Int) = model.edit { TimelineOps.moveClip(it, from, to) }
            override fun transitionTap(clipId: String) { transitionClip = clipId; open(Sheet.Transition) }
            override fun addMusic() { model.select(null); open(Sheet.MusicLibrary) }
            override fun keyframeTap(us: Long) { player.pause(); playhead = us; player.seekTo(us) }
            override fun keyframeHold(us: Long) { keyframeTap(us); open(Sheet.Keyframe) }
        }
    }
    val keyframes = keyframeTarget(p, state.selectedId, playhead)
    val seek: (Long) -> Unit = { us -> actions.keyframeTap(us) }

    val previewArea: @Composable (Modifier) -> Unit = { modifier ->
        // Cropping works on the whole source picture, with handles, in the preview's own space.
        val crop = cropFrame.value?.takeIf { sheet == Sheet.Crop }
        if (crop != null) crop(modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        else Box(modifier.skipsReplay(replay).padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            val ratio = shown.format.ratioWidth.toFloat() / shown.format.ratioHeight
            val animatedRatio by animateFloatAsState(ratio, Motion.bouncy(), label = "ratio")
            with(tr.shared) {
                BoxWithConstraints(
                    Modifier.sharedBounds(rememberSharedContentState("cover-${p.id}"), tr.visibility)
                        .aspectRatio(animatedRatio, matchHeightConstraintsFirst = true).clip(RoundedCornerShape(16.dp)).background(Color.Black),
                ) {
                    PreviewStage(
                        shown, playhead, state.selectedId, player, images, transitionEffect(p, playhead),
                        onTransform = { id, localUs, change -> model.editTransform(id, localUs, change) },
                        onGestureEnd = { model.endGesture() },
                        onTextTransform = { id, localUs, change -> model.editTransform(id, localUs, change) },
                        onSelectText = { id -> model.select(id) },
                        onEditText = { id -> model.select(id); open(Sheet.Text) },
                        stills = cutStills,
                    )
                    if (TimelineOps.clips(shown).isEmpty()) {
                        Text(stringResource(Res.string.empty_timeline), style = Type.caption, textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                    }
                    TimelineOps.clipAt(shown, playhead)?.first?.takeIf { it.assetId in preparing }?.let { clip ->
                        images.thumbnails[clip.assetId]?.let { Image(it, null, Modifier.matchParentSize().alpha(0.45f), contentScale = ContentScale.Fit) }
                        Text(stringResource(Res.string.processing), style = Type.caption, textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                    }
                    subjectBox?.let { box -> SubjectFrame(shown, playhead, box, { subjectBox = it }, Modifier.matchParentSize()) }
                    if (voiceOver) VoiceOverPreviewOverlay(voice, Modifier.matchParentSize())
                }
            }
        }
    }

    val statusAndTransport: @Composable () -> Unit = {
        // The fix panel of the same item already shows the work and its Stop.
        state.tool?.takeUnless { (sheet == Sheet.Stabilize || sheet == Sheet.RemoveBackground) && it.itemId == state.selectedId }?.let { t ->
            // A server tool at work: a thin progress line, the editor stays usable.
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t.message, style = Type.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val shownProgress by animateFloatAsState(t.progress.toFloat().coerceIn(0.02f, 1f), tween(900), label = "toolProgress")
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { shownProgress },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp), color = Palette.accent, trackColor = Palette.border,
                    )
                }
                IconButton(Icons.Close, stringResource(Res.string.fix_stop), { model.cancelTool() }, Modifier.testTag(TestTags.TOOL_STOP), size = 18.dp)
            }
        }
        state.ask?.let { ask ->
            // Work of minutes says so before it starts.
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp).testTag(TestTags.TOOL_ASK), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(Res.string.tool_ask, spell(ask.seconds)), style = Type.caption, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                PrimaryButton(stringResource(Res.string.tool_ask_start), { model.runTool(ask.request, agreed = true) }, icon = Icons.Play)
                IconButton(Icons.Close, stringResource(Res.string.tool_ask_no), { model.cancelTool() }, size = 18.dp)
            }
        }
        val agentPrefix = stringResource(Res.string.agent_summary, "%s")
        if (replay.running) {
            AgentReplayChip(replay, { agentPrefix.replace("%s", it) }, Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        } else state.agent?.let { a ->
            val text = stringResource(Res.string.agent_summary, a.label) + if (a.keptYours) " · " + stringResource(Res.string.agent_kept_yours) else ""
            Banner(text, Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag(TestTags.AGENT_CHIP), color = Palette.accent, icon = Art.AgentFace,
                iconTint = Color.Unspecified, action = stringResource(Res.string.undo), actionIcon = Icons.Undo, onAction = { model.undoAgentTurn() })
            // The summary stays for its 4 s after the replay, with the timeline live underneath (§2.1).
            LaunchedEffect(a) { kotlinx.coroutines.delay(AGENT_CHIP_MS); model.clearAgent(a) }
        }
        state.notice?.let { n ->
            Banner(n, Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = Palette.accent, icon = Icons.Check, action = if (state.canUndo) stringResource(Res.string.undo) else null, actionIcon = Icons.Undo, onAction = { model.undo(); model.clearNotice() })
            LaunchedEffect(n) { kotlinx.coroutines.delay(5000); model.clearNotice() }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Column(Modifier.align(Alignment.CenterStart)) {
                ReplayTimecode(replay, playhead, if (replay.running) shownTotal else total, Modifier)
                // Clips too short to carry their number on the timeline are still named here, under the playhead.
                val number = if (replay.running) 0 else TimelineOps.clipNumberAt(p, playhead)
                if (number > 0) Text(stringResource(Res.string.clip_number, number), style = Type.caption)
            }
            // The diamond stays within reach while a picture or a text is selected on the timeline (its panel has its own).
            if (keyframes != null && !sheet.isPanel() && !replay.running) KeyframeControls(keyframes, model, seek, Modifier.align(Alignment.CenterEnd))
            PressScale({ if (playing) player.pause() else { scrubbing = false; if (playhead >= total) player.seekTo(0); player.play() } }, Modifier.align(Alignment.Center)) { m ->
                Box(m.size(48.dp).clip(CircleShape).background(Palette.surfaceRaised), contentAlignment = Alignment.Center) {
                    AnimatedContent(playing, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "play") { pl ->
                        Icon(if (pl) Icons.Pause else Icons.Play, stringResource(if (pl) Res.string.pause else Res.string.play), tint = Palette.text, modifier = Modifier.size(22.dp))
                    }
                }
            }
        }
    }

    // Under the preview: the timeline and its tools, or a tool panel in their place.
    val workArea: @Composable (Modifier, Dp) -> Unit = { modifier, panelMax ->
        AnimatedContent(
            sheet.isPanel(), modifier,
            transitionSpec = { (fadeIn(tween(Motion.MEDIUM)) + slideInVertically { it / 3 }) togetherWith fadeOut(tween(Motion.SHORT)) },
            contentAlignment = Alignment.BottomCenter, label = "work",
        ) { panel ->
            if (panel) CompositionLocalProvider(LocalCropFrameSlot provides cropFrame) {
                ToolPanel(
                    sheet = sheet, onCancel = { closePanel(keep = false) }, onDone = { closePanel(keep = true) },
                    app = app, model = model, project = p, clip = selectedClip, overlay = selectedOverlay, sound = selectedSound,
                    text = selectedText ?: selectedCaption ?: TimelineOps.textItems(p).lastOrNull(), flipAvailable = ToolKind.FlipH in tools,
                    transitionClip = transitionClip?.let { id -> TimelineOps.clips(p).firstOrNull { it.id == id } },
                    keyframes = keyframes, onSeek = seek, playheadUs = playhead, sticker = selectedSticker, fx = selectedFx,
                    onCompare = { comparing = it }, subjectPicker = subjectPicker,
                    modifier = Modifier.padding(top = 8.dp).heightIn(max = panelMax),
                )
            } else Column {
                Timeline(holding ?: p, playhead, state.selectedId, images, uploads, assetStates, actions, stringResource(Res.string.timeline_add_music), Modifier.padding(top = 8.dp), replay,
                    liveTake = voice.live, working = state.tool)
                AnimatedContent(
                    voiceOver,
                    transitionSpec = { (slideInVertically { it / 2 } + fadeIn(tween(Motion.MEDIUM))) togetherWith (slideOutVertically { it / 2 } + fadeOut(tween(Motion.SHORT))) },
                    label = "voiceOver",
                ) { recording ->
                    if (recording) VoiceOverBar(voice, app, onClose = { voiceOver = false })
                    else ToolRow(app, model, p, playhead, selectedClip, selectedText, selectedCaption, selectedMusic, selectedOverlay, selectedSound, selectedSticker, selectedFx, tools, defaultText,
                        open = { s -> open(s) }, transitionFor = { transitionClip = it }, voiceOver = { model.select(null); voiceOver = true },
                        audioTools = audioTools, onAudioTools = { audioTools = it },
                        deleteClip = { id ->
                            // The playhead moves with the edit itself, so the timeline never shows one without the other.
                            val to = TimelineOps.playheadAfterDelete(model.project, id, playhead)
                            player.pause()
                            playhead = to
                            pendingSeek = to
                            model.edit { TimelineOps.delete(it, id) }
                        })
                }
            }
        }
    }

    // The orientation is read without the keyboard: an open keyboard leaves a portrait window wider than tall, and
    // switching layouts then would take the focused field out of composition and close the keyboard again.
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.exclude(WindowInsets.ime))) {
        val landscape = maxWidth > maxHeight
        BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
            val width = maxWidth
            val height = maxHeight
            Column(Modifier.fillMaxSize()) {
                TopBar(app, model, p, state, tr, onClose, onExport = { open(Sheet.Export) })
                if (landscape) {
                    // Side by side, so neither the picture nor the timeline is squashed into a strip.
                    Row(Modifier.fillMaxWidth().weight(1f)) {
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            previewArea(Modifier.fillMaxWidth().weight(1f))
                            statusAndTransport()
                        }
                        workArea(Modifier.width(width * 0.55f).fillMaxHeight(), height)
                    }
                } else {
                    previewArea(Modifier.fillMaxWidth().weight(1f))
                    statusAndTransport()
                    workArea(Modifier.fillMaxWidth(), height * 0.5f)
                }
            }
        }
    }

    // A text just added gets selected so the panel edits it.
    LaunchedEffect(sheet) {
        if (sheet == Sheet.Text && selectedText == null) TimelineOps.textItems(p).lastOrNull()?.let { model.select(it.id) }
    }

    EditorModalSheets(sheet = sheet, onDismiss = { sheet = Sheet.None; model.dismissExport() }, app = app, model = model, export = export)
}

/** Stabilize and Remove background for a video clip or overlay, lit when the item carries that fix. */
@Composable
private fun FixTools(p: Project, itemId: String, video: Boolean, tools: Set<ToolKind>, open: (Sheet) -> Unit) {
    if (!video) return
    val fix = app.clapchat.shared.model.PictureFixes.fixOf(p, itemId)
    if (ToolKind.Stabilize in tools) ToolButton(Icons.Stabilize, stringResource(Res.string.tool_stabilize), { open(Sheet.Stabilize) },
        active = fix.stabilize != app.clapchat.shared.model.StabilizeLevel.Off)
    if (ToolKind.RemoveBackground in tools) ToolButton(Icons.RemoveBackground, stringResource(Res.string.tool_remove_bg), { open(Sheet.RemoveBackground) },
        active = fix.backdrop != app.clapchat.shared.model.Backdrop.Original)
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun TopBar(app: AppModel, model: EditorModel, p: Project, state: app.clapchat.app.EditorState, tr: Transitions, onClose: () -> Unit, onExport: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(Icons.Back, stringResource(Res.string.back), onClose)
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            with(tr.shared) {
                Text(p.name, style = Type.heading, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).sharedBounds(rememberSharedContentState("title-${p.id}"), tr.visibility))
            }
            Spacer(Modifier.width(6.dp))
            SaveMark(state.save)
        }
        IconButton(Icons.Undo, stringResource(Res.string.undo), model::undo, enabled = state.canUndo)
        IconButton(Icons.Redo, stringResource(Res.string.redo), model::redo, enabled = state.canRedo)
        Spacer(Modifier.width(4.dp))
        PrimaryButton(stringResource(Res.string.export), onExport, enabled = TimelineOps.clips(p).isNotEmpty(), icon = Icons.Export)
        Spacer(Modifier.width(8.dp))
    }
}

/** Save state by shape, not words: a cloud with a check, an arrow while saving, struck through when offline. */
@Composable
private fun SaveMark(save: SaveState) {
    AnimatedContent(save, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "save") { s ->
        val (icon, label, tint) = when (s) {
            SaveState.Saved -> Triple(Icons.Saved, Res.string.saved, Palette.textSecondary)
            SaveState.Saving -> Triple(Icons.Saving, Res.string.saving, Palette.accent)
            SaveState.Offline -> Triple(Icons.Offline, Res.string.offline, Palette.warning)
        }
        Icon(icon, stringResource(label), tint = tint, modifier = Modifier.size(20.dp))
    }
}

/** What applies to the selection, or to the whole project; with a selection a leading arrow goes back to the project tools. */
@Composable
private fun ToolRow(
    app: AppModel, model: EditorModel, p: Project, playhead: Long,
    selectedClip: app.clapchat.shared.model.Clip?, selectedText: TextItem?, selectedCaption: TextItem?,
    selectedMusic: app.clapchat.shared.model.AudioItem?, selectedOverlay: app.clapchat.shared.model.OverlayItem?,
    selectedSound: app.clapchat.shared.model.AudioItem?,
    selectedSticker: app.clapchat.shared.model.StickerItem?, selectedFx: app.clapchat.shared.model.VideoFxItem?,
    tools: Set<ToolKind>, defaultText: String, open: (Sheet) -> Unit, transitionFor: (String) -> Unit, voiceOver: () -> Unit,
    audioTools: Boolean = false, onAudioTools: (Boolean) -> Unit = {},
    deleteClip: (String) -> Unit,
) {
    AnimatedContent(
        targetState = when { selectedClip != null -> 1; selectedText != null || selectedCaption != null -> 2; selectedMusic != null -> 3; selectedOverlay != null -> 4; selectedSound != null -> 5; selectedSticker != null -> 7; selectedFx != null -> 8; audioTools -> 6; else -> 0 },
        transitionSpec = { (slideInVertically { it / 2 } + fadeIn()) togetherWith (slideOutVertically { it / 2 } + fadeOut()) },
        label = "tools",
    ) { kind ->
        Row(Modifier.fillMaxWidth().testTag(TestTags.TOOLS).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            if (kind != 0) BackToTools { if (kind == 6) onAudioTools(false) else model.select(null) }
            when (kind) {
                1 -> selectedClip?.let { c ->
                    ToolButton(Icons.Split, stringResource(Res.string.tool_split), { model.edit { TimelineOps.split(it, playhead) } })
                    ToolButton(Icons.Speed, stringResource(Res.string.tool_speed), { open(Sheet.Speed) })
                    ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { deleteClip(c.id) })
                    ToolButton(Icons.Duplicate, stringResource(Res.string.tool_duplicate), { model.edit { TimelineOps.duplicate(it, c.id) } })
                    ToolButton(if (c.muted) Icons.Mute else Icons.Volume, stringResource(Res.string.tool_volume), { open(Sheet.Volume) })
                    if (model.mediaKind(c.assetId) == MediaKind.Video) ToolButton(Icons.ExtractAudio, stringResource(Res.string.tool_extract_audio), { model.extractAudio(c.id) },
                        enabled = TimelineOps.canExtractAudio(p, c.id))
                    ToolButton(Icons.Transition, stringResource(Res.string.tool_transition), { transitionFor(c.id); open(Sheet.Transition) },
                        enabled = TimelineOps.clips(p).lastOrNull()?.id != c.id)
                    ToolButton(Icons.Adjust, stringResource(Res.string.tool_adjust), { open(Sheet.Adjust) })
                    ToolButton(Icons.Effects, stringResource(Res.string.tool_effects), { open(Sheet.Effects) })
                    ToolButton(Icons.Crop, stringResource(Res.string.tool_crop), { open(Sheet.Crop) })
                    KeyframeTool(p, c.id, playhead) { open(Sheet.Keyframe) }
                    val video = model.mediaKind(c.assetId) == MediaKind.Video
                    if (ToolKind.Reverse in tools && video) ToolButton(Icons.Reverse, stringResource(Res.string.tool_reverse), { model.runTool(ToolRequest(ToolKind.Reverse, clipId = c.id)) })
                    if (ToolKind.Freeze in tools && video) ToolButton(Icons.Freeze, stringResource(Res.string.tool_freeze), { model.runTool(ToolRequest(ToolKind.Freeze, clipId = c.id, atUs = playhead)) })
                    if (ToolKind.SlowMotion in tools && video) ToolButton(Icons.SlowMo, stringResource(Res.string.tool_slowmo), { open(Sheet.SlowMotion) })
                    if (ToolKind.Denoise in tools && video) ToolButton(Icons.Denoise, stringResource(Res.string.tool_denoise), { model.runTool(ToolRequest(ToolKind.Denoise, clipId = c.id)) })
                    if (ToolKind.Reframe in tools && video) ToolButton(Icons.Reframe, stringResource(Res.string.tool_reframe), { model.runTool(ToolRequest(ToolKind.Reframe, clipId = c.id)) })
                    FixTools(p, c.id, video, tools, open)
                }
                4 -> selectedOverlay?.let { o ->
                    ToolButton(Icons.Adjust, stringResource(Res.string.tool_adjust), { open(Sheet.Adjust) })
                    ToolButton(Icons.Crop, stringResource(Res.string.tool_crop), { open(Sheet.Crop) })
                    KeyframeTool(p, o.id, playhead) { open(Sheet.Keyframe) }
                    if (model.mediaKind(o.assetId) == MediaKind.Video) ToolButton(if (o.muted) Icons.Mute else Icons.Volume, stringResource(Res.string.tool_volume), { open(Sheet.Volume) })
                    FixTools(p, o.id, model.mediaKind(o.assetId) == MediaKind.Video, tools, open)
                    ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, o.id) } })
                }
                2 -> (selectedText ?: selectedCaption)?.let { t ->
                    ToolButton(Icons.Text, stringResource(Res.string.tool_edit), { open(Sheet.Text) })
                    if (selectedCaption != null) ToolButton(Icons.Captions, stringResource(Res.string.tool_captions), { open(Sheet.Captions) })
                    KeyframeTool(p, t.id, playhead) { open(Sheet.Keyframe) }
                    ToolButton(Icons.Duplicate, stringResource(Res.string.tool_duplicate), { model.edit { pr -> TimelineOps.addText(pr, t.text, t.startUs + t.durationUs) } })
                    ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, t.id) } })
                }
                7 -> selectedSticker?.let { st ->
                    ToolButton(Icons.Animate, stringResource(Res.string.tool_animate), { open(Sheet.StickerMotion) },
                        active = st.motionIn != StickerMotion.None || st.motionOut != StickerMotion.None)
                    KeyframeTool(p, st.id, playhead) { open(Sheet.Keyframe) }
                    ToolButton(Icons.Sticker, stringResource(Res.string.tool_stickers), { model.select(null); open(Sheet.Stickers) })
                    ToolButton(Icons.Duplicate, stringResource(Res.string.tool_duplicate), { model.edit { TimelineOps.duplicate(it, st.id) } })
                    ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, st.id) } })
                }
                8 -> selectedFx?.let { f ->
                    ToolButton(fxIcon(f.kind), stringResource(Res.string.tool_effects), { open(Sheet.Effects) })
                    ToolButton(Icons.Duplicate, stringResource(Res.string.tool_duplicate), { model.edit { TimelineOps.duplicate(it, f.id) } })
                    ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, f.id) } })
                }
                5 -> selectedSound?.let { s ->
                    ToolButton(Icons.Split, stringResource(Res.string.tool_split), { model.edit { TimelineOps.splitSound(it, s.id, playhead) } },
                        enabled = playhead - s.startUs >= Limits.MIN_CLIP_US && s.startUs + s.durationUs - playhead >= Limits.MIN_CLIP_US)
                    ToolButton(if (s.muted) Icons.Mute else Icons.Volume, stringResource(Res.string.tool_volume), { open(Sheet.Volume) })
                    ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, s.id) } })
                }
                6 -> {
                    // Extract works on the clip under the playhead, the one the preview shows.
                    val under = TimelineOps.clipAt(p, playhead)?.first
                    ToolButton(Icons.Music, stringResource(Res.string.tool_music), { open(Sheet.MusicLibrary) }, enabled = TimelineOps.clips(p).isNotEmpty())
                    ToolButton(Icons.SoundEffect, stringResource(Res.string.tool_sound_effects), { open(Sheet.SoundEffects) }, enabled = TimelineOps.clips(p).isNotEmpty())
                    ToolButton(Icons.VoiceOver, stringResource(Res.string.tool_voice_over), voiceOver, enabled = TimelineOps.clips(p).isNotEmpty() && app.platform.voice != null)
                    ToolButton(Icons.ExtractAudio, stringResource(Res.string.tool_extract_audio), { under?.let { model.extractAudio(it.id) } },
                        enabled = under != null && TimelineOps.canExtractAudio(p, under.id))
                }
                3 -> selectedMusic?.let { m ->
                    ToolButton(if (m.muted) Icons.Mute else Icons.Volume, stringResource(Res.string.tool_volume), { open(Sheet.Music) })
                    ToolButton(Icons.Music, stringResource(Res.string.music_replace), { pickMusic(app, model) })
                    ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, m.id) } })
                }
                else -> {
                    ToolButton(Icons.Agent, stringResource(Res.string.tool_chat), { open(Sheet.Chat) })
                    ToolButton(Icons.Plus, stringResource(Res.string.add_media), {
                        app.platform.pickMedia(setOf(MediaKind.Video, MediaKind.Image)) { model.addMedia(it, TimelineOps.clipAt(p, playhead)?.first?.id) }
                    })
                    if (app.info.collectAsState().value?.originals == true) ToolButton(Icons.Originals, stringResource(Res.string.originals_tool), { open(Sheet.Originals) })
                    ToolButton(Icons.Audio, stringResource(Res.string.tool_audio), { onAudioTools(true) })
                    ToolButton(Icons.Text, stringResource(Res.string.tool_text), { model.edit { pr -> TimelineOps.addText(pr, defaultText, playhead) }; open(Sheet.Text) },
                        enabled = TimelineOps.clips(p).isNotEmpty())
                    ToolButton(Icons.Sticker, stringResource(Res.string.tool_stickers), { open(Sheet.Stickers) }, enabled = TimelineOps.clips(p).isNotEmpty())
                    ToolButton(Icons.Effects, stringResource(Res.string.tool_effects), { open(Sheet.Effects) }, enabled = TimelineOps.clips(p).isNotEmpty())
                    ToolButton(Icons.Overlay, stringResource(Res.string.tool_overlay), {
                        app.platform.pickMedia(setOf(MediaKind.Video, MediaKind.Image)) { list -> list.firstOrNull()?.let { model.addOverlay(it, playhead) } }
                    }, enabled = TimelineOps.clips(p).isNotEmpty())
                    if (ToolKind.Captions in tools) ToolButton(Icons.Captions, stringResource(Res.string.tool_captions), { open(Sheet.Captions) }, enabled = TimelineOps.clips(p).isNotEmpty())
                    if (ToolKind.CutSilences in tools) ToolButton(Icons.Silence, stringResource(Res.string.tool_silences), { open(Sheet.Silences) }, enabled = TimelineOps.clips(p).isNotEmpty())
                    ToolButton(Icons.Format, stringResource(Res.string.tool_format), { open(Sheet.Format) })
                }
            }
        }
    }
}

/** Opens the keyframe panel; lit while the playhead is on one of the item's diamonds. */
@Composable
private fun KeyframeTool(p: Project, itemId: String, playhead: Long, onClick: () -> Unit) {
    val on = keyframeTarget(p, itemId, playhead)?.current != null
    ToolButton(if (on) Icons.KeyframeOn else Icons.Keyframe, stringResource(Res.string.tool_keyframe), onClick, active = on)
}

/** The way out of the selection's tools: a round chevron, 48 dp to touch. */
@Composable
private fun BackToTools(onClick: () -> Unit) {
    PressScale(onClick) { m ->
        Box(m.size(48.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(Palette.surfaceRaised), contentAlignment = Alignment.Center) {
                Icon(Icons.Back, stringResource(Res.string.tools_back), tint = Palette.text, modifier = Modifier.size(20.dp))
            }
        }
    }
}

private fun pickMusic(app: AppModel, model: EditorModel) {
    app.platform.pickMedia(setOf(MediaKind.Audio)) { list -> list.firstOrNull()?.let { model.addMedia(listOf(it), null) } }
}

/** A crossfade is not here: the preview mixes the two pictures themselves ([CutStills]). */
private fun transitionEffect(p: Project, at: Long): Fx {
    var t = 0L
    val clips = TimelineOps.clips(p)
    for ((i, c) in clips.withIndex()) {
        t += c.durationUs
        val tr = c.transitionOut ?: continue
        if (i == clips.lastIndex) break
        val half = tr.durationUs / 2
        val d = at - t
        if (abs(d) < half) {
            val k = 1f - abs(d).toFloat() / half // 0 at the edges of the window, 1 at the cut
            return when (tr.kind) {
                TransitionKind.Zoom -> Fx(scale = 1f + 0.25f * k)
                TransitionKind.Slide -> Fx(shift = if (d < 0) -0.25f * k else 0.25f * k)
                TransitionKind.Crossfade, TransitionKind.Cut -> Fx()
            }
        }
    }
    return Fx()
}

/** "#RRGGBB" or "#RRGGBBAA", the model's order (and CSS's), not Android's ARGB. */
fun parseColor(hex: String): Color = runCatching {
    val v = hex.removePrefix("#").toLong(16)
    if (hex.length <= 7) Color(0xFF000000 or v) else Color(((v and 0xFF) shl 24) or (v ushr 8))
}.getOrDefault(Color.White)


/** Playhead and length; during a replay the length counts to the new one with the track (§2.2). */
@Composable
private fun ReplayTimecode(replay: AgentReplayState, playhead: Long, total: Long, modifier: Modifier) {
    val plan = replay.plan
    // Formatted inside derivedStateOf: the text recomposes when a tenth changes, not on every replay frame.
    val length by remember(plan, total) { derivedStateOf { formatTime(if (plan != null) plan.totalAt(replay.time.floatValue) else total) } }
    Text("${formatTime(playhead)} / $length", style = Type.timecode, modifier = modifier)
}

/** How long an agent turn's summary chip stays (docs/AGENT-VISUALS.md §2.1). */
private const val AGENT_CHIP_MS = 4_000L
