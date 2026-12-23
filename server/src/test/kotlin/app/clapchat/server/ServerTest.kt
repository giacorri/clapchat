package app.clapchat.server

import app.clapchat.server.backend.EditingBackend
import app.clapchat.server.backend.RenderProgress
import app.clapchat.server.backend.RenderRequest
import app.clapchat.server.backend.RenderResult
import app.clapchat.shared.api.ApiException
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.BackendStatus
import app.clapchat.shared.api.CreateUpload
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.assertContains
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A backend that writes a fixed file, to test the job flow without a real editor. */
class FakeBackend(
    private val bytes: ByteArray,
    override val maxExportShortSide: Int = ExportRequest.DEFAULT_SHORT_SIDE,
) : EditingBackend {
    var lastRequest: RenderRequest? = null
    override val kind = "fake"
    override suspend fun status() = BackendStatus(kind, true, "fake")
    override suspend fun render(request: RenderRequest, progress: suspend (RenderProgress) -> Unit): RenderResult {
        lastRequest = request
        progress(RenderProgress(0.5, "Half way"))
        request.output.writeBytes(bytes)
        return RenderResult(listOf("fake warning"))
    }
}

/** A backend whose render runs until it is cancelled, leaving a partial file like a real one. */
class EndlessBackend : EditingBackend {
    val started = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var stopped = false
    override val kind = "endless"
    override suspend fun status() = BackendStatus(kind, true, "endless")
    override suspend fun render(request: RenderRequest, progress: suspend (RenderProgress) -> Unit): RenderResult {
        started.incrementAndGet()
        request.output.writeBytes(byteArrayOf(9, 9))
        try {
            while (true) { progress(RenderProgress(0.3, "Rendering")); delay(50) }
        } finally {
            stopped = true
        }
    }
}

fun ffmpeg(vararg args: String) {
    val p = ProcessBuilder(listOf("ffmpeg", "-y", "-v", "error") + args).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor(120, TimeUnit.SECONDS) && p.exitValue() == 0) { "ffmpeg failed: $out" }
}

/** A short test clip with sound, made with ffmpeg. */
fun testClip(dir: Path, name: String, seconds: Int, size: String = "320x240"): Path {
    val f = dir.resolve(name)
    ffmpeg("-f", "lavfi", "-i", "testsrc2=size=$size:rate=30:duration=$seconds", "-f", "lavfi", "-i", "sine=frequency=440:duration=$seconds",
        "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", f.toString())
    return f
}

class ServerTest {
    private val token = "test-token"

    private fun withServer(backend: EditingBackend = FakeBackend(ByteArray(10) { it.toByte() }), block: suspend ApplicationTestBuilder.(ClapchatClient, Path) -> Unit) {
        val dir = Files.createTempDirectory("clapchat-test")
        val services = Services(Config(dataDir = dir, backend = "none"), token, backend)
        testApplication {
            application { clapchat(services) }
            val api = ClapchatClient("http://localhost", token) { cfg -> createClient { cfg(this) } }
            block(api, dir)
        }
        dir.toFile().deleteRecursively()
    }

    private fun project(id: String = "p1") = Project(id = id, name = "Trip", createdAt = 1, updatedAt = 1)

    @Test fun refusesRequestsWithoutTheToken() = withServer { _, _ ->
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/projects").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/projects") { bearerAuth("wrong") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
    }

