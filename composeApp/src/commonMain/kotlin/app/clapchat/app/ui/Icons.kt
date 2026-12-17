package app.clapchat.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * The app's own icon set: 24 px grid, one 2 px stroke, rounded caps and joins (docs/STYLE.md).
 * Each icon is one or more SVG paths; filled shapes are marked with a leading "F".
 */
object Icons {
    private fun icon(name: String, vararg paths: String): ImageVector {
        val b = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        for (p in paths) {
            if (p.startsWith("F")) b.addPath(addPathNodes(p.drop(1)), fill = SolidColor(Color.White))
            else b.addPath(
                addPathNodes(p), stroke = SolidColor(Color.White), strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            )
        }
        return b.build()
    }

    val Play = icon("play", "FM8 5.5v13a1 1 0 0 0 1.5.86l10.4-6.5a1 1 0 0 0 0-1.72L9.5 4.64A1 1 0 0 0 8 5.5z")
    val Pause = icon("pause", "FM7 5h3v14H7zM14 5h3v14h-3z")
    val Back = icon("back", "M15 5l-7 7 7 7")
    val Close = icon("close", "M6 6l12 12M18 6L6 18")
    val Plus = icon("plus", "M12 5v14M5 12h14")
    val Check = icon("check", "M5 12.5l4.5 4.5L19 7.5")
    val Undo = icon("undo", "M9 7L5 11l4 4", "M5 11h9a5 5 0 0 1 0 10h-2")
    val Redo = icon("redo", "M15 7l4 4-4 4", "M19 11h-9a5 5 0 0 0 0 10h2")
    val Split = icon("split", "M12 3v18", "M8 7H5a1 1 0 0 0-1 1v8a1 1 0 0 0 1 1h3M16 7h3a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1h-3")
    val Delete = icon("delete", "M4 7h16M10 11v6M14 11v6", "M6 7l1 12a2 2 0 0 0 2 2h6a2 2 0 0 0 2-2l1-12M9 7V4h6v3")
    val Duplicate = icon("duplicate", "M9 9h10a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H9a1 1 0 0 1-1-1V10a1 1 0 0 1 1-1z", "M5 15H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v1")
    val Speed = icon("speed", "M4.5 17a8.5 8.5 0 1 1 15 0", "M12 13l4-5")
    val Volume = icon("volume", "M4 9h4l5-4v14l-5-4H4z", "M16.5 8.5a5 5 0 0 1 0 7M19 6a8.5 8.5 0 0 1 0 12")
    val Mute = icon("mute", "M4 9h4l5-4v14l-5-4H4z", "M17 9l5 6M22 9l-5 6")
    val Text = icon("text", "M5 6V4h14v2M12 4v16M9 20h6")
    val Music = icon("music", "M9 18V5l11-2v13", "M9 18a3 3 0 1 1-6 0 3 3 0 0 1 6 0zM20 16a3 3 0 1 1-6 0 3 3 0 0 1 6 0z")
    /** Two frames meeting at a cut: never a diamond, which is [Keyframe]. */
    val Transition = icon("transition", "M3 6l9 6-9 6z", "M21 6l-9 6 9 6z")
    val Format = icon("format", "M7 3h10a1 1 0 0 1 1 1v16a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z")
    val Export = icon("export", "M12 15V3M7 8l5-5 5 5", "M4 14v5a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-5")
    val Settings = icon("settings", "M12 15a3 3 0 1 0 0-6 3 3 0 0 0 0 6z",
        "M19.4 15a1.7 1.7 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.8-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1.1-1.5 1.7 1.7 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.8 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.5-1.1 1.7 1.7 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.8.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.8V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1z")
    val Scan = icon("scan", "M4 8V5a1 1 0 0 1 1-1h3M16 4h3a1 1 0 0 1 1 1v3M20 16v3a1 1 0 0 1-1 1h-3M8 20H5a1 1 0 0 1-1-1v-3", "M4 12h16")
    val Server = icon("server", "M4 4h16v6H4zM4 14h16v6H4z", "M8 7h.01M8 17h.01")
    val Chat = icon("chat", "M21 12a8 8 0 0 1-11.6 7.1L4 20l1-4.6A8 8 0 1 1 21 12z", "M8.5 12h.01M12 12h.01M15.5 12h.01")
    val Film = icon("film", "M4 4h16v16H4z", "M8 4v16M16 4v16M4 9h4M4 15h4M16 9h4M16 15h4")
    val Warning = icon("warning", "M12 4l9 16H3z", "M12 10v4M12 17h.01")
    val Adjust = icon("adjust", "M4 7h9M17 7h3M4 17h3M11 17h9", "M15 5v4M9 15v4")
    val Crop = icon("crop", "M6 2v14a2 2 0 0 0 2 2h14", "M2 6h14a2 2 0 0 1 2 2v14")
    val Rotate = icon("rotate", "M20 11a8 8 0 1 0-2.3 5.7", "M20 4v7h-7")
    val Flip = icon("flip", "M12 3v18", "M9 7L4 17h5zM15 7l5 10h-5z")
    val FlipV = icon("flipv", "M3 12h18", "M7 9L17 4v5zM7 15l10 5v-5z")
    val Keyframe = icon("keyframe", "M12 4l6 8-6 8-6-8z")
    /** Rewind: two triangles pointing back, unlike the curved arrow of [Undo]. */
    val Reverse = icon("reverse", "M11 6v12l-8-6z", "M21 6v12l-8-6z")
    val Freeze = icon("freeze", "M12 2v20M4.5 6.5l15 11M19.5 6.5l-15 11")
    val Denoise = icon("denoise", "M3 12h2l2-5 3 10 3-12 3 9 2-2h3")
    val SlowMo = icon("slowmo", "M12 21a9 9 0 1 1 0-18 9 9 0 0 1 0 18z", "M12 7v5l3 2")
    val Reframe = icon("reframe", "M8 3h8v18H8z", "M3 8v8M21 8v8")
    val Captions = icon("captions", "M3 5h18v14H3z", "M7 12h4M13 12h4M7 15h10")
    val Silence = icon("silence", "M3 12h3M18 12h3", "M8 8v8M16 8v8M11 12h2")
    val Overlay = icon("overlay", "M3 4h18v16H3z", "M12 12h7v6h-7z")
    val Cloud = icon("cloud", "M7 18a4.5 4.5 0 0 1-.5-9 6 6 0 0 1 11.4 1.5A4 4 0 0 1 17.5 18z")

    // Save state by shape, not words: a cloud with a check, an arrow while saving, struck through when offline.
    private const val SAVE_CLOUD = "M7 19a4.5 4.5 0 0 1-.5-9 6 6 0 0 1 11.4 1.5A4 4 0 0 1 17.5 19z"
    val Saved = icon("saved", SAVE_CLOUD, "M9.5 14.5l2 2 3.5-3.5")
    val Saving = icon("saving", SAVE_CLOUD, "M12 17v-5M9.8 14.2l2.2-2.2 2.2 2.2")
    val Offline = icon("offline", SAVE_CLOUD, "M3 3l18 18")
    val Mic = icon("mic", "M12 3a3 3 0 0 1 3 3v6a3 3 0 0 1-6 0V6a3 3 0 0 1 3-3z", "M5.5 11a6.5 6.5 0 0 0 13 0M12 17.5V21")
    val Send = icon("send", "M12 19V5M6 11l6-6 6 6")
    val Stop = icon("stop", "FM7 6h10a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1z")
    /** Play it again: a circular arrow around a small play mark. */
    val Replay = icon("replay", "M4 12a8 8 0 1 0 2.4-5.7", "M4 4v4.5h4.5", "FM10.5 9.2v5.6l4.5-2.8z")
}
