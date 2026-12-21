package app.clapchat.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import app.clapchat.app.ui.Screen
import app.clapchat.app.ui.screenSaver
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ExportJob
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.FilterEffect
import app.clapchat.shared.model.FilterLook
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectJson
import app.clapchat.shared.model.TimelineOps
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The editor across activity recreation, against a small in-process server that keeps revisions like
 * the real one. Each [activity] is what a rotation builds: a new platform and AppModel over the same
 * files on the phone.
 */
class EditorSessionTest {
    private val server = FakeServer()
    private val phoneFiles = HashMap<String, String>()
    private fun activity() = AppModel(FakePlatform(server.url, phoneFiles))

    @AfterTest fun end() {
        EditorSessions.keepOnly(null)
        server.stop()
    }

    private fun project(name: String, revision: Long) = Project(id = "p1", name = name, createdAt = 1, updatedAt = 1, revision = revision)

    private suspend fun waitFor(what: String, ms: Long = 8_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > end) fail("timed out waiting for $what")
            delay(50)
        }
    }

    @Test fun rotationKeepsTheLiveEditorAndRaisesNoOtherEditorNotice() = runBlocking {
        server.store(project("Trip", 0))
        val first = activity()
        val editor = EditorSessions.open(first, server.project())
        editor.edit { it.copy(name = "Trip to the sea") }
        // The phone's copy on disk is behind the live editor, as when a save lands between two writes.
        first.cacheProject(project("Trip", 1))

        // Rotation: the screen is restored in a new activity while the edit is still being saved.
        val second = activity()
        val restored = screenSaver(second).restore("editor:p1") as Screen.Editor
        assertEquals("Trip to the sea", restored.project.name, "the restored screen shows the live copy, not the cached one")
        val again = EditorSessions.open(second, restored.project)
        assertSame(editor, again, "one editor per project, not a second one next to it")

        again.edit { it.copy(name = "Trip to the sea, day 2") }
        waitFor("the edit to reach the server") { server.project().name == "Trip to the sea, day 2" }
        delay(3_000) // a full round of the server check
        assertNull(again.state.value.notice, "no 'Updated by another editor' after a rotation")
        assertEquals("Trip to the sea, day 2", again.project.name)
        assertEquals(again.project.revision, server.project().revision)
    }

    @Test fun theRebuiltScreenKnowsTheMediaAtOnce() = runBlocking {
        val clip = AssetRef("a1", "a.mp4", MediaKind.Video, 1_000_000)
        server.store(TimelineOps.addMedia(project("Trip", 0), listOf(clip)))
        val first = activity()
        EditorSessions.open(first, server.project())
        waitFor("the media state") { first.assets.value["a1"]?.state == AssetState.Ready }

        // The media check runs every 10 s once everything is ready; the preview cannot wait that long.
        delay(2_000)
        val second = activity()
        EditorSessions.open(second, server.project())
        waitFor("the media state in the new activity", ms = 3_000) { second.assets.value["a1"]?.state == AssetState.Ready }
    }

    @Test fun undoNeverPushesAStaleCachedCopyOverANewerRevision() = runBlocking {
        server.store(project("old", 0))
        server.store(server.project().copy(name = "new")) // revision 2 on the server
        val app = activity()
        val editor = EditorSessions.open(app, project("old", 1)) // the phone's cache, one revision behind

        waitFor("the newer revision to be adopted") { editor.project.revision == 2L }
        assertEquals("new", editor.project.name)
        assertFalse(editor.state.value.canUndo, "the stale copy is not an undo step")
        assertNull(editor.state.value.notice)

        editor.undo()
        delay(1_500)
        assertEquals("new", server.project().name)
        assertEquals(2, server.project().revision)
    }

    @Test fun undoStillRevertsAnAgentEditOnAConfirmedCopy() = runBlocking {
        server.store(project("mine", 0))
        val editor = EditorSessions.open(activity(), server.project())
        waitFor("the first server check") { server.reads > 0 }
        delay(200)

        server.store(server.project().copy(name = "agent")) // an agent over MCP
        waitFor("the agent's edit to arrive") { editor.project.name == "agent" }
        assertTrue(editor.state.value.canUndo)
        assertEquals("Renamed", editor.state.value.agent?.label)

        editor.undo()
        waitFor("the revert to reach the server") { server.project().name == "mine" }
        assertEquals(3, server.project().revision)
    }

    // --- agent turns ------------------------------------------------------------------------------

    private val S = 1_000_000L

    /** Three 6 s clips on the server, opened in a confirmed editor that has done its first check. */
    private suspend fun openWithClips(turnGapMs: Long = EditorModel.AGENT_TURN_GAP_MS): EditorModel {
        val refs = listOf("a1", "b1", "c1").map { AssetRef(it, "$it.mp4", MediaKind.Video, 6 * S) }
        var n = 0
        server.store(TimelineOps.addMedia(project("Trip", 0), refs, id = { "clip${++n}" }))
        val editor = if (turnGapMs == EditorModel.AGENT_TURN_GAP_MS) EditorSessions.open(activity(), server.project())
            else EditorModel(activity(), server.project(), turnGapMs).also { extra += it }
        waitFor("the first server check") { server.reads > 0 }
        delay(200)
        return editor
    }
    private val extra = mutableListOf<EditorModel>()
    @AfterTest fun closeExtra() = extra.forEach { it.close() }

    /** An agent over MCP writes [change] on the server, and the open editor receives it. */
    private suspend fun agent(editor: EditorModel, change: (Project) -> Project) {
        val written = change(server.project())
        server.store(written)
        waitFor("the agent's write to arrive") { editor.project.revision == server.project().revision }
    }

    private fun clip(p: Project, id: String) = TimelineOps.clips(p).first { it.id == id }

    @Test fun anAgentTurnInThreeBatchesIsOneUndoStep() = runBlocking {
        val editor = openWithClips()
        val start = editor.project
        assertFalse(editor.state.value.canUndo)
        agent(editor) { TimelineOps.trimClip(it, "clip1", 0, 4 * S) }
        agent(editor) { TimelineOps.trimClip(it, "clip2", 0, 5 * S) }
        agent(editor) { TimelineOps.delete(it, "clip3") }
        assertEquals("Deleted clip · Shortened 2 clips · \u22123 s", editor.state.value.agent?.label)

        editor.undo()
        assertEquals(TimelineOps.clips(start), TimelineOps.clips(editor.project), "one undo takes the whole turn back")
        assertFalse(editor.state.value.canUndo, "the turn was one step, not three")
        waitFor("the revert to reach the server") { TimelineOps.clips(server.project()) == TimelineOps.clips(start) }
    }

    @Test fun aPauseOrALocalEditStartsANewTurn() = runBlocking {
        val editor = openWithClips(turnGapMs = 1_000)
        agent(editor) { TimelineOps.setSpeed(it, "clip1", 2.0) }
        delay(1_500) // longer than the gap: the agent's next write is another turn
        agent(editor) { TimelineOps.setSpeed(it, "clip2", 2.0) }
        assertEquals("Speed 2\u00d7", editor.state.value.agent?.label, "the chip tells the new turn only")
        editor.undo()
        assertEquals(2.0, clip(editor.project, "clip1").speed, "only the second turn went back")
        assertEquals(1.0, clip(editor.project, "clip2").speed)
        assertTrue(editor.state.value.canUndo)
        editor.undo()
        assertEquals(1.0, clip(editor.project, "clip1").speed)
    }

    @Test fun undoTurnAfterALocalEditKeepsTheLocalEdit() = runBlocking {
        val editor = openWithClips()
        agent(editor) { TimelineOps.delete(it, "clip3") }
        editor.edit { TimelineOps.setVolume(it, "clip1", 0.3) }
        editor.undoAgentTurn()
        assertEquals(listOf("clip1", "clip2", "clip3"), TimelineOps.clips(editor.project).map { it.id }, "the agent's delete is back")
        assertEquals(0.3, clip(editor.project, "clip1").volume, "the user's later edit stays")
        assertNull(editor.state.value.agent)
        waitFor("the result to reach the server") { TimelineOps.clips(server.project()).size == 3 && clip(server.project(), "clip1").volume == 0.3 }
    }

    @Test fun aConflictingSaveKeepsBothSidesAndTheUsersSameField() = runBlocking {
        val editor = openWithClips()
        // The user changes clip2's speed; before the save leaves, the agent writes clip2's speed and trims clip3.
        editor.edit { TimelineOps.setSpeed(it, "clip2", 0.5) }
        server.store(TimelineOps.trimClip(TimelineOps.setSpeed(server.project(), "clip2", 2.0), "clip3", 0, 2 * S))
        waitFor("the merged project to be saved") {
            val p = server.project()
            clip(p, "clip2").speed == 0.5 && clip(p, "clip3").sourceOutUs == 2 * S
        }
        assertEquals(0.5, clip(editor.project, "clip2").speed, "the user's value on the same field wins")
        assertEquals(2 * S, clip(editor.project, "clip3").sourceOutUs, "the agent's other change is kept")
        assertTrue(editor.state.value.agent?.keptYours == true)
        // Undo takes the agent's part back and leaves the user's edit.
        editor.undo()
        assertEquals(0.5, clip(editor.project, "clip2").speed)
        assertEquals(6 * S, clip(editor.project, "clip3").sourceOutUs)
    }

    @Test fun CC_AI_11_anAgentsPointEditMergesWithEditsNotSavedYet() = runBlocking {
        val editor = openWithClips()
        editor.edit { TimelineOps.addText(it, "Hello", 0) }
        // Before that save leaves, the agent replaces a clip's media and shortens another over MCP.
        val media = AssetRef("n1", "n1.mp4", MediaKind.Video, 6 * S)
        server.store(TimelineOps.setClipLength(TimelineOps.swapClipMedia(server.project(), "clip2", media), "clip3", 2 * S))
        waitFor("both sides on the server") {
            val p = server.project()
            TimelineOps.textItems(p).size == 1 && clip(p, "clip2").assetId == "n1" && clip(p, "clip3").durationUs == 2 * S
        }
        assertEquals("n1", clip(editor.project, "clip2").assetId)
        assertTrue(editor.state.value.agent != null, "the app says what the agent did")
        editor.undo()
        assertEquals("b1", clip(editor.project, "clip2").assetId, "one undo takes the agent's part back")
        assertEquals("Hello", TimelineOps.textItems(editor.project).single().text, "and leaves the user's")
    }

    @Test fun cancellingAPanelKeepsWhatTheAgentDidMeanwhile() = runBlocking {
        val editor = openWithClips()
        editor.beginPanel()
        editor.edit("speed") { TimelineOps.setSpeed(it, "clip1", 3.0) } // the Speed panel's slider
        waitFor("the slider's value to be saved") { clip(server.project(), "clip1").speed == 3.0 }
        agent(editor) { TimelineOps.setEffect(TimelineOps.setVolume(it, "clip1", 0.4), "clip2", FilterEffect(FilterLook.Warm)) }

        editor.cancelPanel()
        val p = editor.project
        assertEquals(1.0, clip(p, "clip1").speed, "the panel's own change goes back")
        assertEquals(0.4, clip(p, "clip1").volume, "the agent's change on the same clip stays")
        assertEquals(FilterLook.Warm, clip(p, "clip2").effects.filterIsInstance<FilterEffect>().firstOrNull()?.look, "and on another clip")
    }

    @Test fun cancelStopsTheExportOnTheServer() = runBlocking {
        val clip = AssetRef("a1", "a.mp4", MediaKind.Video, 1_000_000)
        server.store(TimelineOps.addMedia(project("Trip", 0), listOf(clip)))
        val editor = EditorSessions.open(activity(), server.project())
        editor.startExport()
        waitFor("the server export") { editor.export.value is ExportUi.Server }

        editor.cancelExport()
        assertEquals(ExportUi.Idle, editor.export.value)
        waitFor("the cancel to reach the server") { server.cancelled.isNotEmpty() }
        assertEquals(listOf("e1"), server.cancelled)
    }
}

