package app.clapchat.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.clapchat.app.ui.Icons.circle
import app.clapchat.app.ui.Icons.rr

/** How the agent looks in a picture: awake, asleep (not set up yet) or worried (no connection). */
enum class Mood { Happy, Sleepy, Worried }

/**
 * Small vector pictures in the brand colours: the agent's face and the empty states. Each picture says what
 * the words under it say (no projects, nothing asked yet, no connection, the agent asleep), so an empty
 * screen still feels finished. They are ImageVectors so they stay crisp and cost nothing to ship.
 */
object Art {
    private val ink = Palette.background
    private val slate = Palette.agentSlate

    /** The agent in colour, on the 24 grid: the clapperboard of the app icon with a face. */
    val AgentFace: ImageVector = picture("agent-face", 24f, 24f) { agent(0f, 0f, 1f, Mood.Happy) }
    val AgentAsleep: ImageVector = picture("agent-asleep", 24f, 24f) { agent(0f, 0f, 1f, Mood.Sleepy) }

    val NoProjects: ImageVector = picture("no-projects", 160f, 120f) {
        glow(80f, 62f)
        group(rotate = -12f, pivotX = 52f, pivotY = 58f) {
            fill(rr(26f, 34f, 52f, 40f, 7f), Palette.surfaceRaised)
            line(rr(26f, 34f, 52f, 40f, 7f), Palette.border, 1.5f)
            fill(rr(31f, 44f, 42f, 20f, 3f), Palette.control)
            for (i in 0 until 5) {
                fill(rr(31.5f + i * 8.5f, 37.5f, 4.5f, 3.5f, 1f), Palette.border)
                fill(rr(31.5f + i * 8.5f, 67f, 4.5f, 3.5f, 1f), Palette.border)
            }
        }
        group(rotate = 10f, pivotX = 108f, pivotY = 54f) {
            fill(rr(82f, 30f, 52f, 40f, 7f), Palette.control)
            line(rr(82f, 30f, 52f, 40f, 7f), Palette.border, 1.5f)
            fill("M88 64l12-14 8 9 6-6 14 11z", Palette.accent, 0.55f)
            fill(circle(121f, 42f, 4.5f), Palette.brand)
        }
        shadow(80f, 97f, 19f)
        agent(56f, 44f, 2f, Mood.Happy)
        fill(circle(105f, 84f, 9f), Palette.accent)
        line("M105 79.5v9M100.5 84h9", Palette.onAccent, 2.2f)
        sparkle(32f, 24f, 5f, Palette.brand)
        sparkle(134f, 90f, 4f, Palette.accent)
        sparkle(124f, 16f, 3f, Palette.text, 0.6f)
    }

    val ChatEmpty: ImageVector = picture("chat-empty", 160f, 104f) {
        glow(70f, 56f)
        shadow(62f, 97f, 18f)
        agent(36f, 42f, 2.15f, Mood.Happy)
        fill(rr(92f, 14f, 50f, 30f, 13f), Palette.surfaceRaised)
        line(rr(92f, 14f, 50f, 30f, 13f), Palette.border, 1.5f)
        fill("M101 41l-5 10 13-7.5z", Palette.surfaceRaised)
        fill(circle(105f, 29f, 3.2f), Palette.accent)
        fill(circle(117f, 29f, 3.2f), Palette.accent, 0.7f)
        fill(circle(129f, 29f, 3.2f), Palette.accent, 0.4f)
        sparkle(26f, 28f, 4.5f, Palette.brand)
        sparkle(140f, 64f, 3.5f, Palette.accent)
    }

    val Offline: ImageVector = picture("offline", 160f, 104f) {
        glow(70f, 56f)
        shadow(52f, 97f, 18f)
        agent(28f, 42f, 2f, Mood.Worried)
        group(translationX = 92f, translationY = 18f, scale = 2.4f) {
            fill(CLOUD, Palette.control)
            line(CLOUD, Palette.textSecondary, 0.75f)
        }
        line("M104 26l34 38", Palette.background, 7f)
        line("M104 26l34 38", Palette.warning, 3f)
        line("M80 74h.01M86 74h.01M92 74h.01", Palette.textSecondary, 3f)
        sparkle(146f, 18f, 3.5f, Palette.text, 0.5f)
    }

    /** The microphone is not allowed: the agent, a little worried, beside a microphone with a gentle slash. */
    val NoMicrophone: ImageVector = picture("no-microphone", 160f, 104f) {
        glow(70f, 56f)
        shadow(52f, 97f, 18f)
        agent(28f, 42f, 2f, Mood.Worried)
        fill(rr(104f, 18f, 22f, 40f, 11f), Palette.control)
        line(rr(104f, 18f, 22f, 40f, 11f), Palette.textSecondary, 2f)
        line("M95 46a20 20 0 0 0 40 0M115 66v12M106 78h18", Palette.textSecondary, 2.4f)
        line("M98 20l36 52", Palette.background, 7f)
        line("M98 20l36 52", Palette.voiceLane, 3f)
        sparkle(146f, 20f, 3.5f, Palette.text, 0.5f)
    }

    val NotSetUp: ImageVector = picture("not-set-up", 160f, 104f) {
        glow(78f, 56f)
        shadow(78f, 97f, 18f)
        agent(52f, 42f, 2.15f, Mood.Sleepy)
        line("M106 34h8l-8 9h8", Palette.textSecondary, 2.2f)
        line("M120 20h5.5l-5.5 6.5h5.5", Palette.textSecondary, 1.8f, 0.7f)
        group(translationX = 118f, translationY = 66f, scale = 1.4f, rotate = -35f, pivotX = 12f, pivotY = 12f) {
            fill("M6.5 7.5h11v3a5.5 5.5 0 0 1-11 0z", Palette.control)
            line("M9 3.5v4M15 3.5v4M6.5 7.5h11v3a5.5 5.5 0 0 1-11 0zM12 16v4.5", Palette.textSecondary, 1.4f)
        }
        sparkle(30f, 30f, 4f, Palette.brand, 0.8f)
    }

