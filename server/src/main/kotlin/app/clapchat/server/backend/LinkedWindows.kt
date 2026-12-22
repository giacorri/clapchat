package app.clapchat.server.backend

import app.clapchat.server.Media
import app.clapchat.server.Store
import app.clapchat.server.tools.ToolException
import app.clapchat.server.tools.VideoTools
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Crossfades
import app.clapchat.shared.model.Item
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Hands [backend] only the parts of linked originals that the timeline plays, as small files in the media folder: the
 * originals are outside the folders it may import from, and too large to go through it whole. Picture and sound are copied
 * as they are, so nothing is lost. A part is kept until an export of the same original needs others, or the asset goes.
 */
class LinkedWindows(
    private val backend: EditingBackend,
    private val store: Store,
    private val media: Media,
    private val video: VideoTools,
    private val reserveBytes: Long,
) : EditingBackend by backend {
    override suspend fun render(request: RenderRequest, progress: suspend (RenderProgress) -> Unit): RenderResult =
        backend.render(cut(request), progress)

    private class Part(val asset: RenderAsset, val fromUs: Long, val toUs: Long)

    internal suspend fun cut(request: RenderRequest): RenderRequest {
        val linked = request.assets.filterValues { it.linked }
        if (linked.isEmpty()) return request
        val p = request.project
        val played = (TimelineOps.clips(p) + TimelineOps.overlays(p)).mapNotNull { item -> window(p, item)?.takeIf { it.first in linked } }
        val parts = played.groupBy({ it.first }, { it.second }).mapValues { (id, windows) -> parts(linked.getValue(id), merge(windows)) }

        fun <T : Item> moved(item: T, assetId: String, inUs: Long, outUs: Long, change: (String, Long, Long) -> T): T {
            val part = parts[assetId]?.first { inUs >= it.fromUs && min(outUs, linked.getValue(assetId).asset.durationUs) <= it.toUs } ?: return item
            return change(part.asset.asset.id, inUs - part.fromUs, outUs - part.fromUs)
        }
        val files = parts.values.flatten().map { it.asset }
        return request.copy(
            // A linked original itself never reaches the backend; its sound, where one is heard alone, is a file of ours already.
            assets = request.assets - linked.keys + files.associateBy { it.asset.id },
            project = p.copy(
                assets = p.assets + files.map { it.asset }.map { AssetRef(it.id, it.name, it.kind, it.durationUs, it.width, it.height, it.hasAudio) },
                tracks = p.tracks.map { t -> t.copy(items = t.items.map { item ->
                    when (item) {
                        is Clip -> moved(item, item.assetId, item.sourceInUs, item.sourceOutUs) { id, a, b -> item.copy(assetId = id, sourceInUs = a, sourceOutUs = b) }
                        is OverlayItem -> moved(item, item.assetId, item.sourceInUs, item.sourceOutUs) { id, a, b -> item.copy(assetId = id, sourceInUs = a, sourceOutUs = b) }
                        else -> item
                    }
                }) },
            ),
        )
    }

    /** The asset an item plays and what it needs of it, the footage its crossfades play beyond the cuts included. */
    private fun window(p: Project, item: Item): Pair<String, LongRange>? = when (item) {
        is OverlayItem -> item.assetId to item.sourceInUs..item.sourceOutUs
        is Clip -> {
            val fades = Crossfades.windows(p)
            fun length(w: Crossfades.Window?) = w?.outgoing?.transitionOut?.durationUs ?: 0
            item.assetId to Crossfades.lead(item, length(fades.firstOrNull { it.incoming.id == item.id }))..
                Crossfades.runOn(item, length(fades.firstOrNull { it.outgoing.id == item.id }))
        }
        else -> null
    }

    /** [windows] with a little room on each side, those that then touch as one. */
    private fun merge(windows: List<LongRange>): List<LongRange> {
        val merged = mutableListOf<LongRange>()
        windows.map { it.first - PictureFixes.HANDLE_US..it.last + PictureFixes.HANDLE_US }.sortedBy { it.first }.forEach { w ->
            val last = merged.lastOrNull()
            if (last != null && w.first <= last.last) merged[merged.lastIndex] = last.first..max(last.last, w.last) else merged += w
        }
        return merged
    }

    private suspend fun parts(source: RenderAsset, windows: List<LongRange>): List<Part> {
        val id = source.asset.id
        val durationUs = source.asset.durationUs
        if (source.asset.kind != MediaKind.Video) {
            val file = file(id, 0, 0, source.ext)
            if (!file.exists()) Files.copy(source.original, file)
            return listOf(Part(RenderAsset(source.asset.copy(id = "$id${MARK}0-0"), file, source.ext), 0, Long.MAX_VALUE))
        }
        val wanted = windows.map { max(0, it.first)..min(durationUs, it.last) }
        val bytes = (source.asset.size.toDouble() * wanted.sumOf { it.last - it.first } / max(1, durationUs)).toLong()
        val free = Files.getFileStore(store.mediaDir).usableSpace
        if (bytes + reserveBytes > free) throw BackendException(ErrorCodes.BACKEND_FAILED,
            "The server's disk is too full to prepare ${source.asset.name}: free ${(bytes + reserveBytes - free) / 1_000_000 + 1} MB more and export again.")
        val made = try {
            wanted.map { w ->
                val (fromS, file) = video.copyWindow(source.original, w.first / 1e6, w.last / 1e6) { file(id, (it * 1e6).roundToLong(), w.last, source.ext) }
                Part(RenderAsset(source.asset.copy(id = file.fileName.toString().substringBeforeLast('.'), size = file.fileSize(),
                    durationUs = media.probe(file).durationUs), file, source.ext), (fromS * 1e6).roundToLong(), w.last)
            }
        } catch (e: ToolException) {
            throw BackendException(ErrorCodes.BACKEND_FAILED, e.message ?: "Could not read ${source.asset.name}", e)
        }
        val used = made.map { it.asset.original }.toSet()
        store.windowFiles(id).filter { it !in used }.forEach { Files.deleteIfExists(it) }
        return made
    }

    private fun file(id: String, fromUs: Long, toUs: Long, ext: String): Path = store.mediaDir.resolve("$id$MARK$fromUs-$toUs.$ext")

    companion object {
        /** Between an asset's id and the window in the names of these files. */
        const val MARK = ".window-"
    }
}
