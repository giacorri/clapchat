package app.clapchat.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The app's own icon set (docs/STYLE.md): 24 px grid, one 1.8 px stroke with round caps and joins, corners
 * rounded at 2–2.5 px, and one soft second tone on the part that carries the meaning (the body of a speaker,
 * the clip that stays, the bubble of a chat). Everything is drawn in white and takes the tint of the
 * [androidx.compose.material3.Icon] that shows it; the soft tone keeps its alpha under the tint.
 *
 * A path is stroked unless it starts with "F" (solid fill) or "S" (soft fill, even-odd so holes stay open).
 */
object Icons {
    private const val STROKE = 1.8f
    private const val SOFT = 0.24f

    internal fun icon(name: String, vararg paths: String): ImageVector {
        val b = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        for (p in paths) when {
            p.startsWith("F") -> b.addPath(addPathNodes(p.drop(1)), fill = SolidColor(Color.White))
            p.startsWith("S") -> b.addPath(
                addPathNodes(p.drop(1)), pathFillType = PathFillType.EvenOdd, fill = SolidColor(Color.White), fillAlpha = SOFT,
            )
            else -> b.addPath(
                addPathNodes(p), stroke = SolidColor(Color.White), strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            )
        }
        return b.build()
    }

    /** A rounded rectangle as path data. */
    internal fun rr(x: Float, y: Float, w: Float, h: Float, r: Float): String =
        "M${x + r} ${y}h${w - 2 * r}a$r $r 0 0 1 $r ${r}v${h - 2 * r}a$r $r 0 0 1 -$r ${r}h-${w - 2 * r}a$r $r 0 0 1 -$r -${r}v-${h - 2 * r}a$r $r 0 0 1 $r -${r}z"

    /** A circle as path data. */
    internal fun circle(cx: Float, cy: Float, r: Float): String =
        "M${cx - r} ${cy}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 -${2 * r} 0z"

    /** A gear of [teeth] flat-topped teeth: our own outline, not a copy of a stock cog. */
    private fun gear(cx: Float, cy: Float, outer: Float, inner: Float, teeth: Int): String {
        val sb = StringBuilder()
        val period = 2 * PI / teeth
        fun pt(r: Float, a: Double) = "${(cx + r * cos(a)).r2()} ${(cy + r * sin(a)).r2()}"
        for (i in 0 until teeth) {
            val a = i * period - PI / 2
            val baseHalf = period * 0.25
            val topHalf = period * 0.16
            sb.append(if (i == 0) "M" else "L").append(pt(inner, a - baseHalf))
            sb.append("L").append(pt(outer, a - topHalf))
            sb.append("A$outer $outer 0 0 1 ").append(pt(outer, a + topHalf))
            sb.append("L").append(pt(inner, a + baseHalf))
            sb.append("A$inner $inner 0 0 1 ").append(pt(inner, a + period - baseHalf))
        }
        return sb.append("z").toString()
    }

    private fun Double.r2() = kotlin.math.round(this * 100) / 100

