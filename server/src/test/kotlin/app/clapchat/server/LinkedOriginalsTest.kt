package app.clapchat.server

import app.clapchat.server.backend.EditingBackend
import app.clapchat.server.backend.LinkedWindows
import app.clapchat.server.backend.RenderAsset
import app.clapchat.server.backend.RenderRequest
import app.clapchat.server.tools.Proc
import app.clapchat.server.tools.ToolsConfig
import app.clapchat.server.tools.VideoTools
import app.clapchat.shared.api.ApiException
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.api.LinkOriginal
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolResult
import app.clapchat.shared.api.ToolState
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.TransitionKind
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Originals used where they are: [disk] stands for the external disk, unplugged by moving it away. */
class LinkedOriginalsTest {
    private val dir: Path = Files.createTempDirectory("clapchat-linked").toRealPath()
    private val disk = dir.resolve("disk").createDirectories()
    private val away = dir.resolve("unplugged")
    private val config = Config(dataDir = dir.resolve("data"), backend = "none", linkRoots = listOf(disk), maxUploadBytes = 1)

    @AfterTest fun cleanUp() { dir.toFile().deleteRecursively() }

    private fun withServer(config: Config = this.config, backend: EditingBackend = FakeBackend(ByteArray(9)), block: suspend (ClapchatClient, Services) -> Unit) {
        val services = Services(config, "t", backend)
        testApplication {
            application { clapchat(services) }
            block(ClapchatClient("http://localhost", "t") { cfg -> createClient { cfg(this) } }, services)
        }
    }

    /** 12 s, a keyframe every 2 s and B-frames between: harder to cut without re-encoding than what cameras write. */
    private fun film(file: Path, seconds: Int = 12, fromS: Double = 0.0, shotAt: java.time.Instant = java.time.Instant.EPOCH): Path = file.also {
        ffmpeg("-f", "lavfi", "-i", "testsrc2=size=320x240:rate=30:duration=${seconds + fromS}", "-f", "lavfi", "-i", "anoisesrc=seed=7:amplitude=0.4:sample_rate=48000:duration=${seconds + fromS}",
            "-ss", "$fromS", "-vf", "noise=alls=8:all_seed=3", "-c:v", "libx264", "-g", "60", "-keyint_min", "60", "-sc_threshold", "0", "-bf", "2", "-pix_fmt", "yuv420p", "-c:a", "aac", "-metadata", "creation_time=$shotAt", "-f", "mp4", it.toString())
    }

    private suspend fun ClapchatClient.ready(id: String): Asset {
        repeat(300) { asset(id).let { if (it.state == AssetState.Ready) return it; check(it.state != AssetState.Failed) { it.error ?: "failed" } }; delay(100) }
        error("not ready: ${asset(id)}")
    }

    private fun ref(a: Asset) = AssetRef(a.id, a.name, a.kind, a.durationUs, a.width, a.height, a.hasAudio)
    private fun project(vararg a: Asset) = TimelineOps.addMedia(Project(id = "p", name = "Trip", createdAt = 1, updatedAt = 1), a.map(::ref))
    /** Size, time and bytes: what must never change in an original. */
    private fun state(f: Path) = Triple(f.fileSize(), Files.getLastModifiedTime(f), f.readBytes().contentHashCode())

    private suspend fun ClapchatClient.run(req: ToolRequest): ToolResult {
        var job = startTool("p", req)
        repeat(600) { if (job.state == ToolState.Done || job.state == ToolState.Failed) return@repeat; delay(100); job = tool(job.id) }
        assertEquals(ToolState.Done, job.state, job.error?.message)
        return assertNotNull(job.result)
    }

    private fun frames(file: Path, fromS: Double = 0.0, count: Int = 1000): List<ByteArray> {
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-ss", "$fromS", "-i", file.toString(), "-frames:v", "$count", "-vf", "scale=80:60,format=gray", "-f", "rawvideo", "-").start()
        return p.inputStream.readBytes().toList().chunked(80 * 60).map { it.toByteArray() }
    }
    private fun apart(a: ByteArray, b: ByteArray) = a.indices.sumOf { abs((a[it].toInt() and 255) - (b[it].toInt() and 255)) } / a.size.toDouble()