/** Projects with revisions and conflicts like the real server, plus an export that renders until cancelled. */
private class FakeServer {
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url = "http://127.0.0.1:${http.address.port}"
    @Volatile private var stored: Project? = null
    @Volatile var reads = 0
    val cancelled = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val job = ExportJob("e1", "p1", 1, ExportState.Rendering, 0.3, createdAt = 1)

    fun project(): Project = stored!!

    /** Writes like an accepted save: the next revision. */
    @Synchronized fun store(p: Project) { stored = p.copy(revision = (stored?.revision ?: 0) + 1) }

    init {
        http.createContext("/") { ex ->
            val path = ex.requestURI.path
            when {
                path == ApiPaths.project("p1") && ex.requestMethod == "GET" -> { reads++; ex.reply(200, ProjectJson.encode(project())) }
                path == ApiPaths.project("p1") && ex.requestMethod == "PUT" -> synchronized(this) {
                    val incoming = ProjectJson.decode(ex.requestBody.readBytes().decodeToString())
                    val base = ex.requestHeaders.getFirst(ApiPaths.BASE_REVISION).toLong()
                    val stale = base != project().revision
                    // The real server merges a stale write itself unless the client asks for the conflict.
                    if (stale && ex.requestHeaders.getFirst(ApiPaths.ON_CONFLICT) != ApiPaths.REJECT) ex.reply(500, error("the app must merge on its side"))
                    else if (stale) ex.reply(409, error(ErrorCodes.CONFLICT))
                    else { store(incoming); ex.reply(200, ProjectJson.encode(project())) }
                }
                path == ApiPaths.asset("a1") -> ex.reply(200, ProjectJson.json.encodeToString(Asset.serializer(), Asset("a1", "a.mp4", MediaKind.Video, 10, AssetState.Ready)))
                path == ApiPaths.projectExports("p1") -> ex.reply(202, ProjectJson.json.encodeToString(ExportJob.serializer(), job))
                path == ApiPaths.export("e1") && ex.requestMethod == "DELETE" -> {
                    cancelled += "e1"
                    ex.reply(200, ProjectJson.json.encodeToString(ExportJob.serializer(), job.copy(state = ExportState.Failed)))
                }
                path == ApiPaths.export("e1") -> ex.reply(200, ProjectJson.json.encodeToString(ExportJob.serializer(), job))
                else -> ex.reply(404, error(ErrorCodes.NOT_FOUND))
            }
        }
        http.start()
    }