    val Play = icon("play", "FM8 5.5v13a1 1 0 0 0 1.5.86l10.4-6.5a1 1 0 0 0 0-1.72L9.5 4.64A1 1 0 0 0 8 5.5z")
    val Pause = icon("pause", "F" + rr(6.5f, 5f, 4f, 14f, 1.6f), "F" + rr(13.5f, 5f, 4f, 14f, 1.6f))
    val Back = icon("back", "M15 5l-7 7 7 7")
    val Close = icon("close", "M6.5 6.5l11 11M17.5 6.5l-11 11")
    val Plus = icon("plus", "M12 5v14M5 12h14")
    val Check = icon("check", "M5 12.5l4.5 4.5L19 7.5")
    val Undo = icon("undo", "M8.5 5.5l-4 4 4 4", "M4.5 9.5h10a4.75 4.75 0 0 1 0 9.5H11")
    val Redo = icon("redo", "M15.5 5.5l4 4-4 4", "M19.5 9.5h-10a4.75 4.75 0 0 0 0 9.5H13")
    /** A clip cut in two by the blade, which stands a little taller than the clip. */
    val Split = icon("split", "S" + rr(3f, 7f, 6.5f, 10f, 2f), rr(3f, 7f, 6.5f, 10f, 2f), rr(14.5f, 7f, 6.5f, 10f, 2f), "M12 3.5v17")
    val Delete = icon("delete",
        "SM6 6.5l.9 12.2a2 2 0 0 0 2 1.8h6.2a2 2 0 0 0 2-1.8L18 6.5z",
        "M6 6.5l.9 12.2a2 2 0 0 0 2 1.8h6.2a2 2 0 0 0 2-1.8L18 6.5", "M4 6.5h16",
        "M9.5 6.5V5A1.5 1.5 0 0 1 11 3.5h2A1.5 1.5 0 0 1 14.5 5v1.5", "M10 10.5v6M14 10.5v6")
    val Duplicate = icon("duplicate",
        "S" + rr(8.5f, 8.5f, 12f, 12f, 2.5f), rr(8.5f, 8.5f, 12f, 12f, 2.5f),
        "M5.5 15.5H5A1.5 1.5 0 0 1 3.5 14V5A1.5 1.5 0 0 1 5 3.5h9A1.5 1.5 0 0 1 15.5 5v.5", "M14.5 12v5M12 14.5h5")
    val Speed = icon("speed", "SM4.2 17.5a8.5 8.5 0 1 1 15.6 0z", "M4.2 17.5a8.5 8.5 0 1 1 15.6 0", "M12 14.5l4-4.5", "F" + circle(12f, 14.5f, 1.7f))
    private const val SPEAKER = "M4 9.5A1.5 1.5 0 0 1 5.5 8H8l4.2-3.4a.8.8 0 0 1 1.3.6v13.6a.8.8 0 0 1-1.3.6L8 16H5.5A1.5 1.5 0 0 1 4 14.5z"
    val Volume = icon("volume", "S$SPEAKER", SPEAKER, "M16.5 9a4.5 4.5 0 0 1 0 6M19 6.5a8 8 0 0 1 0 11")
    val Mute = icon("mute", "S$SPEAKER", SPEAKER, "M17 9.5l4.5 5M21.5 9.5l-4.5 5")
    val Text = icon("text", "M5 7.5V5h14v2.5M12 5v14M9 19h6")
    val Music = icon("music", "M9 17.5V5.5l11-2v12",
        "S" + circle(6.5f, 17.5f, 2.5f), circle(6.5f, 17.5f, 2.5f), "S" + circle(17.5f, 15.5f, 2.5f), circle(17.5f, 15.5f, 2.5f))
    /** Two frames meeting at a cut, the bow tie of the app's own mark; never a diamond, which is [Keyframe]. */
    val Transition = icon("transition", "SM4 6.5v11l7-5.5z", "M4 6.5v11l7-5.5z", "M20 6.5v11L13 12z")
    val Format = icon("format", "S" + rr(6.5f, 3f, 11f, 18f, 2.5f), rr(6.5f, 3f, 11f, 18f, 2.5f), "M10.5 17.5h3")
    val Export = icon("export", "M12 14.5v-11M7.5 8L12 3.5 16.5 8", "M4 13.5V18a2.5 2.5 0 0 0 2.5 2.5h11A2.5 2.5 0 0 0 20 18v-4.5")
    private val GEAR = gear(12f, 12f, 9f, 6.6f, 8)
    val Settings = icon("settings", "S$GEAR" + circle(12f, 12f, 2.8f), GEAR, circle(12f, 12f, 2.8f))
    val Scan = icon("scan",
        "M4 8.5V6a2 2 0 0 1 2-2h2.5M15.5 4H18a2 2 0 0 1 2 2v2.5M20 15.5V18a2 2 0 0 1-2 2h-2.5M8.5 20H6a2 2 0 0 1-2-2v-2.5",
        "M7.5 12h9")
    val Server = icon("server", "S" + rr(4f, 4f, 16f, 7f, 2f), rr(4f, 4f, 16f, 7f, 2f), rr(4f, 13f, 16f, 7f, 2f),
        "F" + circle(7.75f, 7.5f, 1.15f), "F" + circle(7.75f, 16.5f, 1.15f), "M11.5 7.5h5M11.5 16.5h5")
    private const val BUBBLE = "M6 4.5h12A2.5 2.5 0 0 1 20.5 7v8a2.5 2.5 0 0 1-2.5 2.5h-6.5L7 21v-3.5H6A2.5 2.5 0 0 1 3.5 15V7A2.5 2.5 0 0 1 6 4.5z"
    val Chat = icon("chat", "S$BUBBLE", BUBBLE,
        "F" + circle(8.5f, 11f, 1.15f), "F" + circle(12f, 11f, 1.15f), "F" + circle(15.5f, 11f, 1.15f))
    val Film = icon("film", "SM8 4h8v16H8z", rr(3.5f, 4f, 17f, 16f, 2.5f), "M8 4v16M16 4v16M3.5 9H8M3.5 15H8M16 9h4.5M16 15h4.5")
    private const val TRIANGLE = "M10.27 4.6a2 2 0 0 1 3.46 0l7 12.2A2 2 0 0 1 19 19.8H5a2 2 0 0 1-1.73-3z"
    val Warning = icon("warning", "S$TRIANGLE", TRIANGLE, "M12 9.5v4", "F" + circle(12f, 16.6f, 1.15f))
    val Adjust = icon("adjust", "M4 7.5h8M18 7.5h2M4 16.5h2M12 16.5h8",
        "S" + circle(15f, 7.5f, 2.5f), circle(15f, 7.5f, 2.5f), "S" + circle(9f, 16.5f, 2.5f), circle(9f, 16.5f, 2.5f))
    val Crop = icon("crop", "SM6.5 6.5h11v11h-11z", "M6.5 2.5v13a2 2 0 0 0 2 2h13", "M2.5 6.5h13a2 2 0 0 1 2 2v13")
    val Rotate = icon("rotate", "M20 11a8 8 0 1 0-2.3 5.7", "M20 4v7h-7")
    /** The picture (soft) and its mirror image (outline) either side of the axis. */
    val Flip = icon("flip", "M12 3.5v17", "SM9 7.5L4 16.5h5z", "M9 7.5L4 16.5h5z", "M15 7.5l5 9h-5z")
    val FlipV = icon("flipv", "M3.5 12h17", "SM7.5 9l9-5v5z", "M7.5 9l9-5v5z", "M7.5 15l9 5v-5z")
    val Keyframe = icon("keyframe", "SM12 3.5l7 8.5-7 8.5-7-8.5z", "M12 3.5l7 8.5-7 8.5-7-8.5z")
    /** The diamond filled: a keyframe under the playhead. */
    val KeyframeOn = icon("keyframeon", "FM12 3.5l7 8.5-7 8.5-7-8.5z", "M12 3.5l7 8.5-7 8.5-7-8.5z")
    /** Jump to the keyframe before: the chevron leads, the diamond follows. */
    val KeyframePrev = icon("keyframeprev", "SM14.5 6.5l5 5.5-5 5.5-5-5.5z", "M14.5 6.5l5 5.5-5 5.5-5-5.5z", "M6.5 8L3 12l3.5 4")
    val KeyframeNext = icon("keyframenext", "SM9.5 6.5l5 5.5-5 5.5-5-5.5z", "M9.5 6.5l5 5.5-5 5.5-5-5.5z", "M17.5 8L21 12l-3.5 4")
    /** A slow zoom on a photo: the picture's frame with a smaller one inside pushing out to its corners. */
    val SlowZoom = icon("slowzoom", "S" + rr(3f, 5f, 18f, 14f, 2.5f), rr(3f, 5f, 18f, 14f, 2.5f), rr(9f, 10f, 6f, 4f, 1f),
        "M8.5 9.5L6.5 8M15.5 9.5L17.5 8M8.5 14.5L6.5 16M15.5 14.5L17.5 16")
    /** Paste a keyframe's look: the clipboard holding a diamond. */
    val Paste = icon("paste", "S" + rr(5f, 4.5f, 14f, 16.5f, 2.5f), rr(5f, 4.5f, 14f, 16.5f, 2.5f), "M9 4.5V3h6v1.5", "FM12 9.5l3.2 3.8-3.2 3.8-3.2-3.8z")

