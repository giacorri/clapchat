package app.clapchat.server

import app.clapchat.server.backend.RenderAsset
import app.clapchat.server.backend.RenderRequest
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.AudioFadeEffect
import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.AudioRole
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TextStyle
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import app.clapchat.shared.model.Transform
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class FastExportFixtures(private val config: Config, directory: Path, private val side: Int = 1080, private val realFile: Path? = null) : AutoCloseable {
    private val files = mutableListOf<Path>()
    private val folder = Files.createDirectories(directory)
    private val prefix = "fast-export-${UUID.randomUUID()}"
    private val sourceLength = 3_000_000L
    private val first = video("first", false, false)
    private val second = video("second", true, false)
    private val audible = video("audible", false, true)
    private val extracted = make("audible.audio", "m4a", MediaKind.Audio, 0, 0, sourceLength,
        "-i", audible.original.toString(), "-map", "0:a:0", "-vn", "-c:a", "aac", "-b:a", "192k")
    private val photo = make("photo", "png", MediaKind.Image, side, side, 0,
        "-f", "lavfi", "-i", "testsrc=s=${side}x$side", "-frames:v", "1", "-threads", "1")
    private val song = make("music", "wav", MediaKind.Audio, 0, 0, sourceLength,
        "-f", "lavfi", "-i", chirp(360), "-t", "3", "-ac", "2")
    private val voice = make("voice", "wav", MediaKind.Audio, 0, 0, sourceLength,
        "-f", "lavfi", "-i", chirp(1000), "-t", "3", "-ac", "2")
    private val hit = make("sound", "wav", MediaKind.Audio, 0, 0, sourceLength,
        "-f", "lavfi", "-i", chirp(1600), "-t", "3", "-ac", "2")
    private val assets = listOf(first, second, audible, photo, song, voice, hit).associateByTo(mutableMapOf()) { it.asset.id }
    private val phone by lazy {
        val (w, h) = if (side == 1080) 3840 to 2880 else (side * 2) to (side * 3 / 2)
        rotate(deviceVideo("phone-encoded", w, h, "48", "if(lt(X,W/3),0,if(lt(Y,H/2),128,255))"), "phone", -90)
    }
    private val vfr by lazy {
        val (w, h) = if (side == 1080) 1920 to 1440 else (side * 4 / 3) to side
        rotate(deviceVideo("vfr-encoded", w, h, "30", "16+4*N", "select='not(eq(n,29))'"), "vfr", -90)
    }
    private val rotated by lazy { rotate(first, "rotated", -90) }
    private val fullRange by lazy { deviceVideo("full-range", side, side, "30", "if(lt(X,W/2),0,255)") }
    private val resampled by lazy {
        make("resampled", "mp4", MediaKind.Video, side, side, 2_000_000,
            "-f", "lavfi", "-i", "testsrc2=s=${side}x$side:r=48:d=2",
            "-vf", "setsar=1", "-threads", "2", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
            "-color_range", "tv", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709")
    }

    /** Long enough that reading starts inside the file. */
    private val long by lazy {
        make("long", "mp4", MediaKind.Video, side, side, 10_000_000,
            "-f", "lavfi", "-i", "testsrc2=s=${side}x$side:r=30:d=10", "-f", "lavfi", "-i", chirp(500), "-t", "10", "-vf", "setsar=1",
            "-threads", "2", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "320k", "-ac", "2",
            "-color_range", "tv", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", audio = true)
    }

    private fun deviceVideo(name: String, w: Int, h: Int, fps: String, luma: String, selection: String? = null): RenderAsset {
        val picture = "nullsrc=s=96x72:r=$fps:d=2,geq=lum='$luma':cb=128:cr=128"
        val filters = listOfNotNull(selection, "scale=$w:$h:flags=neighbor:in_range=pc:out_range=pc", "setsar=1").joinToString(",")
        return make(name, "mp4", MediaKind.Video, w, h, 2_000_000,
            "-filter_threads", "2", "-f", "lavfi", "-i", picture, "-vf", filters,
            "-fps_mode", "passthrough", "-video_track_timescale", "30000", "-threads", "2",
            "-pix_fmt", "yuv420p", "-c:v", "libx265", "-preset", "ultrafast",
            "-x265-params", "lossless=1:pools=2:frame-threads=2:log-level=error",
            "-tag:v", "hvc1", "-color_range", "pc", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709")
    }

    private fun rotate(source: RenderAsset, name: String, angle: Int): RenderAsset {
        val w = source.asset.width
        val h = source.asset.height
        val (displayW, displayH) = if (angle % 180 != 0) h to w else w to h
        return make(name, "mp4", MediaKind.Video, displayW, displayH, source.asset.durationUs,
            "-display_rotation", angle.toString(), "-i", source.original.toString(), "-map", "0:v:0", "-c", "copy")
    }

    private fun chirp(frequency: Int) =
        "aevalsrc='0.16*sin(2*PI*($frequency*t+73*t*t))*(0.25+0.75*lt(mod(t,0.37),0.18))':s=48000"

    private fun video(name: String, reverse: Boolean, audio: Boolean): RenderAsset {
        val picture = "testsrc2=s=${side}x$side:r=30" + if (reverse) ",hflip" else ""
        val args = buildList {
            addAll(listOf("-f", "lavfi", "-i", picture))
            if (audio) addAll(listOf("-f", "lavfi", "-i", chirp(620), "-c:a", "aac", "-b:a", "320k", "-ac", "2"))
            addAll(listOf("-t", "3", "-vf", "setsar=1", "-threads", "2", "-c:v", "libx264", "-preset", "ultrafast",
                "-pix_fmt", "yuv420p", "-color_range", "tv", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709"))
        }
        return make(name, "mp4", MediaKind.Video, side, side, sourceLength, *args.toTypedArray(), audio = audio)
    }

    private fun make(name: String, ext: String, kind: MediaKind, w: Int, h: Int, duration: Long,
                     vararg arguments: String, audio: Boolean = kind == MediaKind.Audio): RenderAsset {
        val id = "$prefix-$name"
        val file = folder.resolve("$id.$ext")
        files.add(file)
        try {
            fastCommand(config.ffmpeg, "-nostdin", "-v", "error", *arguments, file.toString())
        } catch (e: Exception) {
            close()
            throw e
        }
        return RenderAsset(Asset(id, file.fileName.toString(), kind, Files.size(file), AssetState.Ready, duration, w, h, audio), file, ext)
    }

    fun cuts(output: Path) = request(output, listOf(clip(first, "one", 200_000, 1_200_000), clip(second, "two", 400_000, 1_400_000)))

    fun cases(outputs: Path, selected: Set<String>? = null): Map<String, RenderRequest> {
        val base = clip(first, "main", 0, 2_400_000)
        val music = AudioItem("music", song.asset.id, 100_000, 200_000, 2_300_000, volume = 0.65)
        val spoken = AudioItem("voice", voice.asset.id, 800_000, 100_000, 700_000, role = AudioRole.Voice, volume = 0.7)
        val sound = AudioItem("sound", hit.asset.id, 1_600_000, 100_000, 400_000, role = AudioRole.Effect, volume = 0.6)
        val style = TextStyle(size = 0.085, outline = "#122145", fontFamily = "Caveat")
        val title = TextItem("title", "Caffè e tè\nA second line", 300_000, 1_400_000, style = style)
        val caption = title.copy(id = "caption", text = "A quiet moment", style = style.copy(outline = null, background = "#183048CC"),
            transform = Transform(y = 0.78))
        fun row(sound: AudioItem, n: Int) = Track("sound-$n", TrackKind.Audio, listOf(sound))
        fun text(item: TextItem, track: String) = Track(track, TrackKind.Text, listOf(item))
        fun name(case: String) = outputs.resolve("fast-$case.mp4")
        val cases = linkedMapOf(
            "cuts" to cuts(name("cuts")),
            "photo" to request(name("photo"), listOf(base.copy(sourceOutUs = 1_200_000), clip(photo, "still", 0, 1_200_000))),
            "canvas" to if (side == 1080) request(name("canvas"), listOf(base), format = AspectFormat.Landscape, shortSide = 720)
                else request(name("canvas"), listOf(base), format = AspectFormat.ThreeFour),
            "placement" to request(name("placement"), listOf(base.copy(crop = Crop(0.08, 0.08, 0.88, 0.92),
                transform = Transform(x = 0.58, y = 0.44, scale = 0.72)))),
            "speed" to request(name("speed"), listOf(base.copy(sourceOutUs = 1_000_000, speed = 0.5),
                clip(second, "fast", 400_000, 2_400_000).copy(speed = 2.0))),
            "text" to request(name("text"), listOf(base), listOf(text(title, TimelineOps.TEXT_TRACK_ID))),
            "captions" to request(name("captions"), listOf(base), listOf(text(caption, TimelineOps.CAPTIONS_TRACK_ID))),
            "clip-audio" to request(name("clip-audio"), listOf(clip(audible, "heard", 200_000, 1_400_000).copy(volume = 0.4),
                clip(audible, "muted", 200_000, 1_400_000).copy(muted = true))),
            "music" to request(name("music"), listOf(base), listOf(Track(TimelineOps.MUSIC_TRACK_ID, TrackKind.Audio, listOf(music)))),
            "sound" to request(name("sound"), listOf(base), listOf(row(sound, 1))),
            "voice" to request(name("voice"), listOf(base), listOf(row(spoken, 1))),
            "extracted" to request(name("extracted"), listOf(base), listOf(row(spoken.copy(assetId = audible.asset.id, role = AudioRole.Extracted), 1)))
                .let { request -> request.copy(assets = request.assets + (RenderRequest.audioKey(audible.asset.id) to extracted)) },
            "fades" to request(name("fades"), listOf(base), listOf(row(music.copy(effects = listOf(AudioFadeEffect(400_000, 500_000))), 1))),
            "ducking" to request(name("ducking"), listOf(base), listOf(row(music.copy(duckUnderVoice = true), 1), row(spoken, 2))),
            "combined" to request(name("combined"), listOf(base.copy(sourceOutUs = 1_200_000), clip(photo, "still", 0, 1_200_000)),
                listOf(text(title, TimelineOps.TEXT_TRACK_ID), row(music.copy(duckUnderVoice = true), 1), row(spoken, 2), row(sound, 3))),
        )
        fun add(name: String, fixture: () -> RenderRequest) {
            if (selected == null || name in selected) cases[name] = fixture()
        }
        add("late") { request(name("late"), listOf(clip(long, "late", 6_433_333, 8_100_000), clip(long, "later", 7_000_000, 8_000_000).copy(speed = 1.5))) }
        if (realFile != null) add("real") {
            // Only read, never among [files]: it belongs to somebody.
            val info = videoInfo(config, realFile)
            val (w, h) = info.getValue("height").toInt() to info.getValue("width").toInt()
            val seconds = info.getValue("duration").toDouble()
            val id = realFile.fileName.toString().substringBeforeLast('.')
            val media = RenderAsset(Asset(id, realFile.fileName.toString(), MediaKind.Video, Files.size(realFile), AssetState.Ready,
                (seconds * 1e6).toLong(), w, h, audioInfo(config, realFile) != null), realFile, realFile.fileName.toString().substringAfterLast('.'))
            val step = ((seconds - 3.5) / 5 * 1e6).toLong()
            request(name("real"), (0L..5L).map { clip(media, "real$it", it * step, it * step + 3_000_000) },
                listOf(text(title, TimelineOps.TEXT_TRACK_ID), row(music, 1)), format = AspectFormat.Portrait)
        }
        add("rotated") { request(name("rotated"), listOf(clip(rotated, "rotated", 0, 1_800_000))) }
        add("full-range") { request(name("full-range"), listOf(clip(fullRange, "full-range", 0, 1_800_000))) }
        add("resampled") { request(name("resampled"), listOf(clip(resampled, "resampled", 0, 1_800_000))) }
        add("phone") { request(name("phone"), listOf(clip(phone, "phone", 0, 1_800_000)), format = AspectFormat.ThreeFour) }
        add("vfr") { request(name("vfr"), listOf(clip(vfr, "vfr", 900_000, 2_000_000)), format = AspectFormat.ThreeFour) }
        add("phone-combined") {
            val contained = clip(phone, "contained", 100_000, 1_300_000).copy(transform = Transform(scale = 0.75))
            val cropped = clip(vfr, "cropped", 900_000, 2_000_000).copy(crop = Crop(0.1, 0.05, 0.9, 0.95),
                transform = Transform(x = 0.54, scale = 1.04))
            request(name("phone-combined"), listOf(contained, cropped), listOf(text(title, TimelineOps.TEXT_TRACK_ID), row(music, 1)),
                format = AspectFormat.Portrait, shortSide = if (side == 1080) side else 720)
        }
        return cases
    }

    private fun clip(media: RenderAsset, id: String, from: Long, to: Long): Clip {
        assets[media.asset.id] = media
        return Clip(id, media.asset.id, from, to)
    }

    private fun request(output: Path, clips: List<Clip>, extra: List<Track> = emptyList(),
                        format: AspectFormat = AspectFormat.Square, shortSide: Int = side): RenderRequest {
        val project = Project(id = "$prefix-${output.fileName}", name = output.fileName.toString(), createdAt = 0, updatedAt = 0,
            format = format, tracks = listOf(Track(Project.MAIN_TRACK_ID, TrackKind.Video, clips)) + extra)
        val needed = ExportService.neededAssets(project).associateWith(assets::getValue)
        return RenderRequest(project, needed, shortSide, 30, videoBitrate = 12_000_000, output = output)
    }

    override fun close() {
        files.forEach { Files.deleteIfExists(it) }
    }
}

internal fun fastCommand(vararg command: String): ByteArray {
    val diagnostics = Files.createTempFile("clapchat-compare-", ".stderr")
    val output = Files.createTempFile("clapchat-compare-", ".stdout")
    try {
        val process = ProcessBuilder(command.toList()).redirectOutput(output.toFile()).redirectError(diagnostics.toFile()).start()
        try {
            check(process.waitFor(120, TimeUnit.SECONDS)) { "Timed out: ${command.first()}" }
            check(process.exitValue() == 0) { "${command.first()} failed: ${Files.readString(diagnostics).take(1000)}" }
            return Files.readAllBytes(output)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    } finally {
        Files.deleteIfExists(diagnostics)
        Files.deleteIfExists(output)
    }
}