    /** Phones store a photo lying down with a turn in its EXIF; the picture is as tall as it is shown. */
    @Test fun CC_CANVAS_01_aTurnedPhotoHasTheSizeItIsShownAt() {
        val dir = Files.createTempDirectory("clapchat-exif")
        try {
            val flat = dir.resolve("flat.jpg")
            ProcessBuilder("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=c=red:size=400x300", "-frames:v", "1", flat.toString()).inheritIO().start().waitFor()
            val jpeg = flat.readBytes()
            // Orientation 6: a quarter turn clockwise, as an APP1 segment right after the start marker.
            val tiff = byteArrayOf(0x49, 0x49, 0x2A, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0)
            val body = "Exif".toByteArray() + byteArrayOf(0, 0) + tiff
            val turned = dir.resolve("turned.jpg")
            turned.writeBytes(jpeg.copyOfRange(0, 2) + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, (body.size + 2).toByte()) + body + jpeg.copyOfRange(2, jpeg.size))
            val media = Media(Config(dataDir = dir, backend = "none"))
            runBlocking {
                assertEquals(400 to 300, media.probe(flat).let { it.width to it.height })
                assertEquals(300 to 400, media.probe(turned).let { it.width to it.height })
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** Media3 opens a proxy stream per playlist item and drops it on every seek; that is not a server error. */
    @Test fun clientClosingAProxyStreamMidwayIsNotAServerError() {
        val dir = Files.createTempDirectory("clapchat-abort")
        val services = Services(Config(dataDir = dir, backend = "none"), token, FakeBackend(ByteArray(1)))
        services.store.assetCache("a1").resolve("proxy.mp4").writeBytes(ByteArray(64 shl 20))
        val events = ListAppender<ILoggingEvent>().also { it.start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(events)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { clapchat(services) }.start(wait = false)
        try {
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            repeat(3) {
                Socket("127.0.0.1", port).use { socket ->
                    socket.getOutputStream().write(
                        "GET /api/v1/assets/a1/proxy HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\n\r\n".toByteArray(),
                    )
                    val head = String(socket.getInputStream().readNBytes(64 shl 10), Charsets.ISO_8859_1)
                    assertTrue(head.startsWith("HTTP/1.1 200"), head.take(80))
                    socket.setSoLinger(true, 0)
                }
            }
            Thread.sleep(1_500)
            val errors = events.list.filter { it.level.isGreaterOrEqual(Level.WARN) }
            assertTrue(errors.isEmpty(), errors.joinToString("\n") { "${it.level} ${it.loggerName}: ${it.formattedMessage} ${it.throwableProxy?.className}" })
            assertTrue(events.list.none { it.formattedMessage.contains("500") }, events.list.joinToString("\n") { it.formattedMessage })
        } finally {
            server.stop(0, 1_000)
            root.detachAppender(events)
            dir.toFile().deleteRecursively()
        }
    }

    /** The two shapes a client abort takes, without depending on timing; a timeout stays a server error. */
    @Test fun aCancelledResponseIsNotAServerErrorButATimeoutIs() {
        val closed = io.ktor.utils.io.ClosedByteChannelException(null)
        assertTrue(clientWentAway(closed))
        assertTrue(clientWentAway(kotlinx.coroutines.CancellationException("Job was cancelled").apply { initCause(closed) }))
        assertTrue(clientWentAway(kotlinx.coroutines.CancellationException("Job was cancelled")))
        assertTrue(clientWentAway(IllegalStateException("write failed", kotlinx.coroutines.CancellationException("Job was cancelled"))))
        val timeout = assertFailsWith<kotlinx.coroutines.TimeoutCancellationException> { runBlocking { kotlinx.coroutines.withTimeout(1) { delay(1_000) } } }
        kotlin.test.assertFalse(clientWentAway(timeout))
        kotlin.test.assertFalse(clientWentAway(IllegalStateException("Proxy logic failed")))
    }

    @Test fun aRouteThatTimesOutStillAnswers500() = withServer { _, _ ->
        application { routing { get("/test/timeout") { kotlinx.coroutines.withTimeout(1) { delay(1_000) } } } }
        assertEquals(HttpStatusCode.InternalServerError, client.get("/test/timeout").status)
    }

    @Test fun realFailuresStillAnswer500() = withServer { _, _ ->
        application { routing { get("/test/server-error") { error("Proxy logic failed") } } }
        assertEquals(HttpStatusCode.InternalServerError, client.get("/test/server-error").status)
    }

    @Test fun savesProjectsAndDetectsConflicts() = withServer { api, _ ->
        val saved = api.save(project())
        assertEquals(1, saved.revision)
        val again = api.save(saved.copy(name = "Trip 2"))
        assertEquals(2, again.revision)
        // A write based on revision 1 after revision 2 exists is a conflict.
        val e = assertFailsWith<ApiException> { api.save(saved.copy(name = "stale")) }
        assertEquals(ErrorCodes.CONFLICT, e.error.code)
        assertEquals("Trip 2", api.project("p1").name)
        assertEquals(listOf("p1"), api.projects().map { it.id })
        api.deleteProject("p1")
        assertTrue(api.projects().isEmpty())
    }

    @Test fun uploadsInChunksResumesAndMakesProxies() = withServer { api, dir ->
        val clip = testClip(dir, "in.mp4", 2).readBytes()
        val up = api.createUpload(CreateUpload("asset1", "holiday.mp4", clip.size.toLong(), "video/mp4"))
        assertEquals(0, up.offset)
        val half = clip.size / 2
        api.uploadChunk(up.id, 0, clip.copyOfRange(0, half))
        // Starting again after a dropped connection: the server reports where to resume.
        val resumed = api.createUpload(CreateUpload("asset1", "holiday.mp4", clip.size.toLong(), "video/mp4"))
        assertEquals(half.toLong(), resumed.offset)
        val wrong = assertFailsWith<ApiException> { api.uploadChunk(up.id, 0, clip.copyOfRange(0, 10)) }
        assertEquals(409, wrong.status)
        val done = api.uploadChunk(up.id, resumed.offset, clip.copyOfRange(half, clip.size))
        assertTrue(done.complete)

        var asset = api.asset("asset1")
        repeat(120) { if (asset.state == AssetState.Ready || asset.state == AssetState.Failed) return@repeat; delay(250); asset = api.asset("asset1") }
        assertEquals(AssetState.Ready, asset.state, asset.error)
        assertEquals(320, asset.width)
        assertTrue(asset.hasAudio)
        assertTrue(asset.durationUs in 1_900_000..2_100_000)
        listOf("proxy", "thumbnail", "filmstrip").forEach {
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/assets/asset1/$it") { bearerAuth(token) }.status, it)
        }
        // The preview trusts the proxy's keyframes to sit on a fixed grid and nowhere else (Limits.PROXY_KEYFRAME_US).
        val proxy = dir.resolve("proxy.mp4")
        proxy.writeBytes(client.get("/api/v1/assets/asset1/proxy") { bearerAuth(token) }.readRawBytes())
        val frames = videoPackets(proxy)
        val keyframesUs = frames.filter { it.second }.map { it.first }
        val grid = (0 until (asset.durationUs + Limits.PROXY_KEYFRAME_US - 1) / Limits.PROXY_KEYFRAME_US).map { it * Limits.PROXY_KEYFRAME_US }
        assertEquals(grid, keyframesUs)
        // Media3 ends a clip at the first frame past its end in file order: any frame stored after a later one is lost at a cut.
        assertEquals(frames.map { it.first }.sorted(), frames.map { it.first })
        assertEquals(Media.PROXY_VERSION, Store(Config(dataDir = dir, backend = "none")).asset("asset1")?.proxyVersion)
    }

    /** The video's frames in file order: when each shows, in microseconds, and whether it is a keyframe. */
    private fun videoPackets(file: Path): List<Pair<Long, Boolean>> {
        val probe = ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "packet=pts_time,flags", "-of", "csv=p=0", file.toString())
            .redirectErrorStream(true).start()
        val packets = probe.inputStream.bufferedReader().readLines().map { (it.substringBefore(',').toDouble() * 1e6).roundToLong() to ('K' in it.substringAfter(',')) }
        assertTrue(probe.waitFor(30, TimeUnit.SECONDS))
        return packets
    }

    @Test fun proxiesOfAnOlderServerAreMadeAgainOnce() = withServer { _, dir ->
        val config = Config(dataDir = dir, backend = "none")
        val store = Store(config)
        val clip = testClip(dir, "in.mp4", 2)
        fun add(id: String, state: AssetState): Path {
            val record = AssetRecord(Asset(id, "$id.mp4", MediaKind.Video, 1, state, durationUs = 2_000_000), "mp4")
            Files.copy(clip, store.original(record))
            store.saveAsset(record)
            // The test clip has B-frames, like the proxies made before.
            return Files.copy(clip, store.assetCache(id).resolve("proxy.mp4"))
        }
        val old = add("old", AssetState.Ready)
        val broken = add("broken", AssetState.Ready)
        store.original(store.asset("broken")!!).writeBytes(ByteArray(10))
        assertTrue(videoPackets(old).map { it.first }.let { it != it.sorted() }, "the old proxy has B-frames")

        val assets = AssetService(config, store, Media(config))
        assets.refreshProxies()
        assertTrue(videoPackets(old).map { it.first }.let { it.size == 60 && it == it.sorted() }, "the new proxy has none")
        assertEquals(AssetRecord(Asset("old", "old.mp4", MediaKind.Video, 1, AssetState.Ready, durationUs = 2_000_000), "mp4", proxyVersion = Media.PROXY_VERSION), store.asset("old"))
        // An original that cannot be read keeps the proxy it has, still playable.
        assertTrue(clip.readBytes().contentEquals(broken.readBytes()))
        assertEquals(AssetState.Ready, store.asset("broken")?.asset?.state)

        val made = Files.getLastModifiedTime(old)
        assets.refreshProxies()
        assertEquals(made, Files.getLastModifiedTime(old))
    }

    @Test fun musicWithoutPictureBecomesReady() = withServer { api, dir ->
        val f = dir.resolve("song.mp3")
        ffmpeg("-f", "lavfi", "-i", "sine=frequency=220:duration=2", "-c:a", "libmp3lame", f.toString())
        val bytes = f.readBytes()
        val up = api.createUpload(CreateUpload("song", "song.mp3", bytes.size.toLong(), "audio/mpeg"))
        api.uploadChunk(up.id, 0, bytes)
        var asset = api.asset("song")
        repeat(120) { if (asset.state == AssetState.Ready || asset.state == AssetState.Failed) return@repeat; delay(250); asset = api.asset("song") }
        assertEquals(AssetState.Ready, asset.state, asset.error)
        assertEquals(MediaKind.Audio, asset.kind)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/assets/song/proxy") { bearerAuth(token) }.status)
    }

    @Test fun CC_AUDIO_01_CC_AUDIO_02_theLibraryListsPlaysAndBecomesAnAssetOnce() = withServer { api, dir ->
        val items = api.library()
        assertEquals(8, items.count { it.kind == app.clapchat.shared.api.LibraryKind.Music }, "one piece per mood")
        assertEquals(20, items.count { it.kind == app.clapchat.shared.api.LibraryKind.Effect })
        assertTrue(items.all { it.license == "CC0 1.0" || it.license == "Public domain" }, "only sounds anyone may use")
        assertTrue(items.all { it.source.isNotBlank() && it.author.isNotBlank() })
        val licences = javaClass.classLoader.getResource("library/LICENSES.md")!!.readText()
        items.forEach { assertContains(licences, it.id) }

        val song = items.first { it.kind == app.clapchat.shared.api.LibraryKind.Music }
        val heard = client.get("/api/v1/library/${song.id}/audio") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, heard.status)
        assertTrue(heard.readRawBytes().size > 100_000)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/library/nope/audio") { bearerAuth(token) }.status)

        val asset = api.libraryAsset(song.id)
        assertEquals("lib-${song.id}", asset.id)
        assertEquals(AssetState.Ready, asset.state, asset.error)
        assertEquals(MediaKind.Audio, asset.kind)
        assertTrue(abs(asset.durationUs - song.durationUs) < 100_000, "${asset.durationUs} vs ${song.durationUs}")
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/assets/${asset.id}/waveform") { bearerAuth(token) }.status)
        assertEquals(asset, api.libraryAsset(song.id), "the second use finds the same asset")
    }

    @Test fun exportRefusesAFileTheServerCouldNotRead() = withServer { api, _ ->
        val junk = ByteArray(2048) { 7 }
        val up = api.createUpload(CreateUpload("bad", "broken.mp4", junk.size.toLong(), "video/mp4"))
        api.uploadChunk(up.id, 0, junk)
        var asset = api.asset("bad")
        repeat(120) { if (asset.state == AssetState.Ready || asset.state == AssetState.Failed) return@repeat; delay(250); asset = api.asset("bad") }
        assertEquals(AssetState.Failed, asset.state)
        val p = api.save(TimelineOps.addMedia(project(), listOf(AssetRef("bad", "broken.mp4", app.clapchat.shared.model.MediaKind.Video, 1_000_000))))
        val e = assertFailsWith<ApiException> { api.startExport(p.id) }
        assertEquals(ErrorCodes.ASSET_FAILED, e.error.code)
        assertTrue("broken.mp4" in e.error.message)
    }

    @Test fun CC_EXPORT_05_exportsThroughTheBackendAndServesTheFile() = withServer(FakeBackend(byteArrayOf(1, 2, 3))) { api, dir ->
        val clip = testClip(dir, "in.mp4", 1).readBytes()
        val up = api.createUpload(CreateUpload("a1", "a.mp4", clip.size.toLong(), "video/mp4"))
        api.uploadChunk(up.id, 0, clip)
        var p = TimelineOps.addMedia(project(), listOf(AssetRef("a1", "a.mp4", app.clapchat.shared.model.MediaKind.Video, 1_000_000)))
        p = api.save(p)

        // Not ready yet, or ready: either way the export must eventually succeed once processed.
        var job = runCatching { api.startExport(p.id) }.getOrNull()
        repeat(80) { if (job == null) { delay(250); job = runCatching { api.startExport(p.id) }.getOrNull() } }
        var j = job!!
        repeat(80) { if (j.state == ExportState.Done || j.state == ExportState.Failed) return@repeat; delay(100); j = api.export(j.id) }
        assertEquals(ExportState.Done, j.state, j.error?.message)
        assertEquals(listOf("fake warning"), j.warnings)
        val out = ByteArrayOutputStream()
        api.downloadExport(j.id, { b, n -> out.write(b, 0, n) })
        assertEquals(listOf<Byte>(1, 2, 3), out.toByteArray().toList())
    }

    @Test fun CC_EXPORT_01_CC_EXPORT_03_infoAndExportUseTheBackends4KLimit() {
        val maximum = Limits.MAX_EXPORT_SHORT_SIDE
        val backend = FakeBackend(byteArrayOf(1, 2, 3), maxExportShortSide = maximum)
        withServer(backend) { api, dir ->
            assertEquals(maximum, api.info().maxExportShortSide)
            val project = exportable(api, dir)
            var job = api.startExport(project.id, ExportRequest(shortSide = maximum + 100))
            withTimeout(10_000) {
                while (job.state != ExportState.Done && job.state != ExportState.Failed) {
                    delay(100)
                    job = api.export(job.id)
                }
            }
            assertEquals(ExportState.Done, job.state, job.error?.message)
            assertEquals(maximum, backend.lastRequest?.shortSide)
        }
    }

    /** A saved project whose one clip is ready on the server, so it can be exported. */
    private suspend fun exportable(api: ClapchatClient, dir: Path): Project {
        val clip = testClip(dir, "in.mp4", 1).readBytes()
        val up = api.createUpload(CreateUpload("a1", "a.mp4", clip.size.toLong(), "video/mp4"))
        api.uploadChunk(up.id, 0, clip)
        repeat(120) { if (api.asset("a1").state == AssetState.Ready) return@repeat; delay(250) }
        assertEquals(AssetState.Ready, api.asset("a1").state)
        return api.save(TimelineOps.addMedia(project(), listOf(AssetRef("a1", "a.mp4", app.clapchat.shared.model.MediaKind.Video, 1_000_000))))
    }

    @Test fun CC_AUDIO_09_aFileWithSoundGetsAWaveformAndASilentOneDoesNot() = withServer { api, dir ->
        exportable(api, dir)
        val r = client.get("/api/v1/assets/a1/waveform") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, r.status)
        val peaks = r.readRawBytes()
        // One second of ffmpeg's test sine, whose peaks are 1/8 of full scale: 50 even peaks at that level.
        assertTrue(peaks.size in 49..52, "${peaks.size} peaks")
        val expected = app.clapchat.shared.api.Waveform.level(0.125)
        assertTrue(peaks.drop(2).dropLast(2).all { abs((it.toInt() and 0xFF) - expected) <= 3 }, "$expected vs ${peaks.map { it.toInt() and 0xFF }}")
        val silent = dir.resolve("silent.mp4")
        ffmpeg("-f", "lavfi", "-i", "testsrc2=size=320x240:rate=30:duration=1", "-c:v", "libx264", "-pix_fmt", "yuv420p", silent.toString())
        val bytes = silent.readBytes()
        api.uploadChunk(api.createUpload(CreateUpload("s1", "s.mp4", bytes.size.toLong(), "video/mp4")).id, 0, bytes)
        repeat(120) { if (api.asset("s1").state == AssetState.Ready) return@repeat; delay(250) }
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/assets/s1/waveform") { bearerAuth(token) }.status)
    }