    // Keyframe curves: each is the path the value takes from one diamond to the next.
    val EaseLinear = icon("easelinear", "M4.5 19L19.5 5", "F" + circle(4.5f, 19f, 1.7f), "F" + circle(19.5f, 5f, 1.7f))
    val EaseIn = icon("easein", "M4.5 19C12 19 17 13 19.5 5", "F" + circle(4.5f, 19f, 1.7f), "F" + circle(19.5f, 5f, 1.7f))
    val EaseOut = icon("easeout", "M4.5 19C7 11 12 5 19.5 5", "F" + circle(4.5f, 19f, 1.7f), "F" + circle(19.5f, 5f, 1.7f))
    val EaseInOut = icon("easeinout", "M4.5 19C12.5 19 11.5 5 19.5 5", "F" + circle(4.5f, 19f, 1.7f), "F" + circle(19.5f, 5f, 1.7f))
    /** Rewind: two triangles pointing back, unlike the curved arrow of [Undo]. */
    val Reverse = icon("reverse", "SM11 6.5v11L4 12z", "M11 6.5v11L4 12z", "M20 6.5v11L13 12z")
    val Freeze = icon("freeze", "M12 3v18M4.2 7.5l15.6 9M19.8 7.5l-15.6 9",
        "M9.5 4.5L12 6l2.5-1.5M9.5 19.5L12 18l2.5 1.5", "M4 10.4l2.6-1.4L6.5 6M17.5 18l-.1-3 2.6-1.4M20 10.4L17.4 9l.1-3M6.5 18l.1-3L4 13.6")
    /** Noise on the left settling into a calm line. */
    val Denoise = icon("denoise", "M3 12h1.5l1.5-4.5 2.5 9 2.5-7 1.5 2.5h8.5")
    /** A snail: slow, and a little cute. */
    val SlowMo = icon("slowmo",
        "S" + circle(10f, 12f, 5.5f), circle(10f, 12f, 5.5f), "M12.4 12a2.4 2.4 0 1 1-2.4-2.4",
        "M3 17.5h14a3 3 0 0 0 3-3V10", "M20 10l-1.2-3M20 10l1.6-2.6")
    val Reframe = icon("reframe", "S" + rr(8f, 3.5f, 8f, 17f, 2f), rr(8f, 3.5f, 8f, 17f, 2f), "M4 9.5L2.5 12 4 14.5M20 9.5l1.5 2.5-1.5 2.5")
    val Captions = icon("captions", "S" + rr(3f, 5f, 18f, 14f, 2.5f), rr(3f, 5f, 18f, 14f, 2.5f), "M7 12h3.5M13 12h4M7 15h10")
    /** A waveform with its quiet middle dropped. */
    val Silence = icon("silence", "M4 10v4M7.5 7v10M16.5 7v10M20 10v4", "M10.5 12h.01M12 12h.01M13.5 12h.01")
    val Overlay = icon("overlay", rr(3f, 4f, 18f, 16f, 2.5f), "S" + rr(11.5f, 11f, 6.5f, 5.5f, 1.5f), rr(11.5f, 11f, 6.5f, 5.5f, 1.5f))
    /** Shoulders of the person in the background icons, open at the bottom of the frame. */
    private const val PERSON_BODY = "M6.8 20a5.2 5.2 0 0 1 10.4 0"
    private const val CLOUD = "M7.5 18.5a4.5 4.5 0 0 1-.6-8.96A6 6 0 0 1 18.3 10.6 4 4 0 0 1 17.5 18.5z"
    val Cloud = icon("cloud", "S$CLOUD", CLOUD)

