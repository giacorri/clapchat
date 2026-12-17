package app.clapchat.app.ui

import androidx.compose.ui.Modifier
import app.clapchat.shared.model.VideoFxLook

/**
 * Where the picture drawn under [videoFx] sits in the export's staging canvas, and the effect clock.
 *
 * [timeSec] is already quantised to export frames by the caller. [canvasW] x [canvasH] is the composition size in px
 * (e.g. 1080 x 1920); [left], [top], [width], [height] are the layer's rect in that canvas, y down, in composition px.
 */
data class FxFrame(
    val passes: List<VideoFxLook.Pass>,
    val timeSec: Float,
    val canvasW: Float, val canvasH: Float,
    val left: Float, val top: Float, val width: Float, val height: Float,
)

/**
 * Runs the export renderer's shader passes over everything drawn under this modifier, so the preview shows the
 * effect as the export renders it. Unchanged for a null frame, no passes, or a platform without runtime shaders.
 */
expect fun Modifier.videoFx(frame: FxFrame?): Modifier
