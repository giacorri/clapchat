package app.clapchat.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.EditorModel
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.app.plain
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.StickerInfo
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.StickerItem
import app.clapchat.shared.model.StickerMotion
import app.clapchat.shared.model.StickerMotions
import app.clapchat.shared.model.TimelineOps
import androidx.compose.ui.semantics.selected
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

private sealed interface StickerState {
    data object Loading : StickerState
    data class Ready(val items: List<StickerInfo>) : StickerState
    data class Failed(val message: String) : StickerState
}

/** The families in the order the panel shows them, each with its drawn icon and name. */
private val FAMILIES: List<Triple<String, ImageVector, org.jetbrains.compose.resources.StringResource>> = listOf(
    Triple("faces", Icons.StickerFaces, Res.string.stickers_faces),
    Triple("reactions", Icons.StickerReactions, Res.string.stickers_reactions),
    Triple("labels", Icons.StickerLabels, Res.string.stickers_labels),
    Triple("arrows", Icons.StickerArrows, Res.string.stickers_arrows),
    Triple("shapes", Icons.StickerShapes, Res.string.stickers_shapes),
    Triple("frames", Icons.StickerFrames, Res.string.stickers_frames),
)

/** The panel's Recent family: not a server category. */
private const val RECENT = "recent"

/**
 * Stickers: our own drawings in families (Recent first once something was used), a search over names and tags, and a
 * picture from the phone. A tap adds the sticker at the playhead, selected so it can be placed on the preview at once;
 * the panel stays for the next one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StickerPanel(app: AppModel, model: EditorModel, playheadUs: Long) {
    var attempt by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf<StickerState>(app.stickers?.let { StickerState.Ready(it) } ?: StickerState.Loading) }
    LaunchedEffect(attempt) {
        val c = app.client() ?: run { if (app.stickers == null) state = StickerState.Failed(""); return@LaunchedEffect }
        runCatching { c.stickers() }
            .onSuccess { app.stickers = it; state = StickerState.Ready(it) }
            .onFailure { e -> if (app.stickers == null) state = StickerState.Failed(e.plain()) }
    }
    var recent by remember { mutableStateOf(app.recentStickers) }
    var family by remember { mutableStateOf(app.stickerCategory ?: if (recent.isNotEmpty()) RECENT else FAMILIES.first().first) }
    var query by remember { mutableStateOf("") }
    var added by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    LaunchedEffect(added) { if (added != null) { delay(900); added = null } }

    SearchBox(query, { query = it }, onDone = { focus.clearFocus() })
    Spacer(Modifier.height(10.dp))
    failure?.let { Banner(it, color = Palette.danger); Spacer(Modifier.height(8.dp)) }
    when (val s = state) {
        StickerState.Loading -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            repeat(10) { Skeleton(Modifier.size(TILE)) }
        }
        is StickerState.Failed -> {
            Text(stringResource(Res.string.stickers_offline), style = Type.body.copy(color = Palette.textSecondary))
            Spacer(Modifier.height(8.dp))
            SecondaryButton(stringResource(Res.string.retry), { state = StickerState.Loading; attempt++ }, icon = Icons.Replay)
        }
        is StickerState.Ready -> {
            val searching = query.isNotBlank()
            if (!searching) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (recent.isNotEmpty()) Chip(stringResource(Res.string.stickers_recent), family == RECENT, { family = RECENT; app.stickerCategory = RECENT }, icon = Icons.Recent)
                    FAMILIES.forEach { (id, icon, name) ->
                        Chip(stringResource(name), family == id, { family = id; app.stickerCategory = id }, icon = icon, modifier = Modifier.testTag(TestTags.stickerFamily(id)))
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            val shown = when {
                searching -> s.items.filter { it.matches(query) }
                family == RECENT -> recent.mapNotNull { id -> s.items.firstOrNull { it.id == id } }
                else -> s.items.filter { it.category == family }
            }
            // One height whatever the family, so the panel never jumps under the finger.
            Column(Modifier.fillMaxWidth().height(GRID_HEIGHT).verticalScroll(rememberScrollState())) {
                if (searching && shown.isEmpty()) {
                    Text(stringResource(Res.string.stickers_no_match, query.trim()), style = Type.body.copy(color = Palette.textSecondary),
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 24.dp))
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!searching) FromPhoneTile {
                        app.platform.pickMedia(setOf(MediaKind.Image)) { list -> list.firstOrNull()?.let { model.addStickerFromPhone(it, playheadUs) } }
                    }
                    shown.forEach { item ->
                        StickerTile(app, item, added == item.id) {
                            focus.clearFocus()
                            failure = null
                            added = item.id
                            model.addSticker(item, playheadUs, onAdded = { recent = app.recentStickers }) { failure = it; added = null }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(Res.string.stickers_free_to_use), style = Type.caption)
        }
    }
}

private fun StickerInfo.matches(q: String): Boolean {
    val words = q.trim().lowercase().split(' ').filter { it.isNotBlank() }
    val hay = (listOf(title, category) + tags).joinToString(" ").lowercase()
    return words.all { it in hay }
}

@Composable
private fun SearchBox(query: String, onChange: (String) -> Unit, onDone: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(22.dp)).background(Palette.surface)
            .border(1.dp, Palette.border, RoundedCornerShape(22.dp)).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Search, null, tint = Palette.textSecondary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
            BasicTextField(
                query, { onChange(it.take(40)) }, singleLine = true, textStyle = Type.body, cursorBrush = SolidColor(Palette.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onDone() }),
                modifier = Modifier.fillMaxWidth().testTag(TestTags.STICKER_SEARCH),
                decorationBox = { inner ->
                    if (query.isEmpty()) Text(stringResource(Res.string.stickers_search), style = Type.body.copy(color = Palette.textSecondary))
                    inner()
                },
            )
        }
        AnimatedVisibility(query.isNotEmpty(), enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut()) {
            IconButton(Icons.Close, stringResource(Res.string.stickers_clear_search), { onChange("") }, size = 16.dp)
        }
    }
}

/** A sticker drawn on its tile; a tap adds it, with a pop and a check. */
@Composable
private fun StickerTile(app: AppModel, item: StickerInfo, justAdded: Boolean, onClick: () -> Unit) {
    val img by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.id) { value = app.images.server(ApiPaths.stickerImage(item.id, small = true)) }
    val pop = remember { Animatable(1f) }
    LaunchedEffect(justAdded) { if (justAdded) { pop.snapTo(0.85f); pop.animateTo(1f, Motion.bouncy()) } }
    PressScale(onClick, Modifier.testTag(TestTags.sticker(item.id))) { m ->
        Box(
            m.size(TILE).clip(RoundedCornerShape(14.dp)).background(Palette.surface).semantics { contentDescription = item.title },
            contentAlignment = Alignment.Center,
        ) {
            val i = img
            if (i == null) Skeleton(Modifier.fillMaxSize())
            else Image(i, null, Modifier.fillMaxSize().padding(8.dp).graphicsLayer { scaleX = pop.value; scaleY = pop.value }, contentScale = ContentScale.Fit)
            if (justAdded) Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(18.dp).clip(RoundedCornerShape(9.dp)).background(Palette.success), contentAlignment = Alignment.Center) {
                DrawnCheck(Modifier.size(12.dp), color = Palette.onAccent)
            }
        }
    }
}