    @Test fun CC_EDIT_09_soundTakenOutOfAClipReachesTheBackendAsAnAudioFile() {
        val backend = FakeBackend(byteArrayOf(1))
        withServer(backend) { api, dir ->
            val base = exportable(api, dir).let { it.copy(assets = it.assets.map { a -> a.copy(hasAudio = true) }) }
            val p = api.save(TimelineOps.extractAudio(base, TimelineOps.clips(base).single().id))
            var j = api.startExport(p.id)
            repeat(100) { if (j.state == ExportState.Done || j.state == ExportState.Failed) return@repeat; delay(100); j = api.export(j.id) }
            assertEquals(ExportState.Done, j.state, j.error?.message)
            val copy = backend.lastRequest!!.assets.getValue(RenderRequest.audioKey("a1"))
            assertEquals(MediaKind.Audio, copy.asset.kind)
            assertEquals(dir.resolve("media").resolve("a1.audio.m4a"), copy.original)
            val probe = ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "stream=codec_type,channels", "-of", "csv=p=0", copy.original.toString()).start()
            assertEquals(listOf("audio,2"), probe.inputStream.bufferedReader().readLines().filter { it.isNotBlank() })
            // Mono in, stereo out at the same level on each side: the renderer would play a mono file 3 dB down.
            val source = rmsPerChannel(dir.resolve("media").resolve("a1.mp4"))
            assertEquals(1, source.size)
            rmsPerChannel(copy.original).forEach { assertEquals(source.single(), it, 0.5) }
            // The copy goes with the media when the project is deleted.
            api.deleteProject(p.id)
            assertTrue(!copy.original.toFile().exists())
        }
    }

    /** RMS level of each channel of the file's sound, in dB. */
    private fun rmsPerChannel(file: Path): List<Double> {
        val p = ProcessBuilder("ffmpeg", "-v", "info", "-i", file.toString(), "-vn", "-af", "astats=measure_overall=none:measure_perchannel=RMS_level", "-f", "null", "-")
            .redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readLines().mapNotNull { Regex("RMS level dB: (-?[0-9.]+)").find(it)?.groupValues?.get(1)?.toDouble() }
    }

    @Test fun cancellingARunningExportStopsTheRenderAndDeletesItsFile() {
        val backend = EndlessBackend()
        withServer(backend) { api, dir ->
            val p = exportable(api, dir)
            var j = api.startExport(p.id)
            repeat(100) { if (j.state == ExportState.Rendering) return@repeat; delay(50); j = api.export(j.id) }
            assertEquals(ExportState.Rendering, j.state)
            val output = dir.resolve("exports").resolve("${j.id}.mp4")
            assertTrue(Files.exists(output), "the render has started writing")

            val ended = api.cancelExport(j.id)
            assertEquals(ExportState.Failed, ended.state)
            assertEquals(ErrorCodes.EXPORT_CANCELLED, ended.error?.code)
            assertTrue(backend.stopped, "the backend's render was stopped, not left running")
            assertTrue(!Files.exists(output), "the partial file is deleted")
            // It stays cancelled: no late progress update brings it back.
            delay(300)
            assertEquals(ErrorCodes.EXPORT_CANCELLED, api.export(j.id).error?.code)
            assertEquals(HttpStatusCode.Conflict, client.get("/api/v1/exports/${j.id}/file") { bearerAuth(token) }.status)
        }
    }

    @Test fun aCancelledQueuedExportIsNeverRendered() {
        val backend = EndlessBackend()
        withServer(backend) { api, dir ->
            val p = exportable(api, dir)
            val first = api.startExport(p.id)
            val second = api.startExport(p.id)
            repeat(100) { if (backend.started.get() == 1) return@repeat; delay(50) }
            assertEquals(ExportState.Queued, api.export(second.id).state)

            assertEquals(ErrorCodes.EXPORT_CANCELLED, api.cancelExport(second.id).error?.code)
            api.cancelExport(first.id)
            delay(500)
            assertEquals(1, backend.started.get(), "the cancelled job never reached the backend")
            assertEquals(ErrorCodes.EXPORT_CANCELLED, api.export(second.id).error?.code)
        }
    }

    @Test fun cancellingAFinishedExportKeepsIt() = withServer(FakeBackend(byteArrayOf(1, 2, 3))) { api, dir ->
        val p = exportable(api, dir)
        var j = api.startExport(p.id)
        repeat(80) { if (j.state == ExportState.Done) return@repeat; delay(100); j = api.export(j.id) }
        assertEquals(ExportState.Done, api.cancelExport(j.id).state)
        val out = ByteArrayOutputStream()
        api.downloadExport(j.id, { b, n -> out.write(b, 0, n) })
        assertEquals(3, out.size())
        assertEquals(ErrorCodes.NOT_FOUND, assertFailsWith<ApiException> { api.cancelExport("nope") }.error.code)
    }

    @Test fun refusesToExportAnEmptyTimeline() = withServer { api, _ ->
        api.save(project())
        val e = assertFailsWith<ApiException> { api.startExport("p1") }
        assertEquals(ErrorCodes.EMPTY_TIMELINE, e.error.code)
    }

    @Test fun CC_AI_11_exposesTheTimelineOverMcp() = withServer { api, _ ->
        val p = TimelineOps.addMedia(project(), listOf(AssetRef("a", "a.mp4", app.clapchat.shared.model.MediaKind.Video, 4_000_000)))
        api.save(p)
        suspend fun rpc(body: String) = Json.parseToJsonElement(client.post("/mcp") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(body)
        }.bodyAsText()).jsonObject

        val init = rpc("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""")
        assertEquals("clapchat", init["result"]!!.jsonObject["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val tools = rpc("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("read_timeline" in tools && "split_at" in tools)

        val split = rpc("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"split_at","arguments":{"projectId":"p1","seconds":1.5}}}""")
        assertEquals("false", split["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content)
        val after = api.project("p1")
        assertEquals(2, TimelineOps.clips(after).size)
        assertEquals(2, after.revision) // the app sees a new revision and reloads

        val read = rpc("""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"read_timeline","arguments":{"projectId":"p1"}}}""")
        val text = read["result"]!!.jsonObject["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
        val numbers = Json.parseToJsonElement(text).jsonObject["clips"]!!.jsonArray.map { it.jsonObject["number"]!!.jsonPrimitive.content }
        assertEquals(listOf("1", "2"), numbers) // the numbers the app shows on the clips

        val bad = rpc("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"split_at","arguments":{"projectId":"nope","seconds":1}}}""")
        assertEquals("true", bad["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content)
    }

    @Test fun CC_EDIT_05_theAgentCanGiveAClipASpeedCurve() = withServer { api, _ ->
        val p = TimelineOps.addMedia(project(), listOf(AssetRef("a", "a.mp4", app.clapchat.shared.model.MediaKind.Video, 4_000_000)))
        api.save(p)
        val clipId = TimelineOps.clips(p).single().id
        val call = { args: String -> runBlocking {
            Json.parseToJsonElement(client.post("/mcp") {
                bearerAuth(token); contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"set_speed_curve","arguments":{"projectId":"p1","clipId":"$clipId"$args}}}""")
            }.bodyAsText()).jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content
        } }
        assertEquals("false", call(""","preset":"hero""""))
        assertEquals(app.clapchat.shared.model.SpeedPreset.Hero, TimelineOps.clips(api.project("p1")).single().speedCurve?.preset)
        assertEquals("false", call(""","points":"0:1, 2:4, 4:0.5""""))
        assertEquals(listOf(1.0, 4.0, 0.5), TimelineOps.clips(api.project("p1")).single().speedCurve?.points?.map { it.speed })
        // Neither, both, or something that is no curve.
        for (bad in listOf("", ""","preset":"hero","points":"0:1, 1:2"""", ""","points":"0:1"""", ""","points":"2:1, 1:3"""", ""","points":"fast"""")) assertEquals("true", call(bad), bad)
        assertEquals(3, TimelineOps.clips(api.project("p1")).single().speedCurve?.points?.size)
    }

    @Test fun CC_EDIT_09_theAgentCanTakeAClipsSoundOut() = withServer { api, _ ->
        val p = TimelineOps.addMedia(project(), listOf(AssetRef("a", "a.mp4", app.clapchat.shared.model.MediaKind.Video, 4_000_000, hasAudio = true)))
        api.save(p)
        val clipId = TimelineOps.clips(p).single().id
        suspend fun rpc(body: String) = Json.parseToJsonElement(client.post("/mcp") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(body)
        }.bodyAsText()).jsonObject["result"]!!.jsonObject
        val call = { name: String, args: String -> runBlocking { rpc("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":{"projectId":"p1"$args}}}""") } }

        assertEquals("false", call("extract_audio", ""","clipId":"$clipId"""")["isError"]!!.jsonPrimitive.content)
        val after = api.project("p1")
        assertTrue(TimelineOps.clips(after).single().muted)
        val sound = TimelineOps.sounds(after).single()
        val read = call("read_timeline", "")["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertContains(read, sound.id); assertContains(read, "sound from a clip")
        // Twice: the clip is muted now, there is nothing left to take out.
        assertEquals("true", call("extract_audio", ""","clipId":"$clipId"""")["isError"]!!.jsonPrimitive.content)
    }

    @Test fun CC_OVER_02_theStickersListShowAndBecomeTransparentAssetsOnce() = withServer { api, _ ->
        val items = api.stickers()
        assertTrue(items.size >= 40, "${items.size}")
        assertEquals(setOf("faces", "reactions", "arrows", "shapes", "frames", "labels"), items.map { it.category }.toSet())
        assertTrue(items.all { it.tags.isNotEmpty() && it.width > 0 && it.height > 0 })
        val licences = javaClass.classLoader.getResource("stickers/LICENSES.md")!!.readText()
        assertContains(licences, "CC0 1.0")
        items.forEach { assertContains(licences, "${it.id}.png") }

        val face = items.first { it.category == "faces" }
        val small = client.get("/api/v1/stickers/${face.id}/image?size=small") { bearerAuth(token) }
        assertEquals(ContentType.Image.PNG, small.contentType()?.withoutParameters())
        val big = client.get("/api/v1/stickers/${face.id}/image") { bearerAuth(token) }.readRawBytes()
        assertTrue(small.readRawBytes().size < big.size)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/stickers/nope/image") { bearerAuth(token) }.status)

        val asset = api.stickerAsset(face.id)
        assertEquals("stk-${face.id}", asset.id)
        assertEquals(AssetState.Ready, asset.state, asset.error)
        assertEquals(app.clapchat.shared.model.MediaKind.Image, asset.kind)
        assertEquals(face.width to face.height, asset.width to asset.height)
        // The preview draws a sticker from its thumbnail: it keeps the transparency.
        val thumb = client.get("/api/v1/assets/${asset.id}/thumbnail") { bearerAuth(token) }
        assertEquals(ContentType.Image.PNG, thumb.contentType()?.withoutParameters())
        val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(thumb.readRawBytes()))
        assertTrue(img.colorModel.hasAlpha() && (img.getRGB(0, 0) ushr 24) == 0, "a transparent corner")
        assertEquals(asset, api.stickerAsset(face.id), "the second use finds the same asset")
    }

    @Test fun CC_OVER_02_CC_OVER_06_theAgentAddsStickersAndEffects() = withServer { api, _ ->
        api.save(TimelineOps.addMedia(project(), listOf(AssetRef("a", "a.mp4", app.clapchat.shared.model.MediaKind.Video, 4_000_000))))
        suspend fun rpc(body: String) = Json.parseToJsonElement(client.post("/mcp") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(body)
        }.bodyAsText()).jsonObject["result"]!!.jsonObject
        val call = { name: String, args: String -> runBlocking { rpc("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":{"projectId":"p1"$args}}}""") } }
        val list = runBlocking { rpc("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_stickers","arguments":{}}}""") }
        assertContains(list["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content, "label-wow")

        assertEquals("false", call("add_sticker", ""","stickerId":"label-wow","startSeconds":1,"x":0.3,"scale":0.5,"motionIn":"pop"""")["isError"]!!.jsonPrimitive.content)
        assertEquals("false", call("add_effect", ""","kind":"vhs","startSeconds":0.5,"durationSeconds":1.5,"intensity":0.9""")["isError"]!!.jsonPrimitive.content)
        assertEquals("true", call("add_effect", ""","kind":"sparkle-rain"""")["isError"]!!.jsonPrimitive.content)
        val p = api.project("p1")
        val st = TimelineOps.stickers(p).single()
        assertEquals(listOf(1_000_000L, 0.3, 0.5, app.clapchat.shared.model.StickerMotion.Pop), listOf(st.startUs, st.transform.x, st.transform.scale, st.motionIn))
        assertTrue(p.assets.any { it.id == "stk-label-wow" })
        val fx = TimelineOps.fxItems(p).single()
        assertEquals(listOf(app.clapchat.shared.model.VideoFx.Vhs, 500_000L, 1_500_000L, 0.9), listOf(fx.kind, fx.startUs, fx.durationUs, fx.intensity))
        val read = call("read_timeline", "")["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertContains(read, "\"kind\":\"vhs\""); assertContains(read, "\"motionIn\":\"pop\"")
        call("update_effect", ""","itemId":"${fx.id}","kind":"glitch"""")
        assertEquals(app.clapchat.shared.model.VideoFx.Glitch, TimelineOps.fxItems(api.project("p1")).single().kind)
    }

    @Test fun pairingQrEncodes() {
        val text = qr("clapchat://pair?url=http%3A%2F%2Fx&token=abc")
        assertTrue(text.lines().size > 10)
    }
}
