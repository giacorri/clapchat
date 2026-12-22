package app.clapchat.server

import app.clapchat.server.tools.ToolsConfig
import app.clapchat.server.tools.VidstabMotion
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.ApiException
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.CreateUpload
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.api.ToolJob
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolResult
import app.clapchat.shared.api.ToolState
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.Backdrop
import app.clapchat.shared.model.Keep
import app.clapchat.shared.model.PictureFix
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.StabilizeLevel
import app.clapchat.shared.model.Subject
import app.clapchat.shared.model.Crop
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Every server tool on real media with the real programs: ffmpeg, faster-whisper and OpenCV through the
 * Python helper (server/tools/setup-venv.sh), espeak-ng or ffmpeg's flite for test speech. Results are checked on the
 * files themselves, not on the job's word.
 */
class ToolsTest {
    private val token = "tools-token"

    private class Env(val api: ClapchatClient, val dir: Path, val services: Services, val url: String)

    private fun withServer(diskReserveBytes: Long = Config().diskReserveBytes, block: suspend Env.() -> Unit) {
        val dir = Files.createTempDirectory("clapchat-tools")
        val tools = ToolsConfig(
            python = System.getenv("CLAPCHAT_PYTHON") ?: "python3",
            whisperModel = System.getenv("CLAPCHAT_WHISPER_MODEL") ?: "tiny",
            threads = 4,
        )
        val services = Services(Config(dataDir = dir, backend = "none", tools = tools, diskReserveBytes = diskReserveBytes), token, FakeBackend(ByteArray(1)))
        // A real server: slow motion takes longer than the test host's time limit.
        val server = embeddedServer(Netty, port = 0) { clapchat(services) }.start(wait = false)
        try {
            runBlocking {
                val port = server.engine.resolvedConnectors().first().port
                val api = ClapchatClient("http://127.0.0.1:$port", token) { cfg -> HttpClient(CIO) { cfg(this) } }
                Env(api, dir, services, "http://127.0.0.1:$port").block()
                api.close()
            }
        } finally {
            server.stop(100, 1000)
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun Env.needAi() {
        val check = services.tools.aiCheck()
        assertTrue(check.ok, "The Python helper is not ready (${check.errors}). Run server/tools/setup-venv.sh or set CLAPCHAT_PYTHON.")
    }

    private suspend fun Env.upload(file: Path, id: String, mime: String = "video/mp4"): AssetRef {
        val bytes = file.readBytes()
        val up = api.createUpload(CreateUpload(id, file.fileName.toString(), bytes.size.toLong(), mime))
        api.uploadChunk(up.id, 0, bytes)
        var a = api.asset(id)
        while (a.state != AssetState.Ready) { check(a.state != AssetState.Failed) { a.error ?: "failed" }; delay(100); a = api.asset(id) }
        return AssetRef(a.id, a.name, a.kind, a.durationUs, a.width, a.height, a.hasAudio)
    }

    private suspend fun Env.run(projectId: String, req: ToolRequest, timeoutS: Int = 900): ToolResult {
        var job: ToolJob = api.startTool(projectId, req)
        val end = System.currentTimeMillis() + timeoutS * 1000L
        while (job.state != ToolState.Done && job.state != ToolState.Failed) {
            check(System.currentTimeMillis() < end) { "${req.tool} did not finish in $timeoutS s" }
            delay(200)
            job = api.tool(job.id)
        }
        assertEquals(ToolState.Done, job.state, "${req.tool}: ${job.error?.message}")
        return assertNotNull(job.result)
    }

    /** The original file of a derived asset, as stored in the media folder. */
    private fun Env.file(asset: AssetRef): Path = services.store.original(assertNotNull(services.store.asset(asset.id))).also { assertTrue(it.exists()) }

    private fun project(vararg media: AssetRef, format: AspectFormat = AspectFormat.Portrait) =
        TimelineOps.addMedia(Project(id = "p", name = "Tools", createdAt = 1, updatedAt = 1, format = format), media.toList())

    // --- reverse, flips, freeze ---------------------------------------------------------------

    @Test fun CC_EDIT_07_reversePlaysTheWindowBackwardsAndTogglesBack() = withServer {
        val src = upload(testClip(dir, "in.mp4", 3), "a")
        var p = project(src)
        val clip = TimelineOps.clips(p)[0]
        p = api.save(TimelineOps.trimClip(p, clip.id, 500_000, 2_500_000))
        val res = run(p.id, ToolRequest(ToolKind.Reverse, clip.id))
        val rev = assertNotNull(res.asset)
        assertEquals(ToolKind.Reverse, rev.origin?.tool)
        assertEquals(500_000, rev.origin?.sourceInUs)
        assertTrue(abs(res.sourceOutUs - 2_000_000) < 50_000, "length ${res.sourceOutUs}")
        assertTrue(rev.hasAudio)

        val input = grayFrames(testFile(dir, "in.mp4"))
        val output = grayFrames(file(rev))
        assertTrue(abs(output.size - 60) <= 1, "frames ${output.size}")
        // First frame out = last frame of the window (frame 74); last frame out = first of the window (frame 15).
        assertTrue(mad(output.first(), input[74]) < 3.0, "first ${mad(output.first(), input[74])}")
        assertTrue(mad(output.last(), input[15]) < 3.0, "last ${mad(output.last(), input[15])}")
        assertTrue(mad(output.first(), input[15]) > 3 * mad(output.first(), input[74]) + 2)

        // Reversing the reversed clip gives back the original file and window, with no new file.
        p = api.save(TimelineOps.replaceClipMedia(p.copy(assets = p.assets + rev), clip.id, rev, 200_000, 1_000_000))
        val back = run(p.id, ToolRequest(ToolKind.Reverse, clip.id))
        assertEquals("a", back.asset?.id)
        assertEquals(1_500_000L to 2_300_000L, back.sourceInUs to back.sourceOutUs)
    }

    @Test fun CC_EDIT_07_aLongClipIsReversedAndItsTimeIsToldFirst() = withServer {
        val long = upload(testClip(dir, "long.mp4", 62, "160x120"), "long")
        val p = api.save(project(long))
        val req = ToolRequest(ToolKind.Reverse, TimelineOps.clips(p)[0].id)
        val guess = assertNotNull(api.toolEstimate(p.id, req))
        assertEquals(null, guess.problem)
        assertTrue(guess.seconds > 0 && guess.bytes > 0, "$guess")
        val rev = assertNotNull(run(p.id, req).asset)
        assertTrue(abs(rev.durationUs - 62_000_000) < 100_000, "length ${rev.durationUs}")
        assertTrue(durationS(file(rev), "a:0") in 61.8..62.2, "the sound is whole")
        val input = grayFrames(testFile(dir, "long.mp4"))
        val output = grayFrames(file(rev))
        assertTrue(mad(output.first(), input.last()) < 4.0 && mad(output.last(), input.first()) < 4.0)
        assertEquals(0, api.toolEstimate(p.id, req)?.seconds, "made already: nothing to wait for")
        assertTrue(Files.exists(dir.resolve("tool-costs.json")), "the next guess knows how long this one took")
    }

    @Test fun CC_AI_07_whatTheDiskCannotHoldIsRefusedInPlainWordsAndNothingElseIs() = withServer(diskReserveBytes = Long.MAX_VALUE / 4) {
        val p = project(AssetRef("a", "in.mp4", MediaKind.Video, 90_000_000, 160, 120, true))
        services.store.saveAsset(AssetRecord(app.clapchat.shared.api.Asset("a", "in.mp4", MediaKind.Video, 1, AssetState.Ready, 90_000_000, 160, 120, true), "mp4"))
        testClip(dir, "in.mp4", 90, "160x120").let { Files.move(it, services.store.original(services.store.asset("a")!!)) }
        api.save(p)
        val id = TimelineOps.clips(p)[0].id
        for (req in listOf(ToolRequest(ToolKind.Reverse, id), ToolRequest(ToolKind.SlowMotion, id, factor = 4.0), ToolRequest(ToolKind.Denoise, id))) {
            val e = assertFailsWith<ApiException> { api.startTool(p.id, req) }
            assertEquals(413 to ErrorCodes.NO_SPACE, e.status to e.error.code)
            assertContains(e.error.message, "Not enough space on the server")
            assertEquals(e.error.message, api.toolEstimate(p.id, req)?.problem, "the estimate says the same before starting")
        }
        assertEquals(0, api.toolEstimate(p.id, ToolRequest(ToolKind.CutSilences, id))?.seconds)
    }

    @Test fun CC_AI_07_fixesTakeClipsOfAnyLengthAndTellTheirTime() = withServer {
        val p = api.save(project(upload(testClip(dir, "long.mp4", 90, "160x120"), "a")))
        val id = TimelineOps.clips(p)[0].id
        for (fix in listOf(PictureFix(stabilize = StabilizeLevel.Medium), PictureFix(backdrop = Backdrop.Blur), PictureFix(backdrop = Backdrop.Clear))) {
            val tool = if (fix.backdrop == Backdrop.Original) ToolKind.Stabilize else ToolKind.RemoveBackground
            val guess = assertNotNull(api.toolEstimate(p.id, ToolRequest(tool, id, fix = fix)))
            assertEquals(null, guess.problem)
            assertTrue(guess.seconds > 0, "$fix: $guess")
        }
    }

    @Test fun CC_EDIT_07_aLongReverseStopsWhenAskedAndLeavesNothing() = withServer {
        val p = api.save(project(upload(testClip(dir, "long.mp4", 90), "a")))
        val job = api.startTool(p.id, ToolRequest(ToolKind.Reverse, TimelineOps.clips(p)[0].id))
        while (api.tool(job.id).state == ToolState.Queued) delay(20)
        delay(500)
        assertEquals(ToolState.Failed, api.cancelTool(job.id).state)
        val stoppedAt = System.currentTimeMillis()
        while (Files.list(dir.resolve("work")).use { it.count() } > 0L && System.currentTimeMillis() - stoppedAt < 5_000) delay(50)
        assertEquals(0L, Files.list(dir.resolve("work")).use { it.count() })
        assertEquals(listOf("a"), services.store.assets().map { it.asset.id })
    }

    @Test fun CC_AI_08_slowMotionInPiecesHasEveryFrameOnce() = runBlocking {
        val dir = Files.createTempDirectory("clapchat-rife")
        try {
            // Stands in for RIFE: each picture repeated, so what comes out says which frames went in.
            val rife = dir.resolve("rife").also { Files.writeString(it, """
                #!/bin/sh
                n=0
                for f in "$2"/*.jpg; do for k in 1 2; do n=$((n+1)); ffmpeg -v error -i "${'$'}f" "$4/$(printf %08d ${'$'}n).png" < /dev/null; done; done
                echo "${'$'}n" >> '$dir/pieces'
            """.trimIndent().replace("${'$'}", "$")); it.toFile().setExecutable(true) }
            val config = ToolsConfig(rifeBin = rife.toString(), rifeModel = "any")
            val video = app.clapchat.server.tools.VideoTools(config, app.clapchat.server.tools.Proc(config), "ffmpeg", "ffprobe", rifeDiskBytes = 1)
            val src = testClip(dir, "in.mp4", 2, "160x120")
            val out = dir.resolve("out.mp4")
            video.slowMotion(src, video.info(src), 160, 120, false, 0.0, 2.0, 2, Files.createDirectories(dir.resolve("work")), out) { _ -> }
            val input = grayFrames(src); val made = grayFrames(out)
            assertTrue(Files.readAllLines(dir.resolve("pieces")).size > 3, "drawn in pieces")
            assertEquals(input.size * 2, made.size)
            made.forEachIndexed { i, f -> assertTrue(mad(f, input[i / 2]) < 4.0, "frame $i is ${mad(f, input[i / 2])} away from ${i / 2}") }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun CC_CANVAS_05_flipsMirrorThePictureAndToggleBack() = withServer {
        val src = upload(testClip(dir, "in.mp4", 2), "a")
        var p = api.save(project(src))
        val clip = TimelineOps.clips(p)[0]
        val h = assertNotNull(run(p.id, ToolRequest(ToolKind.FlipH, clip.id)).asset)
        val v = assertNotNull(run(p.id, ToolRequest(ToolKind.FlipV, clip.id)).asset)
        val input = grayFrames(testFile(dir, "in.mp4"))
        val hf = grayFrames(file(h))
        val vf = grayFrames(file(v))
        assertEquals(input.size, hf.size)
        assertTrue(mad(hf[30], mirror(input[30], horizontal = true)) < 3.0, "hflip ${mad(hf[30], mirror(input[30], true))}")
        assertTrue(mad(vf[30], mirror(input[30], horizontal = false)) < 3.0)
        assertTrue(mad(hf[30], input[30]) > 10.0)
        assertTrue(h.hasAudio && v.hasAudio)

        p = api.save(TimelineOps.replaceClipMedia(p.copy(assets = p.assets + h), clip.id, h, 0, h.durationUs))
        assertEquals("a", run(p.id, ToolRequest(ToolKind.FlipH, clip.id)).asset?.id)
    }

    @Test fun CC_EDIT_06_freezeTakesTheFrameUnderThePlayhead() = withServer {
        val first = upload(testClip(dir, "one.mp4", 1), "one")
        val src = upload(testClip(dir, "in.mp4", 4), "a")
        var p = project(first, src)
        val clip = TimelineOps.clips(p)[1]
        p = TimelineOps.trimClip(p, clip.id, 500_000, 4_000_000)
        p = api.save(TimelineOps.setSpeed(p, clip.id, 2.0))
        // 1 s of the first clip, then 1 s of timeline at 2x from 0.5 s: source 2.5 s.
        val res = run(p.id, ToolRequest(ToolKind.Freeze, atUs = 2_000_000))
        val still = assertNotNull(res.asset)
        assertEquals(MediaKind.Image, still.kind)
        assertEquals(2_500_000, still.origin?.sourceInUs)
        assertEquals(AssetState.Ready, api.asset(still.id).state)
        val input = grayFrames(testFile(dir, "in.mp4"))
        val picture = grayFrames(file(still)).single()
        assertTrue(mad(picture, input[75]) < 4.0, "freeze ${mad(picture, input[75])}")
        assertTrue(mad(picture, input[60]) > mad(picture, input[75]) + 2)
    }

    // --- sound ---------------------------------------------------------------------------------

    @Test fun CC_AUDIO_05_denoiseLowersTheNoiseAndCopiesThePicture() = withServer {
        val f = dir.resolve("noisy.mp4")
        // A tone for 2 s over steady noise, then noise alone.
        ffmpeg("-f", "lavfi", "-i", "testsrc2=size=320x240:rate=30:duration=4",
            "-f", "lavfi", "-i", "anoisesrc=color=white:amplitude=0.06:duration=4:sample_rate=48000",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=2:sample_rate=48000",
            "-filter_complex", "[2:a]volume=0.5,apad[t];[1:a][t]amix=inputs=2:duration=first:normalize=0[a]",
            "-map", "0:v", "-map", "[a]", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "192k", f.toString())
        val src = upload(f, "a")
        val p = api.save(project(src))
        val res = run(p.id, ToolRequest(ToolKind.Denoise, TimelineOps.clips(p)[0].id))
        val clean = file(assertNotNull(res.asset))
        assertEquals(videoMd5(f), videoMd5(clean), "the picture must be copied, not re-encoded")
        val noiseBefore = rmsDb(f, 2.5, 1.2)
        val noiseAfter = rmsDb(clean, 2.5, 1.2)
        val toneBefore = rmsDb(f, 0.5, 1.0)
        val toneAfter = rmsDb(clean, 0.5, 1.0)
        assertTrue(noiseBefore - noiseAfter > 10, "noise $noiseBefore -> $noiseAfter dB")
        assertTrue(toneBefore - toneAfter < 3, "tone $toneBefore -> $toneAfter dB")
        assertEquals(res.sourceOutUs, TimelineOps.clips(p)[0].sourceOutUs)
    }

    @Test fun CC_AUDIO_08_cutsTheSilenceBetweenSounds() = withServer {
        val f = dir.resolve("pause.mp4")
        ffmpeg("-f", "lavfi", "-i", "color=c=gray:size=160x120:rate=30:duration=4.5",
            "-f", "lavfi", "-i", "aevalsrc='if(between(t,1.5,3),0,0.4*sin(2*PI*440*t))':s=48000:d=4.5",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", f.toString())
        val src = upload(f, "a")
        var p = project(src)
        val clip = TimelineOps.clips(p)[0]
        p = api.save(TimelineOps.trimClip(p, clip.id, 500_000, 4_500_000))
        val res = run(p.id, ToolRequest(ToolKind.CutSilences))
        val cut = res.cuts.getValue(clip.id).single()
        assertTrue(cut.startUs in 1_550_000..1_750_000 && cut.endUs in 2_750_000..2_950_000, "cut $cut")
        assertTrue(res.summary.startsWith("Removes 1.2 s in 1 place") || res.summary.startsWith("Removes 1.3 s in 1 place"), res.summary)
    }

    @Test fun CC_AUDIO_08_cutsFillerWordsWithSpeechRecognition() = withServer {
        needAi()
        val f = speechClip(dir, "So, um, I think, uh, we should go now.", "fillers.mp4")
        val src = upload(f, "a")
        val p = api.save(project(src))
        val clip = TimelineOps.clips(p)[0]
        val plain = run(p.id, ToolRequest(ToolKind.CutSilences, clip.id)).cuts[clip.id] ?: emptyList()
        val withFillers = run(p.id, ToolRequest(ToolKind.CutSilences, clip.id, language = "en", fillers = true)).cuts.getValue(clip.id)
        // The fillers sit inside the speech, away from the 1 s lead-in the plain cut removes.
        val extra = withFillers.filter { c -> plain.none { it.startUs <= c.startUs && c.endUs <= it.endUs } }
        assertTrue(extra.isNotEmpty(), "plain $plain, with fillers $withFillers")
        assertTrue(extra.all { it.startUs > 1_200_000 && it.endUs - it.startUs < 800_000 }, "$extra")
    }

    // --- slow motion ---------------------------------------------------------------------------

    @Test fun CC_AI_08_slowMotionMakesNewFramesNotCopies() = withServer {
        val f = dir.resolve("pan.mp4")
        // Stripes moving sideways: every frame differs, so duplicated frames would show as zero difference.
        ffmpeg("-f", "lavfi", "-i", "color=c=black:size=320x240:rate=30:duration=3",
            "-f", "lavfi", "-i", "sine=frequency=330:duration=3",
            "-vf", "geq=lum='128+90*sin(2*PI*(X/48-T*0.75))':cb=128:cr=128",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", f.toString())
        val src = upload(f, "a")
        var p = project(src)
        val clip = TimelineOps.clips(p)[0]
        p = api.save(TimelineOps.trimClip(p, clip.id, 500_000, 2_500_000))
        val res = run(p.id, ToolRequest(ToolKind.SlowMotion, clip.id, factor = 4.0))
        assertEquals(1.0, res.speed)
        val slow = assertNotNull(res.asset)
        assertTrue(abs(slow.durationUs - 8_000_000) < 150_000, "duration ${slow.durationUs}")
        assertTrue(abs(res.sourceOutUs - slow.durationUs) < 1_000)
        val frames = grayFrames(file(slow), 64, 48)
        assertTrue(abs(frames.size - 240) <= 2, "frames ${frames.size}")
        val steps = frames.zipWithNext { a, b -> mad(a, b) }
        val median = steps.sorted()[steps.size / 2]
        // Interpolated: every step moves a little. Duplicated: three zero steps then a jump.
        assertTrue(steps.count { it < 0.25 * median } <= steps.size / 50, "near-duplicate steps: ${steps.count { it < 0.25 * median }} of ${steps.size}, median $median")
        assertTrue(durationS(file(slow), "a:0") in 7.8..8.2)
    }

    @Test fun CC_AI_08_slowMotionChecksItsLimits() = withServer {
        val src = upload(testClip(dir, "long.mp4", 16, "160x120"), "a")
        val p = api.save(project(src))
        val id = TimelineOps.clips(p)[0].id
        val slow = assertNotNull(run(p.id, ToolRequest(ToolKind.SlowMotion, id, factor = 2.0)).asset)
        assertTrue(abs(slow.durationUs - 32_000_000) < 200_000, "no longest clip: ${slow.durationUs}")
        assertEquals(400, assertFailsWith<ApiException> { api.startTool(p.id, ToolRequest(ToolKind.SlowMotion, id, factor = 3.0)) }.status)
    }

    // --- captions and reframe -------------------------------------------------------------------

    @Test fun CC_OVER_05_captionsFollowTheTimeline() = withServer {
        needAi()
        val still = dir.resolve("title.jpg").also { ffmpeg("-f", "lavfi", "-i", "color=c=blue:size=320x240", "-frames:v", "1", it.toString()) }
        val photo = upload(still, "photo", "image/jpeg")
        val speech = upload(recordedSpeechClip(dir, "speech.mp4"), "speech")
        var p = project(photo, speech)
        val clip = TimelineOps.clips(p)[1]
        p = api.save(TimelineOps.trimClip(p, clip.id, 500_000, speech.durationUs))
        val clipStart = TimelineOps.clipStartUs(p, clip.id)!!
        assertEquals(3_000_000, clipStart)

        val res = run(p.id, ToolRequest(ToolKind.Captions, language = "en"))
        val caps = res.captions
        val text = caps.joinToString(" ") { it.text }.lowercase().replace(Regex("[^a-z ]"), "")
        assertEquals("and so my fellow americans ask not what your country can do for you ask what you can do for your country", text)
        // Speech starts 1 s into the file, 0.5 s into the trimmed clip.
        assertTrue(abs(caps.first().startUs - (clipStart + 500_000)) < 400_000, "first caption at ${caps.first().startUs}")
        caps.forEach { c ->
            assertTrue(c.words.size in 1..3, "${c.text}: ${c.words.size} words")
            assertTrue(c.endUs > c.startUs && c.startUs >= clipStart && c.endUs <= clipStart + TimelineOps.clips(p)[1].durationUs)
            assertTrue(c.words.first().startUs == 0L && c.words.all { it.endUs <= c.endUs - c.startUs })
        }
        assertTrue(caps.zipWithNext().all { (a, b) -> a.endUs <= b.startUs }, "captions overlap")
        assertTrue(caps.none { it.text.endsWith(".") || it.text.endsWith(",") }, "captions drop the closing punctuation")
        assertTrue("English" in res.summary, res.summary)
    }

    /**
     * The portrait in the test resources (the man stands 0.08 right of its middle), [share] of the picture high, going from [from] to [to] (centre, in fractions of
     * the picture) across a plain wall in [seconds], with a bright disc swinging the other way that must not be followed.
     */
    private fun walkingPerson(name: String, size: String, from: Double, to: Double, seconds: Int, share: Double = 0.5, axis: String = "x"): Path {
        val still = dirFor(name).resolve("walker.jpg").also { Files.copy(assertNotNull(javaClass.getResourceAsStream("/person.jpg")), it, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
        val f = still.resolveSibling(name)
        val h = size.substringAfter('x').toInt()
        val along = "($from+($to-$from)*t/$seconds)"
        val place = if (axis == "x") "x='W*$along-w/2':y='H-h'" else "x='(W-w)/2':y='H*$along-h/2'"
        ffmpeg("-f", "lavfi", "-i", "color=c=0x8090A0:size=$size:rate=30:duration=$seconds", "-loop", "1", "-t", "$seconds", "-i", still.toString(),
            "-f", "lavfi", "-i", "color=c=white:size=40x40:rate=30:duration=$seconds",
            "-filter_complex", "[1]scale=-2:${(h * share).toInt()}[p];[0][2]overlay=x='(W-w)*(0.5-0.5*cos(6*t))':y=10[b];[b][p]overlay=$place",
            "-frames:v", "${seconds * 30}", "-c:v", "libx264", "-pix_fmt", "yuv420p", f.toString())
        return f
    }

    private var made: Path? = null
    private fun dirFor(name: String): Path = made ?: Files.createTempDirectory("clapchat-$name").also { made = it }
    @kotlin.test.AfterTest fun dropMade() { made?.toFile()?.deleteRecursively() }

    @Test fun CC_AI_05_aThreeFourClipInAVerticalProjectFollowsThePerson() = withServer {
        needAi()
        val src = upload(walkingPerson("walk.mp4", "720x960", 0.2, 0.64, 5), "a")
        val p = api.save(project(src))
        val clip = TimelineOps.clips(p)[0]
        val res = run(p.id, ToolRequest(ToolKind.Reframe, clip.id))
        val keys = res.reframe.getValue(clip.id)
        val limit = (4.0 / 3 - 1) / 2
        assertTrue(keys.all { abs(it.value - 0.5) <= limit + 1e-9 })
        assertTrue(keys.first().value > 0.5 + 0.6 * limit && keys.last().value < 0.5 - 0.6 * limit, "from left to right: $keys")
        assertTrue(keys.zipWithNext().all { (a, b) -> b.value <= a.value + 0.005 }, "one way, whatever the disc does: $keys")
        assertEquals("Follows the person in 1 clip", res.summary)
        assertTrue(res.reframeY.isEmpty() && res.skipped.isEmpty())
    }

    @Test fun CC_AI_05_withNobodyInViewTheFrameHoldsStillWhateverMoves() = withServer {
        needAi()
        val f = dir.resolve("disc.mp4")
        ffmpeg("-f", "lavfi", "-i", "color=c=0x8090A0:size=720x960:rate=30:duration=4", "-f", "lavfi", "-i", "color=c=white:size=60x60:rate=30:duration=4",
            "-filter_complex", "[0][1]overlay=x='(W-w)*t/4':y=H/2", "-c:v", "libx264", "-pix_fmt", "yuv420p", f.toString())
        val p = api.save(project(upload(f, "a")))
        val res = run(p.id, ToolRequest(ToolKind.Reframe))
        assertEquals(1, res.reframe.values.single().size, "one position, no movement")
        assertContains(res.summary, "held still")
    }

    @Test fun CC_AI_05_aClipTallerThanTheFrameMovesUpAndDown() = withServer {
        needAi()
        val src = upload(walkingPerson("climb.mp4", "540x960", 0.3, 0.7, 4, share = 0.35, axis = "y"), "a")
        val p = api.save(project(src, format = AspectFormat.Square))
        val res = run(p.id, ToolRequest(ToolKind.Reframe))
        val keys = res.reframeY.values.single()
        assertTrue(res.reframe.isEmpty())
        assertTrue(keys.first().value > keys.last().value + 0.2, "$keys")
    }

    @Test fun CC_AI_05_aClipThatFitsIsSkippedWithAMessageNotAnError() = withServer {
        needAi()
        val src = upload(testClip(dir, "in.mp4", 1, "576x1024"), "a")
        val p = api.save(project(src))
        val id = TimelineOps.clips(p)[0].id
        val res = run(p.id, ToolRequest(ToolKind.Reframe, id))
        assertEquals("Nothing to reframe: this clip already fits the 9:16 frame", res.summary)
        assertEquals(mapOf(id to "already fits the 9:16 frame"), res.skipped)
        assertEquals(p, TimelineOps.applyTool(p, ToolRequest(ToolKind.Reframe, id), res))
        assertEquals(400, assertFailsWith<ApiException> { api.startTool(p.id, ToolRequest(ToolKind.Reframe, clipIds = listOf("nope"))) }.status)
    }

    @Test fun CC_AI_05_theAgentReframesAListOfClipsOverMcpAsOneEdit() = withServer {
        needAi()
        val wide = upload(walkingPerson("side.mp4", "720x960", 0.75, 0.75, 2), "a")
        val fits = upload(testClip(dir, "in.mp4", 1, "576x1024"), "b")
        val p = api.save(project(wide, wide, fits))
        val ids = TimelineOps.clips(p).map { it.id }
        suspend fun call(args: String): kotlinx.serialization.json.JsonObject {
            val msg = Json.parseToJsonElement("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"reframe_clips","arguments":{"projectId":"p"$args}}}""").jsonObject
            return assertNotNull(services.mcp.handle(msg))["result"]!!.jsonObject
        }
        val out = call(""","clipIds":["${ids[0]}","${ids[2]}"]""")
        assertEquals("false", out["isError"]!!.jsonPrimitive.content, out.toString())
        val said = Json.parseToJsonElement(out["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
        assertEquals(listOf(ids[0]), said["reframed"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("already fits the 9:16 frame", said["skipped"]!!.jsonObject[ids[2]]!!.jsonPrimitive.content)
        val after = api.project("p")
        assertEquals(p.revision + 1, after.revision, "one edit")
        val x = TimelineOps.clips(after).map { c -> TimelineOps.transformAt(c.transform, c.keyframes, 0).x }
        assertTrue(x[0] < 0.4, "the person on the right comes to the middle: $x")
        assertEquals(listOf(0.5, 0.5), x.drop(1), "the clips not asked for stay")
        assertEquals("true", call("")["isError"]!!.jsonPrimitive.content)
    }

    @Test fun CC_AI_05_clipsEditedWhileTheyAreLookedAtAreLeftAlone() = withServer {
        needAi()
        val wide = upload(walkingPerson("side.mp4", "720x960", 0.75, 0.75, 2), "a")
        val p = api.save(project(wide, wide, wide))
        val (kept, trimmed, deleted) = TimelineOps.clips(p).map { it.id }
        val msg = Json.parseToJsonElement("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"reframe_clips","arguments":{"projectId":"p","clipIds":["$kept","$trimmed","$deleted"]}}}""").jsonObject
        val out = kotlinx.coroutines.coroutineScope {
            // Undispatched: the tool has read the project before the edit below lands.
            val call = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { services.mcp.handle(msg) }
            services.store.updateProject("p") { TimelineOps.delete(TimelineOps.trimClip(it, trimmed, 500_000, 1_500_000), deleted) }
            assertNotNull(call.await())["result"]!!.jsonObject
        }
        val said = Json.parseToJsonElement(out["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
        assertEquals(listOf(kept), said["reframed"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(setOf(trimmed, deleted), said["skipped"]!!.jsonObject.keys)
        val after = TimelineOps.clips(api.project("p"))
        assertEquals(listOf(kept, trimmed), after.map { it.id })
        assertTrue(after[0].keyframes.isNotEmpty() && after[1].keyframes.isEmpty())
        assertEquals(500_000, after[1].sourceInUs, "the edit made meanwhile stays")
    }

    // --- service ---------------------------------------------------------------------------------

    @Test fun infoListsTheToolsThatWork() = withServer {
        needAi()
        assertEquals(ToolKind.entries.toSet(), api.info().tools.toSet())
    }

    @Test fun speechToolsAreRefusedWithoutThePythonHelper() {
        val dir = Files.createTempDirectory("clapchat-tools")
        try {
            val services = Services(Config(dataDir = dir, backend = "none", tools = ToolsConfig(python = dir.resolve("no-python").toString())), token)
            runBlocking {
                assertTrue(!services.tools.aiCheck().ok)
                assertTrue(ToolKind.Captions !in services.tools.available() && ToolKind.Reverse in services.tools.available())
                val p = services.store.saveProject(Project(id = "p", name = "x", createdAt = 1, updatedAt = 1), 0)
                val e = assertFailsWith<ApiFailure> { services.tools.start(p, ToolRequest(ToolKind.Captions)) }
                assertEquals(ErrorCodes.TOOL_UNAVAILABLE, e.error.code)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun aRestartFailsUnfinishedJobs() {
        val dir = Files.createTempDirectory("clapchat-tools")
        try {
            val config = Config(dataDir = dir, backend = "none")
            Store(config).saveTool(ToolJob("j1", "p", ToolRequest(ToolKind.Reverse, "c"), ToolState.Running, createdAt = 1))
            val services = Services(config, token)
            val job = assertNotNull(services.store.tool("j1"))
            assertEquals(ToolState.Failed, job.state)
            assertTrue("restarted" in job.error!!.message)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // --- media helpers --------------------------------------------------------------------------

    private fun testFile(dir: Path, name: String) = dir.resolve(name)

    // --- picture fixes: stabilize, remove background ---------------------------------------------

    /** The public-domain portrait in the test resources, slowly zooming for [seconds], with sound. */
    private fun personClip(dir: Path, name: String, seconds: Int): Path {
        val still = dir.resolve("person.jpg").also { Files.copy(assertNotNull(javaClass.getResourceAsStream("/person.jpg")), it, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
        val f = dir.resolve(name)
        ffmpeg("-loop", "1", "-i", still.toString(), "-f", "lavfi", "-i", "sine=frequency=440:duration=$seconds",
            "-vf", "scale=360:450,zoompan=z='1.0+0.0015*on':x='iw/2-(iw/zoom/2)':y='ih/2-(ih/zoom/2)':d=1:s=360x450:fps=30,format=yuv420p",
            "-t", "$seconds", "-c:v", "libx264", "-c:a", "aac", "-shortest", f.toString())
        return f
    }

    /** Mean distance in pixels the test clip moves from one frame to the next. */
    private fun shakePx(f: Path): Double =
        // The clip is 4x the 80x100 analysis size.
        shiftPerFrame(grayFrames(f, 80, 100), 80, 100) * 4

    /** One frame as RGBA bytes, w x h. */
    private fun rgba(f: Path, seconds: Double, w: Int, h: Int): ByteArray =
        output("ffmpeg", "-v", "error", "-ss", "$seconds", "-i", f.toString(), "-frames:v", "1", "-vf", "scale=$w:$h,format=rgba", "-f", "rawvideo", "-")

    @Test fun CC_AI_07_stabilizeTakesTheShakeOutKeepsTheSoundAndOffPutsTheClipBack() = withServer {
        val src = upload(shakyClip(dir, "shaky.mp4", 3), "a")
        var p = project(src, format = AspectFormat.Landscape)
        val clip = TimelineOps.clips(p)[0]
        p = api.save(TimelineOps.trimClip(p, clip.id, 500_000, 2_500_000))
        assertTrue(ToolKind.Stabilize in services.tools.available(), "this test needs an ffmpeg with vid.stab")

        val req = ToolRequest(ToolKind.Stabilize, clip.id, fix = PictureFix(stabilize = StabilizeLevel.Medium))
        val res = run(p.id, req)
        val made = assertNotNull(res.asset)
        assertEquals(PictureFix(stabilize = StabilizeLevel.Medium), made.origin?.fix)
        assertEquals(ToolKind.Stabilize, made.origin?.tool)
        // Half a second of handle on each side, cut at the file's own start and end.
        assertEquals(0L, made.origin?.sourceInUs); assertEquals(3_000_000L, made.origin?.sourceOutUs)
        assertEquals(500_000L, res.sourceInUs); assertEquals(2_500_000L, res.sourceOutUs)
        assertTrue(made.hasAudio)
        assertTrue(abs(durationS(file(made), "a:0") - 3.0) < 0.1)

        val before = shakePx(testFile(dir, "shaky.mp4"))
        val after = shakePx(file(made))
        assertTrue(before > 8, "the test clip shakes ($before px a frame)")
        assertTrue(after < before * 0.2, "shake $before px a frame before, $after after")

        val applied = api.save(TimelineOps.applyTool(p, req, res))
        val c = TimelineOps.clips(applied)[0]
        assertEquals(made.id, c.assetId)
        assertEquals(500_000L, c.sourceInUs); assertEquals(2_500_000L, c.sourceOutUs)
        assertEquals(StabilizeLevel.Medium, PictureFixes.fixOf(applied, c.id).stabilize)

        // The same fix again is the same file; Off is the clip's own file at the same place.
        assertEquals(made.id, run(p.id, req).asset?.id)
        val off = ToolRequest(ToolKind.Stabilize, clip.id, fix = PictureFix())
        val back = TimelineOps.applyTool(applied, off, run(applied.id, off))
        assertEquals(src.id, TimelineOps.clips(back)[0].assetId)
        assertEquals(500_000L, TimelineOps.clips(back)[0].sourceInUs); assertEquals(2_500_000L, TimelineOps.clips(back)[0].sourceOutUs)
    }

    @Test fun CC_AI_07_aVeryLargePictureIsMeasuredSmallerAndComesOutAsSteady() = withServer {
        val large = dir.resolve("large.mp4")
        // Every jump within vid.stab's reach: what is left is then the precision of the measure, not the frames it cannot follow.
        ffmpeg("-i", shakyClip(dir, "small.mp4", 3, strength = 0.6).toString(), "-vf", "scale=1600:2000", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "14", "-c:a", "copy", large.toString())
        val p = api.save(project(upload(large, "a")))
        val made = assertNotNull(run(p.id, ToolRequest(ToolKind.Stabilize, TimelineOps.clips(p)[0].id, fix = PictureFix(stabilize = StabilizeLevel.Medium))).asset)
        assertEquals(1600 to 2000, made.width to made.height)
        val before = shakePx(large); val after = shakePx(file(made))
        assertTrue(before > 8 && after < before * 0.05, "shake $before px a frame before, $after after")
        assertEquals(listOf(1, 1, 2, 2, 3), listOf(1080, 1440, 2160, 2880, 4320).map(VidstabMotion::reduction))
    }

    /** Mean distance in pixels the middle of the picture, where [subjectClip] has its subject, moves from one frame to the next. */
    private fun subjectShiftPx(f: Path): Double = shiftPerFrame(grayFrames(f, 100, 120, before = "scale=480:360,crop=100:120:190:120"), 100, 120, reach = 24)

    @Test fun CC_AI_07_aPickedSubjectStaysInPlaceWhileTheBackgroundMoves() = withServer {
        needAi()
        assertTrue(api.info().holdsSubject)
        val src = upload(subjectClip(dir, "toy.mp4", 3), "a")
        val p = api.save(project(src, format = AspectFormat.Landscape))
        val clip = TimelineOps.clips(p)[0]
        fun hold(box: Crop, atUs: Long = 1_500_000) = ToolRequest(ToolKind.Stabilize, clip.id, fix = PictureFix(StabilizeLevel.Subject, subject = Subject(box, atUs)))

        // Picked in the middle of the clip: followed to both ends.
        val req = hold(Crop(0.34, 0.25, 0.67, 0.78))
        val res = run(p.id, req)
        val made = assertNotNull(res.asset)
        assertEquals(req.fix, made.origin?.fix)
        assertEquals("Subject held still", res.summary)
        assertEquals(480 to 360, made.width to made.height)
        assertTrue(made.hasAudio)
        val frames = output("ffprobe", "-v", "error", "-select_streams", "v", "-count_packets", "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", file(made).toString())
        assertEquals(90, String(frames).trim().trimEnd(',').toInt())

        val before = subjectShiftPx(testFile(dir, "toy.mp4"))
        val after = subjectShiftPx(file(made))
        println("subject moves $before px a frame as shot, $after held")
        assertTrue(before > 8, "the subject shakes in the test clip ($before px a frame)")
        assertTrue(after < 0.35, "the subject still moves: $before px a frame before, $after after")
        assertEquals(StabilizeLevel.Subject, PictureFixes.fixOf(TimelineOps.applyTool(p, req, res), clip.id).stabilize)

        // Nothing to follow in a plain patch, and a box or moment that makes no sense is refused at once.
        var failed = api.startTool(p.id, hold(Crop(0.02, 0.02, 0.2, 0.17)))
        while (failed.state != ToolState.Failed) { check(failed.state != ToolState.Done) { "a plain patch cannot be held" }; delay(100); failed = api.tool(failed.id) }
        assertContains(failed.error!!.message, "too little detail")
        assertEquals(400, assertFailsWith<ApiException> { api.startTool(p.id, hold(Crop(0.5, 0.5, 0.5, 0.5))) }.status)
        assertEquals(400, assertFailsWith<ApiException> { api.startTool(p.id, hold(Crop(0.3, 0.3, 0.6, 0.6), atUs = 9_000_000)) }.status)
        assertEquals(400, assertFailsWith<ApiException> { api.startTool(p.id, ToolRequest(ToolKind.Stabilize, clip.id, fix = PictureFix(StabilizeLevel.Subject))) }.status)
    }

    @Test fun CC_AI_07_aPickedSubjectCloseToTheEdgeStaysWholeAndStill() = withServer {
        needAi()
        // The subject's right side swings between 429 and 484 of 480 pixels: now and then a little of it is out of the shot.
        val src = upload(subjectClip(dir, "edge.mp4", 3, right = 138, marked = true), "a")
        val p = api.save(project(src, format = AspectFormat.Landscape))
        val pickedAt = 1_500_000L; val frame = 46 // ffmpeg draws the overlay one step ahead of the 45th frame
        val left = 298 + 18 * sin(frame * 0.9) + 8 * sin(frame * 2.3); val top = 80 + 14 * sin(frame * 0.7 + 1) + 8 * cos(frame * 1.9)
        val box = Crop(left / 480, top / 360, minOf(1.0, (left + 160) / 480), (top + 200) / 360)
        val res = run(p.id, ToolRequest(ToolKind.Stabilize, TimelineOps.clips(p)[0].id, fix = PictureFix(StabilizeLevel.Subject, subject = Subject(box, pickedAt))))
        assertEquals("Subject held still", res.summary)
        val made = file(assertNotNull(res.asset))

        // Red difference along the row through the subject's middle: the marked side, all 10 pixels of it, in every frame.
        val rows = grayFrames(made, 480, 1, before = "crop=480:20:0:170,format=yuv444p,extractplanes=v")
        assertEquals(90, rows.size)
        val marks = rows.map { row -> row.indices.filter { (row[it].toInt() and 0xFF) > 190 } }
        println("marked side: ${marks.minOf { it.size }}..${marks.maxOf { it.size }} px wide, from ${marks.minOfOrNull { it.firstOrNull() ?: 480 }}")
        assertTrue(marks.all { it.size >= 10 }, "the subject's far side is cut: ${marks.map { it.size }}")
        // Past the edge of the shot the last column is repeated, so the mark looks wider there: its start tells it fits.
        assertTrue(marks.all { it.first() in 430..465 }, "the subject was moved from around 448: ${marks.map { it.first() }}")
        assertTrue(marks.minOf { it.size } <= 13, "too much zoom: ${marks.map { it.size }}")

        fun shift(f: Path) = shiftPerFrame(grayFrames(f, 100, 120, before = "scale=480:360,crop=100:120:320:120"), 100, 120, reach = 24)
        val before = shift(testFile(dir, "edge.mp4")); val after = shift(made)
        println("subject by the edge moves $before px a frame as shot, $after held")
        assertTrue(before > 8, "the subject shakes in the test clip ($before px a frame)")
        assertTrue(after < 0.35, "the subject still moves: $before px a frame before, $after after")
    }

    @Test fun CC_AI_07_CC_AI_02_theAgentStabilizesAndRemovesTheBackgroundOverMcp() = withServer {
        needAi()
        val src = upload(personClip(dir, "person.mp4", 2), "a")
        val p = api.save(project(src))
        val clipId = TimelineOps.clips(p)[0].id
        val http = java.net.http.HttpClient.newHttpClient()
        fun call(name: String, args: String): kotlinx.serialization.json.JsonObject {
            val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":{"projectId":"p","clipId":"$clipId"$args}}}"""
            val req = java.net.http.HttpRequest.newBuilder(java.net.URI("$url/mcp")).header("Authorization", "Bearer $token").header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build()
            val reply = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString()).body()
            return assertNotNull(Json.parseToJsonElement(reply).jsonObject["result"], reply).jsonObject
        }
        val stab = call("stabilize_clip", ""","level":"light"""")
        assertEquals("false", stab["isError"]!!.jsonPrimitive.content, stab.toString())
        val cut = call("remove_background", ""","background":"blur"""")
        assertEquals("false", cut["isError"]!!.jsonPrimitive.content, cut.toString())
        val text = cut["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertContains(text, """"stabilize":"light""""); assertContains(text, """"background":"blur"""")
        val after = api.project("p")
        assertEquals(PictureFix(StabilizeLevel.Light, Backdrop.Blur), PictureFixes.fixOf(after, clipId))
        // What to keep is a choice of its own, and stays when only the background changes.
        val still = call("remove_background", ""","background":"clear","keep":"sideways"""")
        assertEquals("true", still["isError"]!!.jsonPrimitive.content)
        assertContains(text, """"keep":"person"""")
        // The subject by its box; the blurred background is made again over the held picture.
        val held = call("stabilize_clip", ""","level":"subject","left":0.3,"top":0.2,"right":0.8,"bottom":0.7,"sourceSeconds":1""")
        assertEquals("false", held["isError"]!!.jsonPrimitive.content, held.toString())
        assertEquals(PictureFix(StabilizeLevel.Subject, Backdrop.Blur, subject = Subject(Crop(0.3, 0.2, 0.8, 0.7), 1_000_000)), PictureFixes.fixOf(api.project("p"), clipId))
        assertEquals("true", call("stabilize_clip", ""","level":"subject"""")["isError"]!!.jsonPrimitive.content)
        assertEquals("true", call("stabilize_clip", ""","level":"wobbly"""")["isError"]!!.jsonPrimitive.content)
    }

    @Test fun CC_AI_07_aFixStopsWhenCancelledAndLeavesNoFile() = withServer {
        val src = upload(shakyClip(dir, "long.mp4", 20), "a")
        val p = api.save(project(src, format = AspectFormat.Landscape))
        val assetsBefore = services.store.assets().size
        val job = api.startTool(p.id, ToolRequest(ToolKind.Stabilize, TimelineOps.clips(p)[0].id, fix = PictureFix(stabilize = StabilizeLevel.Strong)))
        var j = api.tool(job.id)
        while (j.state == ToolState.Queued) { delay(50); j = api.tool(job.id) }
        assertEquals(ToolState.Failed, api.cancelTool(job.id).state)
        delay(1500)
        val stopped = api.tool(job.id)
        assertEquals(ToolState.Failed, stopped.state)
        assertEquals(ErrorCodes.TOOL_CANCELLED, stopped.error?.code)
        assertEquals(assetsBefore, services.store.assets().size)
        assertTrue(Files.list(dir.resolve("work")).use { it.count() } == 0L, "the job's work folder is gone")
    }

    @Test fun CC_AI_02_aCutOutStopsAtOnceWhenCancelled() = withServer {
        needAi()
        val src = upload(personClip(dir, "long-person.mp4", 20), "a")
        val p = api.save(project(src))
        val job = api.startTool(p.id, ToolRequest(ToolKind.RemoveBackground, TimelineOps.clips(p)[0].id, fix = PictureFix(backdrop = Backdrop.Blur)))
        var j = api.tool(job.id)
        // Stopped mid-way, while the helper is cutting frames and has written nothing to its output yet.
        while (j.progress < 0.1 && j.state != ToolState.Done) { delay(100); j = api.tool(job.id) }
        assertEquals(ToolState.Failed, api.cancelTool(job.id).state)
        val stoppedAt = System.currentTimeMillis()
        while (Files.list(dir.resolve("work")).use { it.count() } > 0L && System.currentTimeMillis() - stoppedAt < 5_000) delay(100)
        assertTrue(Files.list(dir.resolve("work")).use { it.count() } == 0L, "the cut-out kept working after the stop")
        assertEquals(ErrorCodes.TOOL_CANCELLED, api.tool(job.id).error?.code)
    }

    @Test fun CC_AI_02_removeBackgroundCutsThePersonOutOverClearOrColour() = withServer {
        needAi()
        val src = upload(personClip(dir, "person.mp4", 2), "a")
        val p = api.save(project(src))
        val clipId = TimelineOps.clips(p)[0].id
        assertTrue(ToolKind.RemoveBackground in services.tools.available())

        // Clear: a transparent .mov the export takes as such; outside the person nothing, on the person everything.
        val clear = assertNotNull(run(p.id, ToolRequest(ToolKind.RemoveBackground, clipId, fix = PictureFix(backdrop = Backdrop.Clear))).asset)
        val file = file(clear)
        assertTrue(file.toString().endsWith(".mov"))
        assertContains(String(output("ffprobe", "-v", "error", "-show_entries", "stream=pix_fmt", "-of", "csv=p=0", file.toString())), "yuva444p")
        val w = 36; val h = 45
        val frame = rgba(file, 1.0, w, h)
        fun alpha(x: Int, y: Int) = frame[(y * w + x) * 4 + 3].toInt() and 0xFF
        assertTrue(alpha(1, 1) < 10 && alpha(w - 2, 2) < 10, "the corners are background: ${alpha(1, 1)}, ${alpha(w - 2, 2)}")
        assertTrue(alpha(w * 6 / 10, h * 6 / 10) > 245, "the chest is the person: ${alpha(w * 6 / 10, h * 6 / 10)}")
        assertTrue(clear.hasAudio)
        // The preview plays it over black, as the bottom of the export does.
        val proxy = services.store.assetCache(clear.id).resolve("proxy.mp4")
        assertTrue(rgba(proxy, 1.0, w, h).let { (it[4].toInt() and 0xFF) < 16 })

        // Stabilized and over a colour: both fixes in one file made from the clip's own one.
        val fix = PictureFix(stabilize = StabilizeLevel.Light, backdrop = Backdrop.Color, color = "#22C55E")
        val both = assertNotNull(run(p.id, ToolRequest(ToolKind.RemoveBackground, clipId, fix = fix)).asset)
        assertEquals(src.id, both.origin?.sourceAssetId)
        assertEquals(fix, both.origin?.fix)
        val green = rgba(file(both), 1.0, w, h)
        val (r, g, b) = Triple(green[4].toInt() and 0xFF, green[5].toInt() and 0xFF, green[6].toInt() and 0xFF)
        assertTrue(abs(r - 0x22) < 24 && abs(g - 0xC5) < 24 && abs(b - 0x5E) < 24, "corner colour $r,$g,$b")
    }

    /**
     * A toy on a dashboard with coloured shapes rushing by behind it, a strip of glass misted to 60 % on the right, and the
     * light changing over everything. Without [toy] only the background; with [rush] off it stands still too; with [sky] a
     * grey patch in the top left corner never changes, fading into the rest as a plain sky does.
     */
    private fun dashboardClip(dir: Path, name: String, toy: Boolean = true, rush: Boolean = true, sky: Boolean = false): Path {
        val f = dir.resolve(name)
        // Drawn at 4:4:4: on halved colour drawbox blends each colour sample four times, and the mist would hide it all.
        val things = "format=yuv444p,drawbox=300:160:60:200:white@0.6:fill,drawbox=0:360:360:120:0x304050:fill,drawbox=120:200:120:170:0xC08040:fill,drawbox=150:240:60:60:0x201008:fill,"
        val patch = "[b];color=0x808080:s=360x480:r=30:d=3,format=yuva444p,geq=lum='p(X,Y)':cb=128:cr=128:a='255*clip((150-hypot(X-60,Y))/90,0,1)'[s];[b][s]overlay=format=yuv444,"
        ffmpeg("-f", "lavfi", "-i", "testsrc2=s=1440x480:r=30:d=3", "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
            "-filter_complex", "[0:v]crop=360:480:${if (rush) "'mod(n*37,1080)'" else "200"}:0,${if (rush) "" else "trim=end_frame=1,loop=89:1,"}${if (sky) "format=yuv444p$patch" else ""}${if (toy) things else ""}" +
                "eq=brightness='${if (rush) "0.05*sin(n/9)" else "0"}':eval=frame,format=yuv420p",
            "-t", "3", "-c:v", "libx264", "-crf", "16", "-c:a", "aac", "-shortest", f.toString())
        return f
    }

    @Test fun CC_AI_02_whatStandsStillIsKeptAndTheRestGoes() = withServer {
        needAi()
        assertTrue(api.info().keepsStill)
        val src = upload(dashboardClip(dir, "dashboard.mp4"), "a")
        val p = api.save(project(src))
        val clipId = TimelineOps.clips(p)[0].id
        val req = ToolRequest(ToolKind.RemoveBackground, clipId, fix = PictureFix(backdrop = Backdrop.Clear, keep = Keep.Still))
        val clear = assertNotNull(run(p.id, req).asset)
        assertEquals(req.fix, clear.origin?.fix)
        assertTrue(clear.hasAudio)
        val frames = output("ffprobe", "-v", "error", "-select_streams", "v", "-count_packets", "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", file(clear).toString())
        assertEquals(90, String(frames).trim().trimEnd(',').toInt())
        val (w, h) = 360 to 480
        for (at in listOf(0.2, 1.5, 2.8)) {
            val px = rgba(file(clear), at, w, h)
            fun v(x: Int, y: Int, c: Int) = px[(y * w + x) * 4 + c].toInt() and 0xFF
            fun alphas(xs: IntRange, ys: IntRange) = ys.flatMap { y -> xs.map { x -> v(x, y, 3) } }
            // The glass is fully clear and what stands on it fully solid, its pattern included.
            assertEquals(0, alphas(5..95, 5..340).max(), "specks in the glass at $at s")
            assertTrue(alphas(128..232, 208..350).min() >= 250, "the toy is see-through at $at s: ${alphas(128..232, 208..350).min()}")
            assertTrue(alphas(5..355, 372..470).min() >= 250, "the dashboard is see-through at $at s")
            // The mist lets about 40 % through and keeps its own white, with nothing of the shapes in it.
            val mist = alphas(320..345, 200..330)
            assertTrue(mist.min() > 115 && mist.max() < 195, "the mist's opacity at $at s: ${mist.min()} to ${mist.max()}, expected about 153")
            for (c in 0..2) assertTrue((200..330 step 5).minOf { y -> v(332, y, c) } > 205, "the mist is not white at $at s")
        }
        // The preview's file for laying it over other clips: colour above, opacity below.
        assertTrue(api.asset(clear.id).alpha)
        val layer = dir.resolve("layer.mp4").also { it.writeBytes(assertNotNull(api.bytes(ApiPaths.assetLayer(clear.id)))) }
        val both = rgba(layer, 1.5, w, 2 * h)
        fun part(x: Int, y: Int) = both[(y * w + x) * 4 + 1].toInt() and 0xFF
        assertTrue(part(50, h + 100) < 12 && part(180, h + 320) > 243, "opacity of glass ${part(50, h + 100)}, of the toy ${part(180, h + 320)}")
        assertTrue(part(50, 100) < 12 && part(135, 320) in 100..160, "colour of glass ${part(50, 100)}, of the toy ${part(135, 320)}")

        // Over a colour: the glass takes it, the mist mixes with it.
        val green = assertNotNull(run(p.id, req.copy(fix = PictureFix(backdrop = Backdrop.Color, color = "#22C55E", keep = Keep.Still))).asset)
        val g = rgba(file(green), 1.5, w, h)
        fun at(x: Int, y: Int) = (0..2).map { g[(y * w + x) * 4 + it].toInt() and 0xFF }
        assertTrue(at(50, 100).zip(listOf(0x22, 0xC5, 0x5E)).all { (a, b) -> abs(a - b) < 12 }, "glass ${at(50, 100)}")
        assertTrue(at(332, 260)[0] in 130..200, "mist ${at(332, 260)}")
        assertTrue(!api.asset(green.id).alpha)
    }

    @Test fun CC_AI_02_aQuietPieceOfSkyIsBackground() = withServer {
        needAi()
        val p = api.save(project(upload(dashboardClip(dir, "sky.mp4", sky = true), "a")))
        val clear = assertNotNull(run(p.id, ToolRequest(ToolKind.RemoveBackground, TimelineOps.clips(p)[0].id, fix = PictureFix(backdrop = Backdrop.Clear, keep = Keep.Still))).asset)
        val px = rgba(file(clear), 1.5, 360, 480)
        fun alpha(x: Int, y: Int) = px[(y * 360 + x) * 4 + 3].toInt() and 0xFF
        assertEquals(0, (2..80).maxOf { y -> (2..130).maxOf { x -> alpha(x, y) } }, "the sky was kept")
        assertTrue(alpha(180, 320) >= 250 && alpha(60, 420) >= 250)
    }

    @Test fun CC_AI_02_nothingStillOrNothingMovingSaysSo() = withServer {
        needAi()
        suspend fun refusal(f: Path, id: String): String {
            val p = api.save(project(upload(f, id)).copy(id = "p-$id"))
            var job = api.startTool(p.id, ToolRequest(ToolKind.RemoveBackground, TimelineOps.clips(p)[0].id, fix = PictureFix(backdrop = Backdrop.Clear, keep = Keep.Still)))
            while (job.state != ToolState.Failed) { check(job.state != ToolState.Done) { "$id made a cut-out" }; delay(100); job = api.tool(job.id) }
            return job.error!!.message
        }
        assertContains(refusal(dashboardClip(dir, "rush.mp4", toy = false), "rush"), "Nothing stands still")
        assertContains(refusal(dashboardClip(dir, "calm.mp4", rush = false), "calm"), "Nothing moves")
    }

    @Test fun CC_AI_07_fixedFilesNoClipUsesAreDeletedAfterAWhile() = withServer {
        val src = upload(shakyClip(dir, "shaky.mp4", 2), "a")
        val p = api.save(project(src, format = AspectFormat.Landscape))
        val clipId = TimelineOps.clips(p)[0].id
        val light = ToolRequest(ToolKind.Stabilize, clipId, fix = PictureFix(stabilize = StabilizeLevel.Light))
        val strong = ToolRequest(ToolKind.Stabilize, clipId, fix = PictureFix(stabilize = StabilizeLevel.Strong))
        val a = assertNotNull(run(p.id, light).asset)
        val used = api.save(TimelineOps.applyTool(p, light, run(p.id, light)))
        val b = assertNotNull(run(used.id, strong).asset)
        val bFile = file(b)
        val now = System.currentTimeMillis()
        services.tools.sweepFixes(now)
        assertNotNull(services.store.asset(b.id), "a file not used yet is kept: the app has not applied it")
        services.tools.sweepFixes(now + 25 * 3_600_000L)
        assertNotNull(services.store.asset(a.id), "the clip plays it")
        assertEquals(null, services.store.asset(b.id))
        assertTrue(!bFile.exists())
    }

    /**
     * [text] spoken after 1 s of silence, over a plain picture: by espeak-ng, or by ffmpeg's own flite
     * voice when espeak-ng is not installed (ffmpeg builds with libflite, as Ubuntu's does).
     */
    private fun speechClip(dir: Path, text: String, name: String): Path {
        val espeak = System.getenv("CLAPCHAT_TEST_ESPEAK") ?: "espeak-ng"
        val wav = dir.resolve("$name.wav")
        val p = runCatching { ProcessBuilder(espeak, "-v", "en-us", "-s", "150", "-w", wav.toString(), text).redirectErrorStream(true).start() }.getOrNull()
        if (p != null) {
            check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "espeak-ng failed: ${p.inputStream.bufferedReader().readText()}" }
        } else {
            val txt = dir.resolve("$name.txt").also { Files.writeString(it, text) }
            runCatching { ffmpeg("-f", "lavfi", "-i", "flite=textfile=$txt:voice=slt", wav.toString()) }
                .getOrElse { throw AssertionError("Speech tests need espeak-ng (or CLAPCHAT_TEST_ESPEAK), or an ffmpeg built with libflite", it) }
        }
        return overPlainPicture(dir, wav, name)
    }

    /**
     * A person speaking after 1 s of silence. The tiny model hears a synthetic voice differently from one processor to
     * the next, whole words included; this recording it hears the same everywhere.
     */
    private fun recordedSpeechClip(dir: Path, name: String): Path {
        val ogg = dir.resolve("$name.ogg").also { f -> assertNotNull(javaClass.getResourceAsStream("/speech.ogg")).use { Files.copy(it, f) } }
        return overPlainPicture(dir, ogg, name)
    }

    private fun overPlainPicture(dir: Path, sound: Path, name: String): Path {
        val f = dir.resolve(name)
        ffmpeg("-f", "lavfi", "-i", "color=c=gray:size=320x240:rate=30", "-i", sound.toString(),
            "-filter_complex", "[1:a]adelay=1000:all=1,apad=pad_dur=0.8,aresample=48000[a]", "-map", "0:v", "-map", "[a]",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", f.toString())
        return f
    }

    private fun output(vararg cmd: String): ByteArray {
        val p = ProcessBuilder(*cmd).start()
        val err = Thread { p.errorStream.readBytes() }.also { it.start() }
        val out = p.inputStream.readBytes()
        check(p.waitFor(120, TimeUnit.SECONDS) && p.exitValue() == 0) { "${cmd.first()} failed" }
        err.join()
        return out
    }

    /** Every frame as a w x h grayscale picture. */
    private fun mirror(frame: ByteArray, horizontal: Boolean, w: Int = 16, h: Int = 16) = ByteArray(frame.size) { i ->
        val x = i % w; val y = i / w
        if (horizontal) frame[y * w + (w - 1 - x)] else frame[(h - 1 - y) * w + x]
    }

    /** Mean absolute difference of two grayscale pictures, 0..255. */
    private fun mad(a: ByteArray, b: ByteArray): Double = a.indices.sumOf { abs((a[it].toInt() and 0xFF) - (b[it].toInt() and 0xFF)) }.toDouble() / a.size

    private fun videoMd5(f: Path) = String(output("ffmpeg", "-v", "error", "-i", f.toString(), "-map", "0:v", "-c", "copy", "-f", "md5", "-")).trim()

    private fun rmsDb(f: Path, startS: Double, lenS: Double): Double {
        val p = ProcessBuilder("ffmpeg", "-hide_banner", "-nostats", "-ss", "$startS", "-t", "$lenS", "-i", f.toString(), "-vn",
            "-af", "astats=measure_perchannel=none", "-f", "null", "-").redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor(60, TimeUnit.SECONDS)
        return Regex("RMS level dB: (-?[0-9.]+|-inf)").findAll(text).last().groupValues[1].let { if (it == "-inf") -150.0 else it.toDouble() }
    }

    private fun durationS(f: Path, stream: String): Double {
        val json = String(output("ffprobe", "-v", "error", "-select_streams", stream, "-show_entries", "stream=duration", "-of", "json", f.toString()))
        return Json.parseToJsonElement(json).jsonObject["streams"]!!.jsonArray[0].jsonObject["duration"]!!.jsonPrimitive.content.toDouble()
    }
}
