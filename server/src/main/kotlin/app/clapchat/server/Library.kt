package app.clapchat.server

import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.LibraryItem
import app.clapchat.shared.api.LibraryKind
import app.clapchat.shared.model.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** One line of `library/library.json`: what the app sees plus the file it plays from. */
@Serializable
private data class LibraryEntry(
    val id: String, val title: String, val kind: LibraryKind, val category: String, val durationUs: Long,
    val author: String, val license: String, val source: String, val file: String,
) {
    fun item() = LibraryItem(id, title, kind, category, durationUs, author, license, source)
}

@Serializable
private data class LibraryManifest(val items: List<LibraryEntry>)

/**
 * The built-in music and sound effects, shipped inside the server (`resources/library`, sources and licences in
 * `LICENSES.md` beside them). A piece becomes an ordinary asset the first time a project uses it, so the preview,
 * the waveform and the export treat it like any file from the phone.
 */
class Library(private val store: Store, private val assets: AssetService, private val root: String = "library") {
    private val entries: List<LibraryEntry> by lazy {
        val text = javaClass.classLoader.getResourceAsStream("$root/library.json")?.use { it.readBytes().decodeToString() } ?: return@lazy emptyList()
        Json { ignoreUnknownKeys = true }.decodeFromString(LibraryManifest.serializer(), text).items
            .filter { Store.safe(it.id) != null && javaClass.classLoader.getResource("$root/${it.file}") != null }
    }
    private val importing = Mutex()

    fun items(): List<LibraryItem> = entries.map { it.item() }

    fun bytes(id: String): ByteArray? = entries.firstOrNull { it.id == id }?.let { e ->
        javaClass.classLoader.getResourceAsStream("$root/${e.file}")?.use { it.readBytes() }
    }

    /** The asset of library piece [id], made and processed on first use; null for an unknown id. */
    suspend fun asset(id: String): Asset? {
        val e = entries.firstOrNull { it.id == id } ?: return null
        val assetId = assetId(id)
        importing.withLock {
            val existing = store.asset(assetId)
            if (existing == null || existing.asset.state == AssetState.Failed || !store.original(existing).exists()) {
                val ext = e.file.substringAfterLast('.', "m4a")
                val record = AssetRecord(Asset(assetId, "${e.title}.$ext", MediaKind.Audio, 0, AssetState.Processing), ext)
                val target = store.original(record)
                val size = withContext(Dispatchers.IO) {
                    javaClass.classLoader.getResourceAsStream("$root/${e.file}")!!.use { Files.copy(it, target, StandardCopyOption.REPLACE_EXISTING) }
                }
                store.saveAsset(record.copy(asset = record.asset.copy(size = size)))
                assets.process(assetId)
            }
        }
        return store.asset(assetId)?.asset
    }

    private fun java.nio.file.Path.exists() = Files.exists(this)

    companion object {
        /** Library assets keep one id on every server, so a project moved between servers still finds them. */
        fun assetId(id: String) = "lib-$id"
    }
}
