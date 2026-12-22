package app.clapchat.shared.model

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Three-way merge of two edits of one project (docs/AGENT-VISUALS.md §4.2): [merge] keeps what each
 * side changed since [base]. When both changed the same field of the same item, [mine] wins: in the app the
 * user, who acts on what they see; on the server the write that arrives. An item deleted on one side and
 * edited on the other stays.
 *
 * Items merge field by field through their JSON form, so a field added to the model later merges too.
 * A clip's source window and speed, a layer's timing, a crop and a transition are each one value:
 * mixing two halves of them could make an invalid item.
 */
object ProjectMerge {

    /** [clashes]: ids of the items (or names of the project fields) both sides changed, where [mine]'s value won. */
    data class Result(val project: Project, val clashes: Set<String> = emptySet()) {
        val keptMine: Boolean get() = clashes.isNotEmpty()
    }

    /** Merges and keeps [theirs]' revision, the one the result is saved on. */
    fun merge(base: Project, mine: Project, theirs: Project): Result {
        val m = Merger()
        val tracks = m.tracks(base, mine, theirs)
        val assets = m.assets(base, mine, theirs, tracks)
        val merged = Project(
            schema = mine.schema,
            id = mine.id,
            name = m.pick(base.name, mine.name, theirs.name, "name"),
            createdAt = m.pick(base.createdAt, mine.createdAt, theirs.createdAt, "createdAt"),
            updatedAt = maxOf(mine.updatedAt, theirs.updatedAt),
            revision = theirs.revision,
            format = m.pick(base.format, mine.format, theirs.format, "format"),
            fps = m.pick(base.fps, mine.fps, theirs.fps, "fps"),
            tracks = tracks,
            assets = assets,
        )
        val whole = TimelineOps.normalize(unfit(base, mine, theirs, oneSong(mine, merged, m)))
        return Result(settleSounds(mine, theirs, settleOverlays(mine, theirs, whole)), m.clashes)
    }

    // --- both sides added something in the same place ---------------------------------------

    /** The music track plays one song: when each side put its own there, mine stays. */
    private fun oneSong(mine: Project, merged: Project, m: Merger): Project = merged.copy(tracks = merged.tracks.map { t ->
        if (t.id != TimelineOps.MUSIC_TRACK_ID || t.items.size < 2) return@map t
        val song = TimelineOps.music(mine)?.id
        val kept = t.items.firstOrNull { it.id == song } ?: t.items.last()
        m.clashes += kept.id
        t.copy(items = listOf(kept))
    })

    /** Overlays each side put on a new layer of the same name get a layer each: a layer cannot show two at once. */
    private fun settleOverlays(mine: Project, theirs: Project, merged: Project): Project {
        fun on(p: Project, track: String) = p.tracks.firstOrNull { it.id == track }?.items.orEmpty().map { it.id }.toSet()
        val used = merged.tracks.map { it.id }.toMutableSet()
        return merged.copy(tracks = merged.tracks.flatMap { t ->
            val ids = t.items.map { it.id }.toSet()
            val layer = t.id.startsWith(TimelineOps.OVERLAY_TRACK_PREFIX)
            if (!layer || ids.size < 2 || on(mine, t.id).containsAll(ids) || on(theirs, t.id).containsAll(ids)) return@flatMap listOf(t)
            val (stay, go) = t.items.partition { it.id in on(theirs, t.id) }
            listOf(t.copy(items = stay)) + go.map { item ->
                val id = generateSequence(1) { it + 1 }.map { "${TimelineOps.OVERLAY_TRACK_PREFIX}$it" }.first { it !in used }
                used += id
                t.copy(id = id, items = listOf(item))
            }
        })
    }

    /**
     * A sound that the merge laid over another on its row moves to a row with room. One that already overlapped on
     * its own side is being dragged, and settles when the finger lifts.
     */
    private fun settleSounds(mine: Project, theirs: Project, merged: Project): Project =
        (overlapping(merged) - overlapping(mine) - overlapping(theirs)).fold(merged) { p, id -> TimelineOps.settleSound(p, id) }

    private fun overlapping(p: Project): Set<String> = TimelineOps.soundRows(p).flatMapTo(linkedSetOf()) { row ->
        row.filter { a -> row.any { b -> a.id != b.id && a.startUs < b.startUs + b.durationUs && b.startUs < a.startUs + a.durationUs } }.map { it.id }
    }

