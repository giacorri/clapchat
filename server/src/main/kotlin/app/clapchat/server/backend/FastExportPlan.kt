package app.clapchat.server.backend

import app.clapchat.server.SpeedCurves
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.model.AudioFadeEffect
import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.AudioRole
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.SoundMix
import app.clapchat.shared.model.TextAlign
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.TrackKind
import app.clapchat.shared.model.Transform
import app.clapchat.shared.model.TransitionKind
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal fun RenderRequest.sounds(): List<AudioItem> =
    (listOfNotNull(TimelineOps.music(project)) + TimelineOps.sounds(project)).filter { !it.muted && it.durationUs > 0 }

internal fun RenderRequest.soundAsset(sound: AudioItem): RenderAsset =
    assets[RenderRequest.audioKey(sound.assetId)] ?: assets.getValue(sound.assetId)

/**
 * Why FFmpeg leaves this edit to the configured backend, or null when it draws the same video. What is let through is
 * what `FastExportEndToEndTest` compares, frame by frame, with that backend.
 */
fun whyNotFast(request: RenderRequest): String? {
    val project = request.project
    if (request.fps != project.fps || request.fps !in 24..60) return "Unsupported output frame rate"
    if (request.shortSide !in setOf(480, 720, ExportRequest.DEFAULT_SHORT_SIDE)) return "Unsupported output size"
    val (width, height) = project.format.size(request.shortSide)
    if (width % 2 != 0 || height % 2 != 0) return "Output dimensions must be even"
    if (request.videoBitrate != null && request.videoBitrate <= 0) return "Invalid video bitrate"
    if (request.hadSpeedCurves) return "Baked speed curve"
    val main = project.tracks.singleOrNull { it.id == Project.MAIN_TRACK_ID }
        ?: return "Missing or ambiguous main track"
    if (main.kind != TrackKind.Video || main.items.isEmpty() || main.hidden || main.muted) return "Unsupported main track"
    for (track in project.tracks) {
        if (track === main || track.items.isEmpty()) continue
        if (track.hidden || track.muted) return "Hidden or muted track"
        when {
            track.id == TimelineOps.STICKER_TRACK_ID -> return "Sticker track"
            track.id == TimelineOps.FX_TRACK_ID -> return "Video effects track"
            track.kind == TrackKind.Video -> return "Overlay track"
            track.kind == TrackKind.Text && track.items.any { it !is TextItem } -> return "Unknown text item"
            track.kind == TrackKind.Audio && track.id != TimelineOps.MUSIC_TRACK_ID && !track.id.startsWith(TimelineOps.SOUND_TRACK_PREFIX) ->
                return "Unknown audio track"
            track.kind == TrackKind.Audio && track.items.any { it !is AudioItem } -> return "Unknown audio item"
        }
    }

    val mapping = OccMapping(width, height, request.fps)
    for (item in main.items) {
        val clip = item as? Clip ?: return "Unsupported main-track item"
        if (clip.transitionOut?.kind?.let { it != TransitionKind.Cut } == true) return "Clip transition"
        if (clip.keyframes.isNotEmpty()) return "Clip keyframes"
        if (clip.effects.any { it !is AudioFadeEffect }) return "Clip effects or adjustments"
        if (clip.speedCurve != null) return "Clip speed curve"
        if (clip.blurFill != 0) return "Blurred canvas"
        // The other engine shows its editor's checkerboard through it, so there is nothing to measure against.
        if (clip.transform.opacity != 1.0) return "See-through clip"
        // FFmpeg's rotation lands on whole pixels, and its edges show it.
        if (clip.transform.rotation != 0.0) return "Turned clip"
        if (!clip.transform.valid() || clip.crop?.let {
                it.left !in 0.0..1.0 || it.top !in 0.0..1.0 || it.right !in 0.0..1.0 ||
                    it.bottom !in 0.0..1.0 || it.width <= 0 || it.height <= 0
            } == true) return "Invalid clip placement"
        if (clip.speed !in Limits.MIN_SPEED..Limits.MAX_SPEED || clip.volume !in 0.0..2.0) return "Invalid clip speed or volume"
        val source = request.assets[clip.assetId] ?: return "Missing clip asset"
        if (SpeedCurves.MARK in source.asset.id || SpeedCurves.MARK in source.original.fileName.toString()) return "Baked speed curve"
        if (source.asset.kind !in setOf(MediaKind.Video, MediaKind.Image) || source.asset.width <= 0 || source.asset.height <= 0) return "Unsupported clip media"
        if (clip.sourceInUs < 0 || clip.sourceOutUs <= clip.sourceInUs ||
            (source.asset.kind == MediaKind.Video && clip.sourceOutUs > source.asset.durationUs)
        ) return "Source window is outside the clip"
    }
    for (text in TimelineOps.allTexts(project)) {
        if (text.keyframes.isNotEmpty() || text.effects.isNotEmpty()) return "Animated text or caption"
        if (text.style.align != TextAlign.Center) return "Non-centered text uses different backend alignment"
        if (text.text.isBlank() || text.startUs < 0 || text.durationUs <= 0 || !text.transform.valid() ||
            mapping.fontSize(text.style, text.transform.scale) > height) return "Unsupported text layout"
    }
    for (sound in request.sounds()) {
        if (sound.speedCurve != null) return "Sound speed curve"
        if (sound.effects.any { it !is AudioFadeEffect }) return "Sound effects other than fades"
        if (sound.startUs < 0 || sound.sourceInUs < 0 || sound.sourceOutUs <= sound.sourceInUs ||
            sound.speed !in Limits.MIN_SPEED..Limits.MAX_SPEED || sound.volume !in 0.0..2.0) return "Invalid sound window, speed or volume"
        if (RenderRequest.audioKey(sound.assetId) !in request.assets && sound.assetId !in request.assets) return "Missing sound asset"
        if (!request.soundAsset(sound).asset.hasAudio) return "Sound asset has no audio"
    }
    return null
}