    // Save state by shape, not words: a cloud with a check, an arrow while saving, struck through when offline.
    val Saved = icon("saved", CLOUD, "M9.5 14l2 2 3.5-3.5")
    val Saving = icon("saving", CLOUD, "M12 16.5v-5M9.8 13.7l2.2-2.2 2.2 2.2")
    val Offline = icon("offline", CLOUD, "M3.5 3.5l17 17")
    /** Voice-over: the microphone with the voice leaving it. */
    val VoiceOver = icon("voice-over", "S" + rr(4.5f, 3f, 6f, 10.5f, 3f), rr(4.5f, 3f, 6f, 10.5f, 3f),
        "M2 10.5a5.5 5.5 0 0 0 11 0M7.5 16v4.5M5 20.5h5", "M15.5 8.5a4 4 0 0 1 0 5M18.5 6a7.5 7.5 0 0 1 0 10")
    /** Extract audio: the clip above, its sound dropping out of it as a wave. */
    val ExtractAudio = icon("extract-audio", "S" + rr(3f, 3f, 18f, 7f, 2f), rr(3f, 3f, 18f, 7f, 2f), "M12 10v3.5M10 11.8l2 2 2-2",
        "M3 18h2.5l1.5-2.5 2 5 2-6 2 6 2-4 1.5 1.5H21")
    /** The Audio tools: a sound's wave in a rounded frame. */
    val Audio = icon("audio", "S" + rr(3f, 5f, 18f, 14f, 3f), rr(3f, 5f, 18f, 14f, 3f), "M7.5 11v2M10 9v6M12.5 7.5v9M15 10v4M17.5 11.2v1.6")
    /** A sound effect: a short burst and the sound leaving it. */
    val SoundEffect = icon("sound-effect", "S" + circle(8.5f, 12f, 2.8f), circle(8.5f, 12f, 2.8f),
        "M8.5 4.5v2M8.5 17.5v2M2.5 12H4M4.3 7.8l1.2 1.2M4.3 16.2l1.2-1.2M12.7 7.8l-1.2 1.2M12.7 16.2l-1.2-1.2",
        "M16 8.5a5 5 0 0 1 0 7M19 6a8.5 8.5 0 0 1 0 12")
    /** A file from the phone: the phone with a note on its screen. */
    val FromPhone = icon("from-phone", "S" + rr(6.5f, 2.5f, 11f, 19f, 2.5f), rr(6.5f, 2.5f, 11f, 19f, 2.5f),
        "M11.5 14.5V8.5l3-1", circle(10.3f, 14.5f, 1.3f))
    /** Videos on the server's own disks: a drive with its light, a play mark above it. */
    val Originals = icon("originals", "S" + rr(3f, 14f, 18f, 7f, 2.5f), rr(3f, 14f, 18f, 7f, 2.5f), "F" + circle(17f, 17.5f, 1.2f),
        "M6.5 17.5h5", "M10 3.5v7l5.5-3.5z")
    val Folder = icon("folder", "SM3 8.5h18V17.5a2.5 2.5 0 0 1-2.5 2.5h-13a2.5 2.5 0 0 1-2.5-2.5z",
        "M3 17.5V6.5a2.5 2.5 0 0 1 2.5-2.5h3.5l2.5 3h7a2.5 2.5 0 0 1 2.5 2.5v8a2.5 2.5 0 0 1-2.5 2.5h-13a2.5 2.5 0 0 1-2.5-2.5z")
    /** Music that steps down under a voice: a note and the level going down beside it. */
    val Duck = icon("duck", "M8.5 17.5V6l6-1.5v3", "S" + circle(6f, 17.5f, 2.5f), circle(6f, 17.5f, 2.5f), "M18.5 9v10M15.5 16l3 3 3-3")
    // Moods of the library's music, each drawn as what it feels like.
    val Upbeat = icon("upbeat", "SM13 2.5L5 13.5h6l-1 8 8-11h-6z", "M13 2.5L5 13.5h6l-1 8 8-11h-6z")
    val Chill = icon("chill", "M3 9.5q2.25-3 4.5 0t4.5 0t4.5 0t4.5 0", "M3 15q2.25-3 4.5 0t4.5 0t4.5 0t4.5 0")
    val Happy = icon("happy", "S" + circle(12f, 12f, 9f), circle(12f, 12f, 9f), "M9 9.8v.6M15 9.8v.6", "M8.3 13.8a4.2 4.2 0 0 0 7.4 0")
    val Epic = icon("epic", "SM2.5 19.5l6.5-11 4 6.5 2.5-3.5 6 8z", "M2.5 19.5l6.5-11 4 6.5 2.5-3.5 6 8z", "M9 8.5V4l3 1.2-3 1.2")
    val Dreamy = icon("dreamy", "SM14 3.5a8.5 8.5 0 1 0 6.5 12.5a7 7 0 0 1-6.5-12.5z", "M14 3.5a8.5 8.5 0 1 0 6.5 12.5a7 7 0 0 1-6.5-12.5z", "M19 3.5v3M17.5 5h3")
    val Funky = icon("funky", "SM11 3l1.8 5.2L18 10l-5.2 1.8L11 17l-1.8-5.2L4 10l5.2-1.8z", "M11 3l1.8 5.2L18 10l-5.2 1.8L11 17l-1.8-5.2L4 10l5.2-1.8z", "M18.5 15.5v5M16 18h5")
    val Emotional = icon("emotional", "SM12 20s-7.5-4.6-7.5-10a4.2 4.2 0 0 1 7.5-2.6A4.2 4.2 0 0 1 19.5 10c0 5.4-7.5 10-7.5 10z",
        "M12 20s-7.5-4.6-7.5-10a4.2 4.2 0 0 1 7.5-2.6A4.2 4.2 0 0 1 19.5 10c0 5.4-7.5 10-7.5 10z")
    val Suspense = icon("suspense", "SM2.5 12s3.5-6.5 9.5-6.5 9.5 6.5 9.5 6.5-3.5 6.5-9.5 6.5S2.5 12 2.5 12z",
        "M2.5 12s3.5-6.5 9.5-6.5 9.5 6.5 9.5 6.5-3.5 6.5-9.5 6.5S2.5 12 2.5 12z", circle(12f, 12f, 2.5f))
    // Families of the library's sound effects.
    val Whoosh = icon("whoosh", "M3 8.5h10a2.5 2.5 0 1 0-2.5-2.5", "M3 12.5h14.5a2.5 2.5 0 1 1-2.5 2.5", "M3 16.5h7")
    val Pop = icon("pop", "S" + circle(12f, 12f, 3.5f), circle(12f, 12f, 3.5f),
        "M12 3v2.5M12 18.5V21M3 12h2.5M18.5 12H21M5.6 5.6l1.8 1.8M16.6 16.6l1.8 1.8M5.6 18.4l1.8-1.8M16.6 7.4l1.8-1.8")
    val Click = icon("click", "SM6 3.5l12 7.5-5.2 1.3 3.2 6-2.4 1.2-3.2-6L6.5 16.5z", "M6 3.5l12 7.5-5.2 1.3 3.2 6-2.4 1.2-3.2-6L6.5 16.5z")
    val Bell = icon("bell", "SM6 16.5V11a6 6 0 0 1 12 0v5.5l1.5 1.5h-15z", "M6 16.5V11a6 6 0 0 1 12 0v5.5l1.5 1.5h-15z", "M10 20.5a2 2 0 0 0 4 0")
    val Crowd = icon("crowd", "S" + circle(12f, 7.5f, 2.8f), circle(12f, 7.5f, 2.8f), circle(5.5f, 10f, 2.2f), circle(18.5f, 10f, 2.2f),
        "M7 19.5a5 5 0 0 1 10 0M1.8 18.5a3.8 3.8 0 0 1 5.5-3.3M22.2 18.5a3.8 3.8 0 0 0-5.5-3.3")
    val Impact = icon("impact", "SM12 2.5l2.2 5 5.3-1.8-2.4 5 4.4 2.8-5.3 1 .8 5.5-5-3.2-5 3.2.8-5.5-5.3-1 4.4-2.8-2.4-5 5.3 1.8z",
        "M12 2.5l2.2 5 5.3-1.8-2.4 5 4.4 2.8-5.3 1 .8 5.5-5-3.2-5 3.2.8-5.5-5.3-1 4.4-2.8-2.4-5 5.3 1.8z")
    val Tech = icon("tech", "S" + rr(3f, 6f, 18f, 12f, 2.5f), rr(3f, 6f, 18f, 12f, 2.5f), "M7 10h4M14 10h3M7 14h2M12 14h5")
    val Mic = icon("mic", "S" + rr(9f, 3f, 6f, 11f, 3f), rr(9f, 3f, 6f, 11f, 3f), "M5.5 11a6.5 6.5 0 0 0 13 0M12 17.5V21M9 21h6")
    val Send = icon("send", "M12 19V5M6 11l6-6 6 6")
    val Stop = icon("stop", "F" + rr(6.5f, 6.5f, 11f, 11f, 2.5f))
    /** Play it again: a circular arrow around a small play mark. */
    val Replay = icon("replay", "M4 12a8 8 0 1 0 2.4-5.7", "M4 4v4.5h4.5", "FM10.5 9.2v5.6l4.5-2.8z")

    /** Where agents plug in (the MCP endpoint). */
    val Plug = icon("plug", "M9 3.5v4M15 3.5v4", "SM6.5 7.5h11v3a5.5 5.5 0 0 1-11 0z", "M6.5 7.5h11v3a5.5 5.5 0 0 1-11 0z", "M12 16v4.5")
    /** The editing backend that renders the video: a film reel. */
    val Reel = icon("reel", "S" + circle(12f, 12f, 8.5f) + circle(12f, 7.6f, 1.9f) + circle(16.2f, 10.6f, 1.9f) +
        circle(14.6f, 15.6f, 1.9f) + circle(9.4f, 15.6f, 1.9f) + circle(7.8f, 10.6f, 1.9f),
        circle(12f, 12f, 8.5f), "F" + circle(12f, 12f, 1.1f))

