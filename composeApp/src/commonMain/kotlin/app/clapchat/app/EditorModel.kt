package app.clapchat.app

import app.clapchat.shared.api.ApiException
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ExportJob
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.api.ExportPreset
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.api.ToolJob
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolState
import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.Transform
import app.clapchat.shared.model.History
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class SaveState { Saved, Saving, Offline }

sealed interface ExportUi {
    data object Idle : ExportUi
    data class Waiting(val message: String) : ExportUi
    data class Server(val job: ExportJob) : ExportUi
    data class Downloading(val fraction: Float) : ExportUi
    data class Saved(val uri: String, val warnings: List<String>) : ExportUi
    data class Failed(val message: String) : ExportUi
}

data class EditorState(
    val project: Project,
    val selectedId: String? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val save: SaveState = SaveState.Saved,
    /** One-line notices, e.g. "Updated by an agent". */
    val notice: String? = null,
    /** A server tool at work (captions, slow motion…); one at a time. */
    val tool: ToolUi? = null,
)

data class ToolUi(val kind: ToolKind, val progress: Double, val message: String)

/**
 * The editor's logic, free of UI: every edit goes through [edit] so it is undoable, saved locally at
 * once and to the server shortly after. Changes made on the server (by an agent over MCP) are pulled in
 * as undoable steps.
 */
