package app.clapchat.app.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Colours from docs/STYLE.md. Change them there first. */
object Palette {
    val background = Color(0xFF0B0E14)
    val surface = Color(0xFF131822)
    val surfaceRaised = Color(0xFF1A2130)
    val border = Color(0xFF252D3B)
    /** Fill of a control you can pick but have not: visibly a button on [surfaceRaised], not text. */
    val control = Color(0xFF313B4E)
    val text = Color(0xFFDCE6EF)
    val textSecondary = Color(0xFF93A1B2)
    val accent = Color(0xFF4FC3F7)
    val onAccent = Color(0xFF04121B)
    val success = Color(0xFF4CAF50)
    val warning = Color(0xFFFFB300)
    val danger = Color(0xFFFF4D4D)
    /** The app icon's orange: only on the agent's clapper and small touches in pictures, never on controls. */
    val brand = Color(0xFFDC7036)
    /** The agent's slate: the warm white of the app icon. */
    val agentSlate = Color(0xFFF3EEE7)
    /** Tints that tell the timeline lanes apart. */
    val textLane = Color(0xFFB388FF)
    val musicLane = Color(0xFF69F0AE)
    val overlayLane = Color(0xFFFFB74D)
    val captionLane = Color(0xFF80CBC4)
    /** A voice-over: warm, a person speaking. */
    val voiceLane = Color(0xFFFF8A80)
    /** Sound taken out of a clip: the blue of the clips it came from. */
    val soundLane = Color(0xFF82B1FF)
    /** A sound effect: a short bright spark. */
    val effectLane = Color(0xFFFFE57F)
    /** A sticker: playful pink, apart from texts and overlays. */
    val stickerLane = Color(0xFFFF80AB)
    /** A video effect over a stretch of the picture. */
    val videoFxLane = Color(0xFF8C9EFF)
}

/** Motion tokens: short, consistent durations and one spring for everything that is dragged. */
object Motion {
    const val SHORT = 150
    const val MEDIUM = 220
    const val LONG = 300
    fun <T> standard() = tween<T>(MEDIUM)
    fun <T> bouncy() = spring<T>(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow)
    fun <T> snappy() = spring<T>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
}

private val tabular = "tnum"

object Type {
    val title = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Palette.text)
    val heading = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Palette.text)
    val body = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Normal, color = Palette.text)
    val label = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Palette.text)
    val caption = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal, color = Palette.textSecondary)
    /** Timecodes: tabular figures so the digits do not dance while playing. */
    val timecode = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Palette.text, fontFeatureSettings = tabular)
}

@Composable
fun ClapchatTheme(content: @Composable () -> Unit) {
    val frames = remember { PreviewFrames() }
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Palette.accent,
            onPrimary = Palette.onAccent,
            secondary = Palette.accent,
            background = Palette.background,
            onBackground = Palette.text,
            surface = Palette.surface,
            onSurface = Palette.text,
            surfaceVariant = Palette.surfaceRaised,
            onSurfaceVariant = Palette.textSecondary,
            surfaceContainer = Palette.surface,
            surfaceContainerHigh = Palette.surfaceRaised,
            surfaceContainerLow = Palette.surface,
            outline = Palette.border,
            outlineVariant = Palette.border,
            error = Palette.danger,
        ),
        shapes = Shapes(
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(14.dp),
            large = RoundedCornerShape(20.dp),
            extraLarge = RoundedCornerShape(28.dp),
        ),
        typography = Typography(
            bodyLarge = Type.body,
            bodyMedium = Type.body,
            labelLarge = Type.label,
            titleLarge = Type.title,
            titleMedium = Type.heading,
        ),
    ) { CompositionLocalProvider(LocalPreviewFrames provides frames, content = content) }
}
