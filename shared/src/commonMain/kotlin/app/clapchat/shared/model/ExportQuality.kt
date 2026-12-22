package app.clapchat.shared.model

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** What a project's footage is good for when it is exported. */
object ExportQuality {
    /** Whether at least half the main track can supply 4K within a 10% tolerance. */
    fun supports4K(project: Project): Boolean {
        if (TimelineOps.mainTrack(project).hidden) return false
        val shortSide = Limits.MAX_EXPORT_SHORT_SIDE
        val (width, height) = project.format.size(shortSide)
        val frame = Frame(width.toDouble(), height.toDouble())
        val requiredPixels = shortSide * 0.9
        val assets = project.assets.associateBy { it.id }
        var totalUs = 0L
        var qualifiedUs = 0L
        for (clip in TimelineOps.clips(project)) {
            val durationUs = clip.durationUs
            if (durationUs <= 0) continue
            totalUs += durationUs
            val asset = assets[clip.assetId] ?: continue
            if (asset.kind == MediaKind.Audio || asset.width <= 0 || asset.height <= 0) continue
            qualifiedUs += qualifiedDuration(clip, asset, frame, requiredPixels, project.fps)
        }
        return totalUs > 0 && qualifiedUs >= totalUs - qualifiedUs
    }

    private fun qualifiedDuration(clip: Clip, asset: AssetRef, frame: Frame, requiredPixels: Double, fps: Int): Long {
        val crop = clip.crop ?: Crop()
        if (crop.width <= 0 || crop.height <= 0) return 0
        fun qualifies(transform: Transform): Boolean {
            if (transform.opacity <= 0 || transform.scale <= 0) return false
            val placed = Geometry.place(
                frame.width, frame.height, asset.width.toDouble(), asset.height.toDouble(),
                transform, crop, contain = clip.blurFill > 0,
            )
            val visible = frame.visibleShortSide(
                transform.x * frame.width, transform.y * frame.height,
                placed.width * crop.width, placed.height * crop.height, placed.rotation,
            )
            // Both the span on the output and the source samples behind it must reach the threshold.
            return visible >= requiredPixels && visible / (placed.width / asset.width) >= requiredPixels
        }

        val durationUs = clip.durationUs
        if (clip.keyframes.none { it.property in TimelineOps.KEYED && it.keyframes.size > 1 }) {
            return if (qualifies(TimelineOps.transformAt(clip.transform, clip.keyframes, 0))) durationUs else 0
        }
        val frameUs = (1_000_000L / fps.coerceAtLeast(1)).coerceAtLeast(1)
        var qualifiedUs = 0L
        var startUs = 0L
        while (startUs < durationUs) {
            val spanUs = minOf(frameUs, durationUs - startUs)
            if (qualifies(TimelineOps.transformAt(clip.transform, clip.keyframes, startUs + spanUs / 2))) {
                qualifiedUs += spanUs
            }
            startUs += spanUs
        }
        return qualifiedUs
    }

    private data class Point(val x: Double, val y: Double)

    private data class Frame(val width: Double, val height: Double) {
        fun visibleShortSide(x: Double, y: Double, pictureW: Double, pictureH: Double, rotation: Double): Double {
            val halfW = pictureW / 2
            val halfH = pictureH / 2
            if (rotation % 360.0 == 0.0) {
                val visibleW = minOf(width, x + halfW) - maxOf(0.0, x - halfW)
                val visibleH = minOf(height, y + halfH) - maxOf(0.0, y - halfH)
                if (visibleW <= 0 || visibleH <= 0) return 0.0
                return shortSide(visibleW, visibleH)
            }

            val radians = rotation * PI / 180
            val sine = sin(radians)
            val cosine = cos(radians)
            fun corner(dx: Double, dy: Double) = Point(x + dx * cosine - dy * sine, y + dx * sine + dy * cosine)
            val visible = listOf(corner(-halfW, -halfH), corner(halfW, -halfH), corner(halfW, halfH), corner(-halfW, halfH))
                .clip { it.x }
                .clip { width - it.x }
                .clip { it.y }
                .clip { height - it.y }
            if (visible.size < 3) return 0.0
            return shortSide(visible.maxOf { it.x } - visible.minOf { it.x }, visible.maxOf { it.y } - visible.minOf { it.y })
        }

        private fun shortSide(visibleW: Double, visibleH: Double): Double = when {
            width < height -> visibleW
            height < width -> visibleH
            else -> minOf(visibleW, visibleH)
        }
    }

    private inline fun List<Point>.clip(distance: (Point) -> Double): List<Point> = buildList {
        var previous = this@clip.lastOrNull() ?: return@buildList
        var previousDistance = distance(previous)
        for (point in this@clip) {
            val currentDistance = distance(point)
            if ((currentDistance >= 0) != (previousDistance >= 0)) {
                val fraction = previousDistance / (previousDistance - currentDistance)
                add(Point(previous.x + fraction * (point.x - previous.x), previous.y + fraction * (point.y - previous.y)))
            }
            if (currentDistance >= 0) add(point)
            previous = point
            previousDistance = currentDistance
        }
    }
}
