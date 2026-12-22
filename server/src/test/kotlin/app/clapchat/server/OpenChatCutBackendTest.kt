package app.clapchat.server

import app.clapchat.server.backend.BackendException
import app.clapchat.server.backend.OpenChatCutBackend
import app.clapchat.server.backend.RenderAsset
import app.clapchat.server.backend.RenderRequest
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ExportPreset
import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Easing
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.StickerMotion
import app.clapchat.shared.model.TransitionKind
import app.clapchat.shared.model.VideoFx
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.ContentType
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.double
import kotlin.math.roundToInt
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.fileSize
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The OpenChatCut adapter against a stand-in that keeps the rules the real v0.2.18 enforces and that
 * broke exports of clips shot on a phone: a source end past the asset's last frame is refused, and
 * media imported during an edit session disappear when that session is discarded.
 */
class OpenChatCutBackendTest {
    private val dir: Path = Files.createTempDirectory("clapchat-occ")
    private val fake = FakeOpenChatCut(dir)
    private val server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> =
        embeddedServer(Netty, port = 0) { fake.install(this) }.start(wait = false)
    private val port = runBlocking { server.engine.resolvedConnectors().first().port }
    private val http = HttpClient(CIO)
    private val backend = OpenChatCutBackend(
        OpenChatCutConfig(url = "http://127.0.0.1:$port", token = "t", mediaDir = dir.toString(), stallSeconds = 30),
        http, Files.createDirectories(dir.resolve("state")),
    )

    @AfterTest fun stop() {
        http.close(); server.stop(100, 500); dir.toFile().deleteRecursively()
    }