    /**
     * A transition the other side only shortened to fit its own faster or shorter clip is no edit of
     * the transition: when that clip's timing did not win, the transition goes back to mine and the
     * final normalize fits it to the merged clip.
     */
    private fun unfit(base: Project, mine: Project, theirs: Project, merged: Project): Project {
        val b = TimelineOps.clips(base).associateBy { it.id }
        val m = TimelineOps.clips(mine).associateBy { it.id }
        val tl = TimelineOps.clips(theirs)
        val t = tl.associateBy { it.id }
        fun refit(c: Clip): Clip {
            val bc = b[c.id] ?: return c; val mc = m[c.id] ?: return c; val tc = t[c.id] ?: return c
            if (c.transitionOut != tc.transitionOut || tc.transitionOut == bc.transitionOut) return c
            val next = tl.getOrNull(tl.indexOf(tc) + 1)
            return if (ProjectDiff.fitOnly(bc.transitionOut, tc.transitionOut, tc, next)) c.copy(transitionOut = mc.transitionOut) else c
        }
        return merged.copy(tracks = merged.tracks.map { tr ->
            if (tr.id != Project.MAIN_TRACK_ID) tr else tr.copy(items = tr.items.map { if (it is Clip) refit(it) else it })
        })
    }

    private val atomicKeys = setOf("crop", "transitionOut", "keyframes", "effects", "words")
    private val windowKeys = setOf("assetId", "sourceInUs", "sourceOutUs", "speed", "speedCurve", "startUs", "durationUs")

    private class Merger {
        val clashes = linkedSetOf<String>()

        fun <T> pick(b: T, m: T, t: T, what: String): T {
            if (m == b) return t
            if (t != b && t != m) clashes += what
            return m
        }

        /**
         * Whether an id survives: added on a side stays, removed on a side goes unless the other side edited it.
         * [what] names it as a clash when my edit outlives their delete; null for a track, whose items speak for it.
         */
        fun <T> exists(b: T?, m: T?, t: T?, what: String?): Boolean = when {
            m != null && t != null -> true
            m != null -> b == null || m != b
            t != null -> b == null || t != b
            else -> false
        }.also { if (what != null && b != null && t == null && m != null && m != b) clashes += what }

        fun assets(base: Project, mine: Project, theirs: Project, tracks: List<Track>): List<AssetRef> {
            val b = base.assets.associateBy { it.id }
            val mm = mine.assets.associateBy { it.id }
            val t = theirs.assets.associateBy { it.id }
            val ids = (theirs.assets.map { it.id } + mine.assets.map { it.id }).distinct()
            val out = ids.filter { exists(b[it], mm[it], t[it], it) }.map { id ->
                val m = mm[id]; val th = t[id]
                if (m != null && th != null) pick(b[id] ?: m, m, th, id) else m ?: th!!
            }.toMutableList()
            // An item kept from one side must find its media.
            val used = tracks.flatMap { it.items }.mapNotNull { assetOf(it) }.toSet()
            for (id in used) if (out.none { it.id == id }) (mm[id] ?: t[id] ?: b[id])?.let { out += it }
            return out
        }

        private fun assetOf(item: Item): String? = when (item) {
            is Clip -> item.assetId
            is OverlayItem -> item.assetId
            is AudioItem -> item.assetId
            is StickerItem -> item.assetId
            is TextItem, is VideoFxItem -> null
        }

        private data class At(val track: String, val item: Item)

        private fun items(p: Project) = p.tracks.flatMap { t -> t.items.map { it.id to At(t.id, it) } }.toMap()

        fun tracks(base: Project, mine: Project, theirs: Project): List<Track> {
            val bi = items(base); val mi = items(mine); val ti = items(theirs)
            // Each item once: merged fields, and the track the side that moved it chose.
            val chosen = linkedMapOf<String, At>()
            for (id in (ti.keys + mi.keys).distinct()) {
                val b = bi[id]; val m = mi[id]; val t = ti[id]
                if (!exists(b, m, t, id)) continue
                chosen[id] = when {
                    m != null && t != null -> At(
                        if (b != null && m.track != b.track) m.track else t.track,
                        if (b == null) m.item else item(b.item, m.item, t.item),
                    )
                    else -> m ?: t!!
                }
            }

            val bt = base.tracks.associateBy { it.id }
            val mt = mine.tracks.associateBy { it.id }
            val tt = theirs.tracks.associateBy { it.id }
            val trackIds = order(theirs.tracks.map { it.id }, mine.tracks.map { it.id }, base.tracks.map { it.id }, moved = emptySet())
                .filter { id -> exists(bt[id], mt[id], tt[id], what = null) || chosen.values.any { it.track == id } }
            return trackIds.map { id ->
                val b = bt[id]; val m = mt[id]; val t = tt[id]
                val shape = when {
                    m != null && t != null -> Track(id, pick((b ?: m).kind, m.kind, t.kind, id),
                        muted = pick((b ?: m).muted, m.muted, t.muted, id), hidden = pick((b ?: m).hidden, m.hidden, t.hidden, id))
                    else -> (m ?: t ?: b!!).copy(items = emptyList())
                }
                val here = chosen.filterValues { it.track == id }
                val ids = itemOrder(id, here.keys, b, m, t)
                shape.copy(items = ids.map { here.getValue(it).item })
            }
        }

