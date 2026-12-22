package app.clapchat.server

import app.clapchat.server.backend.LinkedWindows
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.ExportJob
import app.clapchat.shared.api.MergeReport
import app.clapchat.shared.api.ToolJob
import app.clapchat.shared.model.AssetOrigin
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectDiff
import app.clapchat.shared.model.ProjectJson
import app.clapchat.shared.model.ProjectMerge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.isReadable
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText

@Serializable
data class UploadRecord(val id: String, val assetId: String, val name: String, val size: Long, val mimeType: String, val ext: String)

/**
 * A stored asset plus what only the server needs: the extension of the original on disk and, for a file
 * a server tool made, how it was made. [proxyVersion] is the [Media.PROXY_VERSION] its proxy was made with.
 */
@Serializable
data class AssetRecord(val asset: Asset, val ext: String, val origin: AssetOrigin? = null, val proxyVersion: Int = 0) {
    /** What the app gets. */
    fun served() = asset.copy(proxyVersion = proxyVersion)

    /** What a project keeps of this asset. */
    fun ref() = AssetRef(asset.id, asset.name, asset.kind, asset.durationUs, asset.width, asset.height, asset.hasAudio, origin)
}

/** A write on an older revision than [current] that was not merged; the message says why and what to do. */
class RevisionConflict(val current: Project, message: String) : Exception(message)

/** What [Store.mergeProject] did: [written] is false when the write brought nothing the project did not have. */
data class MergedSave(val project: Project, val merge: MergeReport? = null, val written: Boolean = true)

/**
 * Plain files under the data directory: one JSON per project, asset, upload and export. Easy to back
 * up, inspect and move; writes go through a temp file and an atomic rename.
 *
 * A project's file is its latest revision. The ones it replaced stay in `revisions/<project>/<revision>.json.gz`,
 * the last [Limits.KEPT_REVISIONS] of them, so a write based on one can still be merged ([mergeProject]).
 */
class Store(private val config: Config) {
    private val json = ProjectJson.json
    private val lock = Mutex()

    val projectsDir: Path = config.dataDir.resolve("projects")
    private val revisionsDir: Path = config.dataDir.resolve("revisions")
    val assetsDir: Path = config.dataDir.resolve("assets")
    val cacheDir: Path = config.dataDir.resolve("cache")
    val uploadsDir: Path = config.dataDir.resolve("uploads")
    val exportsDir: Path = config.dataDir.resolve("exports")
    val toolsDir: Path = config.dataDir.resolve("tools")
    val backendDir: Path = config.dataDir.resolve("backend")
    val mediaDir: Path = config.mediaDir

    init {
        listOf(projectsDir, revisionsDir, assetsDir, cacheDir, uploadsDir, exportsDir, toolsDir, backendDir, mediaDir).forEach { it.createDirectories() }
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
        if (current != null && current.revision != baseRevision) {
            throw RevisionConflict(current, "The project changed on the server (revision ${current.revision}). Reload it.")
        }
        replace(id, current, incoming, now)
    }

    /**
     * Saves like [saveProject], and when the project moved on since [baseRevision] merges [incoming] with what is
     * stored ([ProjectMerge], [incoming] winning where both changed the same thing). Throws [RevisionConflict] when
     * that base is no longer kept or the merge would lose something.
     */
    suspend fun mergeProject(incoming: Project, baseRevision: Long, now: Long = System.currentTimeMillis()): MergedSave = lock.withLock {
        val id = requireNotNull(safe(incoming.id)) { "Invalid project id" }
        val current = project(id)
        if (current == null || current.revision == baseRevision) return@withLock MergedSave(replace(id, current, incoming, now))

        fun refuse(why: String): Nothing =
            throw RevisionConflict(current, "$why The project is at revision ${current.revision}: read it again and redo the changes on it.")
        val base = revision(id, baseRevision) ?: refuse("Revision $baseRevision is not kept, so these changes cannot be merged.")
        val ids = incoming.tracks.flatMap { it.items }.map { it.id }
        // Items are merged by id: of two with the same one, only one would come through.
        if (ids.size != ids.toSet().size) refuse("Two items have the same id, so these changes cannot be merged.")
        val merged = runCatching { ProjectMerge.merge(base, mine = incoming, theirs = current) }
            .getOrElse { refuse("These changes do not fit the ones made since revision $baseRevision.") }

        val stays = merged.project.tracks.flatMap { it.items }.map { it.id }.toSet()
        val report = MergeReport(
            baseRevision, current.revision, others = ProjectDiff.summary(base, current), replaced = merged.clashes.toList(),
            notDeleted = base.tracks.flatMap { it.items }.map { it.id }.filter { it !in ids && it in stays },
        )
        if (merged.project.copy(updatedAt = current.updatedAt) == current) MergedSave(current, report, written = false)
        else MergedSave(replace(id, current, merged.project, now), report)
    }

    /** Stores [next] as the revision after [current], which joins the kept ones. Call it holding [lock]. */
    private fun replace(id: String, current: Project?, next: Project, now: Long): Project {
        val file = projectsDir.resolve("$id.json")
        if (current != null) keepRevision(id, current.revision, file)
        val saved = next.copy(revision = (current?.revision ?: 0) + 1, updatedAt = now)
        atomicWrite(file, ProjectJson.encode(saved))
        return saved
    }

