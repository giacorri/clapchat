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
        assertTrue(editor.state.value.notice.orEmpty().contains("another editor"))

        editor.undo()
        waitFor("the revert to reach the server") { server.project().name == "mine" }
        assertEquals(3, server.project().revision)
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
                    if (base != project().revision) ex.reply(409, error(ErrorCodes.CONFLICT))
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