class EditorModel(private val app: AppModel, initial: Project) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val history = History()
    private val _state = MutableStateFlow(EditorState(initial))
    val state: StateFlow<EditorState> = _state
    private val _export = MutableStateFlow<ExportUi>(ExportUi.Idle)
    val export: StateFlow<ExportUi> = _export

    private var saveJob: Job? = null
    private var dirty = false

    val project: Project get() = _state.value.project

    init {
        scope.launch { pollServer() }
        scope.launch { pollAssets() }
        if (initial.revision == 0L) scheduleSave(0)
    }

    fun close() {
        if (dirty) runCatching { app.cacheProject(project) }
        saveNow()
        scope.launch { delay(5_000); scope.cancel() }
    }

    // --- editing -------------------------------------------------------------------------------

    fun edit(coalesceKey: String? = null, change: (Project) -> Project) {
        val before = project
        val after = change(before)
        if (after == before) return
        history.record(before, coalesceKey)
        set(after)
    }

    /**
     * Moves or zooms a clip or overlay from the preview. With keyframes on a property the change
     * becomes a keyframe at the playhead, as in a good mobile video editor; without, it changes the item's transform.
     */
    fun editTransform(itemId: String, localUs: Long, change: (Transform) -> Transform) = edit("xf:$itemId") { pr ->
        val item = TimelineOps.item(pr, itemId)
        val (base, keys) = when (item) {
            is Clip -> item.transform to item.keyframes
            is OverlayItem -> item.transform to item.keyframes
            else -> return@edit pr
        }
        val now = TimelineOps.transformAt(base, keys, localUs)
        val next = change(now)
        val animated = keys.map { it.property }.toSet()
        var out = TimelineOps.setTransform(pr, itemId) { t ->
            t.copy(
                x = if (AnimatedProperty.X in animated) t.x else next.x,
                y = if (AnimatedProperty.Y in animated) t.y else next.y,
                scale = if (AnimatedProperty.Scale in animated) t.scale else next.scale,
            )
        }
        if (AnimatedProperty.X in animated) out = TimelineOps.setKeyframe(out, itemId, AnimatedProperty.X, localUs, next.x)
        if (AnimatedProperty.Y in animated) out = TimelineOps.setKeyframe(out, itemId, AnimatedProperty.Y, localUs, next.y)
        if (AnimatedProperty.Scale in animated) out = TimelineOps.setKeyframe(out, itemId, AnimatedProperty.Scale, localUs, next.scale.coerceIn(0.05, 16.0))
        out
    }

    /** Adds a keyframe of position, zoom and opacity at the playhead, or removes the one there. */
    fun toggleKeyframe(itemId: String, localUs: Long) = edit { pr ->
        val item = TimelineOps.item(pr, itemId)
        val (base, keys) = when (item) {
            is Clip -> item.transform to item.keyframes
            is OverlayItem -> item.transform to item.keyframes
            is TextItem -> item.transform to item.keyframes
            else -> return@edit pr
        }
        val existing = keys.any { k -> k.keyframes.any { kotlin.math.abs(it.atUs - localUs) < TimelineOps.KEYFRAME_SNAP_US } }
        if (existing) return@edit TimelineOps.removeKeyframesAt(pr, itemId, localUs)
        val t = TimelineOps.transformAt(base, keys, localUs)
        var out = pr
        listOf(AnimatedProperty.X to t.x, AnimatedProperty.Y to t.y, AnimatedProperty.Scale to t.scale, AnimatedProperty.Opacity to t.opacity).forEach { (prop, v) ->
            out = TimelineOps.setKeyframe(out, itemId, prop, localUs, v)
        }
        out
    }

    /** Ends a continuous gesture so the next edit is its own undo step. */
    fun endGesture() = history.seal()

    fun undo() { history.undo(project)?.let(::set) }
    fun redo() { history.redo(project)?.let(::set) }

    fun select(id: String?) = _state.update { it.copy(selectedId = id) }

    fun clearNotice() = _state.update { it.copy(notice = null) }

    private fun set(p: Project) {
        val sel = _state.value.selectedId?.takeIf { id -> p.tracks.any { t -> t.items.any { it.id == id } } }
        _state.update { it.copy(project = p, selectedId = sel, canUndo = history.canUndo, canRedo = history.canRedo) }
        dirty = true
        app.cacheProject(p)
        scheduleSave()
    }

    /** Adds picked media to the timeline at once and starts their uploads in the background. */
    fun addMedia(media: List<LocalMedia>, afterClipId: String?) {
        val settings = app.settings.value
        val refs = media.map { m ->
            val id = newId()
            scope.launch { app.rememberLocal(id, m.uri) }
            app.platform.upload(settings, id, m)
            AssetRef(id, m.name, m.kind, m.durationUs, m.width, m.height, m.hasAudio)
        }
        edit { TimelineOps.addMedia(it, refs, afterClipId) }
    }

    /** Adds picked media as an overlay at [atUs]; it uploads like any clip. */
    fun addOverlay(m: LocalMedia, atUs: Long) {
        val id = newId()
        scope.launch { app.rememberLocal(id, m.uri) }
        app.platform.upload(app.settings.value, id, m)
        val ref = AssetRef(id, m.name, m.kind, m.durationUs, m.width, m.height, m.hasAudio)
        edit { TimelineOps.addOverlay(it, ref, atUs) }
        TimelineOps.overlays(project).lastOrNull()?.let { select(it.id) }
    }

    // --- saving and syncing --------------------------------------------------------------------

    private fun scheduleSave(delayMs: Long = 700) {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(delayMs)
            saveNow()
        }
    }

    private fun saveNow() {
        val c = app.client() ?: return
        val toSave = project
        _state.update { it.copy(save = SaveState.Saving) }
        scope.launch {
            try {
                val saved = c.save(toSave)
                // Keep edits made while the request was in flight; adopt only the new revision.
                _state.update { s ->
                    val p = if (s.project == toSave) saved else s.project.copy(revision = saved.revision)
                    s.copy(project = p, save = SaveState.Saved)
                }
                if (project == saved) dirty = false else scheduleSave(200)
                app.cacheProject(project)
            } catch (e: ApiException) {
                if (e.error.code == ErrorCodes.CONFLICT) adoptServer(c.project(toSave.id), "Updated from the server")
                else _state.update { it.copy(save = SaveState.Offline) }
            } catch (e: Exception) {
                _state.update { it.copy(save = SaveState.Offline) }
                // Probably the network changed: find the address that answers now and retry soon.
                app.connectionLost()
                scheduleSave(3_000)
            }
        }
    }

    private fun adoptServer(server: Project, notice: String) {
        history.record(project)
        _state.update { it.copy(project = server, canUndo = history.canUndo, canRedo = history.canRedo, save = SaveState.Saved, notice = notice) }
        dirty = false
        app.cacheProject(server)
    }

    /** Picks up edits made elsewhere (an agent over MCP) when nothing local is pending. */
    private suspend fun pollServer() {
        while (scope.isActive) {
            delay(2_500)
            val c = app.client() ?: continue
            if (dirty || saveJob?.isActive == true) continue
            val server = runCatching { c.project(project.id) }.getOrNull() ?: continue
            if (server.revision > project.revision && !dirty) adoptServer(server, "Updated by another editor. Undo to revert.")
        }
    }

    private suspend fun pollAssets() {
        while (scope.isActive) {
            val ids = project.assets.map { it.id }
            val pending = ids.filter { app.assets.value[it]?.state != AssetState.Ready && app.assets.value[it]?.state != AssetState.Failed }
            if (pending.isNotEmpty()) app.refreshAssets(pending)
            delay(if (pending.isEmpty()) 10_000 else 1_500)
        }
    }

    // --- export -------------------------------------------------------------------------------

    /** The preset the next export uses; Social unless the user picks another. */
    var exportRequest: ExportRequest = ExportPreset.Social.request

    fun startExport() {
        val c = app.client() ?: return
        if (_export.value is ExportUi.Server || _export.value is ExportUi.Downloading || _export.value is ExportUi.Waiting) return
        exportJob = scope.launch {
            try {
                if (TimelineOps.clips(project).isEmpty()) { _export.value = ExportUi.Failed("Add a clip before exporting."); return@launch }
                // Wait for local edits to reach the server and for uploads to finish.
                while (true) {
                    if (dirty) { _export.value = ExportUi.Waiting("Saving your changes"); saveNow(); delay(800); continue }
                    val uploads = app.platform.uploads.value
                    val pendingUploads = project.assets.count { a -> uploads[a.id]?.let { !it.done && !it.failed } == true }
                    if (pendingUploads > 0) { _export.value = ExportUi.Waiting("Uploading $pendingUploads clip(s)"); delay(1000); continue }
                    break
                }
                var job = startWhenReady(c)
                _export.value = ExportUi.Server(job)
                while (job.state != ExportState.Done && job.state != ExportState.Failed) {
                    delay(1000)
                    job = runCatching { c.export(job.id) }.getOrElse { job }
                    _export.value = ExportUi.Server(job)
                }
                if (job.state == ExportState.Failed) { _export.value = ExportUi.Failed(job.error?.message ?: "The export failed."); return@launch }
                _export.value = ExportUi.Downloading(0f)
                val uri = app.platform.saveExportToGallery(c, job.id, job.fileName ?: "clapchat.mp4") { f -> if (isActive) _export.value = ExportUi.Downloading(f) }
                _export.value = ExportUi.Saved(uri, job.warnings)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _export.value = ExportUi.Failed(e.plain())
            }
        }
    }

    private suspend fun startWhenReady(c: app.clapchat.shared.api.ClapchatClient): ExportJob {
        while (true) {
            try {
                return c.startExport(project.id, exportRequest)
            } catch (e: ApiException) {
                if (e.error.code != ErrorCodes.ASSETS_NOT_READY) throw e
                _export.value = ExportUi.Waiting("The server is preparing your clips")
                delay(1500)
            }
        }
    }

    /**
     * Runs a server tool and turns its result into one undoable edit. The server works on its copy
     * of the project, so local edits are saved and uploads finished first.
     */
    fun runTool(req: ToolRequest) {
        val c = app.client() ?: return
        if (_state.value.tool != null) return
        scope.launch {
            fun show(progress: Double, message: String) = _state.update { it.copy(tool = ToolUi(req.tool, progress, message)) }
            try {
                while (true) {
                    if (dirty) { show(0.0, "Saving your changes"); saveNow(); delay(600); continue }
                    val uploads = app.platform.uploads.value
                    val pending = project.assets.count { a -> uploads[a.id]?.let { !it.done && !it.failed } == true }
                    if (pending > 0) { show(0.0, "Uploading $pending clip(s)"); delay(1000); continue }
                    break
                }
                var job = startToolWhenReady(c, req) { show(0.0, it) }
                while (job.state != ToolState.Done && job.state != ToolState.Failed) {
                    show(job.progress, job.message.ifBlank { "Working" })
                    delay(1000)
                    job = runCatching { c.tool(job.id) }.getOrElse { job }
                }
                val result = job.result
                if (job.state == ToolState.Failed || result == null) {
                    _state.update { it.copy(notice = job.error?.message ?: "The tool failed.") }
                    return@launch
                }
                history.seal()
                edit { TimelineOps.applyTool(it, req, result) }
                history.seal()
                if (result.summary.isNotBlank()) _state.update { it.copy(notice = result.summary) }
            } catch (e: Exception) {
                _state.update { it.copy(notice = e.plain()) }
            } finally {
                _state.update { it.copy(tool = null) }
            }
        }
    }

    private suspend fun startToolWhenReady(c: app.clapchat.shared.api.ClapchatClient, req: ToolRequest, waiting: (String) -> Unit): ToolJob {
        while (true) {
            try {
                return c.startTool(project.id, req)
            } catch (e: ApiException) {
                if (e.error.code != ErrorCodes.ASSETS_NOT_READY) throw e
                waiting("The server is preparing your clips")
                delay(1500)
            }
        }
    }

    private var exportJob: Job? = null

    /**
     * Stops following the export and drops a half-saved file. The server has no cancel yet: its
     * render runs to the end and the result is simply never fetched.
     */
    fun cancelExport() {
        exportJob?.cancel()
        exportJob = null
        _export.value = ExportUi.Idle
    }

    fun dismissExport() {
        if (_export.value is ExportUi.Saved || _export.value is ExportUi.Failed) _export.value = ExportUi.Idle
    }

    /** True when a clip's media can be previewed: a proxy on the server or the file on this phone. */
    fun mediaKind(assetId: String): MediaKind? = TimelineOps.asset(project, assetId)?.kind
}
