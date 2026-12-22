package app.clapchat.server

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The public-domain portrait in the test resources, 320x400, shaken hard on both axes every frame, with sound. At full
 * [strength] a few frames jump further than vid.stab looks (about a seventh of the picture), so some shake always stays.
 */
fun shakyClip(dir: Path, name: String, seconds: Int, strength: Double = 1.0): Path {
    val still = dir.resolve("shake-person.jpg")
    Files.copy(checkNotNull(object {}.javaClass.getResourceAsStream("/person.jpg")), still, StandardCopyOption.REPLACE_EXISTING)
    val f = dir.resolve(name)
    ffmpeg("-loop", "1", "-i", still.toString(), "-f", "lavfi", "-i", "sine=frequency=330:duration=$seconds",
        "-vf", "scale=400:500,crop=w=320:h=400:x='40+$strength*(22*sin(n*1.3)+12*sin(n*2.9))':y='50+$strength*(20*sin(n*1.1+1)+10*cos(n*3.7))',format=yuv420p",
        "-r", "30", "-t", "$seconds", "-c:v", "libx264", "-crf", "16", "-c:a", "aac", "-shortest", f.toString())
    return f
}

/**
 * [seconds] at 480x360 of a person's picture shaking around (240, 180) over a background that slides by on its own, as a toy on
 * a dashboard does over the road; a plain grey patch in the top left corner; with sound. [right] moves the subject that many
 * pixels to the right, and a red line 10 pixels wide marks its right side when [marked].
 */
fun subjectClip(dir: Path, name: String, seconds: Int, right: Int = 0, marked: Boolean = false): Path {
    val mark = if (marked) ",drawbox=x=150:y=0:w=10:h=200:color=red:t=fill" else ""
    val still = dir.resolve("shake-person.jpg")
    Files.copy(checkNotNull(object {}.javaClass.getResourceAsStream("/person.jpg")), still, StandardCopyOption.REPLACE_EXISTING)
    val f = dir.resolve(name)
    ffmpeg("-loop", "1", "-framerate", "30", "-i", still.toString(), "-f", "lavfi", "-i", "sine=frequency=330:duration=$seconds", "-filter_complex",
        "[0:v]split[a][b];[a]scale=1280:1600,crop=w=480:h=360:x='100+3*n':y='500+60*sin(n*0.05)'[road];[b]scale=160:200$mark[toy];" +
            "[road][toy]overlay=x='${160 + right}+18*sin(n*0.9)+8*sin(n*2.3)':y='80+14*sin(n*0.7+1)+8*cos(n*1.9)',drawbox=x=0:y=0:w=110:h=70:color=gray:t=fill,format=yuv420p[v]",
        "-map", "[v]", "-map", "1:a", "-r", "30", "-t", "$seconds", "-c:v", "libx264", "-crf", "16", "-c:a", "aac", f.toString())
    return f
}

/**
 * The frames of [f] as grayscale [w]x[h] pictures. [before] is a filter applied ahead of the scaling (a crop, say);
 * [from] and [seconds] pick a stretch of the file.
 */
fun grayFrames(f: Path, w: Int = 16, h: Int = 16, before: String? = null, from: Double? = null, seconds: Double? = null): List<ByteArray> {
    val cmd = buildList {
        addAll(listOf("ffmpeg", "-v", "error"))
        if (from != null) addAll(listOf("-ss", "%.3f".format(from)))
        if (seconds != null) addAll(listOf("-t", "%.3f".format(seconds)))
        addAll(listOf("-i", f.toString(), "-vf", listOfNotNull(before, "scale=$w:$h:flags=area", "format=gray").joinToString(","), "-f", "rawvideo", "-"))
    }
    val p = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val raw = p.inputStream.readBytes()
    check(p.waitFor(120, TimeUnit.SECONDS) && p.exitValue() == 0) { "ffmpeg could not read $f" }
    return raw.toList().chunked(w * h).map { it.toByteArray() }
}

/** Mean distance, in analysis pixels, the picture moves from one frame to the next, found by matching each frame to the one before. */
fun shiftPerFrame(frames: List<ByteArray>, w: Int, h: Int, reach: Int = 10): Double =
    frames.zipWithNext { a, b ->
        var best = Double.MAX_VALUE; var at = 0.0
        for (dy in -reach..reach) for (dx in -reach..reach) {
            var sum = 0L; var n = 0
            for (y in reach until h - reach) for (x in reach until w - reach) {
                sum += abs((a[y * w + x].toInt() and 0xFF) - (b[(y + dy) * w + x + dx].toInt() and 0xFF)); n++
            }
            val cost = sum.toDouble() / n
            if (cost < best) { best = cost; at = hypot(dx.toDouble(), dy.toDouble()) }
        }
        at
    }.average()
