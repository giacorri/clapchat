package app.clapchat.app

import app.clapchat.shared.model.StickerItem
import app.clapchat.shared.api.ApiException
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ExportJob
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.api.ExportPreset
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.api.ServerInfo
import app.clapchat.shared.api.ToolJob
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolState
import app.clapchat.shared.api.LibraryItem
import app.clapchat.shared.api.LibraryKind
import app.clapchat.shared.api.LinkOriginal
import app.clapchat.shared.api.ServerVideo
import app.clapchat.shared.model.AnimatedProperty
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.clapchat.shared.model.Keep
import app.clapchat.shared.model.PictureFix
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.Easing
import app.clapchat.shared.model.ExportQuality
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.AudioRole
import app.clapchat.shared.model.Transform
import app.clapchat.shared.model.History
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectDiff
import app.clapchat.shared.model.ProjectMerge
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.TimeMark
import kotlin.time.TimeSource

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
    /** A tool that takes long, held until the person says to start it. */
    val ask: ToolAsk? = null,
    /** What the last turn of an agent (or another editor) changed, until shown long enough or undone. */
    val agent: AgentChip? = null,
)

/**
 * The calm summary of one agent turn, e.g. "Shortened 47 clips · −22 s". [keptYours] says a change of
 * the user's won over the agent's on the same field.
 */
data class AgentChip(val turn: Int, val label: String, val keptYours: Boolean = false)

/**
 * One agent batch for the screen to replay (docs/AGENT-VISUALS.md §2.3-2.4): from the project the screen
 * displayed ([before]) to the one the model already holds ([after]). [seq] grows with every request;
 * [fromChat] marks a replay asked for again (no haptics, no playhead change).
 */
data class AgentReplay(val seq: Int, val turn: Int, val before: Project, val after: Project, val fromChat: Boolean = false)

/** [request] would take about [seconds] on the server. */
data class ToolAsk(val request: ToolRequest, val seconds: Long)

data class ToolUi(val kind: ToolKind, val progress: Double, val message: String, val itemId: String? = null, val fix: app.clapchat.shared.model.PictureFix? = null)

/**
 * The editor that is open, kept for the whole process rather than one activity. Rotation and other
 * configuration changes rebuild the activity, its [AppModel] and the screen; reopening the editor from
 * the phone's cached copy then ran a second editor on the project next to the first one, still saving,
 * and the new one took the first one's save for another editor's change. The screen asks here instead
 * and gets the same live editor back.
 */
object EditorSessions {
    private var current: EditorModel? = null

    /** The live editor of [initial]'s project, rebound to [app]; a new one if that project is not open. */
    fun open(app: AppModel, initial: Project): EditorModel {
        current?.takeIf { it.project.id == initial.id }?.let { it.attach(app); return it }
        current?.close()
        return EditorModel(app, initial).also { current = it }
    }

    /** The project as the open editor holds it, newer than any cached copy. */
    fun live(id: String): Project? = current?.project?.takeIf { it.id == id }

    /** Closes the open editor unless it edits [projectId]: called when the screen changes. */
    fun keepOnly(projectId: String?) {
        if (current?.project?.id == projectId) return
        current?.close()
        current = null
    }
}

/**
 * The editor's logic, free of UI: every edit goes through [edit] so it is undoable, saved locally at
 * once and to the server shortly after. Changes made on the server (by an agent over MCP) are pulled in
 * as undoable steps.
 */