    /** A phone clip: 2.000 s of picture and 2.023 s of sound, as the Xperia records them. */
    private fun phoneClip(id: String): RenderAsset {
        val f = dir.resolve("$id.mp4")
        ffmpeg("-f", "lavfi", "-i", "testsrc2=size=1080x1920:rate=30:duration=2", "-f", "lavfi", "-i", "sine=frequency=440:duration=2.023:sample_rate=48000",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", f.toString())
        return RenderAsset(Asset(id, "VID_$id.mp4", MediaKind.Video, f.fileSize(), AssetState.Ready, 2_023_000, 1080, 1920, true), f, "mp4")
    }

    /** The project as the phone builds it: the clip as long as Android measured it, i.e. the sound. */
    private fun project(vararg media: RenderAsset): Project {
        val refs = media.map { AssetRef(it.asset.id, it.asset.name, it.asset.kind, it.asset.durationUs, it.asset.width, it.asset.height, it.asset.hasAudio) }
        return TimelineOps.addMedia(Project(id = "p1", name = "Phone", createdAt = 0, updatedAt = 0), refs)
    }

    private fun request(p: Project, vararg media: RenderAsset) =
        RenderRequest(p, media.associateBy { it.asset.id }, 1080, 30, output = dir.resolve("out-${System.nanoTime()}.mp4"))

    @Test fun CC_EXPORT_03_the4KPresetSends4K30FpsAnd45MbpsToOpenChatCut() = runBlocking {
        val a = phoneClip("four-k-request")
        val preset = ExportPreset.FourK.request
        val render = request(project(a), a).copy(
            shortSide = preset.shortSide, fps = requireNotNull(preset.fps), videoBitrate = preset.videoBitrate,
        )
        backend.render(render) { }
        val sent = fake.exportStarts.single()
        // Its tool refuses "4k": the timeline is rendered at that size with its own copy inside, then put back.
        assertEquals(null, sent["resolution"])
        assertEquals(listOf("clear", "list", "duplicate t1", "clear", "update 2160x3840", "insert t4k", "export", "clear", "update 1080x1920", "list", "delete t4k", "clear"), fake.timelineSteps)
        assertEquals("h264", sent["codec"]?.jsonPrimitive?.content)
        assertEquals(30, sent["fps"]?.jsonPrimitive?.intOrNull)
        assertEquals(45_000_000L, sent["videoBitrate"]?.jsonPrimitive?.longOrNull)
    }

    @Test fun aTimelineOfAHundredClipsIsPlacedInAnswersThatCanBeRead() = runBlocking {
        val clip = phoneClip("a")
        val ref = project(clip).assets.single()
        val p = TimelineOps.addMedia(Project(id = "p1", name = "Long", createdAt = 0, updatedAt = 0), List(100) { ref })
        assertEquals(100, TimelineOps.clips(p).size)
        backend.render(request(p, clip)) {}
        assertEquals(100, fake.adds.count { it["type"]?.jsonPrimitive?.content == "video" })
    }

    @Test fun CC_EXPORT_03_a4KVideoIsKeptWhenTidyingUpAfterItFails() = runBlocking {
        val a = phoneClip("four-k-tidy")
        fake.keepsCopies = true
        val render = request(project(a), a).copy(shortSide = ExportPreset.FourK.request.shortSide)
        val result = backend.render(render) { }
        assertTrue(java.nio.file.Files.size(render.output) > 0)
        assertTrue(result.warnings.any { "the video is fine" in it }, "${result.warnings}")
        assertEquals(1, fake.discards, "the draft must not lock the project")
    }

    @Test fun CC_EXPORT_04_theRenderHoldsOnlyTheUsersOwnItemsNoWatermark() = runBlocking {
        val a = phoneClip("w1"); val b = phoneClip("w2")
        backend.render(request(project(a, b), a, b)) { }
        // Two clips in, two pictures out: no end card, logo or caption the user did not put there.
        val types = fake.adds.map { it["type"]?.jsonPrimitive?.contentOrNull }
        assertEquals(2, types.count { it == "video" }, "$types")
        assertTrue(types.none { it == "text" || it == "image" }, "$types")
    }

    @Test fun CC_CANVAS_01_aThreeFourProjectRendersOnAThreeFourCanvas() = runBlocking {
        val a = phoneClip("c1")
        backend.render(request(TimelineOps.setFormat(project(a), AspectFormat.ThreeFour), a)) { }
        assertEquals(listOf("3:4"), fake.ratios)
    }

    @Test fun CC_OVER_03_eachTextReachesOpenChatCutWithItsOwnFontOutlineAndBox() = runBlocking {
        val a = phoneClip("f1")
        var p = project(a)
        listOf("Anton" to null, "Caveat" to "#FFFFFFB3", "Nonexistent" to null).forEachIndexed { i, (font, box) ->
            // One after the other, so they share one text track.
            p = TimelineOps.addText(p, "Text $i", i * 600_000L) { "t$i" }
            p = TimelineOps.updateText(p, "t$i") { it.copy(durationUs = 600_000, style = it.style.copy(fontFamily = font, background = box, outline = if (i == 0) "#000000" else null)) }
        }
        backend.render(request(p, a)) { }
        val texts = fake.updates.filter { it["type"]?.jsonPrimitive?.contentOrNull == "text" }.map { it["props"]!!.jsonObject }
        assertEquals(listOf("Anton", "Caveat", "Montserrat"), texts.map { it["fontFamily"]!!.jsonPrimitive.content })
        assertEquals(listOf(false, true, false), texts.map { it["bgEnabled"]!!.jsonPrimitive.content.toBoolean() })
        assertTrue(fake.adds.none { it["type"]?.jsonPrimitive?.contentOrNull == "solid" }, "no separate box layers")
    }

    @Test fun CC_OVER_02_CC_OVER_06_stickersFlashesAndEffectShadersReachOpenChatCut() = runBlocking {
        val a = phoneClip("s1")
        val png = dir.resolve("stk-star.png")
        ffmpeg("-f", "lavfi", "-i", "color=c=red@0.5:size=64x48,format=rgba", "-frames:v", "1", png.toString())
        val star = RenderAsset(Asset("stk-star", "Star.png", MediaKind.Image, png.fileSize(), AssetState.Ready, 0, 64, 48, false), png, "png")
        var p = project(a)
        p = TimelineOps.addSticker(p, AssetRef("stk-star", "Star.png", MediaKind.Image, 0, 64, 48), 200_000, "star", "Star") { "st" }
        p = TimelineOps.updateSticker(p, "st") { it.copy(motionIn = StickerMotion.Pop) }
        p = TimelineOps.addFx(p, VideoFx.Glitch, 500_000, 1_000_000) { "g" }
        p = TimelineOps.addFx(p, VideoFx.LightLeak, 500_000, 1_000_000) { "l" }
        p = TimelineOps.addFx(p, VideoFx.Flash, 0) { "f" }
        backend.render(request(p, a, star)) { }

        val videos = fake.adds.filter { it["type"]?.jsonPrimitive?.contentOrNull == "video" }
        assertEquals(listOf(0.0 to 0.5, 0.5 to 1.5, 1.5 to 2.0), videos.map { it["sourceStartSeconds"]!!.jsonPrimitive.double to it["sourceEndSeconds"]!!.jsonPrimitive.double },
            "the clip is cut where the effects start and end")
        val shaders = fake.adds.filter { it["type"]?.jsonPrimitive?.contentOrNull == "effect" && it["propertyOverrides"] != null }
        assertEquals(listOf("builtin:fx-glitch", "builtin:fx-light-leak"), shaders.map { it["assetId"]!!.jsonPrimitive.content })
        assertEquals(1, shaders.map { it["targetItemId"]!!.jsonPrimitive.content }.distinct().size, "both on the middle piece only")
        assertEquals(0.25 + 1.25 * 0.6, shaders[0]["propertyOverrides"]!!.jsonObject["intensity"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(listOf(1.0, 0.45, 0.2), shaders[1]["propertyOverrides"]!!.jsonObject["tint"]!!.jsonArray.map { it.jsonPrimitive.double }, "a colour goes as one vector")

        val solid = fake.adds.single { it["type"]?.jsonPrimitive?.contentOrNull == "solid" }
        assertEquals("#FFFFFF", solid["color"]!!.jsonPrimitive.content)
        val white = fake.updates.single { it["type"]?.jsonPrimitive?.contentOrNull == "solid" }["keyframes"]!!.jsonObject["opacity"]!!.jsonArray
        assertEquals(listOf(0.0, 0.8, 0.0), white.map { it.jsonObject["value"]!!.jsonPrimitive.double }, "the flash rises and fades")

        val image = fake.adds.single { it["type"]?.jsonPrimitive?.contentOrNull == "image" }
        assertEquals(6, image["fromFrame"]!!.jsonPrimitive.int)
        val sticker = fake.updates.single { it["type"]?.jsonPrimitive?.contentOrNull == "image" }
        val scale = sticker["keyframes"]!!.jsonObject["scale"]!!.jsonArray.map { it.jsonObject["value"]!!.jsonPrimitive.double }
        assertTrue(scale.first() < scale.last() && scale.max() > scale.last(), "the sticker pops in: $scale")
        assertEquals(0.0, sticker["keyframes"]!!.jsonObject["opacity"]!!.jsonArray.first().jsonObject["value"]!!.jsonPrimitive.double)
    }

    @Test fun CC_EDIT_09_CC_AUDIO_03_soundsPlayFromAudioFilesOnTracksWhereNoneTouch() = runBlocking {
        val a = phoneClip("x1"); val b = phoneClip("x2")
        val copy = dir.resolve("${RenderRequest.audioKey("x2")}.m4a")
        ffmpeg("-i", b.original.toString(), "-vn", "-c:a", "aac", copy.toString())
        val audioCopy = RenderAsset(b.asset.copy(id = RenderRequest.audioKey("x2"), kind = MediaKind.Audio), copy, "m4a")
        val voiceFile = dir.resolve("vo.m4a")
        ffmpeg("-f", "lavfi", "-i", "sine=frequency=300:duration=1.5", "-c:a", "aac", voiceFile.toString())
        val voice = RenderAsset(Asset("vo", "voice.m4a", MediaKind.Audio, voiceFile.fileSize(), AssetState.Ready, 1_500_000, 0, 0, true), voiceFile, "m4a")

        var p = project(a, b)
        val second = TimelineOps.clips(p)[1].id
        p = TimelineOps.setSpeed(p, second, 2.0)
        p = TimelineOps.setVolume(p, second, 0.5)
        p = TimelineOps.extractAudio(p, second) { "sx" }
        // A take over the end of the first clip and the start of the extracted sound: it needs its own track.
        p = TimelineOps.addVoice(p, AssetRef("vo", "voice.m4a", MediaKind.Audio, 1_500_000, hasAudio = true), 1_500_000) { "vx" }
        backend.render(request(p, a, b, audioCopy, voice)) { }

        val audio = fake.adds.filter { it["type"]?.jsonPrimitive?.contentOrNull == "audio" }
        assertEquals(2, audio.size)
        assertEquals(2, audio.map { it["track"]!!.jsonPrimitive.content }.toSet().size, "an overlapping take is on another track")
        val sped = fake.updates.single { it["type"]?.jsonPrimitive?.contentOrNull == "audio" && it["speed"] != null }
        assertEquals(2.0, sped["speed"]!!.jsonPrimitive.doubleOrNull)
        assertEquals(0.5, sped["volume"]!!.jsonPrimitive.doubleOrNull)
        val mutedClip = fake.updates.last { it["type"]?.jsonPrimitive?.contentOrNull == "video" }
        assertEquals(0.0, mutedClip["volume"]!!.jsonPrimitive.doubleOrNull, "the clip itself is silent: its sound plays once")
    }

    @Test fun CC_AUDIO_10_musicUnderAVoiceStepsDownWithVolumeKeyframes() = runBlocking {
        val a = phoneClip("d1")
        val songFile = dir.resolve("song.m4a")
        ffmpeg("-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-c:a", "aac", songFile.toString())
        val song = RenderAsset(Asset("song", "song.m4a", MediaKind.Audio, songFile.fileSize(), AssetState.Ready, 2_000_000, 0, 0, true), songFile, "m4a")
        val voiceFile = dir.resolve("vd.m4a")
        ffmpeg("-f", "lavfi", "-i", "sine=frequency=300:duration=0.6", "-c:a", "aac", voiceFile.toString())
        val voice = RenderAsset(Asset("vd", "voice.m4a", MediaKind.Audio, voiceFile.fileSize(), AssetState.Ready, 600_000, 0, 0, true), voiceFile, "m4a")
        var p = project(a)
        p = TimelineOps.addAudio(p, AssetRef("song", "song.m4a", MediaKind.Audio, 2_000_000, hasAudio = true), 0, app.clapchat.shared.model.AudioRole.Music) { "m" }
        p = TimelineOps.setVolume(p, "m", 0.8)
        p = TimelineOps.addVoice(p, AssetRef("vd", "voice.m4a", MediaKind.Audio, 600_000, hasAudio = true), 900_000) { "v" }
        backend.render(request(p, a, song, voice)) { }

        val music = fake.updates.single { it["type"]?.jsonPrimitive?.contentOrNull == "audio" && it["keyframes"] != null }
        val keys = music["keyframes"]!!.jsonObject["volume"]!!.jsonArray.map { it.jsonObject }
        val curve = app.clapchat.shared.model.SoundMix.duckCurve(p, TimelineOps.sounds(p).first { it.id == "m" })
        assertEquals(curve.map { (at, _) -> (at * p.fps / 1_000_000.0).roundToInt() }, keys.map { it["frame"]!!.jsonPrimitive.int }, "the same points as the preview's curve")
        assertEquals(curve.map { it.second }, keys.map { it["value"]!!.jsonPrimitive.double })
        assertTrue(fake.updates.none { it["type"]?.jsonPrimitive?.contentOrNull == "audio" && it["keyframes"] != null && it !== music }, "the voice itself is not ducked")
    }

    /** A clip of the crossfade tests as OpenChatCut was told to place it. */
    private class PlacedClip(val add: JsonObject, val update: JsonObject) {
        val track = add["track"]!!.jsonPrimitive.content
        val from = update["fromFrame"]!!.jsonPrimitive.int
        val frames = update["durationInFrames"]!!.jsonPrimitive.int
        val sourceFrame = ((add["sourceStartSeconds"]?.jsonPrimitive?.double ?: 0.0) * 30).roundToInt()
        fun keys(name: String): Map<Int, Double> = update["keyframes"]?.jsonObject?.get(name)?.jsonArray.orEmpty()
            .associate { it.jsonObject["frame"]!!.jsonPrimitive.int to it.jsonObject["value"]!!.jsonPrimitive.double }

        /** The value at timeline [frame], or null when the clip is not there or has no such keyframes. */
        fun at(name: String, frame: Int): Double? {
            val k = keys(name).toSortedMap(); val local = frame - from
            if (local !in 0 until frames || k.isEmpty()) return null
            val a = k.entries.lastOrNull { it.key <= local } ?: return k.values.first()
            val b = k.entries.firstOrNull { it.key > local } ?: return a.value
            return a.value + (b.value - a.value) * (local - a.key) / (b.key - a.key)
        }
    }

    /** The main clips after an export, in timeline order; the update with a place in it is the last word on each. */
    private fun placedClips(): List<PlacedClip> {
        val adds = fake.adds.withIndex().filter { (_, a) -> a["type"]?.jsonPrimitive?.contentOrNull in listOf("video", "image") }
        return adds.map { (i, a) -> PlacedClip(a, fake.updates.last { it["itemId"]!!.jsonPrimitive.content == "item-${i + 1}" && it["fromFrame"] != null }) }
    }

    /** No crossfade reaches OpenChatCut as its own transition, and on each track the clips never overlap. */
    private fun assertSound(clips: List<PlacedClip>) {
        assertTrue(fake.adds.none { it["type"]?.jsonPrimitive?.contentOrNull == "transition" }, "OpenChatCut's dissolve forgets crop and zoom")
        clips.groupBy { it.track }.forEach { (t, l) ->
            l.sortedBy { it.from }.zipWithNext { a, b -> assertTrue(a.from + a.frames <= b.from, "$t: ${a.from}+${a.frames} runs into ${b.from}") }
        }
    }

    @Test fun CC_OVER_10_aCrossfadeIsTwoWholeClipsOverEachOtherWithTheirOwnCropZoomAndSound() = runBlocking {
        val a = phoneClip("cf1"); val b = phoneClip("cf2")
        var p = project(a, b)
        val (c1, c2) = TimelineOps.clips(p).map { it.id }
        p = TimelineOps.trimClip(p, c1, 0, 1_000_000)
        p = TimelineOps.trimClip(p, c2, 1_000_000, 2_000_000)
        p = TimelineOps.setTransform(p, c1) { it.copy(scale = 1.5) }
        p = TimelineOps.setKeyframe(p, c2, AnimatedProperty.Scale, 0, 1.2, Easing.Linear)
        p = TimelineOps.setKeyframe(p, c2, AnimatedProperty.Scale, 500_000, 2.0, Easing.Linear)
        p = TimelineOps.setTransition(p, c1, TransitionKind.Crossfade, 400_000)
        backend.render(request(p, a, b)) { }

        val clips = placedClips()
        assertSound(clips)
        val (out, inc) = clips
        // 12 frames around the cut at 30: each clip is one item that plays through the window.
        assertEquals(listOf(0 to 36, 24 to 36), clips.map { it.from to it.frames })
        assertEquals(listOf(0, 24), clips.map { it.sourceFrame }, "the incoming clip starts on the footage before its cut")
        assertEquals(2, clips.map { it.track }.toSet().size)
        assertEquals(1.5, out.update["transform"]!!.jsonObject["scale"]!!.jsonPrimitive.double)
        assertEquals(1.2, inc.at("scale", 30)!!, 1e-6); assertEquals(2.0, inc.at("scale", 45)!!, 1e-6)
        assertTrue(out.keys("opacity").isEmpty(), "the clip below stays opaque: two half-seen clips would let the black through")
        assertEquals(0.5, (inc.at("opacity", 29)!! + inc.at("opacity", 30)!!) / 2, 0.002)
        assertTrue(inc.at("opacity", 24)!! < 0.05 && inc.at("opacity", 35)!! > 0.95 && inc.at("opacity", 36) == 1.0)
        // One sound at a time, changing over at the cut.
        for (f in 0 until 60) assertEquals(1.0, (out.at("volume", f) ?: 0.0) + (inc.at("volume", f) ?: 0.0), 1e-6, "sound at frame $f")
        assertEquals(1.0, out.at("volume", 29)); assertEquals(1.0, inc.at("volume", 30))
    }

    @Test fun CC_OVER_10_aCrossfadeExportsWhenTheProjectListsMediaTheTimelineDoesNotPlay() = runBlocking {
        val a = phoneClip("st1"); val b = phoneClip("st2")
        var p = project(a, b)
        val (c1, c2) = TimelineOps.clips(p).map { it.id }
        p = TimelineOps.trimClip(p, c1, 0, 1_000_000)
        p = TimelineOps.trimClip(p, c2, 1_000_000, 2_000_000)
        p = TimelineOps.setTransition(p, c1, TransitionKind.Crossfade, 400_000)
        // A stabilized clip: the project keeps the file it was made from, which is on no track and so not in the render.
        p = p.copy(assets = p.assets + AssetRef("shaky", "shaky.mp4", MediaKind.Video, 9_000_000, 1080, 1920, true))
        backend.render(request(p, a, b)) { }
        assertEquals(listOf(0 to 36, 24 to 36), placedClips().map { it.from to it.frames })
    }

    @Test fun onlyAFailedConnectionIsReportedAsOpenChatCutUnreachable() = runBlocking {
        val a = phoneClip("er1")
        // A clip whose medium was left out of the render: a fault on this side, with OpenChatCut up.
        val fault = assertFailsWith<BackendException> { backend.render(request(project(a))) { } }
        assertEquals(ErrorCodes.INTERNAL, fault.code, fault.message)

        val nobody = OpenChatCutBackend(OpenChatCutConfig(url = "http://127.0.0.1:1", token = "t", mediaDir = dir.toString()), http, dir.resolve("state"))
        val down = assertFailsWith<BackendException> { nobody.render(request(project(a), a)) { } }
        assertEquals(ErrorCodes.BACKEND_UNAVAILABLE, down.code, down.message)
    }

    @Test fun CC_OVER_10_twentyTwoShortClipsDissolveInARowWithoutDriftOrGap() = runBlocking {
        val a = phoneClip("s22")
        var p = project(*Array(22) { a })
        TimelineOps.clips(p).forEach { p = TimelineOps.trimClip(p, it.id, 680_000, 1_320_000) }
        TimelineOps.clips(p).dropLast(1).forEach { p = TimelineOps.setTransition(p, it.id, TransitionKind.Crossfade, 400_000) }
        backend.render(request(p, a)) { }
        val clips = placedClips()
        assertSound(clips)
        assertEquals(22, clips.size)
        assertEquals((TimelineOps.totalDurationUs(p) * 30 / 1e6).roundToInt(), clips.maxOf { it.from + it.frames }, "the video keeps its length")
        for (f in 0 until clips.maxOf { it.from + it.frames }) {
            val here = clips.filter { f in it.from until it.from + it.frames }
            assertTrue(here.size in 1..2, "frame $f shows ${here.size} clips")
            assertTrue(here.any { (it.at("opacity", f) ?: 1.0) == 1.0 }, "frame $f has nothing solid under the mix")
            assertEquals(1.0, here.sumOf { it.at("volume", f) ?: 1.0 }, 1e-6, "sound at frame $f")
        }
    }

    @Test fun CC_OVER_10_aCrossfadeMovesToTheSideThatHasFootage() = runBlocking {
        val a = phoneClip("r1"); val b = phoneClip("r2")
        // The first clip ends with its file; the second has a second to spare before its start.
        var p = project(a, b)
        val (c1, c2) = TimelineOps.clips(p).map { it.id }
        p = TimelineOps.trimClip(p, c1, 1_000_000, 2_000_000); p = TimelineOps.trimClip(p, c2, 1_000_000, 2_000_000)
        p = TimelineOps.setTransition(p, c1, TransitionKind.Crossfade, 400_000)
        backend.render(request(p, a, b)) { }
        val clips = placedClips()
        assertSound(clips)
        assertEquals(listOf(0 to 30, 18 to 42), clips.map { it.from to it.frames }, "the whole window is before the cut")
        assertEquals(18, clips[1].sourceFrame)
    }

    @Test fun CC_OVER_10_withNoFootageOnEitherSideTheCrossfadeIsACutAndTheExportSaysSo() = runBlocking {
        val a = phoneClip("n1"); val b = phoneClip("n2")
        var p = TimelineOps.fitToMedia(project(a, b), mapOf("n1" to 2_000_000L, "n2" to 2_000_000L))
        p = TimelineOps.setTransition(p, TimelineOps.clips(p)[0].id, TransitionKind.Crossfade, 400_000)
        val result = backend.render(request(p, a, b)) { }
        assertEquals(listOf(0 to 60, 60 to 60), placedClips().map { it.from to it.frames })
        assertContains(result.warnings.single(), "became a cut")
    }

    @Test fun CC_OVER_10_blurredCanvasesDissolveToo() = runBlocking {
        val a = phoneClip("b1"); val b = phoneClip("b2")
        var p = project(a, b)
        val (c1, c2) = TimelineOps.clips(p).map { it.id }
        p = TimelineOps.trimClip(p, c1, 0, 1_000_000); p = TimelineOps.trimClip(p, c2, 1_000_000, 2_000_000)
        p = p.copy(tracks = p.tracks.map { t -> t.copy(items = t.items.map { if (it is Clip) it.copy(blurFill = 50) else it }) })
        p = TimelineOps.setTransition(p, c1, TransitionKind.Crossfade, 400_000)
        backend.render(request(p, a, b)) { }
        val clips = placedClips()
        assertSound(clips)
        // The clip above the main track cannot have OpenChatCut's canvas: a blurred copy of it goes just under it.
        assertEquals(listOf(true, false, false), clips.map { it.update["backgroundFill"] != null })
        val (canvas, picture) = clips.drop(1)
        assertTrue(canvas.track < picture.track)
        assertEquals(canvas.from to canvas.keys("opacity"), picture.from to picture.keys("opacity"))
        assertTrue(canvas.update["filters"]!!.jsonObject["blur"]!!.jsonPrimitive.double > 10)
        assertEquals(0.0, canvas.update["volume"]!!.jsonPrimitive.double)
    }

    @Test fun CC_OVER_10_aSlideNextToACrossfadeJoinsTheClipsThemselvesOnOneTrack() = runBlocking {
        val a = phoneClip("w1")
        var p = project(a, a, a)
        val ids = TimelineOps.clips(p).map { it.id }
        ids.forEach { p = TimelineOps.trimClip(p, it, 500_000, 1_500_000) }
        p = p.copy(tracks = p.tracks.map { t -> t.copy(items = t.items.map { if (it is Clip) it.copy(blurFill = 50) else it }) })
        p = TimelineOps.setTransition(p, ids[0], TransitionKind.Crossfade, 400_000)
        p = TimelineOps.setTransition(p, ids[1], TransitionKind.Slide, 400_000)
        backend.render(request(p, a)) { }
        val clips = placedClips()
        val slide = fake.adds.single { it["type"]?.jsonPrimitive?.contentOrNull == "transition" }
        val (out, inc) = listOf("outgoingItemId", "incomingItemId").map { k -> clips.single { it.update["itemId"] == slide[k] } }
        assertEquals(out.track, inc.track)
        assertEquals(out.from + out.frames, inc.from)
        assertTrue(listOf(out, inc).all { it.keys("scale").isEmpty() && it.update["volume"]?.jsonPrimitive?.double != 0.0 }, "not the blurred copies")
    }

    @Test fun CC_OVER_10_theClipThatHidesTheOtherLiesAboveIt() = runBlocking {
        val a = phoneClip("z1"); val b = phoneClip("z2")
        var p = project(a, b)
        val (c1, c2) = TimelineOps.clips(p).map { it.id }
        p = TimelineOps.trimClip(p, c1, 0, 1_000_000); p = TimelineOps.trimClip(p, c2, 1_000_000, 2_000_000)
        // The second clip leaves black around it: faded in on top, the first would stay around it and then vanish.
        p = TimelineOps.setTransform(p, c2) { it.copy(scale = 0.5) }
        p = TimelineOps.setTransition(p, c1, TransitionKind.Crossfade, 400_000)
        backend.render(request(p, a, b)) { }
        val (out, inc) = placedClips()
        assertTrue(out.track > inc.track)
        assertTrue(inc.keys("opacity").isEmpty())
        assertTrue(out.at("opacity", 23) == 1.0 && out.at("opacity", 24)!! > 0.95 && out.at("opacity", 35)!! < 0.05)
    }

    @Test fun CC_EDIT_04_aFasterClipGetsItsSpeedBeforeItsKeyframes() = runBlocking {
        val a = phoneClip("k1")
        var p = project(a)
        val c = TimelineOps.clips(p).single().id
        p = TimelineOps.setSpeed(p, c, 2.0)
        p = TimelineOps.setKeyframe(p, c, AnimatedProperty.Scale, 0, 1.0); p = TimelineOps.setKeyframe(p, c, AnimatedProperty.Scale, 900_000, 2.0)
        backend.render(request(p, a)) { }
        // Sent together, OpenChatCut squeezes the keyframes by the speed as well.
        assertEquals(listOf(true, false), fake.updates.map { it["speed"] != null })
        assertEquals(listOf(false, true), fake.updates.map { it["keyframes"] != null })
    }

    @Test fun clipWhoseSoundOutlastsThePictureExports() = runBlocking {
        val clip = phoneClip("a1")
        val p = project(clip)
        assertEquals(2_023_000, TimelineOps.clips(p).single().sourceOutUs)

        val req = request(p, clip)
        backend.render(req) { }

        assertTrue(req.output.readBytes().contentEquals(FakeOpenChatCut.RENDER))
        val end = fake.adds.single { it["type"]?.jsonPrimitive?.contentOrNull == "video" }["sourceEndSeconds"]!!.jsonPrimitive.doubleOrNull!!
        assertEquals(2.0, end, 1e-9)
    }

    @Test fun aProjectOfManyMediaExportsASecondTimeWithoutImportingThemAgain() = runBlocking {
        val first = phoneClip("m0")
        val media = listOf(first) + (1 until 60).map { i ->
            val f = Files.copy(first.original, dir.resolve("m$i.mp4"))
            first.copy(asset = first.asset.copy(id = "m$i", name = "VID_m$i.mp4"), original = f)
        }
        val request = request(project(*media.toTypedArray()), *media.toTypedArray())
        backend.render(request) {}
        backend.render(request) {}
        assertEquals(1, fake.imports)
    }

    @Test fun mediaDiscardedWithAFailedExportAreImportedAgain() = runBlocking {
        val clip = phoneClip("a2")
        val p = project(clip)
        fake.failNextEdit = "simulated failure after the import"
        val first = assertFailsWith<BackendException> { backend.render(request(p, clip)) { } }
        assertContains(first.message.orEmpty(), "simulated failure")
        assertEquals(1, fake.discards, "the failed export discards its edit session")
        assertTrue(fake.committedNames.isEmpty(), "and OpenChatCut drops what that session imported")

        val req = request(p, clip)
        backend.render(req) { }

        assertTrue(req.output.readBytes().contentEquals(FakeOpenChatCut.RENDER))
        assertEquals(2, fake.imports, "the medium is imported again instead of using the discarded id")
    }

    @Test fun aStaleRenderFailsAtOnce() = runBlocking {
        val clip = phoneClip("a3")
        fake.staleRender = true
        val started = System.currentTimeMillis()
        val e = assertFailsWith<BackendException> { backend.render(request(project(clip), clip)) { } }
        assertContains(e.message.orEmpty(), "stale")
        assertTrue(System.currentTimeMillis() - started < 10_000, "did not wait for the render to be called stuck")
    }

    @Test fun CC_EXPORT_01_aLongRenderGoesOnWhileItMovesAndIsStoppedWhenItDoesNot() = runBlocking {
        val clip = phoneClip("a5")
        val impatient = OpenChatCutBackend(OpenChatCutConfig(url = "http://127.0.0.1:$port", token = "t", mediaDir = dir.toString(), stallSeconds = 3),
            http, Files.createDirectories(dir.resolve("impatient")))
        fake.slowRender = 8
        val started = System.currentTimeMillis()
        impatient.render(request(project(clip), clip)) { }
        assertTrue(System.currentTimeMillis() - started > 3_000, "it took longer than a stuck render is given")
        fake.endlessRender = true
        val e = assertFailsWith<BackendException> { impatient.render(request(project(clip), clip)) { } }
        assertContains(e.message.orEmpty(), "stopped moving")
        assertEquals(listOf("r1"), fake.cancelledRenders, "the render is stopped in OpenChatCut too")
    }

    @Test fun cancellingTheExportStopsTheRenderInOpenChatCut() = runBlocking {
        val clip = phoneClip("a4")
        fake.endlessRender = true
        val rendering = CompletableDeferred<Unit>()
        val render = launch(Dispatchers.IO) { backend.render(request(project(clip), clip)) { if (it.message.startsWith("Rendering frame")) rendering.complete(Unit) } }
        withTimeout(20_000) { rendering.await() }
        render.cancelAndJoin()
        assertEquals(listOf("r1"), fake.cancelledRenders, "the render job is deleted in OpenChatCut")
        assertEquals(1, fake.discards, "the draft does not lock the project for the next export")
    }

    @Test fun sourceWindowStaysInsideTheFramesOpenChatCutCounted() {
        assertEquals(0.0 to 2.0, OpenChatCutBackend.sourceWindowSeconds(0, 2_023_000, 60, 30))
        assertEquals(1.5 to 2.0, OpenChatCutBackend.sourceWindowSeconds(1_500_000, 2_023_000, 60, 30))
        // A start in the last frame moves back one frame so the window is never empty.
        val (s, e) = OpenChatCutBackend.sourceWindowSeconds(1_990_000, 2_023_000, 60, 30)
        assertEquals(2.0, e); assertEquals(59, Math.round(s * 30).toInt())
        assertEquals(0.5 to 1.5, OpenChatCutBackend.sourceWindowSeconds(500_000, 1_500_000, 60, 30))
        assertEquals(0.0 to 3.0, OpenChatCutBackend.sourceWindowSeconds(0, 3_000_000, null, 30))
    }

    @Test fun aVideoLastsAsLongAsItsPicture() = runBlocking {
        val clip = phoneClip("a4")
        val probe = Media(Config(dataDir = dir)).probe(clip.original)
        assertEquals(2_000_000, probe.durationUs)
        assertTrue(probe.hasAudio)
    }
}

/**
 * Just enough of OpenChatCut's external MCP endpoint for one export. Asset lengths are counted in
 * frames from the file's video stream, as OpenChatCut does.
 */
class FakeOpenChatCut(private val mediaDir: Path) {
    var failNextEdit: String? = null
    var staleRender = false
    /** The render never finishes until it is cancelled through the export job route. */
    /** Answers that say it moved a frame, before the render ends. */
    var slowRender = 0
    var endlessRender = false
    val cancelledRenders = java.util.Collections.synchronizedList(mutableListOf<String>())
    val adds = mutableListOf<JsonObject>()
    val exportStarts = mutableListOf<JsonObject>()
    val ratios = mutableListOf<String>()
    /** What was done to the timelines, with the render among it. */
    val timelineSteps = mutableListOf<String>()
    private var copyName: String? = null
    /** Deleting a timeline fails, as when the editor is busy. */
    var keepsCopies = false
    val updates = mutableListOf<JsonObject>()
    var imports = 0; private set
    var discards = 0; private set

    private data class PoolAsset(val id: String, val name: String, val frames: Int)
    val committedNames get() = synchronized(this) { committed.map { it.name } }
    private val created = mutableListOf<String>()
    private val tracks = mutableListOf("v1", "v2", "v3", "a1")
    /** Audio placed so far, per track: start and end frame. */
    private val audioSpans = mutableMapOf<String, MutableList<Pair<Int, Int>>>()
    private val committed = mutableListOf<PoolAsset>()
    private val drafted = mutableListOf<PoolAsset>()
    private var items = 0
    private var projects = 0

    fun install(app: io.ktor.server.application.Application) = app.routing {
        post("/api/external-mcp/mcp") {
            val req = Json.parseToJsonElement(call.receiveText()).jsonObject
            val id = req["id"] ?: run { call.respondText(""); return@post }
            val method = req["method"]!!.jsonPrimitive.content
            val result = when (method) {
                "initialize" -> buildJsonObject { put("serverInfo", buildJsonObject { put("name", "fake") }) }
                "tools/list" -> buildJsonObject {
                    put("tools", buildJsonArray { (OpenChatCutBackend.REQUIRED_TOOLS + setOf("read_project", "list_projects")).forEach { add(buildJsonObject { put("name", it) }) } })
                }
                else -> {
                    val p = req["params"]!!.jsonObject
                    val body = tool(p["name"]!!.jsonPrimitive.content, p["arguments"]?.jsonObject ?: JsonObject(emptyMap()))
                    buildJsonObject { put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", body.toString()) }) }) }
                }
            }
            call.respondText(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) }.toString(), ContentType.Application.Json)
        }
        get("/renders/out.mp4") { call.respondBytes(RENDER) }
        delete("/export/job/{id}") {
            // OpenChatCut's gate for writes outside MCP: same-origin on its own host, marked by the browser header.
            val host = call.request.headers[HttpHeaders.Host]
            if (call.request.headers[HttpHeaders.Origin] != "http://$host" || call.request.headers["Sec-Fetch-Site"] != "same-origin") {
                call.respond(HttpStatusCode.Forbidden); return@delete
            }
            cancelledRenders += call.parameters["id"]!!
            call.respond(HttpStatusCode.NoContent)
        }
    }

    private fun failed(msg: String) = buildJsonObject { put("outcome", "failed"); put("message", msg) }

    private fun tool(name: String, a: JsonObject): JsonObject = synchronized(this) {
        when (name) {
            "list_projects" -> buildJsonObject { put("result", buildJsonArray { created.forEach { add(buildJsonObject { put("id", it) }) } }) }
            "create_project" -> buildJsonObject { put("id", "occ-${++projects}".also { created += it }) }
            "target_project" -> buildJsonObject { put("ok", true) }
            "begin_edit_session" -> buildJsonObject { put("editSessionId", "es") }
            "discard_edit_session" -> { discards++; drafted.clear(); buildJsonObject { put("status", "cancelled") } }
            "review_edit_session" -> { committed += drafted; drafted.clear(); buildJsonObject { put("status", "applied") } }
            "import_assets" -> {
                imports++
                val imported = a["paths"]!!.jsonArray.map { it.jsonPrimitive.content }.mapNotNull { path ->
                    val file = mediaDir.resolve(path.substringAfterLast('/'))
                    val name = file.fileName.toString()
                    if ((committed + drafted).any { it.name == name }) return@mapNotNull null
                    PoolAsset(java.util.UUID.nameUUIDFromBytes("$name $imports".toByteArray()).toString(), name, frames(file)).also { drafted += it }
                }
                buildJsonObject { put("imported", buildJsonArray { imported.forEach { add(buildJsonObject { put("id", it.id); put("name", it.name) }) } }) }
            }
            // An answer over 16,000 characters is withheld, as in [editItem]; a medium takes some 330.
            "read_project" -> if ((committed + drafted).count { it.id.startsWith(a["assetId"]?.jsonPrimitive?.content.orEmpty()) } * 330 > 16_000) buildJsonObject { put("artifactId", "artifact-1") } else buildJsonObject {
                put("timelines", buildJsonArray { add(buildJsonObject { put("fps", 30); put("active", true) }) })
                put("mediaPool", buildJsonObject {
                    put("assetCount", (committed + drafted).size)
                    put("assets", buildJsonArray { (committed + drafted).filter { it.id.startsWith(a["assetId"]?.jsonPrimitive?.content.orEmpty()) }.forEach { add(buildJsonObject { put("id", it.id); put("name", it.name); put("durationInFrames", it.frames); put("offline", false) }) } })
                })
            }
            "clear_timeline" -> { timelineSteps += "clear"; buildJsonObject { put("ok", true) } }
            "set_aspect_ratio" -> { ratios += a["ratio"]!!.jsonPrimitive.content; buildJsonObject { put("ok", true) } }
            "manage_timelines" -> {
                val action = a["action"]!!.jsonPrimitive.content
                timelineSteps += listOfNotNull(action, a["timelineId"]?.jsonPrimitive?.content, a["width"]?.let { "${it.jsonPrimitive.content}x${a["height"]!!.jsonPrimitive.content}" }).joinToString(" ")
                when (action) {
                    "list" -> buildJsonObject {
                        put("result", buildJsonArray {
                            add(buildJsonObject { put("id", "t1"); put("active", true) })
                            if (copyName != null) add(buildJsonObject { put("id", "t4k"); put("name", copyName); put("active", false) })
                        })
                    }
                    "duplicate" -> { copyName = a["name"]!!.jsonPrimitive.content; buildJsonObject { put("ok", true); putJsonObject("duplicated") { put("id", "t4k") } } }
                    "delete" -> if (keepsCopies) buildJsonObject { put("error", "busy") } else { copyName = null; buildJsonObject { put("ok", true) } }
                    else -> buildJsonObject { put("ok", true) }
                }
            }
            "edit_track" -> buildJsonObject {
                if (a["action"]?.jsonPrimitive?.content == "create") {
                    val type = Json.parseToJsonElement(a["json"]!!.jsonPrimitive.content).jsonObject["trackType"]!!.jsonPrimitive.content
                    tracks += "${type.first()}${tracks.count { it.first() == type.first() } + 1}"
                }
                put("result", buildJsonArray {
                    tracks.forEachIndexed { i, t -> add(buildJsonObject { put("id", t); put("trackType", if (t.startsWith("v")) "video" else "audio"); put("order", i) }) }
                })
            }
            "edit_item" -> editItem(a)
            "read_timeline" -> buildJsonObject { put("items", JsonArray(emptyList())) }
            "export_video" -> {
                a["resolution"]?.jsonPrimitive?.content?.let { if (it !in listOf("480p", "720p", "1080p")) return failed("/resolution must be equal to one of the allowed values") }
                if ("renderId" !in a) { exportStarts += a; timelineSteps += "export" }
                if (slowRender > 0) buildJsonObject {
                    Thread.sleep(500)
                    put("renderId", "r1"); put("status", "running"); put("processedFrames", 30 - slowRender--); put("totalFrames", 30)
                }
                else if (endlessRender) buildJsonObject {
                    put("renderId", "r1"); put("status", "running"); put("progress", 30); put("processedFrames", 9); put("totalFrames", 30)
                }
                else if (staleRender) buildJsonObject { put("outcome", "stale"); put("message", "Offline Agent run is owned by another active process.") }
                else buildJsonObject { put("renderId", "r1"); put("status", "completed"); put("path", "/renders/out.mp4") }
            }
            else -> failed("unknown tool $name")
        }
    }

    private fun editItem(a: JsonObject): JsonObject {
        failNextEdit?.let { failNextEdit = null; return failed(it) }
        a["updates"]?.jsonArray?.forEach { updates += it.jsonObject }
        val list = a["adds"]?.jsonArray ?: return buildJsonObject { put("ok", true) }
        val pool = committed + drafted
        val results = list.mapIndexed { i, e ->
            val add = e.jsonObject
            val type = add["type"]!!.jsonPrimitive.content
            add["assetId"]?.jsonPrimitive?.content?.takeUnless { it.startsWith("builtin:") }?.let { assetId ->
                val asset = pool.firstOrNull { it.id == assetId } ?: return failed("adds[$i]: no pool asset matching \"$assetId\"")
                add["sourceEndSeconds"]?.jsonPrimitive?.doubleOrNull?.let { end ->
                    if (Math.round(end * 30) > asset.frames) return failed("adds[$i]: source end ${end}s exceeds the asset length (${"%.2f".format(asset.frames / 30.0)}s)")
                }
                // Media kinds must match: an audio item cannot play a video's sound.
                val kind = if (asset.name.endsWith(".m4a") || asset.name.endsWith(".mp3")) "audio" else "video"
                if (type == "audio" && kind != "audio") return failed("adds[$i]: asset ${asset.id} is kind=$kind, not audio")
            }
            if (type == "audio") {
                val track = add["track"]!!.jsonPrimitive.content
                if (!track.startsWith("a")) return failed("adds[$i]: $track is not an audio track")
                val from = add["fromFrame"]!!.jsonPrimitive.content.toInt()
                val len = Math.round((add["sourceEndSeconds"]!!.jsonPrimitive.doubleOrNull!! - add["sourceStartSeconds"]!!.jsonPrimitive.doubleOrNull!!) * 30).toInt()
                val spans = audioSpans.getOrPut(track) { mutableListOf() }
                // The real one would move an overlapping item to after the other; touching ones ripple on a speed change.
                if (spans.any { (s, e) -> from <= e && s <= from + len }) return failed("adds[$i]: overlaps or touches another audio item on $track")
                spans += from to from + len
            }
            adds += add
            buildJsonObject { put("kind", type); put("placed", buildJsonObject { put("itemId", "item-${++items}") }) }
        }
        val reply = buildJsonObject { put("results", JsonArray(results)) }
        // The real one keeps an answer over 16,000 characters to itself and gives its name instead; its own say about 210 an item.
        return if (results.size * 210 > 16_000) buildJsonObject { put("artifactId", "artifact-1") } else reply
    }

    private fun frames(file: Path): Int {
        val stream = if (file.toString().endsWith(".m4a")) "a:0" else "v:0"
        val p = ProcessBuilder("ffprobe", "-v", "error", "-select_streams", stream, "-show_entries", "stream=duration", "-of", "csv=p=0", file.toString()).start()
        val out = p.inputStream.bufferedReader().readText().trim(); p.waitFor(30, TimeUnit.SECONDS)
        // A still picture has no length.
        return out.toDoubleOrNull()?.let { Math.round(it * 30).toInt() } ?: 0
    }

    companion object {
        val RENDER = "rendered".toByteArray()
    }
}
