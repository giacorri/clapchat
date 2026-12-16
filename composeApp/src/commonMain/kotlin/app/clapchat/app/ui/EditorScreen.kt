package app.clapchat.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.EditorModel
import app.clapchat.app.ExportUi
import app.clapchat.app.MediaSource
import app.clapchat.app.SaveState
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.app.plain
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.TransitionKind
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import kotlin.math.roundToInt

enum class Sheet { None, Speed, Volume, Text, Music, Transition, Format, Export, Chat, Adjust, Crop, Captions, Silences, SlowMotion }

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
    val model = remember(initial.id) { EditorModel(app, initial) }
    val player = remember { app.platform.createPlayer() }
    DisposableEffect(model) { onDispose { model.close(); player.release() } }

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
    val total = TimelineOps.totalDurationUs(p)

    if (playing && !scrubbing) playhead = position.coerceAtMost(total)

    // Preview sources: the server's proxy when ready, the phone's own file until then.
    val assetStates = assets.mapValues { it.value.state }
    LaunchedEffect(p, assetStates) {
        val local = app.localMedia()
        player.setTimeline(p) { id ->
            val ready = assetStates[id] == AssetState.Ready
            val kind = TimelineOps.asset(p, id)?.kind
            when {
                ready -> MediaSource(app.proxyUrl(id)!!, app.authHeaders(), isImage = kind == MediaKind.Image)
                local[id] != null -> MediaSource(local[id]!!, isImage = kind == MediaKind.Image)
                else -> null
            }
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
    LaunchedEffect(Unit) { if (pickOnOpen) app.platform.pickMedia(setOf(MediaKind.Video, MediaKind.Image)) { model.addMedia(it, null) } }

    val selectedClip = TimelineOps.clips(p).firstOrNull { it.id == state.selectedId }
    val selectedText = TimelineOps.textItems(p).firstOrNull { it.id == state.selectedId }
    val selectedMusic = TimelineOps.music(p)?.takeIf { it.id == state.selectedId }
    val selectedOverlay = TimelineOps.overlays(p).firstOrNull { it.id == state.selectedId }
    val selectedCaption = TimelineOps.captions(p).firstOrNull { it.id == state.selectedId }
    val info by app.info.collectAsState()
    // Server tools show only when this server can run them.
    val tools = info?.tools?.toSet() ?: emptySet()

    val actions = remember(model) {
        object : TimelineActions {
            override fun scrub(us: Long) { playhead = us; player.seekTo(us) }
            override fun scrubStart() { scrubbing = true; player.pause() }
            override fun scrubEnd() { scrubbing = false }
            override fun select(id: String?) = model.select(id)
            override fun trim(clipId: String, sourceInUs: Long, sourceOutUs: Long) = model.edit("trim:$clipId") { TimelineOps.trimClip(it, clipId, sourceInUs, sourceOutUs) }
            override fun moveText(textId: String, startUs: Long, durationUs: Long) = model.edit("text-time:$textId") { pr -> TimelineOps.updateText(pr, textId) { it.copy(startUs = startUs, durationUs = durationUs) } }
            override fun moveOverlay(overlayId: String, startUs: Long, durationUs: Long) = model.edit("overlay-time:$overlayId") { pr ->
                val o = TimelineOps.overlays(pr).firstOrNull { it.id == overlayId } ?: return@edit pr
                TimelineOps.placeOverlay(pr, overlayId, startUs, o.sourceInUs, o.sourceInUs + durationUs)
            }
            override fun gestureEnd() { scrubbing = false; model.endGesture() }
            override fun move(from: Int, to: Int) = model.edit { TimelineOps.moveClip(it, from, to) }
            override fun transitionTap(clipId: String) { transitionClip = clipId; sheet = Sheet.Transition }
        }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        // --- top bar
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(Icons.Back, stringResource(Res.string.back), onClose)
            Column(Modifier.weight(1f)) {
                with(tr.shared) {
                    Text(p.name, style = Type.heading, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.sharedBounds(rememberSharedContentState("title-${p.id}"), tr.visibility))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val reach by app.reach.collectAsState()
                    ConnectionDot(reach)
                    Spacer(Modifier.width(8.dp))
                    AnimatedContent(state.save, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "save") { s ->
                        Text(
                            stringResource(when (s) { SaveState.Saved -> Res.string.saved; SaveState.Saving -> Res.string.saving; SaveState.Offline -> Res.string.offline }),
                            style = Type.caption.copy(color = if (s == SaveState.Offline) Palette.warning else Palette.textSecondary),
                        )
                    }
                }
            }
            IconButton(Icons.Undo, stringResource(Res.string.undo), model::undo, enabled = state.canUndo)
            IconButton(Icons.Redo, stringResource(Res.string.redo), model::redo, enabled = state.canRedo)
            Spacer(Modifier.width(4.dp))
            PrimaryButton(stringResource(Res.string.export), { sheet = Sheet.Export }, enabled = TimelineOps.clips(p).isNotEmpty())
            Spacer(Modifier.width(8.dp))
        }

        // --- preview
        Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            val ratio = p.format.ratioWidth.toFloat() / p.format.ratioHeight
            val animatedRatio by animateFloatAsState(ratio, Motion.bouncy(), label = "ratio")
            with(tr.shared) {
                BoxWithConstraints(
                    Modifier.sharedBounds(rememberSharedContentState("cover-${p.id}"), tr.visibility)
                        .aspectRatio(animatedRatio, matchHeightConstraintsFirst = true).clip(RoundedCornerShape(16.dp)).background(Color.Black),
                ) {
                    PreviewStage(
                        p, playhead, state.selectedId, player, images, transitionEffect(p, playhead),
                        onTransform = { id, localUs, change -> model.editTransform(id, localUs, change) },
                        onGestureEnd = { model.endGesture() },
                        onTextMove = { id, x, y -> model.edit("text-pos:$id") { pr -> TimelineOps.updateText(pr, id) { it.copy(transform = it.transform.copy(x = x, y = y)) } } },
                    )
                    if (TimelineOps.clips(p).isEmpty()) {
                        Text(stringResource(Res.string.empty_timeline), style = Type.caption, textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                    }
                }
            }
        }
        state.tool?.let { t ->
            // A server tool at work: a thin progress line, the editor stays usable.
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text(t.message, style = Type.caption)
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { t.progress.toFloat().coerceIn(0.02f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp), color = Palette.accent, trackColor = Palette.border,
                )
            }
        }
        state.notice?.let { n ->
            Banner(n, Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = Palette.accent, icon = Icons.Check, action = stringResource(Res.string.undo), onAction = { model.undo(); model.clearNotice() })
            LaunchedEffect(n) { kotlinx.coroutines.delay(5000); model.clearNotice() }
        }

        // --- transport
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text("${formatTime(playhead)} / ${formatTime(total)}", style = Type.timecode, modifier = Modifier.align(Alignment.CenterStart))
            PressScale({ if (playing) player.pause() else { if (playhead >= total) player.seekTo(0); player.play() } }, Modifier.align(Alignment.Center)) { m ->
                Box(m.size(44.dp).clip(CircleShape).background(Palette.surfaceRaised), contentAlignment = Alignment.Center) {
                    AnimatedContent(playing, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "play") { pl ->
                        Icon(if (pl) Icons.Pause else Icons.Play, stringResource(if (pl) Res.string.pause else Res.string.play), tint = Palette.text, modifier = Modifier.size(22.dp))
                    }
                }
            }
        }

        Timeline(p, playhead, state.selectedId, images, uploads, assetStates, actions, Modifier.padding(top = 8.dp))

        // --- tools: what applies to the selection, or to the whole project
        AnimatedContent(
            targetState = when { selectedClip != null -> 1; selectedText != null || selectedCaption != null -> 2; selectedMusic != null -> 3; selectedOverlay != null -> 4; else -> 0 },
            transitionSpec = { (slideInVertically { it / 2 } + fadeIn()) togetherWith (slideOutVertically { it / 2 } + fadeOut()) },
            label = "tools",
        ) { kind ->
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                when (kind) {
                    1 -> selectedClip?.let { c ->
                        ToolButton(Icons.Split, stringResource(Res.string.tool_split), { model.edit { TimelineOps.split(it, playhead) } })
                        ToolButton(Icons.Speed, stringResource(Res.string.tool_speed), { sheet = Sheet.Speed })
                        ToolButton(if (c.muted) Icons.Mute else Icons.Volume, stringResource(Res.string.tool_volume), { sheet = Sheet.Volume })
                        ToolButton(Icons.Transition, stringResource(Res.string.tool_transition), { transitionClip = c.id; sheet = Sheet.Transition },
                            enabled = TimelineOps.clips(p).lastOrNull()?.id != c.id)
                        ToolButton(Icons.Adjust, stringResource(Res.string.tool_adjust), { sheet = Sheet.Adjust })
                        ToolButton(Icons.Crop, stringResource(Res.string.tool_crop), { sheet = Sheet.Crop })
                        val local = (TimelineOps.clipAt(p, playhead)?.takeIf { it.first.id == c.id }?.second) ?: 0L
                        ToolButton(Icons.Keyframe, stringResource(Res.string.tool_keyframe), { model.toggleKeyframe(c.id, local) },
                            active = c.keyframes.any { k -> k.keyframes.any { kotlin.math.abs(it.atUs - local) < TimelineOps.KEYFRAME_SNAP_US } })
                        val video = model.mediaKind(c.assetId) == MediaKind.Video
                        if (ToolKind.Reverse in tools && video) ToolButton(Icons.Reverse, stringResource(Res.string.tool_reverse), { model.runTool(ToolRequest(ToolKind.Reverse, clipId = c.id)) })
                        if (ToolKind.Freeze in tools && video) ToolButton(Icons.Freeze, stringResource(Res.string.tool_freeze), { model.runTool(ToolRequest(ToolKind.Freeze, clipId = c.id, atUs = playhead)) })
                        if (ToolKind.SlowMotion in tools && video) ToolButton(Icons.SlowMo, stringResource(Res.string.tool_slowmo), { sheet = Sheet.SlowMotion })
                        if (ToolKind.Denoise in tools && video) ToolButton(Icons.Denoise, stringResource(Res.string.tool_denoise), { model.runTool(ToolRequest(ToolKind.Denoise, clipId = c.id)) })
                        if (ToolKind.Reframe in tools && video) ToolButton(Icons.Reframe, stringResource(Res.string.tool_reframe), { model.runTool(ToolRequest(ToolKind.Reframe, clipId = c.id)) })
                        ToolButton(Icons.Duplicate, stringResource(Res.string.tool_duplicate), { model.edit { TimelineOps.duplicate(it, c.id) } })
                        ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, c.id) } })
                    }
                    4 -> selectedOverlay?.let { o ->
                        ToolButton(Icons.Adjust, stringResource(Res.string.tool_adjust), { sheet = Sheet.Adjust })
                        ToolButton(Icons.Crop, stringResource(Res.string.tool_crop), { sheet = Sheet.Crop })
                        ToolButton(Icons.Keyframe, stringResource(Res.string.tool_keyframe), { model.toggleKeyframe(o.id, playhead - o.startUs) })
                        if (model.mediaKind(o.assetId) == MediaKind.Video) ToolButton(if (o.muted) Icons.Mute else Icons.Volume, stringResource(Res.string.tool_volume), { sheet = Sheet.Volume })
                        ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, o.id) } })
                    }
                    2 -> (selectedText ?: selectedCaption)?.let { t ->
                        ToolButton(Icons.Text, stringResource(Res.string.tool_edit), { sheet = Sheet.Text })
                        if (selectedCaption != null) ToolButton(Icons.Captions, stringResource(Res.string.tool_captions), { sheet = Sheet.Captions })
                        ToolButton(Icons.Keyframe, stringResource(Res.string.tool_keyframe), { model.toggleKeyframe(t.id, playhead - t.startUs) })
                        ToolButton(Icons.Duplicate, stringResource(Res.string.tool_duplicate), { model.edit { pr -> TimelineOps.addText(pr, t.text, t.startUs + t.durationUs) } })
                        ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, t.id) } })
                    }
                    3 -> selectedMusic?.let { m ->
                        ToolButton(if (m.muted) Icons.Mute else Icons.Volume, stringResource(Res.string.tool_volume), { sheet = Sheet.Music })
                        ToolButton(Icons.Music, stringResource(Res.string.music_replace), { pickMusic(app, model) })
                        ToolButton(Icons.Delete, stringResource(Res.string.tool_delete), { model.edit { TimelineOps.delete(it, m.id) } })
                    }
                    else -> {
                        ToolButton(Icons.Plus, stringResource(Res.string.add_media), {
                            app.platform.pickMedia(setOf(MediaKind.Video, MediaKind.Image)) { model.addMedia(it, TimelineOps.clipAt(p, playhead)?.first?.id) }
                        })
                        ToolButton(Icons.Text, stringResource(Res.string.tool_text), { model.edit { pr -> TimelineOps.addText(pr, defaultText, playhead) }; sheet = Sheet.Text },
                            enabled = TimelineOps.clips(p).isNotEmpty())
                        ToolButton(Icons.Overlay, stringResource(Res.string.tool_overlay), {
                            app.platform.pickMedia(setOf(MediaKind.Video, MediaKind.Image)) { list -> list.firstOrNull()?.let { model.addOverlay(it, playhead) } }
                        }, enabled = TimelineOps.clips(p).isNotEmpty())
                        ToolButton(Icons.Music, stringResource(Res.string.tool_music), { if (TimelineOps.music(p) == null) pickMusic(app, model) else sheet = Sheet.Music })
                        if (ToolKind.Captions in tools) ToolButton(Icons.Captions, stringResource(Res.string.tool_captions), { sheet = Sheet.Captions }, enabled = TimelineOps.clips(p).isNotEmpty())
                        if (ToolKind.CutSilences in tools) ToolButton(Icons.Silence, stringResource(Res.string.tool_silences), { sheet = Sheet.Silences }, enabled = TimelineOps.clips(p).isNotEmpty())
                        ToolButton(Icons.Format, stringResource(Res.string.tool_format), { sheet = Sheet.Format })
                        ToolButton(Icons.Chat, stringResource(Res.string.tool_chat), { sheet = Sheet.Chat })
                    }
                }
            }
        }
    }

    // A text just added gets selected so the sheet edits it.
    LaunchedEffect(sheet) {
        if (sheet == Sheet.Text && selectedText == null) TimelineOps.textItems(p).lastOrNull()?.let { model.select(it.id) }
    }

    EditorSheets(
        sheet = sheet, onDismiss = { sheet = Sheet.None; model.endGesture(); model.dismissExport() },
        app = app, model = model, project = p, clip = selectedClip, overlay = selectedOverlay,
        text = selectedText ?: selectedCaption ?: TimelineOps.textItems(p).lastOrNull(), flipAvailable = ToolKind.FlipH in tools,
        transitionClip = transitionClip?.let { id -> TimelineOps.clips(p).firstOrNull { it.id == id } }, export = export,
    )
}

private fun pickMusic(app: AppModel, model: EditorModel) {
    app.platform.pickMedia(setOf(MediaKind.Audio)) { list -> list.firstOrNull()?.let { model.addMedia(listOf(it), null) } }
}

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
                TransitionKind.Crossfade -> Fx(alpha = 1f - 0.6f * k)
                TransitionKind.Zoom -> Fx(scale = 1f + 0.25f * k)
                TransitionKind.Slide -> Fx(shift = if (d < 0) -0.25f * k else 0.25f * k)
                TransitionKind.Cut -> Fx()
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