class EditorModel(
    app: AppModel,
    initial: Project,
    /** Server writes closer than this to each other are one agent turn, until the server says where turns end. */
    private val turnGapMs: Long = AGENT_TURN_GAP_MS,
) {
    companion object {
        /** A tool expected to take longer than this many seconds says so and waits for a yes. */
        const val ASK_FROM_S = 30L
        /** The gap that closes a turn of an outside MCP client in docs/AGENT-VISUALS.md §1.6. */
        const val AGENT_TURN_GAP_MS = 8_000L
        /** Turns whose snapshots stay in memory for Replay (§2.4). */
        const val KEPT_TURNS = 20
        private const val TURN_NOT_KEPT = "This turn is too old to replay."
    }

    /** Rebound by [EditorSessions] when the activity is recreated. */
    private var app: AppModel = app
    private val scope = CoroutineScope(SupervisorJob() + app.dispatcher)
    private val history = History()
    private val _state = MutableStateFlow(EditorState(initial))
    val state: StateFlow<EditorState> = _state
    private val _export = MutableStateFlow<ExportUi>(ExportUi.Idle)
    val export: StateFlow<ExportUi> = _export

    private var saveJob: Job? = null
    /** One save at a time: two in flight with the same revision would conflict with each other. */
    private val saveLock = Mutex()
    private var dirty = initial.revision == 0L

    /**
     * True once this copy is known to descend from the server's latest revision: read from or accepted
     * by the server, or a project the server does not have yet. A copy from the phone's cache is not,
     * until checked. Replacing an unconfirmed copy with a newer server one must not be undoable: Undo
     * would push the stale copy back over the newer revision.
     */
    private var confirmed = initial.revision == 0L

    /** The last copy known to equal the server's: what both sides share in a three-way merge. */
    private var base: Project? = null

    /**
     * The agent turn being received. Until the server sends turn ids, a turn is a burst of server
     * writes with no local edit in between and gaps under [turnGapMs]; the whole burst is one undo step.
     */
    private class Turn(val id: Int, val before: Project, var after: Project, var lastAt: TimeMark, var keptYours: Boolean)
    private var turn: Turn? = null
    private var turnCount = 0
    /** A local edit, undo or redo since the turn: the history's last step is no longer the turn. */
    private var editedSinceTurn = false

    private val _replays = MutableStateFlow<AgentReplay?>(null)
    /** The latest agent batch to replay; the screen plays it over the state, which is never late (§2.4). */
    val replays: StateFlow<AgentReplay?> = _replays
    private var replaySeq = 0
    private fun nextSeq() = synchronized(snapshotLock) { ++replaySeq }
    /**
     * The last [KEPT_TURNS] turns' snapshots for [replay]: the project before and after, and the server
     * revisions the turn brought in, `(fromRevision, toRevision]`, to find a chat turn's edits among them.
     */
    private class TurnSnapshot(val before: Project, val after: Project, val fromRevision: Long, val toRevision: Long)
    private val turnSnapshots = LinkedHashMap<Int, TurnSnapshot>()
    private val snapshotLock = SynchronizedObject()

    /** An open tool panel: the project when it opened, and that project with only the panel's own edits. */
    private var panelStart: Project? = null
    private var panelOwn: Project? = null

    val project: Project get() = _state.value.project

    init {
        scope.launch { pollServer() }
        scope.launch { pollAssets() }
        if (initial.revision == 0L) scheduleSave(0)
    }

    internal fun attach(app: AppModel) {
        this.app = app
        // The new AppModel knows no media yet: without this the preview stays black until the next check.
        scope.launch { app.refreshAssets(project.assets.map { it.id }) }
    }

    /** The screen went away, maybe only for a rotation: keep the latest edits safe, keep running. */
    fun flush() {
        if (!dirty) return
        runCatching { app.cacheProject(project) }
        saveNow()
    }

    /** The user left the editor: save what is pending, then stop. */
    fun close() {
        flush()
        scope.launch { delay(5_000); scope.cancel() }
    }

    // --- editing -------------------------------------------------------------------------------

    fun edit(coalesceKey: String? = null, change: (Project) -> Project) {
        val before = project
        val after = change(before)
        if (after == before) return
        history.record(before, coalesceKey)
        editedSinceTurn = true
        panelOwn = panelOwn?.let(change)
        set(after)
    }

    /**
     * Moves, zooms or turns a visual item from the preview at item-local [localUs]: with diamonds the change
     * keys the look there ([TimelineOps.transformAt]), without it changes the item's transform.
     */
    fun editTransform(itemId: String, localUs: Long, change: (Transform) -> Transform) = edit("xf:$itemId") { pr ->
        TimelineOps.transformAt(pr, itemId, localUs, change)
    }

    /** The curve a new diamond leaves with: the last one the user picked, as a good editor remembers it. */
    private val _keyframeEasing = MutableStateFlow(Easing.EaseInOut)
    val keyframeEasing: StateFlow<Easing> = _keyframeEasing

    /** The look copied from a diamond, ready to paste on another; null until one is copied. */
    private val _copiedKeyframe = MutableStateFlow<Map<AnimatedProperty, Double>?>(null)
    val copiedKeyframe: StateFlow<Map<AnimatedProperty, Double>?> = _copiedKeyframe

    /** The diamond button: removes the diamond at item-local [localUs], or keys the whole look there. */
    fun toggleKeyframe(itemId: String, localUs: Long) = edit { pr -> TimelineOps.toggleKeyframe(pr, itemId, localUs, _keyframeEasing.value) }

    /** Sets the curve leaving the diamond at item-local [localUs] (none: only for diamonds still to come). */
    fun setKeyframeEasing(itemId: String, localUs: Long?, easing: Easing) {
        _keyframeEasing.value = easing
        if (localUs != null) edit { pr -> TimelineOps.setEasingAt(pr, itemId, localUs, easing) }
    }

    fun copyKeyframe(itemId: String, localUs: Long) {
        val (base, keys) = TimelineOps.look(TimelineOps.item(project, itemId)) ?: return
        _copiedKeyframe.value = TimelineOps.valuesAt(base, keys, localUs)
    }

    fun pasteKeyframe(itemId: String, localUs: Long) {
        val values = _copiedKeyframe.value ?: return
        edit { pr -> TimelineOps.pasteKeyframe(pr, itemId, localUs, values, _keyframeEasing.value) }
    }

    fun slowZoom(itemId: String) = edit { pr -> TimelineOps.slowZoom(pr, itemId) }

    fun clearKeyframes(itemId: String) = edit { pr -> TimelineOps.clearKeyframes(pr, itemId) }

    /** Ends a continuous gesture so the next edit is its own undo step. */
    fun endGesture() = history.seal()

    fun undo() { history.undo(project)?.let { editedSinceTurn = true; set(it) } }
    fun redo() { history.redo(project)?.let { editedSinceTurn = true; set(it) } }

    /**
     * Takes the last agent turn back. Right after it this is a plain undo; after local edits it puts
     * back only what the turn changed, so the user's later edits stay (one undo step of its own).
     */
    fun undoAgentTurn() {
        val t = turn ?: return
        turn = null
        _state.update { it.copy(agent = null) }
        if (!editedSinceTurn) { undo(); return }
        edit { cur -> ProjectMerge.merge(base = t.after, mine = cur, theirs = t.before).project.copy(revision = cur.revision, updatedAt = cur.updatedAt) }
    }

    /**
     * Plays an agent turn again on the timeline, from its own two snapshots (the chat's Replay goes
     * through [replayChatTurn]). [turnId] is [AgentChip.turn] of that turn (null: the latest). The project is not touched;
     * if it changed since, the replay ends on the current state. False when the turn is no longer
     * kept (only the last [KEPT_TURNS] are).
     */
    fun replay(turnId: Int? = null): Boolean {
        val (id, snap) = synchronized(snapshotLock) {
            val id = turnId ?: turnSnapshots.keys.lastOrNull() ?: return false
            id to (turnSnapshots[id] ?: return false)
        }
        _replays.value = AgentReplay(nextSeq(), id, snap.before, snap.after, fromChat = true)
        return true
    }

    /**
     * The chat's Replay: plays again what the server's agent turn [chatTurnId] (`ChatLine.turnId`) wrote.
     * The server's change log names the revisions that turn made; the editor replays, from the first
     * kept turn that brought one of them in to the last, before to after. A turn the editor no longer
     * keeps (or never saw) says so in a notice.
     */
    fun replayChatTurn(chatTurnId: String) {
        val oldest = synchronized(snapshotLock) { turnSnapshots.values.minOfOrNull { it.fromRevision } }
        if (oldest == null) { _state.update { it.copy(notice = TURN_NOT_KEPT) }; return }
        val c = app.client() ?: return
        scope.launch {
            val revisions = try {
                c.changes(project.id, oldest).entries.filter { it.turnId == chatTurnId }.map { it.revision }.toSet()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(notice = e.plain()) }; return@launch
            }
            val hit = synchronized(snapshotLock) {
                turnSnapshots.entries.filter { (_, s) -> revisions.any { it > s.fromRevision && it <= s.toRevision } }
            }
            if (hit.isEmpty()) { _state.update { it.copy(notice = TURN_NOT_KEPT) }; return@launch }
            _replays.value = AgentReplay(nextSeq(), hit.last().key, hit.first().value.before, hit.last().value.after, fromChat = true)
        }
    }

    /** The chip has been shown long enough; [chip] guards against hiding a newer one. */
    fun clearAgent(chip: AgentChip) = _state.update { if (it.agent == chip) it.copy(agent = null) else it }

    // --- tool panels -----------------------------------------------------------------------------

    fun beginPanel() { panelStart = project; panelOwn = project }

    fun endPanel() { panelStart = null; panelOwn = null }

    /**
     * Cancelling a panel puts back only what the panel changed: an agent edit that arrived while it was
     * open stays (docs/AGENT-VISUALS.md §4.4).
     */
    fun cancelPanel() {
        val start = panelStart ?: return
        val own = panelOwn ?: start
        endPanel()
        edit { cur -> ProjectMerge.merge(base = own, mine = cur, theirs = start).project.copy(revision = cur.revision, updatedAt = cur.updatedAt) }
    }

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

    /**
     * Adds a voice-over take at [atUs] as one undoable step; it uploads like any picked file and plays from the
     * phone until the server has it. Returns the take's asset id.
     */
    fun addVoiceTake(take: VoiceTake, atUs: Long): String {
        val id = newId()
        val n = TimelineOps.sounds(project).count { it.role == AudioRole.Voice } + 1
        val media = LocalMedia(take.uri, "Voice $n.m4a", take.mimeType, take.sizeBytes, MediaKind.Audio, take.durationUs, 0, 0, true)
        scope.launch { app.rememberLocal(id, take.uri) }
        app.platform.upload(app.settings.value, id, media)
        history.seal()
        edit { TimelineOps.addVoice(it, AssetRef(id, media.name, MediaKind.Audio, take.durationUs, hasAudio = true), atUs) }
        history.seal()
        return id
    }

    /** A song or sound from the phone at [atUs] on the first free sound row; it uploads like any picked file. */
    fun addAudioFile(m: LocalMedia, atUs: Long, role: AudioRole) {
        val id = newId()
        scope.launch { app.rememberLocal(id, m.uri) }
        app.platform.upload(app.settings.value, id, m)
        addSoundAndSelect { TimelineOps.addAudio(it, AssetRef(id, m.name, MediaKind.Audio, m.durationUs, hasAudio = true), atUs, role) }
    }

    /**
     * A library piece at [atUs]: the server makes it an asset (at once when another project used it before), then it
     * lands as one undo step and is selected. Calls [onFail] with plain words when the server cannot be reached.
     */
    fun addLibrary(item: LibraryItem, atUs: Long, onAdded: () -> Unit = {}, onFail: (String) -> Unit = {}) {
        scope.launch {
            val c = app.client() ?: return@launch onFail("Not connected to the server.")
            runCatching { c.libraryAsset(item.id) }.onSuccess { a ->
                app.knowAsset(a)
                val role = if (item.kind == LibraryKind.Music) AudioRole.Music else AudioRole.Effect
                val ref = AssetRef(a.id, item.title, MediaKind.Audio, a.durationUs.takeIf { it > 0 } ?: item.durationUs, hasAudio = true)
                addSoundAndSelect { TimelineOps.addAudio(it, ref, atUs, role) }
                onAdded()
            }.onFailure { onFail(it.plain()) }
        }
    }

    /**
     * A video on the server's own disks as a clip after [afterClipId], used where it is: nothing is copied or uploaded.
     * One undo step; [onAdded] gets the new clip's id.
     */
    fun addOriginal(video: ServerVideo, afterClipId: String?, onAdded: (String) -> Unit = {}, onFail: (String) -> Unit = {}) {
        scope.launch {
            val c = app.client() ?: return@launch onFail("Not connected to the server.")
            runCatching { c.linkOriginal(LinkOriginal(video.path)) }.onSuccess { a ->
                app.knowAsset(a)
                val ref = AssetRef(a.id, a.name, MediaKind.Video, video.durationUs ?: a.durationUs, video.width, video.height, video.hasAudio)
                val id = newId()
                history.seal()
                edit { TimelineOps.addMedia(it, listOf(ref), afterClipId) { id } }
                history.seal()
                onAdded(id)
            }.onFailure { onFail(it.plain()) }
        }
    }

    /** A built-in sticker at [atUs], selected so it can be placed at once; a frame covers the whole picture. */
    fun addSticker(item: app.clapchat.shared.api.StickerInfo, atUs: Long, onAdded: () -> Unit = {}, onFail: (String) -> Unit = {}) {
        scope.launch {
            val c = app.client() ?: return@launch onFail("Not connected to the server.")
            runCatching { c.stickerAsset(item.id) }.onSuccess { a ->
                app.knowAsset(a)
                app.usedSticker(item.id)
                val ref = AssetRef(a.id, item.title, MediaKind.Image, 0, a.width.takeIf { it > 0 } ?: item.width, a.height.takeIf { it > 0 } ?: item.height)
                val id = newId()
                history.seal()
                edit { TimelineOps.addSticker(it, ref, atUs, item.id, item.title, scale = StickerItem.startScale(item.category)) { id } }
                history.seal()
                select(id)
                onAdded()
            }.onFailure { onFail(it.plain()) }
        }
    }

    /** A picture from the phone (a PNG keeps its transparency) as a sticker at [atUs]; it uploads like any picked file. */
    fun addStickerFromPhone(m: LocalMedia, atUs: Long) {
        val asset = newId()
        scope.launch { app.rememberLocal(asset, m.uri) }
        app.platform.upload(app.settings.value, asset, m)
        val id = newId()
        history.seal()
        edit { TimelineOps.addSticker(it, AssetRef(asset, m.name, MediaKind.Image, 0, m.width, m.height), atUs, name = m.name.substringBeforeLast('.')) { id } }
        history.seal()
        select(id)
    }

    /**
     * A video effect: over the selected clip when there is one, else from [atUs] for its usual length. It takes the
     * intensity used last and is selected, so its row shows where it went.
     */
    fun addFx(kind: app.clapchat.shared.model.VideoFx, atUs: Long, clipId: String? = null) {
        val clip = clipId?.let { id -> TimelineOps.clips(project).firstOrNull { it.id == id } }
        val start = clip?.let { TimelineOps.clipStartUs(project, it.id) }
        val id = newId()
        history.seal()
        edit { TimelineOps.addFx(it, kind, start ?: atUs, clip?.durationUs) { id } }
        history.seal()
        select(id)
    }

    private fun addSoundAndSelect(change: (Project) -> Project) {
        val before = TimelineOps.sounds(project).map { it.id }.toSet()
        history.seal()
        edit(null, change)
        history.seal()
        TimelineOps.sounds(project).firstOrNull { it.id !in before }?.let { select(it.id) }
    }

    /** Takes the clip's sound out to a sound of its own and selects it, so its tools are at hand. */
    fun extractAudio(clipId: String) {
        val before = TimelineOps.sounds(project).map { it.id }.toSet()
        edit { TimelineOps.extractAudio(it, clipId) }
        TimelineOps.sounds(project).firstOrNull { it.id !in before }?.let { select(it.id) }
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
        _state.update { it.copy(save = SaveState.Saving) }
        scope.launch { saveLock.withLock { save(c) } }
    }

    private suspend fun save(c: app.clapchat.shared.api.ClapchatClient) {
        if (!dirty) { _state.update { it.copy(save = SaveState.Saved) }; return }
        val toSave = project
        try {
            val saved = c.save(toSave)
            confirmed = true
            base = saved
            // Keep edits made while the request was in flight; adopt only the new revision.
            _state.update { s ->
                val p = if (s.project == toSave) saved else s.project.copy(revision = saved.revision)
                s.copy(project = p, save = SaveState.Saved)
            }
            if (project == saved) dirty = false else scheduleSave(200)
            app.cacheProject(project)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            val server = if (e.error.code == ErrorCodes.CONFLICT) runCatching { c.project(toSave.id) }.getOrNull() else null
            when {
                server == null -> _state.update { it.copy(save = SaveState.Offline) }
                // The agent wrote meanwhile: keep both sides instead of dropping the user's edits.
                confirmed && base != null -> receive(server)
                else -> adoptServer(server, "Updated from the server")
            }
        } catch (e: Exception) {
            _state.update { it.copy(save = SaveState.Offline) }
            // Probably the network changed: find the address that answers now and retry soon.
            app.connectionLost()
            scheduleSave(3_000)
        }
    }

    private fun same(a: Project, b: Project) = a.copy(revision = 0, updatedAt = 0) == b.copy(revision = 0, updatedAt = 0)

    /**
     * Brings in a newer server revision written elsewhere (an agent over MCP). Local edits not saved
     * yet are merged with it, the user winning on the same field; the result is one undo step per
     * agent turn and a summary chip of what the turn changed. Call it holding [saveLock].
     */
    private fun receive(server: Project) {
        val current = project
        val shared = base
        val merged = if (dirty && shared != null && !same(current, shared)) ProjectMerge.merge(shared, current, server) else ProjectMerge.Result(server)
        val next = merged.project
        base = server
        confirmed = true
        if (!same(current, next)) {
            val open = turn?.takeIf { !editedSinceTurn && it.lastAt.elapsedNow().inWholeMilliseconds <= turnGapMs }
            val t = open ?: Turn(++turnCount, current, next, TimeSource.Monotonic.markNow(), false).also {
                history.record(current, "agent:${it.id}")
                history.seal()
            }
            t.after = next
            t.lastAt = TimeSource.Monotonic.markNow()
            t.keptYours = t.keptYours || merged.keptMine
            turn = t
            editedSinceTurn = false
            val label = ProjectDiff.summary(t.before, next) ?: "Other changes"
            synchronized(snapshotLock) {
                val from = turnSnapshots.remove(t.id)?.fromRevision ?: current.revision
                turnSnapshots[t.id] = TurnSnapshot(t.before, next, from, server.revision)
                while (turnSnapshots.size > KEPT_TURNS) turnSnapshots.remove(turnSnapshots.keys.first())
            }
            _state.update { it.copy(agent = AgentChip(t.id, label, t.keptYours)) }
            _replays.value = AgentReplay(nextSeq(), t.id, current, next)
        }
        dirty = !same(next, server)
        val sel = _state.value.selectedId?.takeIf { id -> TimelineOps.item(next, id) != null }
        _state.update { it.copy(project = next, selectedId = sel, canUndo = history.canUndo, canRedo = history.canRedo, save = if (dirty) SaveState.Saving else SaveState.Saved) }
        app.cacheProject(next)
        if (dirty) scheduleSave(0)
    }

    /** Replaces a copy not known to descend from the server's latest (the phone's cache) with the server's. */
    private fun adoptServer(server: Project, notice: String) {
        val undoable = confirmed
        // Every step of an unconfirmed copy builds on the stale one: none may be pushed back.
        if (undoable) history.record(project) else history.clear()
        _state.update {
            it.copy(project = server, canUndo = history.canUndo, canRedo = history.canRedo, save = SaveState.Saved,
                notice = notice.takeIf { undoable || dirty })
        }
        confirmed = true
        base = server
        dirty = false
        app.cacheProject(server)
    }

    /**
     * Checks the copy against the server at once, then picks up edits made elsewhere (an agent over MCP)
     * when nothing local is pending.
     */
    private suspend fun pollServer() {
        var first = true
        while (scope.isActive) {
            if (!first) delay(2_500)
            first = false
            val c = app.client() ?: continue
            if (dirty || saveJob?.isActive == true) continue
            val server = runCatching { c.project(project.id) }.getOrNull() ?: continue
            saveLock.withLock {
                if (dirty) return@withLock
                if (server.revision > project.revision) { if (confirmed) receive(server) else adoptServer(server, "Updated by another editor. Undo to revert.") }
                else if (server.revision == project.revision) { confirmed = true; base = server }
            }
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

    fun canExport4K(project: Project, info: ServerInfo?): Boolean =
        info != null && info.backend.ready && info.maxExportShortSide >= ExportPreset.FourK.request.shortSide &&
            ExportQuality.supports4K(project)

    fun startExport() {
        val c = app.client() ?: return
        if (_export.value is ExportUi.Server || _export.value is ExportUi.Downloading || _export.value is ExportUi.Waiting) return
        val request = exportRequest.takeUnless { it == ExportPreset.FourK.request && !canExport4K(project, app.info.value) }
            ?: ExportPreset.Social.request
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
                var job = startWhenReady(c, request)
                serverExportId = job.id
                _export.value = ExportUi.Server(job)
                while (job.state != ExportState.Done && job.state != ExportState.Failed) {
                    delay(1000)
                    job = runCatching { c.export(job.id) }.getOrElse { job }
                    _export.value = ExportUi.Server(job)
                }
                serverExportId = null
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

    private suspend fun startWhenReady(c: app.clapchat.shared.api.ClapchatClient, request: ExportRequest): ExportJob {
        while (true) {
            try {
                return c.startExport(project.id, request)
            } catch (e: ApiException) {
                if (e.error.code != ErrorCodes.ASSETS_NOT_READY) throw e
                _export.value = ExportUi.Waiting("The server is preparing your clips")
                delay(1500)
            }
        }
    }

    /**
     * Runs a server tool and turns its result into one undoable edit. The server works on its copy
     * of the project, so local edits are saved and uploads finished first. One that takes longer than [ASK_FROM_S] waits
     * in [EditorState.ask] until it is run again [agreed].
     */
    fun runTool(req: ToolRequest, agreed: Boolean = false) {
        val c = app.client() ?: return
        if (_state.value.tool != null) return
        _state.update { it.copy(ask = null) }
        toolRun = scope.launch {
            fun show(progress: Double, message: String) = _state.update { it.copy(tool = ToolUi(req.tool, progress, message, req.clipId, req.fix)) }
            try {
                while (true) {
                    if (dirty) { show(0.0, "Saving your changes"); saveNow(); delay(600); continue }
                    val uploads = app.platform.uploads.value
                    val pending = project.assets.count { a -> uploads[a.id]?.let { !it.done && !it.failed } == true }
                    if (pending > 0) { show(0.0, "Uploading $pending clip(s)"); delay(1000); continue }
                    break
                }
                val waiting: (String) -> Unit = { show(0.0, it) }
                val cost = whenReady(waiting) { c.toolEstimate(project.id, req) }
                cost?.problem?.let { why -> _state.update { it.copy(notice = why) }; return@launch }
                if (cost != null && cost.seconds > ASK_FROM_S && !agreed) {
                    _state.update { it.copy(ask = ToolAsk(req, cost.seconds)) }
                    return@launch
                }
                var job = whenReady(waiting) { c.startTool(project.id, req) }
                toolJobId = job.id
                while (job.state != ToolState.Done && job.state != ToolState.Failed) {
                    show(job.progress, job.message.ifBlank { "Working" } + (job.etaSeconds?.let { " · ${spell(it)} left" } ?: ""))
                    delay(1000)
                    job = runCatching { c.tool(job.id) }.getOrElse { job }
                }
                val result = job.result
                if (job.error?.code == ErrorCodes.TOOL_CANCELLED) return@launch
                if (job.state == ToolState.Failed || result == null) {
                    _state.update { it.copy(notice = job.error?.message ?: "The tool failed.") }
                    return@launch
                }
                history.seal()
                edit { TimelineOps.applyTool(it, req, result) }
                history.seal()
                if (result.summary.isNotBlank()) _state.update { it.copy(notice = result.summary) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(notice = e.plain()) }
            } finally {
                toolJobId = null
                _state.update { it.copy(tool = null) }
            }
        }
    }

    private var toolRun: Job? = null
    /** The colour a new coloured background takes: the last one picked. */
    var lastBackdropColor: String = PictureFixes.COLORS.first()
    /** What the next removed background keeps: the last one picked. */
    var lastKeep: Keep by mutableStateOf(Keep.Person)
    /** The server's job of the tool at work, so it can be stopped there too. */
    private var toolJobId: String? = null

    /** Stops the tool at work on the phone and on the server, which deletes what it had made; the project is not touched. */
    fun cancelTool() {
        toolRun?.cancel()
        toolRun = null
        _state.update { it.copy(tool = null, ask = null) }
        val id = toolJobId ?: return
        toolJobId = null
        val c = app.client() ?: return
        scope.launch { runCatching { c.cancelTool(id) } }
    }

    /**
     * Puts [fix] on a clip or overlay: its own file at once when nothing is left to fix, else a job on the server that
     * makes the fixed file (or finds it made already) and swaps it in as one undoable edit. A fix already at work is
     * stopped first: the last choice wins.
     */
    fun picture(itemId: String, tool: ToolKind, fix: PictureFix) {
        if (_state.value.tool != null) cancelTool()
        val wanted = fix.normalized()
        if (PictureFixes.fixOf(project, itemId) == wanted) return
        if (wanted.isNone) { edit { PictureFixes.original(it, itemId) }; return }
        runTool(ToolRequest(tool, clipId = itemId, fix = wanted))
    }

    private suspend fun <T> whenReady(waiting: (String) -> Unit, call: suspend () -> T): T {
        while (true) {
            try {
                return call()
            } catch (e: ApiException) {
                if (e.error.code != ErrorCodes.ASSETS_NOT_READY) throw e
                waiting("The server is preparing your clips")
                delay(1500)
            }
        }
    }

    private var exportJob: Job? = null
    /** The server's job while it renders, so Cancel can stop it there too. */
    private var serverExportId: String? = null

    /** Stops the export on the phone and on the server, which stops its render and deletes the file. */
    fun cancelExport() {
        exportJob?.cancel()
        exportJob = null
        _export.value = ExportUi.Idle
        val id = serverExportId ?: return
        serverExportId = null
        val c = app.client() ?: return
        scope.launch { runCatching { c.cancelExport(id) } }
    }

    fun dismissExport() {
        if (_export.value is ExportUi.Saved || _export.value is ExportUi.Failed) _export.value = ExportUi.Idle
    }

    /** True when a clip's media can be previewed: a proxy on the server or the file on this phone. */
    fun mediaKind(assetId: String): MediaKind? = TimelineOps.asset(project, assetId)?.kind
}
