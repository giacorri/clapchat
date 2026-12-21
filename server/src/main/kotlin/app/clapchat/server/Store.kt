package app.clapchat.server

import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.ExportJob
import app.clapchat.shared.api.ToolJob
import app.clapchat.shared.model.AssetOrigin
import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

@Serializable
data class UploadRecord(val id: String, val assetId: String, val name: String, val size: Long, val mimeType: String, val ext: String)

/**
 * A stored asset plus what only the server needs: the extension of the original on disk and, for a file
 * a server tool made, how it was made. [proxyVersion] is the [Media.PROXY_VERSION] its proxy was made with.
 */
@Serializable
data class AssetRecord(val asset: Asset, val ext: String, val origin: AssetOrigin? = null, val proxyVersion: Int = 0)

class RevisionConflict(val current: Project) : Exception("Revision conflict")

/**
 * Plain files under the data directory: one JSON per project, asset, upload and export. Easy to back
 * up, inspect and move; writes go through a temp file and an atomic rename.
 */
class Store(private val config: Config) {
    private val json = ProjectJson.json
    private val lock = Mutex()

    val projectsDir: Path = config.dataDir.resolve("projects")
    val assetsDir: Path = config.dataDir.resolve("assets")
    val cacheDir: Path = config.dataDir.resolve("cache")
    val uploadsDir: Path = config.dataDir.resolve("uploads")
    val exportsDir: Path = config.dataDir.resolve("exports")
    val toolsDir: Path = config.dataDir.resolve("tools")
    val backendDir: Path = config.dataDir.resolve("backend")
    val mediaDir: Path = config.mediaDir

    init {
        listOf(projectsDir, assetsDir, cacheDir, uploadsDir, exportsDir, toolsDir, backendDir, mediaDir).forEach { it.createDirectories() }
    }

    // --- projects ---------------------------------------------------------------------------

    fun projects(): List<Project> = projectsDir.listDirectoryEntries("*.json").mapNotNull {
        runCatching { ProjectJson.decode(it.readText()) }.getOrNull()
    }

    fun project(id: String): Project? = safe(id)?.let { projectsDir.resolve("$it.json") }?.takeIf { it.exists() }?.let { ProjectJson.decode(it.readText()) }

    /**
     * Saves when [incoming] is based on the stored revision (or the project is new) and returns it with
     * the next revision; otherwise throws [RevisionConflict] carrying what is stored.
     */
    suspend fun saveProject(incoming: Project, baseRevision: Long, now: Long = System.currentTimeMillis()): Project = lock.withLock {
        val id = requireNotNull(safe(incoming.id)) { "Invalid project id" }
        val current = project(id)
        if (current != null && current.revision != baseRevision) throw RevisionConflict(current)
        val saved = incoming.copy(revision = (current?.revision ?: 0) + 1, updatedAt = now)
        atomicWrite(projectsDir.resolve("$id.json"), ProjectJson.encode(saved))
        saved
    }

    /** Applies [change] to the stored project under the lock; used by the MCP tools. */
    suspend fun updateProject(id: String, change: (Project) -> Project): Project? = lock.withLock {
        val current = project(id) ?: return@withLock null
        val next = change(current)
        if (next == current) return@withLock current
        val saved = next.copy(revision = current.revision + 1, updatedAt = System.currentTimeMillis())
        atomicWrite(projectsDir.resolve("${safe(id)}.json"), ProjectJson.encode(saved))
        saved
    }

    /**
     * Deletes the project and what only it used: its exports and tool jobs, and every asset (original,
     * proxies, thumbnails, upload record) that no other project still points at.
     */
    suspend fun deleteProject(id: String): Boolean = lock.withLock {
        val safeId = safe(id) ?: return@withLock false
        val file = projectsDir.resolve("$safeId.json")
        val doomed = project(safeId)?.let { assetIds(it) }.orEmpty()
        if (!file.deleteIfExists()) return@withLock false

        val stillUsed = projects().flatMapTo(HashSet()) { assetIds(it) }
        for (assetId in doomed - stillUsed) deleteAsset(assetId)
        exports().filter { it.projectId == safeId }.forEach { exportsDir.resolve("${it.id}.json").deleteIfExists(); exportFile(it.id).deleteIfExists() }
        tools().filter { it.projectId == safeId }.forEach { toolsDir.resolve("${it.id}.json").deleteIfExists() }
        true
    }

