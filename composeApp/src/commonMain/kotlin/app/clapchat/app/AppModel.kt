package app.clapchat.app

import androidx.compose.ui.graphics.ImageBitmap
import app.clapchat.shared.api.Addresses
import app.clapchat.shared.api.ApiException
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.Pairing
import app.clapchat.shared.api.PairingRead
import app.clapchat.shared.api.ProjectSummary
import app.clapchat.shared.api.Reach
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.api.ServerInfo
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectJson
import app.clapchat.shared.model.newId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

/** Words for errors: what happened and what to do, never a stack trace. */
fun Throwable.plain(): String = when (this) {
    is ApiException -> error.message
    else -> when {
        message?.contains("Unable to resolve host", true) == true || message?.contains("Failed to connect", true) == true ||
            message?.contains("timeout", true) == true || message?.contains("refused", true) == true ->
            "Can't reach the server at any of its addresses. Check that it is running, and that this phone is at home or on the VPN."
        else -> message ?: "Something went wrong."
    }
}

/** A wait in words, rounded as a person would say it. */
fun spell(seconds: Long): String {
    val minutes = (seconds + 30) / 60
    return when {
        seconds < 60 -> "${(seconds + 4) / 5 * 5} s"
        minutes < 60 -> "$minutes min"
        else -> "${minutes / 60} h" + (minutes % 60 / 5 * 5).let { if (it == 0L) "" else " $it min" }
    }
}

/** How long a deleted project can be brought back. */
internal const val UNDO_DELETE_MS = 4_000L

private const val SHOW_AGENT_ACTIONS_FILE = "show-agent-actions.txt"