    @Test fun aFileInAnAllowedFolderBecomesAnAssetWithoutBeingCopied() = withServer { api, s ->
        val file = film(disk.resolve("VID 1.MP4")); val before = state(file)
        val made = api.linkOriginal(LinkOriginal(file.toString(), "big"))
        assertEquals("big" to "VID 1.MP4", made.id to made.name)
        val a = api.ready("big")
        assertEquals(before.first, a.size, "the upload cap (1 byte here) is not for files already on the server")
        assertTrue(a.hasAudio && abs(a.durationUs - 12_000_000) < 50_000)
        val stored = s.store.original(s.store.asset("big")!!)
        assertTrue(stored.isSymbolicLink())
        listOf("proxy", "thumbnail", "filmstrip", "waveform").forEach { assertNotNull(api.bytes("/api/v1/assets/big/$it"), it) }
        assertEquals("big", api.linkOriginal(LinkOriginal(file.toString())).id, "the same file again is the same asset")
        assertEquals(before, state(file))
    }

    @Test fun CC_EDIT_13_aVideoJustAddedDoesNotWaitForALongOnesBetterPreview() {
        for (n in 1..2) { film(disk.resolve("VID_$n.mp4")); film(disk.resolve("LRV_$n.lrv")) }
        // The preview of "one" from its original takes for ever.
        val slow = dir.resolve("slow-ffmpeg").also {
            it.writeText("#!/bin/sh\ncase \"$*\" in *one.mp4*proxy.tmp*) exec sleep 60;; esac\nexec '${config.ffmpeg}' \"$@\"\n"); it.toFile().setExecutable(true)
        }
        withServer(config.copy(ffmpeg = slow.toString(), lightCopies = listOf(LightCopyName.parse("VID_*.mp4=LRV_*.lrv")))) { api, s ->
            api.linkOriginal(LinkOriginal(disk.resolve("VID_1.mp4").toString(), "one"))
            api.ready("one")
            delay(500)
            api.linkOriginal(LinkOriginal(disk.resolve("VID_2.mp4").toString(), "two"))
            assertNotNull(api.bytes("/api/v1/assets/two/thumbnail"), "its picture is there from the start")
            api.ready("two")
            assertEquals(AssetService.LIGHT_PROXY, s.store.asset("one")!!.proxyVersion)
        }
    }

    @Test fun CC_EDIT_13_theAppBrowsesTheAllowedFoldersAndSeesOnlyTheirVideos() {
        val day = disk.resolve("day one").createDirectories()
        val outside = dir.resolve("private").createDirectories()
        film(outside.resolve("secret.mp4"), 1)
        val first = film(day.resolve("VID_1.mp4"), 2); film(day.resolve("VID_2.mp4"), 3, shotAt = java.time.LocalDateTime.of(2026, 1, 31, 9, 15).atZone(java.time.ZoneId.systemDefault()).toInstant())
        // The light copy is another picture: the thumbnail says which file it was drawn from.
        ffmpeg("-f", "lavfi", "-i", "color=red:size=320x240:rate=30:duration=2", "-f", "mp4", day.resolve("LRV_1.lrv").toString())
        day.resolve("broken.mp4").writeText("x"); day.resolve("notes.txt").writeText("x"); day.resolve("._VID_1.mp4").writeText("x")
        Files.createSymbolicLink(day.resolve("escape.mp4"), outside.resolve("secret.mp4"))
        Files.createSymbolicLink(day.resolve("way out"), outside)
        Files.setLastModifiedTime(first, java.nio.file.attribute.FileTime.from(java.time.LocalDateTime.of(2026, 1, 31, 14, 7, 24).atZone(java.time.ZoneId.systemDefault()).toInstant()))
        val before = state(first)
        val c = config.copy(lightCopies = listOf(LightCopyName.parse("VID_*.mp4=LRV_*.lrv")))
        withServer(c) { api, s ->
            assertTrue(api.info().originals)
            val top = api.originals()
            assertEquals(listOf("day one"), top.folders.map { it.name }, "one allowed folder opens by itself")
            assertEquals(null, top.parent)
            val list = api.originals(top.folders.single().path)
            assertEquals(disk.toString(), list.parent)
            assertEquals(emptyList(), list.folders, "a link out of the allowed folders is not shown")
            assertEquals(listOf("VID_1.mp4", "VID_2.mp4", "broken.mp4"), list.videos.map { it.name }.sorted())
            val v = list.videos.single { it.name == "VID_1.mp4" }
            assertEquals("2026-01-31T14:07:24", v.date)
            val stamped = list.videos.single { it.name == "VID_2.mp4" }.date
            assertEquals("2026-01-31T09:15:00", stamped, "when the camera started, not when the file was written")
            assertEquals(320 to 240, v.width to v.height)
            assertTrue(v.hasAudio && abs(v.durationUs!! - 2_000_000) < 50_000)
            assertFalse(list.videos.single { it.name == "broken.mp4" }.readable)
            val picture = dir.resolve("picture.jpg").also { Files.write(it, assertNotNull(api.bytes("/api/v1/originals/thumbnail?path=" + java.net.URLEncoder.encode(v.path, "UTF-8")))) }
            val p = ProcessBuilder("ffmpeg", "-v", "error", "-i", picture.toString(), "-vf", "scale=1:1", "-pix_fmt", "rgb24", "-f", "rawvideo", "-").start().inputStream.readBytes()
            assertTrue((p[0].toInt() and 255) > 200 && (p[1].toInt() and 255) < 60, "drawn from the light copy")
            for (path in listOf(outside.toString(), dir.toString(), "$day/way out", "$disk/../private", "/etc")) {
                assertEquals(403, assertFailsWith<ApiException>(path) { api.originals(path) }.status)
                assertEquals(null, api.bytes("/api/v1/originals/thumbnail?path=" + java.net.URLEncoder.encode("$path/secret.mp4", "UTF-8")))
            }
            val a = api.ready(api.linkOriginal(LinkOriginal(v.path)).id)
            assertTrue(s.store.original(s.store.asset(a.id)!!).isSymbolicLink())
            assertEquals(before, state(first))
            // The disk goes away: said, and back again without a restart.
            disk.moveTo(away)
            assertEquals(listOf("disk" to true), api.originals().folders.map { it.name to it.offline })
            assertTrue("connect it" in assertFailsWith<ApiException> { api.originals(day.toString()) }.error.message)
            away.moveTo(disk)
            assertEquals(3, api.originals(day.toString()).videos.size)
        }
        withServer(config.copy(linkRoots = emptyList())) { api, _ ->
            assertFalse(api.info().originals)
            assertEquals(403, assertFailsWith<ApiException> { api.originals(disk.toString()) }.status)
        }
        withServer(config.copy(linkRoots = listOf(disk, outside))) { api, _ ->
            assertEquals(listOf("disk", "private"), api.originals().folders.map { it.name })
            assertEquals("", api.originals(disk.toString()).parent)
        }
    }