    fun stop() = http.stop(0)

    private fun error(code: String) = ProjectJson.json.encodeToString(ApiError.serializer(), ApiError(code, code))

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.encodeToByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}

/** The phone, paired with [url]; [files] outlive the activity like the app's private storage. */
private class FakePlatform(url: String, private val files: MutableMap<String, String>) : Platform {
    override val settings: StateFlow<ServerSettings> = MutableStateFlow(ServerSettings(listOf(url), "token", url))
    override fun saveSettings(s: ServerSettings) {}
    override fun client(s: ServerSettings) = ClapchatClient(s.url, s.token) { cfg -> HttpClient(OkHttp) { cfg(this) } }
    override val appVersion = "test"
    override suspend fun reachable(url: String) = true
    override fun onNetworkChange(onChange: () -> Unit) {}
    override fun readFile(name: String) = synchronized(files) { files[name] }
    override fun writeFile(name: String, text: String) = synchronized(files) { files[name] = text }
    override fun deleteFile(name: String) { synchronized(files) { files.remove(name) } }
    override fun pickMedia(kinds: Set<MediaKind>, onPicked: (List<LocalMedia>) -> Unit) = error("not in tests")
    override fun scanQr(onResult: (ScanResult) -> Unit) = error("not in tests")
    override fun openAppSettings() = error("not in tests")
    override fun upload(settings: ServerSettings, assetId: String, media: LocalMedia) = error("not in tests")
    override val uploads: StateFlow<Map<String, UploadProgress>> = MutableStateFlow(emptyMap())
    override suspend fun saveExportToGallery(client: ClapchatClient, exportId: String, fileName: String, progress: (Float) -> Unit) = error("not in tests")
    override fun openVideo(uri: String) = error("not in tests")
    override suspend fun localThumbnail(uri: String): ImageBitmap? = null
    override suspend fun decodeImage(bytes: ByteArray): ImageBitmap? = null
    override fun createPlayer(): PreviewPlayer = error("not in tests")
}