    /**
     * The agent, as one colour: the app's clapperboard with a face. Its clapper is the bar of the app icon;
     * its slate is the icon's chat bubble. [Art.AgentFace] is the same character in the brand colours.
     */
    val Agent = icon("agent",
        "S" + AgentShape.SLATE, AgentShape.SLATE, "F" + AgentShape.CLAPPER, AgentShape.CLAPPER,
        "F" + circle(9.6f, 14.4f, 1.25f), "F" + circle(14.4f, 14.4f, 1.25f))

    /** A four-pointed twinkle as path data, for icons that need a touch of "styled" or "automatic". */
    private fun twinkle(cx: Float, cy: Float, r: Float): String {
        val k = r * 0.2f
        return "M$cx ${cy - r}C${cx + k} ${cy - k} ${cx + k} ${cy - k} ${cx + r} ${cy}C${cx + k} ${cy + k} ${cx + k} ${cy + k} $cx ${cy + r}" +
            "C${cx - k} ${cy + k} ${cx - k} ${cy + k} ${cx - r} ${cy}C${cx - k} ${cy - k} ${cx - k} ${cy - k} $cx ${cy - r}z"
    }

    // Text: styles, fonts and colours.
    /** A letter with a twinkle: a ready-made look. */
    val Styles = icon("styles", "M4 19.5L9.5 6l5.5 13.5M6.1 14.5h6.8", "F" + twinkle(18.5f, 6f, 3.5f))
    /** "Aa": the typeface. */
    val Font = icon("font", "M3 18.5L8 6l5 12.5M4.9 14h6.2", "S" + circle(17.5f, 15.5f, 3f), circle(17.5f, 15.5f, 3f), "M20.5 12.5v6")
    private const val PALETTE = "M12 3.5a8.5 8.5 0 0 0 0 17c1.3 0 2-.9 2-1.9 0-.6-.3-1-.6-1.4-.3-.4-.5-.8-.5-1.3 0-1 .8-1.8 1.8-1.8h2.1a3.7 3.7 0 0 0 3.7-3.7C20.5 6.6 16.7 3.5 12 3.5z"
    val Colour = icon("colour", "S$PALETTE", PALETTE,
        "F" + circle(7.6f, 11.6f, 1.3f), "F" + circle(9.6f, 7.6f, 1.3f), "F" + circle(14.2f, 7.3f, 1.3f), "F" + circle(17f, 10.4f, 1.3f))
    val Bold = icon("bold", "SM7 4.5h5.5a3.75 3.75 0 0 1 0 7.5H7zM7 12h6.5a3.75 3.75 0 0 1 0 7.5H7z",
        "M7 4.5h5.5a3.75 3.75 0 0 1 0 7.5H7zM7 12h6.5a3.75 3.75 0 0 1 0 7.5H7z")
    /** "TT": every letter a capital. */
    val Caps = icon("caps", "M3 6h8M7 6v12.5M13 6h8M17 6v12.5")
    /** The letters' own colour: a letter over a colour bar. */
    val TextFill = icon("textfill", "M6.5 15L12 3.5 17.5 15M8.4 11h7.2", "F" + rr(4f, 17.5f, 16f, 3.5f, 1.5f))
    /** A hollow letter: its outline. */
    val TextOutline = icon("textoutline", "M3.8 19.5L10.2 4.5h3.6l6.4 15h-4l-1.3-3.3H9.1l-1.3 3.3zM10.4 13h3.2L12 8.7z")
    /** A letter on its box. */
    val TextBox = icon("textbox", "S" + rr(3f, 4f, 18f, 16f, 3f), rr(3f, 4f, 18f, 16f, 3f), "M8 16.5L12 7.5l4 9M9.4 13.5h5.2")

    // Picture adjustments.
    val Intensity = icon("intensity", circle(12f, 12f, 8.5f), "S" + circle(12f, 12f, 4.5f), circle(12f, 12f, 4.5f), "F" + circle(12f, 12f, 1.5f))
    val Brightness = icon("brightness", "S" + circle(12f, 12f, 4f), circle(12f, 12f, 4f),
        "M12 2.5v2M12 19.5v2M2.5 12h2M19.5 12h2M5.3 5.3l1.4 1.4M17.3 17.3l1.4 1.4M5.3 18.7l1.4-1.4M17.3 6.7l1.4-1.4")
    val Contrast = icon("contrast", circle(12f, 12f, 8.5f), "FM12 3.5a8.5 8.5 0 0 1 0 17z")
    private const val DROP = "M12 3.5c3 3.6 6 7 6 10.5a6 6 0 0 1-12 0c0-3.5 3-6.9 6-10.5z"
    val Saturation = icon("saturation", "S$DROP", DROP, "M9.3 14.3a2.7 2.7 0 0 0 2.2 2.4")
    val Temperature = icon("temperature", "M10 13.5V5a2 2 0 0 1 4 0v8.5a4 4 0 1 1-4 0z", "M12 16.5V9", "F" + circle(12f, 17f, 1.9f), "M17 6h2.5M17 9.5h2.5")
    /** A ramp up from nothing: fades in. [FadeOut] is the same ramp going down. */
    val FadeIn = icon("fadein", "SM3.5 19L20.5 5v14z", "M3.5 19L20.5 5v14z")
    val FadeOut = icon("fadeout", "SM3.5 5l17 14H3.5z", "M3.5 5l17 14H3.5z")

    // Transitions: each drawn as what it does.
    val Cut = icon("cut", circle(6.5f, 6.5f, 2.5f), circle(6.5f, 17.5f, 2.5f), "M8.6 8L20 18M8.6 16L20 6")
    val Crossfade = icon("crossfade", "S" + circle(9f, 12f, 5.5f), circle(9f, 12f, 5.5f), circle(15f, 12f, 5.5f))
    val Slide = icon("slide", "S" + rr(8.5f, 5.5f, 12.5f, 13f, 2.5f), rr(8.5f, 5.5f, 12.5f, 13f, 2.5f), "M3 9h2.5M2 12h3.5M3 15h2.5")
    val Zoom = icon("zoom", "S" + rr(8f, 8f, 8f, 8f, 1.5f), rr(8f, 8f, 8f, 8f, 1.5f), "M3.5 8V3.5H8M16 3.5h4.5V8M20.5 16v4.5H16M8 20.5H3.5V16")