    @Test fun onlyFilesReallyInsideTheAllowedFoldersCanBeLinked() {
        val outside = dir.resolve("secret.mp4").also { it.writeText("x") }
        disk.resolve("in.mp4").writeText("x")
        Files.createSymbolicLink(disk.resolve("escape.mp4"), outside)
        val beside = dir.resolve("disk-2").createDirectories().resolve("a.mp4").also { it.writeText("x") }
        withServer { api, s ->
            suspend fun refused(path: String) = assertFailsWith<ApiException>(path) { api.linkOriginal(LinkOriginal(path)) }.status
            listOf(outside, disk.resolve("escape.mp4"), disk.resolve("../secret.mp4"), beside, dir.resolve("not-there.mp4")).forEach { assertEquals(403, refused("$it"), "$it") }
            assertEquals(404, refused("${disk.resolve("not-there.mp4")}"))
            assertEquals(400, refused("in.mp4"))
            assertEquals(400, refused("$disk"))
            assertTrue(s.store.assets().isEmpty())
        }
        withServer(config.copy(linkRoots = emptyList(), dataDir = dir.resolve("data2"))) { api, _ ->
            assertEquals(403, assertFailsWith<ApiException> { api.linkOriginal(LinkOriginal("${disk.resolve("in.mp4")}")) }.status, "off unless folders are set")
        }
    }

    @Test fun deletingTheProjectOrTheAssetNeverTouchesTheOriginal() = withServer { api, s ->
        val file = film(disk.resolve("a.mp4")); val before = state(file)
        api.linkOriginal(LinkOriginal(file.toString(), "a"))
        api.save(project(api.ready("a")))
        s.store.mediaDir.resolve("a${LinkedWindows.MARK}0-1.mp4").writeText("piece")
        api.deleteProject("p")
        assertEquals(emptyList(), Files.list(s.store.mediaDir).use { it.toList() }, "our link and pieces are gone")
        assertEquals(null, s.store.asset("a"))
        assertEquals(before, state(file))

        api.linkOriginal(LinkOriginal(file.toString(), "b")); api.ready("b")
        s.store.deleteAsset("b")
        assertEquals(before, state(file))
    }