    /** Deletes an asset's files and records; the caller makes sure no project plays it. */
    @OptIn(ExperimentalPathApi::class)
    fun deleteAsset(assetId: String) {
        val id = safe(assetId) ?: return
        asset(id)?.let { original(it).deleteIfExists() }
        audioCopy(id).deleteIfExists()
        assetsDir.resolve("$id.json").deleteIfExists()
        cacheDir.resolve(id).takeIf { it.exists() }?.deleteRecursively()
        uploadsDir.listDirectoryEntries("*.json").mapNotNull { f -> upload(f.fileName.toString().removeSuffix(".json")) }
            .filter { it.assetId == id }.forEach { deleteUpload(it.id) }
    }

    /** Every asset a project points at: its list plus whatever the clips, overlays and music reference. */
    private fun assetIds(p: Project): Set<String> = buildSet {
        p.assets.forEach { add(it.id) }
        p.tracks.flatMap { it.items }.forEach {
            when (it) {
                is Clip -> add(it.assetId)
                is OverlayItem -> add(it.assetId)
                is AudioItem -> add(it.assetId)
                is app.clapchat.shared.model.StickerItem -> add(it.assetId)
                else -> Unit
            }
        }
    }

    // --- assets -------------------------------------------------------------------------------

    fun asset(id: String): AssetRecord? = read(assetsDir, id, AssetRecord.serializer())
    fun saveAsset(r: AssetRecord) = write(assetsDir, r.asset.id, r, AssetRecord.serializer())
    fun assets(): List<AssetRecord> = all(assetsDir, AssetRecord.serializer())

    fun original(r: AssetRecord): Path = mediaDir.resolve("${r.asset.id}.${r.ext}")
    /** The sound of a video alone, made when a sound on the timeline plays from it (see [app.clapchat.server.backend.RenderRequest.audioKey]). */
    fun audioCopy(assetId: String): Path = mediaDir.resolve("${requireNotNull(safe(assetId))}.audio.m4a")
    fun assetCache(id: String): Path = cacheDir.resolve(requireNotNull(safe(id))).also { it.createDirectories() }

    // --- uploads ------------------------------------------------------------------------------

    fun upload(id: String): UploadRecord? = read(uploadsDir, id, UploadRecord.serializer())
    fun saveUpload(r: UploadRecord) = write(uploadsDir, r.id, r, UploadRecord.serializer())
    fun uploadPart(id: String): Path = uploadsDir.resolve("${requireNotNull(safe(id))}.part")
    fun deleteUpload(id: String) {
        safe(id)?.let { uploadsDir.resolve("$it.json").deleteIfExists(); uploadsDir.resolve("$it.part").deleteIfExists() }
    }

    // --- exports ------------------------------------------------------------------------------

    fun export(id: String): ExportJob? = read(exportsDir, id, ExportJob.serializer())
    fun saveExport(j: ExportJob) = write(exportsDir, j.id, j, ExportJob.serializer())
    fun exports(): List<ExportJob> = all(exportsDir, ExportJob.serializer())
    fun exportFile(id: String): Path = exportsDir.resolve("${requireNotNull(safe(id))}.mp4")

    // --- tool jobs ----------------------------------------------------------------------------

    fun tool(id: String): ToolJob? = read(toolsDir, id, ToolJob.serializer())
    fun saveTool(j: ToolJob) = write(toolsDir, j.id, j, ToolJob.serializer())
    fun tools(): List<ToolJob> = all(toolsDir, ToolJob.serializer())

    // --- generic ------------------------------------------------------------------------------

    fun <T> read(dir: Path, id: String, s: KSerializer<T>): T? =
        safe(id)?.let { dir.resolve("$it.json") }?.takeIf { it.isRegularFile() }?.let { runCatching { json.decodeFromString(s, it.readText()) }.getOrNull() }

    fun <T> write(dir: Path, id: String, value: T, s: KSerializer<T>) =
        atomicWrite(dir.resolve("${requireNotNull(safe(id)) { "Invalid id" }}.json"), json.encodeToString(s, value))

    private fun <T> all(dir: Path, s: KSerializer<T>): List<T> =
        dir.listDirectoryEntries("*.json").mapNotNull { runCatching { json.decodeFromString(s, it.readText()) }.getOrNull() }

    private fun atomicWrite(target: Path, text: String) {
        val tmp = target.resolveSibling(target.fileName.toString() + ".tmp")
        tmp.writeText(text)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        private val ID = Regex("^[A-Za-z0-9_-]{1,80}$")
        /** Ids become file names: anything but a plain token is refused. */
        fun safe(id: String): String? = id.takeIf { ID.matches(it) }
    }
}