    // Captions and audio.
    /** Find the language on its own. */
    val Globe = icon("globe", circle(12f, 12f, 8.5f), "M3.5 12h17",
        "M12 3.5c-2.4 2.4-3.5 5.3-3.5 8.5s1.1 6.1 3.5 8.5M12 3.5c2.4 2.4 3.5 5.3 3.5 8.5s-1.1 6.1-3.5 8.5")
    /** A hesitation ("ehm") taken out: the speech bubble with its dots struck. */
    val Filler = icon("filler", BUBBLE, "F" + circle(8.5f, 11f, 1.15f), "F" + circle(12f, 11f, 1.15f), "F" + circle(15.5f, 11f, 1.15f), "M2.5 2.5l19 19")

    // Export presets: where the video goes.
    /** Vertical video for the phone. */
    val Vertical = icon("vertical", "S" + rr(7f, 2.5f, 10f, 19f, 2.5f), rr(7f, 2.5f, 10f, 19f, 2.5f), "FM10.8 9.3v5.4l4.2-2.7z")
    /** A wide screen, for a video site. */
    val Widescreen = icon("widescreen", "S" + rr(2.5f, 5.5f, 19f, 13f, 3f), rr(2.5f, 5.5f, 19f, 13f, 3f), "FM10 9.3v5.4l4.5-2.7z")
    /** Smooth: a stopwatch, many frames a second. */
    val Smooth = icon("smooth", "S" + circle(12f, 13.5f, 7.5f), circle(12f, 13.5f, 7.5f), "M12 13.5l3-3", "M10 3h4M12 3v3", "M19 5.5l1.5 1.5")
    /** Smaller file: the frame squeezed in from its corners. */
    val Smaller = icon("smaller", "S" + rr(8.5f, 8.5f, 7f, 7f, 1.5f), rr(8.5f, 8.5f, 7f, 7f, 1.5f),
        "M3.5 3.5L6.5 6.5M6.5 3.8v2.7H3.8M20.5 3.5l-3 3M17.5 3.8v2.7h2.7M3.5 20.5l3-3M3.8 17.5h2.7v2.7M20.5 20.5l-3-3M20.2 17.5h-2.7v2.7")
    /** Small enough to send in a message. */
    val PaperPlane = icon("paperplane", "SM21 3L3 10.5l7 2.5 2.5 7z", "M21 3L3 10.5l7 2.5 2.5 7z", "M21 3L10 13")

    /** A five-pointed star as path data; the stroke's round joins soften its points. */
    private fun star(cx: Float, cy: Float, outer: Float, inner: Float): String {
        val sb = StringBuilder()
        for (i in 0 until 10) {
            val r = if (i % 2 == 0) outer else inner
            val a = -PI / 2 + i * PI / 5
            sb.append(if (i == 0) "M" else "L").append("${(cx + r * cos(a)).r2()} ${(cy + r * sin(a)).r2()}")
        }
        return sb.append("z").toString()
    }

    // Stickers and effects.
    /** A sticker with its corner peeling up: the peel is what makes it a sticker. */
    private const val STICKER = "M6 3.5h12a2.5 2.5 0 0 1 2.5 2.5v7.5l-7 7H6a2.5 2.5 0 0 1-2.5-2.5V6A2.5 2.5 0 0 1 6 3.5z"
    private const val PEEL = "M20.5 13.5H16a2.5 2.5 0 0 0-2.5 2.5v4.5"
    val Sticker = icon("sticker", STICKER, "S${PEEL}z", PEEL, "M8.5 8.3v.6M13.5 8.3v.6", "M8 12a3.6 3.6 0 0 0 4.2 1.2")
    /** A magic wand with its spark. */
    /** A frame held still between two shakes, steady cross in the middle. */
    val Stabilize = icon("stabilize", "S" + rr(6f, 5f, 12f, 14f, 2.5f), rr(6f, 5f, 12f, 14f, 2.5f), "M12 10v4M10 12h4",
        "M3.5 8.5l-1.2 1.75 1.2 1.75-1.2 1.75 1.2 1.75", "M20.5 8.5l1.2 1.75-1.2 1.75 1.2 1.75-1.2 1.75")
    /** A person inside the corners of a cut. */
    val RemoveBackground = icon("remove-bg", "S" + PERSON_BODY + "z", circle(12f, 9.5f, 2.6f), PERSON_BODY,
        "M3 7.5V5a2 2 0 0 1 2-2h2.5M16.5 3H19a2 2 0 0 1 2 2v2.5M21 16.5V19a2 2 0 0 1-2 2h-2.5M7.5 21H5a2 2 0 0 1-2-2v-2.5")
    /** Half of a picture as it was, half as it is. */
    val Compare = icon("compare", "S" + "M12 4H6a2.5 2.5 0 0 0-2.5 2.5v11A2.5 2.5 0 0 0 6 20h6z", rr(3.5f, 4f, 17f, 16f, 2.5f), "M12 2.5v19")
    // How the picture moves at each Stabilize level: from a hard shake to a straight, held line.
    val ShakeHard = icon("shake-hard", "M2.5 12l2.4-5 3 10 3-10 3 10 3-10 2.4 5")
    val ShakeLight = icon("shake-light", "M2.5 12l3-3.2 3 6.4 3-6.4 3 6.4 3-6.4 3 3.2")
    val ShakeSoft = icon("shake-soft", "M2.5 12c2.2-2.4 4.1-2.4 6.3 0s4.1 2.4 6.3 0 4.1-2.4 6.4 0")
    val ShakeNone = icon("shake-none", "M2.5 12h19", "F" + circle(12f, 12f, 1.8f))
    /** Something held in the middle of its frame. */
    val HoldSubject = icon("hold-subject", "F" + circle(12f, 12f, 3.6f),
        "M3.5 8V6A2.5 2.5 0 0 1 6 3.5h2M16 3.5h2A2.5 2.5 0 0 1 20.5 6v2M20.5 16v2a2.5 2.5 0 0 1-2.5 2.5h-2M8 20.5H6A2.5 2.5 0 0 1 3.5 18v-2")
    /** The picture's own background, for the Off choice of Remove background. */
    val BackdropOriginal = icon("backdrop-original", rr(3f, 4f, 18f, 16f, 2.5f), "M3.5 17l5-5 4 4 2.5-2.5 5.5 5.5", circle(16f, 8.5f, 1.6f))
    // What Remove background keeps.
    val KeepPerson = icon("keep-person", "S" + circle(12f, 8f, 4f), circle(12f, 8f, 4f), "M4.5 20.5a7.5 7.5 0 0 1 15 0")
    /** A round-eared toy sitting on a ledge while lines rush by behind it. */
    val KeepStill = icon("keep-still", "S" + circle(12f, 13f, 5f), circle(12f, 13f, 5f), circle(8.3f, 8.2f, 1.7f), circle(15.7f, 8.2f, 1.7f), "M3 19.5h18", "M2.5 6h3M2 10.5h2.5M19 6h2.5M19.5 10.5H22")
    /** The same toy in solid white on its ledge, in front of each drawn backdrop. */
    val StillThing = icon("still-thing", "F" + circle(12f, 13.4f, 5.2f), "F" + circle(8f, 8.6f, 2.1f), "F" + circle(16f, 8.6f, 2.1f), "FM0 18h24v6H0z")
    /** A person in solid white, standing in front of each drawn backdrop. */
    val Person = icon("person", "F" + circle(12f, 9.5f, 4.4f), "FM3 24a9 9 0 0 1 18 0z")
    val Effects = icon("effects", "M4 20L13.5 10.5", "S" + twinkle(16.5f, 7.5f, 4.5f), twinkle(16.5f, 7.5f, 4.5f),
        "M6.5 4v3M5 5.5h3M19.5 15.5v3M18 17h3")
    val Recent = icon("recent", "S" + circle(12f, 12f, 8.5f), circle(12f, 12f, 8.5f), "M12 7.5V12l3 2")
    val Search = icon("search", "S" + circle(10.5f, 10.5f, 6.5f), circle(10.5f, 10.5f, 6.5f), "M15.3 15.3l5.2 5.2")
    val StickerFaces = icon("sticker-faces", "S" + circle(12f, 12f, 8.5f), circle(12f, 12f, 8.5f),
        "F" + circle(9f, 10f, 1.2f), "F" + circle(15f, 10f, 1.2f), "M8 14a4.6 4.6 0 0 0 8 0")
    private const val HEART = "M12 20.5s-6.5-4-6.5-8.6a3.6 3.6 0 0 1 6.5-2.2A3.6 3.6 0 0 1 18.5 11.9c0 4.6-6.5 8.6-6.5 8.6z"
    val StickerReactions = icon("sticker-reactions", "S$HEART", HEART, "M12 3v2.5M5.5 4.5l1.4 2M18.5 4.5l-1.4 2")
    val StickerArrows = icon("sticker-arrows", "M4.5 19.5c0-7 4.5-11.5 13-11.5", "M14 4l4 4-4 4")
    private val STAR = star(9f, 9.5f, 6.5f, 3f)
    val StickerShapes = icon("sticker-shapes", "S$STAR", STAR, circle(16f, 16f, 4.5f))
    val StickerFrames = icon("sticker-frames", rr(3f, 3f, 18f, 18f, 2.5f), "S" + rr(7.5f, 7.5f, 9f, 9f, 1.5f), rr(7.5f, 7.5f, 9f, 9f, 1.5f),
        "M3.8 3.8l3.9 3.9M20.2 3.8l-3.9 3.9M3.8 20.2l3.9-3.9M20.2 20.2l-3.9-3.9")
    val StickerLabels = icon("sticker-labels", "S" + rr(2.5f, 6f, 19f, 12f, 3f), rr(2.5f, 6f, 19f, 12f, 3f),
        "F" + twinkle(8f, 12f, 3f), "M12.5 12h5")
    /** A ball leaving its motion lines behind: the In/Out animation picker. */
    val Animate = icon("animate", "S" + circle(15.5f, 8.5f, 4.5f), circle(15.5f, 8.5f, 4.5f),
        "M3.5 20.5l5-5M3.5 15l3-3M9 20.5l3-3")