    @Test fun anUnpluggedDiskIsSaidPlainlyAndEverythingWorksWhenItIsBack() = withServer { api, _ ->
        api.linkOriginal(LinkOriginal(film(disk.resolve("a.mp4")).toString(), "a"))
        val p = api.save(project(api.ready("a"))); val clip = TimelineOps.clips(p).single().id
        disk.moveTo(away)
        val export = assertFailsWith<ApiException> { api.startExport("p") }
        assertEquals(ErrorCodes.ORIGINAL_OFFLINE, export.error.code)
        assertTrue("a.mp4" in export.error.message && "Connect the disk" in export.error.message, export.error.message)
        assertEquals(ErrorCodes.ORIGINAL_OFFLINE, assertFailsWith<ApiException> { api.startTool("p", ToolRequest(ToolKind.Reverse, clip)) }.error.code)
        assertEquals(AssetState.Ready, api.asset("a").state)
        assertNotNull(api.bytes("/api/v1/assets/a/proxy"), "editing goes on with the preview")

        away.moveTo(disk)
        var job = api.startExport("p")
        repeat(100) { if (job.state != ExportState.Done && job.state != ExportState.Failed) { delay(50); job = api.export(job.id) } }
        assertEquals(ExportState.Done, job.state, job.error?.message)
    }

    @Test fun aDiskUnpluggedBeforeThePreviewIsMadeIsWaitedForAlsoAcrossARestart() = runBlocking {
        val store = Store(config)
        film(disk.resolve("a.mp4"))
        disk.moveTo(away)
        store.saveAsset(AssetRecord(Asset("a", "a.mp4", app.clapchat.shared.model.MediaKind.Video, 1, AssetState.Processing), "mp4"))
        Files.createSymbolicLink(store.mediaDir.resolve("a.mp4"), disk.resolve("a.mp4"))
        AssetService(config, store, Media(config), offlineRetryMs = 3_600_000).process("a")
        val waiting = store.asset("a")!!.asset
        assertEquals(AssetState.Processing, waiting.state, "not Failed: nothing is wrong with the file")
        assertTrue("Connect the disk" in waiting.error!!)

        AssetService(config, store, Media(config), offlineRetryMs = 50).resume()
        delay(200)
        away.moveTo(disk)
        repeat(200) { if (store.asset("a")!!.asset.state != AssetState.Ready) delay(100) }
        assertEquals(AssetState.Ready to null, store.asset("a")!!.asset.let { it.state to it.error })
    }

    /** As macOS does with an external disk until its owner answers: the file is there, and reading it never ends. */
    @Test fun aDiskThatDoesNotAnswerIsSaidAndTriedAgain() = runBlocking {
        film(disk.resolve("a.mp4"))
        val stuck = dir.resolve("stuck").createDirectories().resolve("on").also { it.writeText("") }
        val ffprobe = dir.resolve("ffprobe").also { it.writeText("#!/bin/bash\n[ -e '$stuck' ] && exec sleep 600\nexec ffprobe \"$@\"\n"); it.toFile().setExecutable(true) }
        val c = config.copy(ffprobe = ffprobe.toString())
        val store = Store(c); val assets = AssetService(c, store, Media(c, probeTimeoutS = 1), offlineRetryMs = 50)
        assets.link(LinkOriginal("${disk.resolve("a.mp4")}", "a"))
        repeat(100) { if (store.asset("a")!!.asset.error == null) delay(50) }
        val waiting = store.asset("a")!!.asset
        assertTrue(waiting.state == AssetState.Processing && "does not answer" in waiting.error!!, "$waiting")
        Files.delete(stuck)
        repeat(200) { if (store.asset("a")!!.asset.state != AssetState.Ready) delay(50) }
        assertEquals(AssetState.Ready to null, store.asset("a")!!.asset.let { it.state to it.error })
    }

