package app.clapchat.server

import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.StickerInfo
import app.clapchat.shared.model.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
private data class StickerEntry(
    val id: String, val title: String, val category: String, val tags: List<String> = emptyList(),
    val file: String, val width: Int = 0, val height: Int = 0,
) {
    fun info() = StickerInfo(id, title, category, tags, width, height)
}

@Serializable
private data class StickerManifest(val items: List<StickerEntry>)

/**
 * The built-in stickers, drawn for the project (`resources/stickers`, made by `server/stickers/make_stickers.py`,
 * licences in `LICENSES.md` beside them). A sticker becomes an ordinary picture asset (`stk-<id>`) the first time a
 * project uses it, so the preview and the export draw it like any picture from the phone.
 */
class Stickers(private val store: Store, private val assets: AssetService, private val root: String = "stickers") {
    private val entries: List<StickerEntry> by lazy {
        val text = javaClass.classLoader.getResourceAsStream("$root/stickers.json")?.use { it.readBytes().decodeToString() } ?: return@lazy emptyList()
        Json { ignoreUnknownKeys = true }.decodeFromString(StickerManifest.serializer(), text).items
            .filter { Store.safe(it.id) != null && javaClass.classLoader.getResource("$root/${it.file}") != null }
    }
    private val importing = Mutex()

    fun items(): List<StickerInfo> = entries.map { it.info() }

    /** The sticker's PNG; [small] is the picker's 160 px copy. */
    fun bytes(id: String, small: Boolean = false): ByteArray? = entries.firstOrNull { it.id == id }?.let { e ->
        val path = if (small) "$root/thumb/${e.file}" else "$root/${e.file}"
        (javaClass.classLoader.getResourceAsStream(path) ?: javaClass.classLoader.getResourceAsStream("$root/${e.file}"))?.use { it.readBytes() }
    }

    /** The asset of sticker [id], made and processed on first use; null for an unknown id. */
    suspend fun asset(id: String): Asset? {
        val e = entries.firstOrNull { it.id == id } ?: return null
        val assetId = assetId(id)
        importing.withLock {
            val existing = store.asset(assetId)
            if (existing == null || existing.asset.state == AssetState.Failed || !Files.exists(store.original(existing))) {
                val record = AssetRecord(Asset(assetId, "${e.title}.png", MediaKind.Image, 0, AssetState.Processing), "png")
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

    companion object {
        /** Sticker assets keep one id on every server, so a project moved between servers still finds them. */
        fun assetId(id: String) = "stk-$id"
    }
}
