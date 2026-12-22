package app.clapchat.app.ui

import kotlin.math.abs
import kotlin.math.sign

/**
 * How fast the timeline leaves the finger. A drag always moves it one to one, and a calm release glides like any list;
 * the harder the flick, and the more of them follow each other the same way, the further each one goes, so a long
 * project takes a few flicks and not twenty. Speeds are in dp per second; the caller's decay turns them into distance.
 */
internal class Glide {
    private var flicks = 0
    private var direction = 0f

    /**
     * The speed to glide at after a release at [release]. [moving] is the speed the timeline still had when the finger came
     * down on it, 0 when it stood still: a flick the same way adds to it, any other starts afresh.
     */
    fun launch(release: Float, moving: Float): Float {
        val way = sign(release)
        val hard = abs(release) >= CALM
        flicks = if (hard && moving != 0f && way == sign(moving) && (flicks == 0 || way == direction)) flicks + 1 else 0
        direction = way
        if (!hard) return release
        val push = 1f + (MAX_PUSH - 1f) * ((abs(release) - CALM) / (HARD - CALM)).coerceIn(0f, 1f)
        val chain = 1f + CHAIN_STEP * flicks.coerceAtMost(MAX_CHAIN)
        val carried = if (flicks > 0) abs(moving) else 0f
        return way * (abs(release) * push * chain + carried).coerceAtMost(MAX_SPEED)
    }

    companion object {
        /** Below this a release glides exactly as it was let go: the way to land on a frame. */
        const val CALM = 800f
        /** From this on a flick gets the whole push. */
        const val HARD = 4_000f
        const val MAX_PUSH = 1.6f
        const val CHAIN_STEP = 0.5f
        const val MAX_CHAIN = 4
        const val MAX_SPEED = 40_000f
    }
}