    private fun keepRevision(id: String, revision: Long, file: Path) {
        val dir = revisionsDir.resolve(id).also { it.createDirectories() }
        val target = dir.resolve("$revision$REVISION_EXT")
        val tmp = dir.resolve("$revision.tmp")
        GZIPOutputStream(tmp.outputStream()).use { it.write(file.readBytes()) }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        dir.listDirectoryEntries("*$REVISION_EXT")
            .sortedByDescending { it.fileName.toString().removeSuffix(REVISION_EXT).toLongOrNull() ?: 0 }
            .drop(Limits.KEPT_REVISIONS).forEach { it.deleteIfExists() }
    }

    /** A replaced revision still kept, or null. */
    private fun revision(id: String, revision: Long): Project? =
        revisionsDir.resolve(id).resolve("$revision$REVISION_EXT").takeIf { it.exists() }
            ?.let { f -> ProjectJson.decode(GZIPInputStream(f.inputStream()).use { it.readBytes().decodeToString() }) }

    /** Applies [change] to the stored project under the lock; used by the MCP tools. */
    suspend fun updateProject(id: String, change: (Project) -> Project): Project? = lock.withLock {
        val current = project(id) ?: return@withLock null
        val next = change(current)
        if (next == current) return@withLock current
        replace(requireNotNull(safe(id)), current, next, System.currentTimeMillis())
    }

    /**
     * Deletes the project and what only it used: its kept revisions, exports and tool jobs, and every asset (original,
     * proxies, thumbnails, upload record) that no other project still points at.
     */
    @OptIn(ExperimentalPathApi::class)
    suspend fun deleteProject(id: String): Boolean = lock.withLock {
        val safeId = safe(id) ?: return@withLock false
        val file = projectsDir.resolve("$safeId.json")
        val doomed = project(safeId)?.let { assetIds(it) }.orEmpty()
        if (!file.deleteIfExists()) return@withLock false
        revisionsDir.resolve(safeId).deleteRecursively()

        val stillUsed = projects().flatMapTo(HashSet()) { assetIds(it) }
        for (assetId in doomed - stillUsed) deleteAsset(assetId)
        exports().filter { it.projectId == safeId }.forEach { exportsDir.resolve("${it.id}.json").deleteIfExists(); exportFile(it.id).deleteIfExists() }
        tools().filter { it.projectId == safeId }.forEach { toolsDir.resolve("${it.id}.json").deleteIfExists() }
        true
    }

    /** Deletes an asset's files and records, of a linked original only the link; the caller makes sure no project plays it. */
    @OptIn(ExperimentalPathApi::class)
    fun deleteAsset(assetId: String) {
        val id = safe(assetId) ?: return
        asset(id)?.let { original(it).deleteIfExists() }
        audioCopy(id).deleteIfExists()
        (curveFiles(id) + windowFiles(id)).forEach { it.deleteIfExists() }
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

    /**
     * The asset's original in the media folder. A linked one ([AssetService.link]) is a symbolic link there: deleting or
     * replacing this path never touches the file it points at, but writing into it would, so new files are always moved here.
     */
    fun original(r: AssetRecord): Path = mediaDir.resolve("${r.asset.id}.${r.ext}")
    fun isLinked(r: AssetRecord): Boolean = original(r).isSymbolicLink()
    /** True when a linked original cannot be reached now: its disk is unplugged, or the file was moved. */
    fun isOffline(r: AssetRecord): Boolean = isLinked(r) && !original(r).isReadable()
    /** The pieces cut out of a linked original for the renderer ([app.clapchat.server.backend.LinkedWindows]). */
    fun windowFiles(assetId: String): List<Path> = mediaDir.listDirectoryEntries("${requireNotNull(safe(assetId))}${LinkedWindows.MARK}*")
    /** The sound of a video alone, made when a sound on the timeline plays from it (see [app.clapchat.server.backend.RenderRequest.audioKey]). */
    fun audioCopy(assetId: String): Path = mediaDir.resolve("${requireNotNull(safe(assetId))}.audio.m4a")
    /** The files made of [assetId] with a speed curve in them ([SpeedCurves]). */
    fun curveFiles(assetId: String): List<Path> = mediaDir.listDirectoryEntries("${requireNotNull(safe(assetId))}${SpeedCurves.MARK}*")
    fun assetCache(id: String): Path = cacheDir.resolve(requireNotNull(safe(id))).also { it.createDirectories() }

    // --- uploads ------------------------------------------------------------------------------

    fun upload(id: String): UploadRecord? = read(uploadsDir, id, UploadRecord.serializer())
    fun uploads(): List<UploadRecord> = all(uploadsDir, UploadRecord.serializer())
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
        private const val REVISION_EXT = ".json.gz"
        private val ID = Regex("^[A-Za-z0-9_-]{1,80}$")
        /** Ids become file names: anything but a plain token is refused. */
        fun safe(id: String): String? = id.takeIf { ID.matches(it) }
    }
}
