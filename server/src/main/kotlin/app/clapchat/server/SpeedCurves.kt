package app.clapchat.server

import app.clapchat.server.backend.RenderAsset
import app.clapchat.server.tools.VideoTools
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Crossfades
import app.clapchat.shared.model.Item
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.Retimed
import app.clapchat.shared.model.TimelineOps
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.math.min

/**
 * Speed curves for renderers that know one speed per clip: every item with a curve plays, at normal speed, a file
 * with the curve already in it. The timeline keeps its times to the frame, and the renderer needs to know nothing.
 */
class SpeedCurves(private val store: Store, private val media: Media, private val video: VideoTools) {
    /** [p] with no curve left in it; the files it now plays are added to [assets]. */
    @OptIn(ExperimentalPathApi::class)
    suspend fun bake(p: Project, assets: MutableMap<String, RenderAsset>, fps: Int, progress: (Double) -> Unit): Project {
        val curved = (TimelineOps.clips(p) + TimelineOps.sounds(p) + listOfNotNull(TimelineOps.music(p))).filter { (it as Retimed).speedCurve != null }
            .map { if (it is Clip) withCrossfades(p, it, fps) else it }
        if (curved.isEmpty()) return p
        val keys = curved.associate { it.id to key(p, it, fps) }
        // Curves this media had in earlier exports: each change of a curve would otherwise leave a file behind.
        curved.map { assetOf(it) }.toSet().forEach { a -> store.curveFiles(a).filter { f -> keys.values.none { f.fileName.toString().startsWith("$it.") } }.forEach { Files.deleteIfExists(it) } }
        val baked = curved.withIndex().associate { (i, item) ->
            val key = keys.getValue(item.id)
            val source = assets.getValue(assetOf(item))
            val picture = item is Clip
            val sound = hears(p, item)
            val ext = if (picture) "mp4" else "m4a"
            val file = store.mediaDir.resolve("$key.$ext")
            if (!file.exists()) {
                val work = createTempDirectory(store.cacheDir, "curve")
                try {
                    val out = work.resolve("out.$ext")
                    video.retime(source.original, item as Retimed, picture, sound, media.probe(source.original).alpha, fps, work, out) { progress((i + it) / curved.size) }
                    Files.move(out, file, StandardCopyOption.REPLACE_EXISTING)
                } finally { work.deleteRecursively() }
            }
            progress((i + 1.0) / curved.size)
            // The file is a frame longer than this (VideoTools.retime).
            val asset = source.asset.copy(id = key, kind = if (picture) MediaKind.Video else MediaKind.Audio, durationUs = (item as Retimed).durationUs, hasAudio = sound,
                width = if (picture) source.asset.width else 0, height = if (picture) source.asset.height else 0)
            assets[key] = RenderAsset(asset, file, ext)
            item.id to asset
        }
        val leads = TimelineOps.clips(p).associate { c -> c.id to (withCrossfades(p, c, fps).let { it.localAt(c.sourceInUs) }) }
        return p.copy(
            assets = p.assets + baked.values.distinctBy { it.id }.map { AssetRef(it.id, it.name, it.kind, it.durationUs, it.width, it.height, it.hasAudio) },
            tracks = p.tracks.map { t -> t.copy(items = t.items.map { item ->
                val a = baked[item.id]
                when {
                    a == null -> item
                    item is Clip -> {
                        val before = leads.getValue(item.id)
                        item.copy(assetId = a.id, sourceInUs = before, sourceOutUs = before + item.durationUs, speed = 1.0, speedCurve = null)
                    }
                    item is AudioItem -> item.copy(assetId = a.id, sourceInUs = 0, sourceOutUs = item.durationUs, speed = 1.0, speedCurve = null)
                    else -> item
                }
            }) },
        )
    }

    /** [c] with the footage beyond its cuts that its crossfades play, and a frame more on each side for their rounding. */
    private fun withCrossfades(p: Project, c: Clip, fps: Int): Clip {
        val windows = Crossfades.windows(p)
        val lead = windows.firstOrNull { it.incoming.id == c.id }?.let { it.cutUs - it.startUs } ?: 0
        val tail = windows.firstOrNull { it.outgoing.id == c.id }?.let { it.endUs - it.cutUs } ?: 0
        if (lead + tail == 0L) return c
        val (before, after) = Crossfades.room(p, c) ?: return c
        val frame = 1_000_000L / fps
        return c.copy(
            sourceInUs = if (lead == 0L) c.sourceInUs else Crossfades.lead(c, min(before, lead + frame)),
            sourceOutUs = if (tail == 0L) c.sourceOutUs else Crossfades.runOn(c, min(after, tail + frame)),
        )
    }

    private fun assetOf(item: Item) = if (item is Clip) item.assetId else (item as AudioItem).assetId

    private fun hears(p: Project, item: Item) = item !is Clip || !item.muted && TimelineOps.asset(p, item.assetId)?.hasAudio == true

    /** The same media, window, curve and rate give the same name, so an export again reuses the file here and in the renderer's pool. */
    private fun key(p: Project, item: Item, fps: Int): String {
        val r = item as Retimed
        val what = "$VERSION|${r.sourceInUs}|${r.sourceOutUs}|${r.speedCurve!!.points}|$fps|${item is Clip}|${hears(p, item)}"
        val hash = MessageDigest.getInstance("SHA-256").digest(what.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        return "${assetOf(item)}$MARK$hash"
    }

    companion object {
        /** Goes up when [VideoTools.retime] writes different files for the same curve. */
        private const val VERSION = 1
        /** Between an asset's id and the hash of the curve in the names of these files. */
        const val MARK = ".curve-"
    }
}