        /**
         * Their order, with my moves and inserts replayed onto it by neighbour: each goes right after the
         * item that precedes it in my order.
         */
        private fun itemOrder(trackId: String, keep: Set<String>, b: Track?, m: Track?, t: Track?): List<String> {
            val mineIds = m?.items?.map { it.id }.orEmpty()
            val baseIds = b?.items?.map { it.id }.orEmpty()
            val moved = if (trackId == Project.MAIN_TRACK_ID) movedBetween(baseIds, mineIds) else emptySet()
            val ordered = order(t?.items?.map { it.id }.orEmpty(), mineIds, baseIds, moved).filter { it in keep }
            return ordered + keep.filter { it !in ordered }
        }

        private fun order(theirs: List<String>, mine: List<String>, base: List<String>, moved: Set<String>): List<String> {
            val out = theirs.filterNot { it in moved }.toMutableList()
            for ((i, id) in mine.withIndex()) {
                if (id in out) continue
                val pred = (i - 1 downTo 0).map { mine[it] }.firstOrNull { it in out }
                out.add(if (pred == null) 0 else out.indexOf(pred) + 1, id)
            }
            // Items only the base had are dropped later by existence; keep the order total meanwhile.
            return out + base.filter { it !in out }
        }

        /** Items I moved: outside the longest run that kept the base order. */
        private fun movedBetween(base: List<String>, mine: List<String>): Set<String> {
            val idx = base.withIndex().associate { (i, id) -> id to i }
            val both = mine.filter { it in idx }
            val seq = both.map { idx.getValue(it) }
            val tails = mutableListOf<Int>(); val prev = IntArray(seq.size) { -1 }
            for (i in seq.indices) {
                var lo = 0; var hi = tails.size
                while (lo < hi) { val mid = (lo + hi) / 2; if (seq[tails[mid]] < seq[i]) lo = mid + 1 else hi = mid }
                if (lo > 0) prev[i] = tails[lo - 1]
                if (lo == tails.size) tails += i else tails[lo] = i
            }
            val kept = mutableSetOf<String>()
            var k = tails.lastOrNull() ?: -1
            while (k >= 0) { kept += both[k]; k = prev[k] }
            return both.filterNot { it in kept }.toSet()
        }

        private fun item(b: Item, m: Item, t: Item): Item {
            if (m == b) return t
            if (t == b || t == m) return m
            if (b::class != m::class || m::class != t::class) return pick(b, m, t, b.id)
            val json = ProjectJson.json
            val s = Item.serializer()
            val merged = obj(json.encodeToJsonElement(s, b) as JsonObject, json.encodeToJsonElement(s, m) as JsonObject, json.encodeToJsonElement(s, t) as JsonObject, b.id, top = true)
            return json.decodeFromJsonElement(s, merged)
        }

        private fun obj(b: JsonObject, m: JsonObject, t: JsonObject, what: String, top: Boolean): JsonObject {
            val keys = (b.keys + m.keys + t.keys)
            val out = linkedMapOf<String, JsonElement>()
            if (top) {
                // The window moves as one: their in-point with my out-point could cross.
                val w = keys.filter { it in windowKeys }
                val mineMoved = w.any { m[it] != b[it] }
                val src = if (mineMoved) m else t
                if (mineMoved && w.any { t[it] != b[it] && t[it] != m[it] }) clashes += what
                for (k in w) src[k]?.let { out[k] = it }
            }
            for (k in keys) {
                if (top && k in windowKeys) continue
                val bv = b[k]; val mv = m[k]; val tv = t[k]
                val v = if (bv is JsonObject && mv is JsonObject && tv is JsonObject && k !in atomicKeys) obj(bv, mv, tv, what, top = false)
                else pick(bv, mv, tv, what)
                if (v != null) out[k] = v
            }
            return JsonObject(out)
        }
    }
}
