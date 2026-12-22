package app.clapchat.server

import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Sound played along a changing speed at its own pitch (WSOLA: short windows of the source, overlapped and added).
 * Every window is taken from where the time map says, give or take [SEEK] samples to line its wave up with the one
 * before, so the sound never drifts from the picture. ffmpeg's atempo, told a new tempo along the way, ends up
 * hundreds of milliseconds off on a clip of a few seconds.
 */
object TimeStretch {
    const val CHANNELS = 2
    /** 20 ms at 48 kHz: a window is two of these, long enough for a low voice. */
    private const val HOP = 960
    private const val SEEK = 480
    /** Samples compared, one every so many, when lining two windows up. */
    private const val STRIDE = 6
    /** What a start [SEEK] away gives up, of a perfect match. */
    private const val PULL = 0.15f

    /**
     * Writes [outFrames] stereo frames to [write], block by block. [source] holds [inFrames] interleaved stereo frames;
     * [sourceFrame] says which of them plays at an output frame.
     */
    fun stretch(source: ShortBuffer, inFrames: Int, outFrames: Int, sourceFrame: (Int) -> Double, write: (ShortArray, Int) -> Unit) {
        fun sample(frame: Int, ch: Int): Float = if (frame < 0 || frame >= inFrames) 0f else source.get(frame * CHANNELS + ch).toFloat()
        fun mono(frame: Int): Float = sample(frame, 0) + sample(frame, 1)
        val rise = FloatArray(HOP) { (0.5 - 0.5 * cos(PI * (it + 0.5) / HOP)).toFloat() }
        val block = ShortArray(HOP * CHANNELS)
        // Where the window playing now started: its second half fades out under the next one.
        var last = 0
        var done = 0
        while (done < outFrames) {
            // A window is loudest at its middle, a hop after it starts: that is the instant that has to be right.
            val aim = sourceFrame(done + HOP).roundToInt() - HOP
            val next = if (done == 0) aim else aligned(aim, last + HOP, ::mono)
            val from = last + HOP
            for (i in 0 until HOP) for (ch in 0 until CHANNELS) {
                val v = if (done == 0) sample(next + i, ch) else sample(from + i, ch) * (1 - rise[i]) + sample(next + i, ch) * rise[i]
                block[i * CHANNELS + ch] = v.roundToInt().coerceIn(-32768, 32767).toShort()
            }
            write(block, min(HOP, outFrames - done))
            last = next
            done += HOP
        }
    }

    /** The start near [aim] whose wave is most like the one at [target], which is how the sound would go on by itself. */
    private fun aligned(aim: Int, target: Int, mono: (Int) -> Float): Int {
        // Played at normal speed the sound simply goes on: no seam at all.
        if (abs(aim - target) <= 1) return target
        val wanted = FloatArray(HOP / STRIDE) { mono(target + it * STRIDE) }
        var best = aim
        fun score(at: Int): Float {
            var dot = 0f; var energy = 1f
            for (k in wanted.indices) { val v = mono(at + k * STRIDE); dot += v * wanted[k]; energy += v * v }
            return dot / kotlin.math.sqrt(energy)
        }
        // How well a perfect match would score. Moving away has to be worth it: in silence every start is as good.
        val full = kotlin.math.sqrt(wanted.fold(0f) { a, v -> a + v * v })
        fun worth(at: Int) = score(at) - full * PULL * abs(at - aim) / SEEK
        var bestScore = worth(aim)
        fun search(from: Int, to: Int, step: Int) {
            var at = from
            while (at <= to) { val s = worth(at); if (s > bestScore) { bestScore = s; best = at }; at += step }
        }
        search(aim - SEEK, aim + SEEK, 8)
        val coarse = best
        search(max(aim - SEEK, coarse - 7), min(aim + SEEK, coarse + 7), 1)
        return best
    }
}