    private const val CLOUD = "M7.5 18.5a4.5 4.5 0 0 1-.6-8.96A6 6 0 0 1 18.3 10.6 4 4 0 0 1 17.5 18.5z"

    /** The agent at ([x], [y]) on its 24 grid scaled by [s]. */
    private fun ImageVector.Builder.agent(x: Float, y: Float, s: Float, mood: Mood) = group(translationX = x, translationY = y, scale = s) {
        fill(AgentShape.SLATE, slate)
        fill(AgentShape.CLAPPER, Palette.brand)
        line(AgentShape.CLAPPER, Palette.brand, 1.4f)
        fill(circle(7.3f, 16.4f, 0.95f), Palette.brand, 0.45f)
        fill(circle(16.7f, 16.4f, 0.95f), Palette.brand, 0.45f)
        when (mood) {
            Mood.Sleepy -> line("M8.5 14.4q1.1 1 2.2 0M13.3 14.4q1.1 1 2.2 0", ink, 0.95f)
            Mood.Happy, Mood.Worried -> {
                fill(circle(9.6f, 14.3f, 1.3f), ink)
                fill(circle(14.4f, 14.3f, 1.3f), ink)
                fill(circle(10.05f, 13.85f, 0.42f), slate)
                fill(circle(14.85f, 13.85f, 0.42f), slate)
            }
        }
        when (mood) {
            Mood.Happy -> line("M11 16.6q1 .8 2 0", ink, 0.85f)
            Mood.Worried -> {
                line("M10.9 17.3q1.1-.7 2.2 0", ink, 0.85f)
                line("M8.4 12.3l2.1-.6M15.6 12.3l-2.1-.6", ink, 0.8f)
            }
            Mood.Sleepy -> line("M11.3 16.9h1.4", ink, 0.85f)
        }
    }

    private fun ImageVector.Builder.glow(cx: Float, cy: Float) {
        fill(circle(cx, cy, 44f), Palette.accent, 0.05f)
        fill(circle(cx, cy, 31f), Palette.accent, 0.06f)
    }

    private fun ImageVector.Builder.shadow(cx: Float, cy: Float, rx: Float) =
        fill("M${cx - rx} ${cy}a$rx 3.5 0 1 0 ${2 * rx} 0a$rx 3.5 0 1 0 -${2 * rx} 0z", Color.Black, 0.35f)

    /** A four-pointed twinkle. */
    private fun ImageVector.Builder.sparkle(cx: Float, cy: Float, r: Float, color: Color, alpha: Float = 1f) {
        val k = r * 0.18f
        fill(
            "M$cx ${cy - r}C${cx + k} ${cy - k} ${cx + k} ${cy - k} ${cx + r} ${cy}C${cx + k} ${cy + k} ${cx + k} ${cy + k} $cx ${cy + r}" +
                "C${cx - k} ${cy + k} ${cx - k} ${cy + k} ${cx - r} ${cy}C${cx - k} ${cy - k} ${cx - k} ${cy - k} $cx ${cy - r}z",
            color, alpha,
        )
    }

    private fun picture(name: String, w: Float, h: Float, draw: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(name, w.dp, h.dp, w, h).apply(draw).build()

    private fun ImageVector.Builder.fill(path: String, color: Color, alpha: Float = 1f) {
        addPath(addPathNodes(path), fill = SolidColor(color), fillAlpha = alpha)
    }

    private fun ImageVector.Builder.line(path: String, color: Color, width: Float, alpha: Float = 1f) {
        addPath(
            addPathNodes(path), stroke = SolidColor(color), strokeAlpha = alpha, strokeLineWidth = width,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
        )
    }

    private fun ImageVector.Builder.group(
        translationX: Float = 0f, translationY: Float = 0f, scale: Float = 1f,
        rotate: Float = 0f, pivotX: Float = 0f, pivotY: Float = 0f, content: ImageVector.Builder.() -> Unit,
    ) {
        addGroup(rotate = rotate, pivotX = pivotX, pivotY = pivotY, scaleX = scale, scaleY = scale, translationX = translationX, translationY = translationY)
        content()
        clearGroup()
    }
}

/** The agent's face; [working] makes it bob gently, as long as the answer is being written. */
@Composable
fun AgentAvatar(modifier: Modifier = Modifier, size: Dp = 24.dp, working: Boolean = false, asleep: Boolean = false) {
    // Read in the layer, not in composition: the bob never recomposes anything.
    val bob = if (working) {
        rememberInfiniteTransition(label = "agentBob").animateFloat(0f, 1f, infiniteRepeatable(tween(520), RepeatMode.Reverse), label = "bob")
    } else null
    Box(modifier.size(size).graphicsLayer {
        val b = bob?.value ?: return@graphicsLayer
        translationY = -b * size.toPx() * 0.08f
        rotationZ = (b - 0.5f) * 6f
    }) {
        Image(if (asleep) Art.AgentAsleep else Art.AgentFace, null, Modifier.size(size))
    }
}

/** An empty-state picture that pops in once, with a little spring. */
@Composable
fun EmptyArt(art: ImageVector, modifier: Modifier = Modifier, width: Dp = 160.dp) {
    val pop = remember(art) { Animatable(0.85f) }
    LaunchedEffect(art) { pop.animateTo(1f, Motion.bouncy()) }
    val height = width * (art.viewportHeight / art.viewportWidth)
    Image(art, null, modifier.size(width, height).graphicsLayer { scaleX = pop.value; scaleY = pop.value })
}
