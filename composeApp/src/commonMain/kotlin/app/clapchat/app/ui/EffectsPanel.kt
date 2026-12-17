package app.clapchat.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.clapchat.app.EditorModel
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.VideoFx
import app.clapchat.shared.model.VideoFxItem
import app.clapchat.shared.model.VideoFxLook
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** Each effect's icon, drawn as what it does. */
fun fxIcon(kind: VideoFx): ImageVector = when (kind) {
    VideoFx.Shake -> Icons.FxShake
    VideoFx.ZoomPulse -> Icons.FxZoomPulse
    VideoFx.Glitch -> Icons.FxGlitch
    VideoFx.RgbSplit -> Icons.FxRgbSplit
    VideoFx.Vhs -> Icons.FxVhs
    VideoFx.Blur -> Icons.FxBlur
    VideoFx.LightLeak -> Icons.FxLightLeak
    VideoFx.Flash -> Icons.FxFlash
}

/** The export's canvas for [format]: 1080 on the short side, as the server renders it. */
fun fxCanvas(format: AspectFormat): Pair<Float, Float> {
    val rw = format.ratioWidth.toFloat(); val rh = format.ratioHeight.toFloat()
    return if (rw <= rh) 1080f to 1080f * rh / rw else 1080f * rw / rh to 1080f
}

/**
 * Video effects: each one playing on the clip's own frame, so the tiles show what they do. With an effect selected a
 * tap swaps it for another (None takes it away); otherwise a tap adds one at the playhead, over the selected clip when
 * there is one. The slider sets how strong the selected effect is.
 */
@Composable
fun EffectsPanel(model: EditorModel, project: Project, fx: VideoFxItem?, clipId: String?, playheadUs: Long, animate: Boolean = true) {
    val frames = LocalPreviewFrames.current
    // The frame the effects play on: the clip under the effect, else the one under the playhead.
    val under = TimelineOps.clipAt(project, fx?.startUs ?: playheadUs)?.first
    val frame = frames.thumbnail(under?.assetId ?: TimelineOps.clips(project).firstOrNull()?.assetId)
    val canvas = fxCanvas(project.format)
    var clock by remember { mutableFloatStateOf(TILE_STILL_S) }
    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        // An infinite animation: tests and the system's "remove animations" stop it, and the tiles rest at work.
        val start = withInfiniteAnimationFrameNanos { it }
        while (true) withInfiniteAnimationFrameNanos { now -> clock = (TILE_STILL_S + (now - start) / 1e9f) % TILE_LOOP_S }
    }
    val intensity = fx?.intensity ?: TimelineOps.fxItems(project).lastOrNull()?.intensity ?: VideoFxLook.DEFAULT_INTENSITY

    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (fx != null) NoneTile(frame) { model.edit { TimelineOps.delete(it, fx.id) }; model.select(null) }
        VideoFxLook.ALL.forEach { kind ->
            FxTile(frame, kind, intensity, clock, canvas, fx?.kind == kind) {
                if (fx != null) model.edit { pr -> TimelineOps.updateFx(pr, fx.id) { it.copy(kind = kind) } }
                else model.addFx(kind, playheadUs, clipId)
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Intensity, null, tint = Palette.textSecondary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(Res.string.adjust_intensity), style = Type.caption, modifier = Modifier.weight(1f))
        Text("${(intensity * 100).roundToInt()}%", style = Type.caption.copy(fontFeatureSettings = "tnum"))
    }
    Slider(
        intensity.toFloat(), { v -> fx?.let { f -> model.edit("fx-intensity:${f.id}") { pr -> TimelineOps.updateFx(pr, f.id) { it.copy(intensity = v.toDouble()) } } } },
        enabled = fx != null, onValueChangeFinished = { model.endGesture() },
        colors = SliderDefaults.colors(thumbColor = Palette.accent, activeTrackColor = Palette.accent, inactiveTrackColor = Palette.border),
        modifier = Modifier.testTag(TestTags.FX_INTENSITY),
    )
    if (fx == null) Text(stringResource(if (clipId != null) Res.string.fx_hint_clip else Res.string.fx_hint), style = Type.caption)
}

/** One effect on the frame, playing in a loop as it would over the video. */
@Composable
private fun FxTile(frame: ImageBitmap?, kind: VideoFx, intensity: Double, clock: Float, canvas: Pair<Float, Float>, selected: Boolean, onClick: () -> Unit) {
    val ring by animateColorAsState(if (selected) Palette.accent else Color.Transparent, label = "fxRing")
    val name = VideoFxLook.label(kind)
    val sample = remember(kind, intensity) { VideoFxItem("tile", kind, 0, (TILE_LOOP_S * 1e6).toLong(), intensity) }
    val atUs = ((clock * FPS).toInt() * 1_000_000L / FPS)
    val zoom = VideoFxLook.zoom(sample, atUs).toFloat()
    val flash = VideoFxLook.flash(sample, atUs % VideoFxLook.FLASH_DEFAULT_US).toFloat()
    val passes = remember(kind, intensity) { VideoFxLook.passes(kind, intensity) }
    PressScale(onClick, Modifier.testTag(TestTags.effect(kind.name)).semantics { this.selected = selected; contentDescription = name }) { m ->
        Column(m.width(64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(60.dp, 76.dp).border(2.dp, ring, RoundedCornerShape(12.dp)).padding(3.dp).clip(RoundedCornerShape(9.dp)).background(Palette.control)) {
                Box(
                    Modifier.matchParentSize().graphicsLayer { scaleX = zoom; scaleY = zoom }
                        .videoFx(FxFrame(passes, atUs / 1e6f, canvas.first, canvas.second, 0f, 0f, canvas.first, canvas.second)),
                ) { TileFrame(frame) }
                if (flash > 0f) Box(Modifier.matchParentSize().background(Color.White.copy(alpha = flash)))
                // The effect's icon on a dark chip, readable over any frame.
                Box(Modifier.align(Alignment.BottomStart).padding(4.dp).size(20.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                    Icon(fxIcon(kind), null, tint = Color.White, modifier = Modifier.size(14.dp))
                }
                if (selected) Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(18.dp).clip(CircleShape).background(Palette.accent), contentAlignment = Alignment.Center) {
                    Icon(Icons.Check, null, tint = Palette.onAccent, modifier = Modifier.size(12.dp))
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(name, style = Type.caption, color = if (selected) Palette.accent else Palette.textSecondary, maxLines = 1)
        }
    }
}

@Composable
private fun NoneTile(frame: ImageBitmap?, onClick: () -> Unit) {
    val name = stringResource(Res.string.adjust_none)
    PressScale(onClick, Modifier.testTag(TestTags.effect("none")).semantics { contentDescription = name }) { m ->
        Column(m.width(60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(60.dp, 76.dp).padding(3.dp).clip(RoundedCornerShape(9.dp)).background(Palette.control), contentAlignment = Alignment.Center) {
                Box(Modifier.matchParentSize().graphicsLayer { alpha = 0.45f }) { TileFrame(frame) }
                Icon(Icons.MotionNone, null, tint = Palette.text, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.height(4.dp))
            Text(name, style = Type.caption, color = Palette.textSecondary, maxLines = 1)
        }
    }
}

@Composable
private fun TileFrame(frame: ImageBitmap?) {
    if (frame != null) Image(frame, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    else Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF7FA7C9), Color(0xFFC9A27F), Color(0xFF4E5B3A)))))
}

private const val TILE_LOOP_S = 1.8f
private const val FPS = 30
/** Where a tile rests when animations are off: each effect clearly at work. */
private const val TILE_STILL_S = 0.3f