    @Test fun theRendererGetsOnlyThePartsTheTimelinePlaysFrameForFrame() = runBlocking {
        val file = film(disk.resolve("long.mp4")); val before = state(file)
        val store = Store(config); val media = Media(config)
        val record = AssetRecord(Asset("long", "long.mp4", app.clapchat.shared.model.MediaKind.Video, file.fileSize(), AssetState.Ready, 12_000_000, 320, 240, true), "mp4")
        Files.createSymbolicLink(store.original(record), file); store.saveAsset(record)
        val tools = ToolsConfig()
        val windows = LinkedWindows(FakeBackend(ByteArray(1)), store, media, VideoTools(tools, Proc(tools), "ffmpeg", "ffprobe"), 0)
        fun request(p: Project) = RenderRequest(p, mapOf("long" to RenderAsset(record.asset, store.original(record), "mp4", linked = true)), 1080, 30, output = dir.resolve("o.mp4"))

        var p = project(record.asset, record.asset)
        val (c1, c2) = TimelineOps.clips(p).map { it.id }
        p = TimelineOps.trimClip(p, c1, 2_700_000, 3_700_000)
        p = TimelineOps.trimClip(p, c2, 9_300_000, 10_300_000)
        p = TimelineOps.setTransition(p, c1, TransitionKind.Crossfade, 1_000_000)
        val cut = windows.cut(request(p))

        assertEquals(2, cut.assets.size)
        assertTrue(cut.assets.values.none { it.linked || it.original.isSymbolicLink() }, "the original itself never reaches it")
        assertTrue(cut.assets.values.all { it.asset.durationUs < 6_000_000 && it.original.parent == store.mediaDir })
        TimelineOps.clips(p).zip(TimelineOps.clips(cut.project)).forEach { (old, new) ->
            assertEquals(old.durationUs, new.durationUs)
            val want = frames(file, old.sourceInUs / 1e6, 5); val got = frames(cut.assets.getValue(new.assetId).original, new.sourceInUs / 1e6, 5)
            want.zip(got).forEach { (a, b) -> assertContentEquals(a, b) }
        }
        fun fades(x: Project) = app.clapchat.shared.model.Crossfades.windows(x).map { Triple(it.startUs, it.cutUs, it.endUs) }
        assertEquals(fades(p), fades(cut.project), "the footage a crossfade plays beyond the cut is there too")

        // Overlapping clips share a part; the parts no longer played go.
        var q = project(record.asset, record.asset)
        TimelineOps.clips(q).map { it.id }.let { (a, b) -> q = TimelineOps.trimClip(TimelineOps.trimClip(q, a, 5_000_000, 6_000_000), b, 5_500_000, 7_000_000) }
        val shared = windows.cut(request(q)).assets.values.single().original
        assertEquals(listOf("long.mp4", shared.name).sorted(), Files.list(store.mediaDir).use { l -> l.map { it.name }.sorted().toList() })
        assertEquals(before, state(file))
    }

    @Test fun mirroringAndCleaningALinkedOriginalMakeOnlyTheClipsPart() = withServer { api, s ->
        val file = film(disk.resolve("a.mp4")); val before = state(file)
        api.linkOriginal(LinkOriginal(file.toString(), "a"))
        var p = project(api.ready("a")); val clip = TimelineOps.clips(p).single().id
        p = api.save(TimelineOps.trimClip(p, clip, 7_000_000, 8_000_000))
        val clean = api.run(ToolRequest(ToolKind.Denoise, clip))
        assertTrue(clean.asset!!.durationUs < 4_000_000, "${clean.asset!!.durationUs}")
        assertEquals(1_000_000, clean.sourceOutUs - clean.sourceInUs)
        val stored = s.store.original(s.store.asset(clean.asset!!.id)!!)
        assertTrue(apart(frames(stored, clean.sourceInUs / 1e6)[0], frames(file, 7.0, 1)[0]) < 1.0)

        val flip = api.run(ToolRequest(ToolKind.FlipH, clip))
        assertTrue(flip.asset!!.durationUs < 4_000_000)
        api.save(TimelineOps.replaceClipMedia(p.copy(assets = p.assets + flip.asset!!), clip, flip.asset!!, flip.sourceInUs + 200_000, flip.sourceOutUs))
        val back = api.run(ToolRequest(ToolKind.FlipH, clip))
        assertEquals(Triple("a", 7_200_000L, 8_000_000L), Triple(back.asset!!.id, back.sourceInUs, back.sourceOutUs))
        assertEquals(before, state(file))
    }

    @Test fun aLightCopyInStepStandsInUntilThePreviewOfTheOriginalIsReady() = runBlocking {
        val c = config.copy(lightCopies = listOf(LightCopyName.parse("VID_*.mp4=LRV_*.lrv")))
        val media = Media(c)
        val original = film(disk.resolve("VID_1.mp4")); val light = film(disk.resolve("LRV_1.lrv")); val late = film(disk.resolve("LRV_2.lrv"), fromS = 0.35)
        assertEquals(light, c.lightCopies.single().beside(original))
        assertEquals(null, c.lightCopies.single().beside(disk.resolve("IMG_1.jpg")))
        assertTrue(media.inStep(original, light, 12.0))
        assertFalse(media.inStep(original, late, 12.0), "a copy that starts 0.35 s later would put every cut in the wrong place")

        val store = Store(c); val assets = AssetService(c, store, media)
        assets.link(LinkOriginal(original.toString(), "a"))
        val versions = LinkedHashSet<Int>()
        repeat(400) { store.asset("a")!!.let { if (it.asset.state == AssetState.Ready) versions += it.proxyVersion }; if (Media.PROXY_VERSION !in versions) delay(25) }
        assertEquals(listOf(AssetService.LIGHT_PROXY, Media.PROXY_VERSION), versions.toList())
    }
}