    // In and Out animations of a sticker or a text.
    val MotionNone = icon("motion-none", circle(12f, 12f, 8.5f), "M6 18L18 6")
    /** A small square popping up to its full size, with a spring at the corner it grows towards. */
    val MotionPop = icon("motion-pop", rr(3.5f, 7f, 13.5f, 13.5f, 2.5f), "S" + rr(3.5f, 13f, 7.5f, 7.5f, 2f), rr(3.5f, 13f, 7.5f, 7.5f, 2f),
        "M19.5 4.5l2-2M20 8.5h2.5M15.5 2v2.5")
    /** Half a square still there, the other half fading to dots. */
    val MotionFade = icon("motion-fade", "SM12 4H6.5A2.5 2.5 0 0 0 4 6.5v11A2.5 2.5 0 0 0 6.5 20H12z",
        "M12 4H6.5A2.5 2.5 0 0 0 4 6.5v11A2.5 2.5 0 0 0 6.5 20H12",
        "M16 4h.01M19.3 4.7h.01M20 8h.01M20 12h.01M20 16h.01M19.3 19.3h.01M16 20h.01")
    val MotionSlideIn = icon("motion-slide-in", "S" + rr(11f, 5.5f, 10f, 13f, 2.5f), rr(11f, 5.5f, 10f, 13f, 2.5f), "M2.5 12h5.5M5.5 9l3 3-3 3")
    val MotionSlideOut = icon("motion-slide-out", "S" + rr(3f, 5.5f, 10f, 13f, 2.5f), rr(3f, 5.5f, 10f, 13f, 2.5f), "M16 12h5.5M18.5 9l3 3-3 3")
    /** See-through: the solid half soft, the other half a checkerboard. */
    val Opacity = icon("opacity", "SM12 3.5H6A2.5 2.5 0 0 0 3.5 6v12A2.5 2.5 0 0 0 6 20.5H12z", rr(3.5f, 3.5f, 17f, 17f, 2.5f),
        "FM12 3.5h4.25v4.25H12zM16.25 7.75h4.25V12h-4.25zM12 12h4.25v4.25H12zM16.25 16.25h4.25v1.75a2.5 2.5 0 0 1-2.5 2.5h-1.75z")