/** App-wide state: pairing, the project list, and the client for the current server. */
class AppModel(
    val platform: Platform,
    /** Where the app's background work runs; tests pass a dispatcher they drive, so they never wait on real threads. */
    internal val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    val settings: StateFlow<ServerSettings> = platform.settings
    private var cachedClient: Pair<ServerSettings, ClapchatClient>? = null

    fun client(): ClapchatClient? {
        val s = settings.value
        if (!s.paired) return null
        cachedClient?.let { if (it.first == s) return it.second; it.second.close() }
        return platform.client(s).also { cachedClient = s to it }
    }

    // --- connection: the address that answers, picked again whenever the network changes

    private val _reach = MutableStateFlow(Reach.Offline)
    /** Home network, remote (VPN or public URL) or offline, for the status dot. */
    val reach: StateFlow<Reach> = _reach
    private val connectLock = Mutex()

    init {
        platform.onNetworkChange { reconnect() }
        scope.launch { watchConnection() }
    }

    /** Probes every address of the paired server and switches to the preferred one that answers. */
    fun reconnect() {
        scope.launch { pickAddress() }
    }

    suspend fun pickAddress(): Boolean = connectLock.withLock {
        val s = settings.value
        if (!s.paired) return@withLock false
        val picked = Addresses.pick(s.urls, s.lastGood) { platform.reachable(it) }
        if (picked == null) { _reach.value = Reach.Offline; return@withLock false }
        if (picked != s.lastGood) platform.saveSettings(s.copy(lastGood = picked))
        _reach.value = Addresses.reachOf(picked)
        true
    }

    /**
     * Checks the connection on its own: every 15 s while offline, and every 60 s while remote so the
     * phone moves back to the home address when it gets home.
     */
    private suspend fun watchConnection() {
        pickAddress()
        while (scope.isActive) {
            delay(if (_reach.value == Reach.Offline) 15_000 else 60_000)
            if (_reach.value != Reach.Home || !runCatching { platform.reachable(settings.value.url) }.getOrDefault(false)) pickAddress()
        }
    }

    /** A request failed in a way that looks like the network: find another address. */
    fun connectionLost() {
        if (_reach.value != Reach.Offline) reconnect()
    }

    /** Learns addresses the server added since pairing (e.g. a new VPN name), keeping the working one. */
    private fun learnAddresses(info: ServerInfo) {
        val s = settings.value
        if (info.addresses.isEmpty()) return
        val next = (listOf(s.url) + info.addresses).distinct()
        if (next.toSet() != s.urls.toSet()) platform.saveSettings(s.copy(urls = next))
    }

    /** null while loading: the UI shows skeletons. */
    private val _projects = MutableStateFlow<List<ProjectSummary>?>(null)
    val projects: StateFlow<List<ProjectSummary>?> = _projects
    private val _listError = MutableStateFlow<String?>(null)
    val listError: StateFlow<String?> = _listError
    private val _info = MutableStateFlow<ServerInfo?>(null)
    val info: StateFlow<ServerInfo?> = _info

    val images = ImageCache(this)

    fun refreshProjects() {
        val c = client() ?: return
        scope.launch {
            try {
                val listed = c.projects()
                _projects.value = listed.filterNot { it.id in deleted.value }
                _listError.value = null
                runCatching { c.info() }.onSuccess { _info.value = it; learnAddresses(it) }
            } catch (e: Exception) {
                if (e !is ApiException) { connectionLost(); if (pickAddress()) return@launch refreshProjects() }
                _listError.value = e.plain()
                // Offline: show what this phone has cached.
                if (_projects.value == null) _projects.value = cachedSummaries()
            }
        }
    }

    /**
     * Tries a server before saving it, so a typo is caught at pairing time. With several addresses
     * the one that answers is used, and every address is kept for later.
     */
    suspend fun testAndPair(urls: List<String>, token: String): Result<ServerInfo> {
        val list = urls.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
        val working = Addresses.pick(list, null) { platform.reachable(it) }
            ?: return Result.failure(Exception(Exception("Failed to connect").plain()))
        val s = ServerSettings(list, token.trim(), working)
        val c = platform.client(s)
        return try {
            val info = c.info()
            platform.saveSettings(s.copy(urls = (list + info.addresses).distinct()))
            _forgotten.value = null
            _reach.value = Addresses.reachOf(working)
            _info.value = info
            _projects.value = null
            refreshProjects()
            Result.success(info)
        } catch (e: Exception) {
            Result.failure(Exception(e.plain()))
        } finally {
            c.close()
        }
    }

    fun pairFromUri(uri: String, onResult: (Result<ServerInfo>) -> Unit) {
        val p = when (val read = Pairing.read(uri)) {
            is PairingRead.Ok -> read.pairing
            is PairingRead.Bad -> return onResult(Result.failure(Exception(read.problem.message)))
        }
        scope.launch { onResult(testAndPair(p.serverUrls, p.token)) }
    }

    private val _forgotten = MutableStateFlow<ServerSettings?>(null)
    /** The server just forgotten, kept in memory so the pairing screen can offer Undo. */
    val forgotten: StateFlow<ServerSettings?> = _forgotten

    fun unpair() {
        _forgotten.value = settings.value.takeIf { it.paired }
        platform.saveSettings(ServerSettings())
        _projects.value = null
        _info.value = null
    }

    fun undoUnpair() {
        val back = _forgotten.value ?: return
        _forgotten.value = null
        platform.saveSettings(back)
        refreshProjects()
        reconnect()
    }

    fun newProject(name: String): Project {
        val now = nowMs()
        val p = Project(id = newId(), name = name, createdAt = now, updatedAt = now)
        cacheProject(p)
        return p
    }

    private val _pendingDelete = MutableStateFlow<ProjectSummary?>(null)
    /** The project being deleted while Undo is still offered; the server is told when [UNDO_DELETE_MS] pass. */
    val pendingDelete: StateFlow<ProjectSummary?> = _pendingDelete
    private var undoWindow: Job? = null
    /** Deleted here, so a list the server answered before the deletion reached it cannot bring them back. */
    private val deleted = MutableStateFlow<Set<String>>(emptySet())

    /** Lives here, not in the screen: leaving the list or deleting another project must not lose the deletion. */
    fun requestDelete(s: ProjectSummary) {
        _pendingDelete.getAndUpdate { s }?.takeIf { it.id != s.id }?.let { deleteProject(it.id) }
        undoWindow?.cancel()
        undoWindow = scope.launch {
            delay(UNDO_DELETE_MS)
            if (_pendingDelete.compareAndSet(s, null)) deleteProject(s.id)
        }
    }

    fun undoDelete() {
        undoWindow?.cancel()
        _pendingDelete.value = null
    }

    fun deleteProject(id: String) {
        val c = client() ?: return
        val before = _projects.value
        deleted.update { it + id }
        _projects.update { list -> list?.filterNot { it.id == id } }
        scope.launch {
            try {
                c.deleteProject(id)
            } catch (e: Exception) {
                // Already gone on the server is what was asked for.
                if ((e as? ApiException)?.error?.code != ErrorCodes.NOT_FOUND) {
                    deleted.update { it - id }
                    val s = before?.find { it.id == id }
                    if (s != null) _projects.update { list -> list?.let { l -> (l.filterNot { it.id == id } + s).sortedByDescending { it.updatedAt } } }
                    _listError.value = e.plain()
                    return@launch
                }
            }
            platform.deleteFile("project-$id.json")
        }
    }

    private val _showAgentActions = MutableStateFlow(platform.readFile(SHOW_AGENT_ACTIONS_FILE)?.trim() != "false")
    /** "Show agent actions" in Settings: an agent's edits replay on the timeline; off, they apply at once (on by default). */
    val showAgentActions: StateFlow<Boolean> = _showAgentActions

    fun setShowAgentActions(on: Boolean) {
        _showAgentActions.value = on
        platform.writeFile(SHOW_AGENT_ACTIONS_FILE, on.toString())
    }

    fun cacheProject(p: Project) = platform.writeFile("project-${p.id}.json", ProjectJson.encode(p))
    fun cachedProject(id: String): Project? = platform.readFile("project-$id.json")?.let { runCatching { ProjectJson.decode(it) }.getOrNull() }

    private fun cachedSummaries(): List<ProjectSummary> = emptyList()

    // --- local media links: assets picked on this phone play from the file until the proxy is ready

    private val localLock = Mutex()
    private val localSerializer = MapSerializer(String.serializer(), String.serializer())
    private var localMediaCache: Map<String, String>? = null

    fun localMedia(): Map<String, String> = localMediaCache ?: (platform.readFile("local-media.json")
        ?.let { runCatching { ProjectJson.json.decodeFromString(localSerializer, it) }.getOrNull() } ?: emptyMap()).also { localMediaCache = it }

    suspend fun rememberLocal(assetId: String, uri: String) = localLock.withLock {
        val next = localMedia() + (assetId to uri)
        localMediaCache = next
        platform.writeFile("local-media.json", ProjectJson.json.encodeToString(localSerializer, next))
    }

    // --- assets known to the server

    private val _assets = MutableStateFlow<Map<String, Asset>>(emptyMap())
    val assets: StateFlow<Map<String, Asset>> = _assets

    suspend fun refreshAssets(ids: Collection<String>) {
        val c = client() ?: return
        val updated = _assets.value.toMutableMap()
        for (id in ids) runCatching { c.asset(id) }.onSuccess { updated[id] = it }
        _assets.value = updated
    }

    /** The server's library as last loaded, so the Audio panel opens on it at once (and offline). */
    var library: List<app.clapchat.shared.api.LibraryItem>? = null
    /** The mood or family last picked in the library, per kind, so the panel opens where it was left. */
    /** The server folder last looked in for originals. */
    var originalsFolder: String? = null
    val libraryCategory = mutableMapOf<app.clapchat.shared.api.LibraryKind, String>()

    /** The built-in stickers as last loaded, so the Stickers panel opens on them at once. */
    var stickers: List<app.clapchat.shared.api.StickerInfo>? = null
    /** The sticker family last picked; null is Recent (or all, when nothing was used yet). */
    var stickerCategory: String? = null

    /** Stickers used last, newest first, across projects and launches. */
    val recentStickers: List<String> get() = recentStickersCache ?: (platform.readFile(RECENT_STICKERS)?.lines()?.filter { it.isNotBlank() } ?: emptyList()).also { recentStickersCache = it }
    private var recentStickersCache: List<String>? = null

    fun usedSticker(id: String) {
        val next = (listOf(id) + recentStickers.filter { it != id }).take(RECENT_STICKER_COUNT)
        recentStickersCache = next
        platform.writeFile(RECENT_STICKERS, next.joinToString("\n"))
    }

    /** An asset the server just made (a library sound), known at once without another round trip. */
    fun knowAsset(a: Asset) { _assets.value = _assets.value + (a.id to a) }

    fun proxyUrl(assetId: String): String? = client()?.url(ApiPaths.assetProxy(assetId))?.let { "$it?v=${_assets.value[assetId]?.proxyVersion ?: 0}" }
    /** The preview of a see-through video for laying over others; null for any other file. */
    fun layerUrl(assetId: String): String? = _assets.value[assetId]?.takeIf { it.alpha && it.kind == app.clapchat.shared.model.MediaKind.Video }
        ?.let { a -> client()?.url(ApiPaths.assetLayer(assetId))?.let { "$it?v=${a.proxyVersion}" } }
    fun authHeaders(): Map<String, String> = client()?.authorizationHeader?.let { mapOf(it) } ?: emptyMap()
}

/** A small in-memory cache of thumbnails and filmstrips fetched from the server. */
private const val RECENT_STICKERS = "recent-stickers.txt"
private const val RECENT_STICKER_COUNT = 16

class ImageCache(private val app: AppModel) {
    private val cache = LinkedHashMap<String, ImageBitmap>()
    private val lock = Mutex()

    suspend fun get(key: String, fetch: suspend () -> ImageBitmap?): ImageBitmap? {
        lock.withLock { cache[key]?.let { return it } }
        val img = runCatching { fetch() }.getOrNull()
        lock.withLock {
            if (img != null) {
                cache[key] = img
                if (cache.size > 120) cache.remove(cache.keys.first())
            }
        }
        return img
    }

    suspend fun server(path: String): ImageBitmap? = get(path) {
        val bytes = app.client()?.bytes(path) ?: return@get null
        app.platform.decodeImage(bytes)
    }

    suspend fun local(uri: String): ImageBitmap? = get("local:$uri") { app.platform.localThumbnail(uri) }
}