private fun Transform.valid() =
    x.isFinite() && y.isFinite() && scale.isFinite() && scale > 0

/** [seekS]: where reading starts, in whole seconds of the file; its timestamps then count from there. */
internal data class FastInput(val path: Path, val still: Boolean = false, val seekS: Long = 0)
internal data class FastExportPlan(val inputs: List<FastInput>, val graph: String, val frames: Long, val fps: Int, val hasAudio: Boolean)
internal data class FastSource(
    val matrix: String?,
    val range: String,
)

/** How a file asks to be shown; ffmpeg turns the pictures itself while decoding. */
internal enum class SourceRotation(val swapsDimensions: Boolean = false) {
    None,
    Clockwise(true),
    HalfTurn,
    Counterclockwise(true),
}

/** Clips [first] to [last] of the main track, the frames [from] until [end] of the video. */
internal data class FastPart(val first: Int, val last: Int, val from: Long, val end: Long)

/**
 * What FFmpeg is asked to draw: the whole video, or one [FastPart] of its picture. FFmpeg opens every file of a graph at
 * once, so a long timeline of large clips is drawn a part at a time ([FfmpegBackend]); the frames are the same ones.
 */
internal class FastGraph(
    private val request: RenderRequest,
    private val scratch: Path,
    private val sources: Map<Path, FastSource>,
) {
    private val clips = TimelineOps.clips(request.project)
    private val fps = request.fps
    private val size = request.project.format.size(request.shortSide)
    private val width = size.first
    private val height = size.second
    private val layout = request.project.format.size(ExportRequest.DEFAULT_SHORT_SIDE)
    private val mapping = OccMapping(layout.first, layout.second, fps)
    private val inputs = mutableListOf<FastInput>()
    private val filters = mutableListOf<String>()
    private val video = mutableListOf<String>()
    private val audio = mutableListOf<String>()
    private var firstInput = 0
    /** Where each clip starts, in frames, and after them where the last one ends. */
    private val starts = clips.map { frames(it).toLong() }.runningFold(0L, Long::plus)
    private val layers = textLayers()
    /** Length of the video, in frames. */
    val length: Long = maxOf(
        starts.last(), fps.toLong(),
        request.sounds().maxOfOrNull { frame(it.startUs) + window(it.sourceInUs, it.sourceOutUs, it.speed).third.toLong() } ?: 0,
        layers.flatten().maxOfOrNull { span(it).last + 1 } ?: 0,
    )

    /** The most clips from [first] on that open within [memory] bytes, and never none. */
    fun part(first: Int, memory: Long): FastPart {
        var last = first
        var used = bytes(first)
        while (last < clips.lastIndex) {
            used += bytes(last + 1)
            if (used > memory) break
            last++
        }
        return FastPart(first, last, starts[first], if (last == clips.lastIndex) length else starts[last + 1])
    }

    /** What clip [i] and the texts that begin on it take while they are open. */
    private fun bytes(i: Int): Long {
        val asset = request.assets.getValue(clips[i].assetId).asset
        val texts = layers.flatten().count { span(it).first in starts[i]..<starts[i + 1] }
        return asset.width.toLong() * asset.height * CLIP_BYTES_PER_PIXEL + texts * width.toLong() * height * TEXT_BYTES_PER_PIXEL
    }

    /** The video as one job. */
    fun build(): FastExportPlan {
        clips.indices.forEach { clip(it, picture = true, sound = true) }
        draw(FastPart(0, clips.lastIndex, 0, length))
        sounds()
        return plan(length)
    }

    /** The picture of [part] alone. Each graph is made by a [FastGraph] of its own. */
    fun picture(part: FastPart): FastExportPlan {
        (part.first..part.last).forEach { clip(it, picture = true, sound = false) }
        draw(part)
        return plan(part.end - part.from)
    }

    /** The sound of the whole video alone, after [others] inputs that are not the graph's. */
    fun sound(others: Int): FastExportPlan {
        firstInput = others
        clips.indices.forEach { clip(it, picture = false, sound = true) }
        sounds()
        return plan(length)
    }

    private fun plan(frames: Long) = FastExportPlan(inputs, filters.joinToString(";\n"), frames, fps, audio.isNotEmpty())

    /** Texts in layers where none overlap, as the timeline stacks them. */
    private fun textLayers(): List<List<TextItem>> {
        val layers = mutableListOf<MutableList<TextItem>>()
        TimelineOps.allTexts(request.project).sortedBy { it.startUs }.forEach { text ->
            val layer = layers.firstOrNull { it.last().let { prior -> prior.startUs + prior.durationUs <= text.startUs } }
                ?: mutableListOf<TextItem>().also(layers::add)
            layer.add(text)
        }
        return layers
    }

    private fun span(text: TextItem): LongRange = frame(text.startUs).toLong().let { it..<it + frame(text.durationUs).coerceAtLeast(1) }

    private fun sounds() {
        for (sound in request.sounds()) {
            val start = frame(sound.startUs)
            val (from, end, length) = window(sound.sourceInUs, sound.sourceOutUs, sound.speed)
            if (sound.volume > 0) {
                val curve = SoundMix.duckCurve(request.project, sound).map { (us, gain) -> frame(us).toLong() to gain }
                val fade = sound.effects.filterIsInstance<AudioFadeEffect>().firstOrNull()
                val seek = seekFor(from)
                mix(input(request.soundAsset(sound).original, seekS = seek), seek, from, end, start.toLong(), length, sound.speed, sound.volume, curve, fade)
            }
        }
        if (audio.isNotEmpty()) {
            // adelay/apad can emit synthesized samples with missing timestamps.
            filters += audio.joinToString("") + "amix=inputs=${audio.size}:normalize=0:dropout_transition=0," +
                "apad,atrim=end_sample=${samples(length)},asettb=1/$AUDIO_RATE,asetpts=N[a]"
        }
    }

    private fun draw(part: FastPart) {
        filters += video.joinToString("") + "concat=n=${video.size}:v=1:a=0,settb=1/$fps,setpts=N," +
            "tpad=stop_mode=add:stop=${part.end - starts[part.last + 1]}[picture]"
        var picture = "[picture]"
        // Text tracks are drawn bottom to top, then the earliest item on each track first.
        for ((i, text) in layers.asReversed().flatten().withIndex()) {
            val shown = span(text)
            if (shown.last < part.from || shown.first >= part.end) continue
            val path = scratch.resolve("text-$i.png")
            if (Files.notExists(path)) check(ImageIO.write(TextRaster.draw(text, request.project.format, layout.first, layout.second, mapping), "png", path.toFile()))
            val raster = input(path)
            val label = "[text$i]"
            filters += "[$raster:v]scale=$width:$height:out_color_matrix=bt709:out_range=tv:$CHROMA,format=yuva420p[raster$i]"
            filters += "${picture}[raster$i]overlay=format=yuv420:eof_action=repeat:enable='between(n,${shown.first - part.from},${shown.last - part.from})'$label"
            picture = label
        }
        filters += "${picture}format=yuv420p,setparams=range=tv:color_primaries=bt709:color_trc=bt709:colorspace=bt709[v]"
    }

    private fun isStill(clip: Clip) = request.assets.getValue(clip.assetId).asset.kind == MediaKind.Image
    private fun frames(clip: Clip): Int =
        if (isStill(clip)) frame(clip.durationUs).coerceAtLeast(1) else window(clip.sourceInUs, clip.sourceOutUs, clip.speed).third

    private fun clip(i: Int, picture: Boolean, sound: Boolean) {
        val clip = clips[i]
        val asset = request.assets.getValue(clip.assetId)
        val still = isStill(clip)
        val heard = sound && !still && asset.asset.hasAudio && !clip.muted && clip.volume > 0.0
        if (!picture && !heard) return
        val frames = frames(clip)
        val (from, end) = if (still) 0 to 0 else window(clip.sourceInUs, clip.sourceOutUs, clip.speed).let { it.first to it.second }
        val seek = if (still) 0 else seekFor(from)
        val index = input(asset.original, still, seek)
        if (picture) show(clip, asset, index, seek, from, end, frames)
        if (heard) {
            val keys = mapping.volumeKeyframes(emptyList(), clip.volume, clip.effects, clip.durationUs)
                .map { (us, gain) -> frame(us).toLong() to gain }
            mix(index, seek, from, end, starts[i], frames, clip.speed, clip.volume, keys, null)
        }
    }

    private fun show(clip: Clip, asset: RenderAsset, index: Int, seek: Long, from: Int, end: Int, frames: Int) {
        val still = isStill(clip)
        val source = OccMapping.Source(asset.asset.width, asset.asset.height)
        val place = mapping.place(clip.transform, clip.crop, source)
        val contain = min(width.toDouble() / source.width, height.toDouble() / source.height)
        val scale = contain * place.scale.coerceIn(0.05, 16.0)
        val drawW = (source.width * scale).roundToInt().coerceAtLeast(2)
        val drawH = (source.height * scale).roundToInt().coerceAtLeast(2)
        require(drawW.toLong() * drawH <= width.toLong() * height * 16) { "Clip placement exceeds render bounds" }
        val plain = drawW == width && drawH == height && place.x == 0.0 && place.y == 0.0
        val output = "[clip$index]"
        // Round presentation times up to the output grid: a later source frame cannot replace
        // the one still visible at the sample time. Keep the frame already visible at a trim.
        val timing = if (still) "fps=$fps,trim=end_frame=$frames,settb=1/$fps,setpts=N" else {
            val sourceStart = (seconds(from.toLong()) * 1_000_000).roundToLong() - seek * 1_000_000
            "settb=AVTB," + (if (seek == 0L) "setpts=PTS-STARTPTS," else "") + "trim=end=${seconds(end.toLong()) - seek}," +
                "setpts=(PTS-$sourceStart-$BROWSER_TIMESTAMP_TOLERANCE_US)/${clip.speed}," +
                "fps=$fps:start_time=0:round=up,tpad=stop_mode=clone:stop=$frames,trim=end_frame=$frames,settb=1/$fps,setpts=N"
        }
        val layout = if (plain) "format=yuv420p" else "format=yuv444p"
        val metadata = sources.getValue(asset.original.toAbsolutePath())
        val inputColor = metadata.matrix?.let { ":in_color_matrix=$it:in_range=${metadata.range}" }.orEmpty()
        val resize = if (plain && source.width == width && source.height == height &&
            metadata.matrix == "bt709" && metadata.range == "tv") "" else
            "scale=$drawW:$drawH:flags=lanczos+accurate_rnd$inputColor:out_color_matrix=bt709:out_range=tv${if (plain) ":$CHROMA" else ""},"
        val layer = if (plain) output else "[layer$index]"
        filters += "[$index:v:0]$timing,$resize$layout,setsar=1$layer"
        if (!plain) {
            filters += "color=black:s=${width}x$height:r=$fps,trim=end_frame=$frames[canvas$index]"
            val x = width * (0.5 + place.x / 100)
            val y = height * (0.5 + place.y / 100)
            filters += "[canvas$index]${layer}overlay=x='round($x-overlay_w/2)':y='round($y-overlay_h/2)':format=yuv444:shortest=1,scale=$CHROMA,format=yuv420p$output"
        }
        video += output
    }

    private fun mix(index: Int, seek: Long, from: Int, end: Int, start: Long, frames: Int, speed: Double, level: Double,
                    keys: List<Pair<Long, Double>>, fade: AudioFadeEffect?) {
        val label = "[audio${audio.size}]"
        val tempo = when {
            speed < 0.5 -> "atempo=0.5,atempo=${speed * 2},"
            speed > 2.0 -> "atempo=2,atempo=${speed / 2},"
            speed != 1.0 -> "atempo=$speed,"
            else -> ""
        }
        val gain = volumeExpression(keys, level, fps)
        val ramps = buildList {
            if (fade != null && fade.inUs > 0) add("clip(t/${fade.inUs / 1e6},0,1)")
            if (fade != null && fade.outUs > 0) add("clip((${seconds(frames.toLong())}-t)/${fade.outUs / 1e6},0,1)")
        }
        val fadeGain = when (ramps.size) {
            2 -> "min(${ramps[0]},${ramps[1]})"
            1 -> ramps[0]
            else -> "1"
        }
        val volume = "($gain)*($fadeGain)"
        filters += "[$index:a:0]atrim=start=${seconds(from.toLong()) - seek}:end=${seconds(end.toLong()) - seek}," +
            "asetpts=PTS-STARTPTS,$tempo" +
            "aformat=sample_fmts=fltp:sample_rates=$AUDIO_RATE:channel_layouts=stereo," +
            "asetnsamples=n=${AUDIO_RATE / 1000}:p=0,volume='$volume':eval=frame," +
            "apad,atrim=end_sample=${samples(frames.toLong())},adelay=${samples(start)}S:all=1$label"
        audio += label
    }

    private fun input(path: Path, still: Boolean = false, seekS: Long = 0): Int = (firstInput + inputs.size).also {
        inputs += FastInput(path.toAbsolutePath(), still, seekS)
    }

    /** Early enough that the picture already on screen at [from] is read too, even in a file with gaps between pictures. */
    private fun seekFor(from: Int): Long = (seconds(from.toLong()).toLong() - SEEK_MARGIN_S).coerceAtLeast(0)

    private fun frame(us: Long) = mapping.frames(us)
    private fun seconds(frames: Long) = frames.toDouble() / fps
    private fun samples(frames: Long) = (frames * AUDIO_RATE.toDouble() / fps).roundToLong()

    private fun window(inUs: Long, outUs: Long, speed: Double): Triple<Int, Int, Int> {
        val from = frame(inUs)
        val end = frame(outUs).coerceAtLeast(from + 1)
        return Triple(from, end, ((end - from) / speed).roundToInt().coerceAtLeast(1))
    }

    companion object {
        const val AUDIO_RATE = 48_000
        /** Where H.264 has its colour samples. Unsaid, newer FFmpegs take it from the other clips of the same graph. */
        private const val CHROMA = "out_h_chr_pos=0:out_v_chr_pos=128"
        /** What FFmpeg holds of each open clip: decoder pictures and the queues between its threads. Measured with 4K HEVC. */
        private const val CLIP_BYTES_PER_PIXEL = 10L
        /** A text is a picture as large as the video, kept with its transparency and once more converted. */
        private const val TEXT_BYTES_PER_PIXEL = 7L
        private const val SEEK_MARGIN_S = 2L
        private const val BROWSER_TIMESTAMP_TOLERANCE_US = 1_000
    }
}

internal fun volumeExpression(keys: List<Pair<Long, Double>>, level: Double, fps: Int): String {
    val points = keys.distinctBy { it.first }
    if (points.size < 2) return (points.firstOrNull()?.second ?: level).toString()

    fun expression(from: Int, to: Int): String {
        if (to == from + 1) {
            val (frame, gain) = points[from]
            val (end, nextGain) = points[to]
            val start = frame.toDouble() / fps
            val duration = (end - frame).toDouble() / fps
            return "$gain+(${nextGain - gain})*clip((t-$start)/$duration,0,1)"
        }
        // FFmpeg limits expression depth. Split by timestamp so the parser only descends log2(n) levels.
        val middle = (from + to) / 2
        val threshold = points[middle].first.toDouble() / fps
        return "if(lt(t,$threshold),${expression(from, middle)},${expression(middle, to)})"
    }

    return expression(0, points.lastIndex)
}