    // Video effects.
    val FxShake = icon("fx-shake", "S" + rr(7.5f, 4.5f, 9f, 15f, 2.5f), rr(7.5f, 4.5f, 9f, 15f, 2.5f), "M4.5 8.5v7M2 10.5v3M19.5 8.5v7M22 10.5v3")
    val FxZoomPulse = icon("fx-zoom-pulse", rr(3f, 3f, 18f, 18f, 3f), "S" + rr(7f, 7f, 10f, 10f, 2.5f), rr(7f, 7f, 10f, 10f, 2.5f),
        "F" + rr(10.5f, 10.5f, 3f, 3f, 1f))
    /** The picture torn into slices that slipped sideways. */
    val FxGlitch = icon("fx-glitch", rr(2.5f, 4f, 14f, 4.5f, 1.5f), "S" + rr(6.5f, 9.75f, 15f, 4.5f, 1.5f), rr(6.5f, 9.75f, 15f, 4.5f, 1.5f),
        rr(4f, 15.5f, 13f, 4.5f, 1.5f), "F" + rr(19f, 4.5f, 2.5f, 2.5f, .6f), "F" + rr(19.5f, 16.5f, 2f, 2f, .5f))
    val FxRgbSplit = icon("fx-rgb-split", circle(7.5f, 12f, 5f), "S" + circle(12f, 12f, 5f), circle(12f, 12f, 5f), circle(16.5f, 12f, 5f))
    val FxVhs = icon("fx-vhs", "S" + rr(2.5f, 5f, 19f, 14f, 2.5f), rr(2.5f, 5f, 19f, 14f, 2.5f), circle(8.5f, 11f, 2.2f), circle(15.5f, 11f, 2.2f),
        "M8.5 8.8h7", "M7.5 19l1.2-2.5h6.6l1.2 2.5")
    /** A drop going soft at its edge. */
    private const val BLUR_DROP = "M10 3.5c3 3.6 6 7 6 10.5a6 6 0 0 1-12 0c0-3.5 3-6.9 6-10.5z"
    val FxBlur = icon("fx-blur", "S$BLUR_DROP", BLUR_DROP, "M19 9h.01M20.5 13h.01M19 17h.01M21.5 5.5h.01M22 17.5h.01")
    /** Light spilling in from a corner. */
    val FxLightLeak = icon("fx-light-leak", rr(3f, 3f, 18f, 18f, 2.5f), "SM5.5 3h5a7.5 7.5 0 0 1-7.5 7.5v-5a2.5 2.5 0 0 1 2.5-2.5z",
        "M10.5 3a7.5 7.5 0 0 1-7.5 7.5", "M13.4 6.4l4.7 1.7M11.4 11.4l4.6 4.6M6.4 13.4l1.7 4.7")
    val FxFlash = icon("fx-flash", "SM13.5 2.5L5.5 13.5h6l-1 8 8-11h-6z", "M13.5 2.5L5.5 13.5h6l-1 8 8-11h-6z", "M19.5 3.5l-1.5 2M21 7.5h-2")

    /** Every icon with its name, for the icon sheet golden that keeps the set coherent. */
    val all: List<Pair<String, ImageVector>> by lazy {
        listOf(
            "Play" to Play, "Pause" to Pause, "Back" to Back, "Close" to Close, "Plus" to Plus, "Check" to Check,
            "Undo" to Undo, "Redo" to Redo, "Split" to Split, "Delete" to Delete, "Duplicate" to Duplicate, "Speed" to Speed,
            "Volume" to Volume, "Mute" to Mute, "Text" to Text, "Music" to Music, "Transition" to Transition, "Format" to Format,
            "Export" to Export, "Settings" to Settings, "Scan" to Scan, "Server" to Server, "Chat" to Chat, "Film" to Film,
            "Warning" to Warning, "Adjust" to Adjust, "Crop" to Crop, "Rotate" to Rotate, "Flip" to Flip, "FlipV" to FlipV,
            "Keyframe" to Keyframe, "Reverse" to Reverse, "Freeze" to Freeze, "Denoise" to Denoise, "SlowMo" to SlowMo,
            "Reframe" to Reframe, "Captions" to Captions, "Silence" to Silence, "Overlay" to Overlay, "Cloud" to Cloud,
            "Saved" to Saved, "Saving" to Saving, "Offline" to Offline, "Mic" to Mic, "Send" to Send, "Stop" to Stop,
            "Replay" to Replay, "Plug" to Plug, "Reel" to Reel, "Agent" to Agent,
            "Styles" to Styles, "Font" to Font, "Colour" to Colour, "Bold" to Bold, "Caps" to Caps, "TextFill" to TextFill,
            "TextOutline" to TextOutline, "TextBox" to TextBox, "Intensity" to Intensity, "Brightness" to Brightness, "Contrast" to Contrast,
            "Saturation" to Saturation, "Temperature" to Temperature, "FadeIn" to FadeIn, "FadeOut" to FadeOut, "Cut" to Cut,
            "Crossfade" to Crossfade, "Slide" to Slide, "Zoom" to Zoom, "Globe" to Globe, "Filler" to Filler, "Vertical" to Vertical,
            "Widescreen" to Widescreen, "Smooth" to Smooth, "Smaller" to Smaller, "PaperPlane" to PaperPlane,
            "KeyframeOn" to KeyframeOn, "KeyframePrev" to KeyframePrev, "KeyframeNext" to KeyframeNext, "SlowZoom" to SlowZoom,
            "Paste" to Paste, "EaseLinear" to EaseLinear, "EaseIn" to EaseIn, "EaseOut" to EaseOut, "EaseInOut" to EaseInOut,
            "Sticker" to Sticker, "Effects" to Effects, "Recent" to Recent, "Search" to Search, "StickerFaces" to StickerFaces,
            "StickerReactions" to StickerReactions, "StickerArrows" to StickerArrows, "StickerShapes" to StickerShapes,
            "StickerFrames" to StickerFrames, "StickerLabels" to StickerLabels, "Animate" to Animate, "MotionNone" to MotionNone,
            "MotionPop" to MotionPop, "MotionFade" to MotionFade, "MotionSlideIn" to MotionSlideIn, "MotionSlideOut" to MotionSlideOut,
            "Opacity" to Opacity, "FxShake" to FxShake, "FxZoomPulse" to FxZoomPulse, "FxGlitch" to FxGlitch, "FxRgbSplit" to FxRgbSplit,
            "FxVhs" to FxVhs, "FxBlur" to FxBlur, "FxLightLeak" to FxLightLeak, "FxFlash" to FxFlash,
        )
    }
}

/** The agent's outline on the 24 grid, shared by the one-colour [Icons.Agent] and the coloured [Art.AgentFace]. */
internal object AgentShape {
    /** The slate: a rounded bubble with the app icon's tail at the bottom left. */
    const val SLATE = "M6 10.5h12a2 2 0 0 1 2 2v3.5a3.5 3.5 0 0 1-3.5 3.5H9.8L6.4 21.6a.5.5 0 0 1-.8-.5l.5-1.9A3.5 3.5 0 0 1 4 16v-3.5a2 2 0 0 1 2-2z"
    /** The clapper, tilted open like the bar of the app icon. */
    const val CLAPPER = "M4.6 8.4l13.6-3.1 1.3-2.4L5.9 6z"
}
