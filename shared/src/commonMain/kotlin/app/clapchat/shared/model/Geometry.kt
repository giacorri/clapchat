package app.clapchat.shared.model

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Where a visual item lands on the output frame. The preview and every backend use this one rule, so
 * what the phone shows is what the export renders.
 *
 * At scale 1 an item covers the frame (the main track) or fits inside it ([contain]: overlays and
 * clips on a blurred canvas). A crop zooms its region to that size and moves the region's centre to
 * the item's position; a quarter turn swaps the sides it has to cover.
 */
object Geometry {
    /** In output pixels: the centre of the whole source picture, its drawn size, and its rotation. */
    data class Placed(val centerX: Double, val centerY: Double, val width: Double, val height: Double, val rotation: Double, val opacity: Double) {
        /** Scale relative to the source fitted inside the frame (what OpenChatCut calls scale 1). */
        fun scaleOverContained(frameW: Double, frameH: Double, srcW: Double, srcH: Double) = width / (srcW * min(frameW / srcW, frameH / srcH))
    }

    fun place(frameW: Double, frameH: Double, srcW: Double, srcH: Double, t: Transform, crop: Crop?, contain: Boolean): Placed {
        val c = crop ?: Crop()
        val rw = srcW * c.width; val rh = srcH * c.height
        val quarter = ((t.rotation % 180.0) + 180.0) % 180.0 == 90.0
        val (tw, th) = if (quarter) frameH to frameW else frameW to frameH
        val want = if (contain) min(tw / rw, th / rh) else max(tw / rw, th / rh)
        val total = want * t.scale
        var dx = (0.5 - (c.left + c.right) / 2) * srcW * total
        var dy = (0.5 - (c.top + c.bottom) / 2) * srcH * total
        if (t.rotation != 0.0) {
            val r = t.rotation * kotlin.math.PI / 180
            val rx = dx * cos(r) - dy * sin(r)
            val ry = dx * sin(r) + dy * cos(r)
            dx = rx; dy = ry
        }
        return Placed(t.x * frameW + dx, t.y * frameH + dy, srcW * total, srcH * total, t.rotation, t.opacity)
    }

    /**
     * A 4x5 colour matrix (row-major, offsets in 0..255) for the basic adjustments of [look]: the
     * preview's approximation of the backend's filters.
     */
    fun colorMatrix(look: ColorEffect): FloatArray {
        val b = look.brightness.toFloat(); val c = look.contrast.toFloat(); val s = look.saturation.toFloat()
        val warm = look.temperature.toFloat() * 0.12f
        // Saturation around Rec. 709 luma, then contrast around mid grey, then brightness, then warmth.
        val lr = 0.2126f; val lg = 0.7152f; val lb = 0.0722f
        val sr = (1 - s) * lr; val sg = (1 - s) * lg; val sb = (1 - s) * lb
        val off = 128f * (1 - c)
        val rm = b * c * (1 + warm); val gm = b * c; val bm = b * c * (1 - warm)
        return floatArrayOf(
            (sr + s) * rm, sg * rm, sb * rm, 0f, off,
            sr * gm, (sg + s) * gm, sb * gm, 0f, off,
            sr * bm, sg * bm, (sb + s) * bm, 0f, off,
            0f, 0f, 0f, 1f, 0f,
        )
    }
}