@Composable
private fun FromPhoneTile(onClick: () -> Unit) {
    val label = stringResource(Res.string.stickers_from_phone)
    PressScale(onClick, Modifier.testTag(TestTags.FROM_PHONE)) { m ->
        Column(
            m.size(TILE).clip(RoundedCornerShape(14.dp)).border(1.dp, Palette.border, RoundedCornerShape(14.dp)).semantics { contentDescription = label },
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            Icon(Icons.FromPhone, null, tint = Palette.text, modifier = Modifier.size(22.dp))
            Spacer(Modifier.height(4.dp))
            Text(label, style = Type.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private val TILE = 64.dp
private val GRID_HEIGHT = 208.dp

private val MOTIONS: List<Triple<StickerMotion, ImageVector, org.jetbrains.compose.resources.StringResource>> = listOf(
    Triple(StickerMotion.None, Icons.MotionNone, Res.string.motion_none),
    Triple(StickerMotion.Pop, Icons.MotionPop, Res.string.motion_pop),
    Triple(StickerMotion.Fade, Icons.MotionFade, Res.string.motion_fade),
    Triple(StickerMotion.Slide, Icons.MotionSlideIn, Res.string.motion_slide),
)

/**
 * How a sticker arrives and leaves, each motion drawn as what it does, and how see-through it is. Picking a motion
 * plays that end of the sticker in the preview, so the choice is seen at once.
 */
@Composable
fun StickerMotionPanel(model: EditorModel, sticker: StickerItem, onSeek: (Long) -> Unit) {
    @Composable
    fun row(label: org.jetbrains.compose.resources.StringResource, direction: String, current: StickerMotion, pick: (StickerMotion) -> Unit) {
        // The row's name sits beside its choices, so both rows and the opacity fit the panel without scrolling.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), style = Type.caption, modifier = Modifier.width(36.dp))
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MOTIONS.forEach { (motion, icon, name) ->
                    val shown = if (direction == "out" && motion == StickerMotion.Slide) Icons.MotionSlideOut else icon
                    MotionTile(shown, stringResource(name), motion == current, Modifier.testTag(TestTags.motion(direction, motion.name))) { pick(motion) }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
    row(Res.string.motion_in, "in", sticker.motionIn) { m ->
        model.edit { pr -> TimelineOps.updateSticker(pr, sticker.id) { it.copy(motionIn = m) } }
        onSeek(sticker.startUs)
    }
    row(Res.string.motion_out, "out", sticker.motionOut) { m ->
        model.edit { pr -> TimelineOps.updateSticker(pr, sticker.id) { it.copy(motionOut = m) } }
        onSeek(sticker.startUs + sticker.durationUs - StickerMotions.outLength(sticker.copy(motionOut = m)))
    }
    val opacity = sticker.transform.opacity
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Opacity, null, tint = Palette.textSecondary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(Res.string.sticker_opacity), style = Type.caption, modifier = Modifier.weight(1f))
        Text("${(opacity * 100).roundToInt()}%", style = Type.caption.copy(fontFeatureSettings = "tnum"))
    }
    androidx.compose.material3.Slider(
        opacity.toFloat(), { v -> model.edit("sticker-opacity:${sticker.id}") { pr -> TimelineOps.updateSticker(pr, sticker.id) { it.copy(transform = it.transform.copy(opacity = v.toDouble())) } } },
        valueRange = 0.05f..1f, onValueChangeFinished = { model.endGesture() },
        colors = androidx.compose.material3.SliderDefaults.colors(thumbColor = Palette.accent, activeTrackColor = Palette.accent, inactiveTrackColor = Palette.border),
        modifier = Modifier.testTag(TestTags.STICKER_OPACITY),
    )
}

@Composable
private fun MotionTile(icon: ImageVector, label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val ring by androidx.compose.animation.animateColorAsState(if (selected) Palette.accent else Palette.border, label = "motionRing")
    PressScale(onClick, modifier.semantics { this.selected = selected }) { m ->
        Column(m.width(58.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(if (selected) Palette.accent.copy(alpha = 0.16f) else Palette.surface)
                .border(if (selected) 2.dp else 1.dp, ring, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = if (selected) Palette.accent else Palette.text, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.height(4.dp))
            Text(label, style = Type.caption, color = if (selected) Palette.accent else Palette.textSecondary, maxLines = 1)
        }
    }
}
