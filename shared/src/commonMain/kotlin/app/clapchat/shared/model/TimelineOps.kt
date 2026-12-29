package app.clapchat.shared.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
fun newId(): String = Uuid.random().toString()

/** A time range in a clip's source, e.g. a silence to remove. */
@kotlinx.serialization.Serializable
data class SourceRange(val startUs: Long, val endUs: Long)

/** Limits shared by the editor UI, the server and the MCP tools, so all three refuse the same things. */
object Limits {
    /** Short side of the largest export: 4K. */
    const val MAX_EXPORT_SHORT_SIDE = 2160
    const val MIN_SPEED = 0.25
    const val MAX_SPEED = 4.0
    /** The slowest and the fastest a point of a [SpeedCurve] can be: wider than one speed for a whole clip, as it passes quickly. */
    const val MIN_CURVE_SPEED = 0.1
    /** The most the phone plays with its sound (Media3), so the preview never lies. */
    const val MAX_CURVE_SPEED = 8.0
    const val MAX_CURVE_POINTS = 12
    const val MAX_VOLUME = 2.0
    /** Shortest clip on the timeline. */
    const val MIN_CLIP_US = 100_000L
    /**
     * The server's video proxies have a keyframe at every multiple of this, and only there: the preview counts on
     * it to play from one clip into the next without restarting its decoders.
     */
    const val PROXY_KEYFRAME_US = 500_000L
    /** Pictures side by side in a video's filmstrip, evenly spread over its length. */
    const val FILMSTRIP_FRAMES = 10
    /** Frame rate of the server's video proxies. */
    const val PROXY_FPS = 30
    /** Length a still image gets when added. */
    const val IMAGE_DEFAULT_US = 3_000_000L
    /** Longest a still image can be stretched. */
    const val IMAGE_MAX_US = 60_000_000L
    const val TEXT_DEFAULT_US = 3_000_000L
    /** Longest message to the agent, in characters. */
    const val AGENT_MESSAGE_CHARS = 2_000
    /** Longest voice message; the recorder stops itself here. */
    const val AGENT_VOICE_US = 60_000_000L
    /** Largest voice upload (60 s of AAC is well under it). */
    const val AGENT_VOICE_BYTES = 8L * 1024 * 1024
    /** Longest the app waits for one agent turn's stream (the server stops a turn sooner, by its own timeout). */
    const val AGENT_STREAM_MS = 15 * 60_000L
    /** The server sends a keep-alive every 15 s: this much silence means the stream is gone. */
    const val AGENT_STREAM_IDLE_MS = 60_000L
    /** Longest voice-over take; the recorder stops itself here (and at the end of the video). */
    const val VOICE_OVER_US = 10 * 60_000_000L
    /** A sound set to step down under a voice plays at this share of its volume while the voice speaks (about -10 dB). */
    const val DUCK_LEVEL = 0.3
    /** How long it takes to step down before a voice and back up after it. */
    const val DUCK_RAMP_US = 300_000L
    /** Writes the server keeps in a project's change log. */
    const val CHANGE_LOG_ENTRIES = 200
    /** Replaced revisions the server keeps of a project, to merge late writes against. */
    const val KEPT_REVISIONS = 200
    /** An outside MCP client's writes belong to one turn until it pauses this long. */
    const val AGENT_TURN_GAP_MS = 8_000L
}

/**
 * Pure edits on a [Project]. Every function returns a new project and never throws on a bad target:
 * an unknown id or an out-of-range value leaves the project unchanged or clamped, so a stale tap or a
 * confused agent cannot corrupt the document.
 */
object TimelineOps {

    // --- reading --------------------------------------------------------------------------------

    fun mainTrack(p: Project): Track =
        p.tracks.firstOrNull { it.id == Project.MAIN_TRACK_ID } ?: Track(Project.MAIN_TRACK_ID, TrackKind.Video)

    fun clips(p: Project): List<Clip> = mainTrack(p).items.filterIsInstance<Clip>()

    fun totalDurationUs(p: Project): Long = clips(p).sumOf { it.durationUs }

    fun clipStartUs(p: Project, clipId: String): Long? {
        var t = 0L
        for (c in clips(p)) {
            if (c.id == clipId) return t
            t += c.durationUs
        }
        return null
    }

    /** The clip under [timeUs] and the offset into it; the end of the timeline maps to the last clip. */
    fun clipAt(p: Project, timeUs: Long): Pair<Clip, Long>? {
        var t = 0L
        val all = clips(p)
        for (c in all) {
            if (timeUs < t + c.durationUs) return c to max(0, timeUs - t)
            t += c.durationUs
        }
        return all.lastOrNull()?.let { it to it.durationUs }
    }

    /** The place in the sequence, from 1, of the clip under a time: the number people call it by. 0 when there are no clips. */
    fun clipNumberAt(p: Project, timeUs: Long): Int = clipAt(p, timeUs)?.first?.let { clips(p).indexOf(it) + 1 } ?: 0

    /** Clip edges in timeline time, for snapping. */
    fun edgesUs(p: Project): List<Long> {
        var t = 0L
        val edges = mutableListOf(0L)
        for (c in clips(p)) { t += c.durationUs; edges += t }
        return edges
    }

    fun asset(p: Project, id: String): AssetRef? = p.assets.firstOrNull { it.id == id }

    /** Text layers the user placed; automatic captions are in [captions]. */
    fun textItems(p: Project): List<TextItem> = p.tracks.filter { it.kind == TrackKind.Text && it.id != CAPTIONS_TRACK_ID }.flatMap { it.items }.filterIsInstance<TextItem>()

    /** Every text that shows in the video: layers and captions. */
    fun allTexts(p: Project): List<TextItem> = p.tracks.filter { it.kind == TrackKind.Text }.flatMap { it.items }.filterIsInstance<TextItem>()

    fun music(p: Project): AudioItem? = p.tracks.firstOrNull { it.id == MUSIC_TRACK_ID }?.items?.filterIsInstance<AudioItem>()?.firstOrNull()

    /** Every sound on the `sound-N` rows (music, sound effects, voice-overs, sounds taken out of clips), row by row. */
    fun sounds(p: Project): List<AudioItem> = soundRows(p).flatten()

    /** The sound rows top to bottom, each one's sounds in time order; a row never holds two sounds that overlap. */
    fun soundRows(p: Project): List<List<AudioItem>> = soundTracks(p).map { t -> t.items.filterIsInstance<AudioItem>().sortedBy { it.startUs } }

    private fun soundTracks(p: Project): List<Track> = p.tracks.filter { it.id.startsWith(SOUND_TRACK_PREFIX) }

    fun overlays(p: Project): List<OverlayItem> = p.tracks.filter { it.kind == TrackKind.Video && it.id != Project.MAIN_TRACK_ID }
        .flatMap { it.items }.filterIsInstance<OverlayItem>()

    /** Overlays on as few rows as keep them from overlapping: each, in layer order, on the first row with room for it. */
    fun overlayRows(p: Project): List<List<OverlayItem>> {
        val rows = mutableListOf<MutableList<OverlayItem>>()
        overlays(p).forEach { o ->
            val row = rows.firstOrNull { r -> r.none { it.startUs < o.startUs + o.durationUs && o.startUs < it.startUs + it.durationUs } }
            if (row != null) row += o else rows += mutableListOf(o)
        }
        return rows
    }

    fun captions(p: Project): List<TextItem> = p.tracks.firstOrNull { it.id == CAPTIONS_TRACK_ID }?.items?.filterIsInstance<TextItem>() ?: emptyList()

    fun item(p: Project, id: String): Item? = p.tracks.firstNotNullOfOrNull { t -> t.items.firstOrNull { it.id == id } }

    /** Stickers, in the order they were added (the last one is drawn on top). */
    fun stickers(p: Project): List<StickerItem> = p.tracks.firstOrNull { it.id == STICKER_TRACK_ID }?.items?.filterIsInstance<StickerItem>() ?: emptyList()

    /** Video effects over stretches of time, in the order they were added. */
    fun fxItems(p: Project): List<VideoFxItem> = p.tracks.firstOrNull { it.id == FX_TRACK_ID }?.items?.filterIsInstance<VideoFxItem>() ?: emptyList()

    const val TEXT_TRACK_ID = "text"
    const val STICKER_TRACK_ID = "stickers"
    const val FX_TRACK_ID = "fx"
    const val MUSIC_TRACK_ID = "music"
    const val CAPTIONS_TRACK_ID = "captions"
    const val OVERLAY_TRACK_PREFIX = "overlay-"
    const val SOUND_TRACK_PREFIX = "sound-"

    // --- main track edits ---------------------------------------------------------------------

    /** Appends media as clips, or inserts them after [afterClipId]. Audio files become the music track. */
    fun addMedia(p: Project, media: List<AssetRef>, afterClipId: String? = null, id: () -> String = ::newId): Project {
        var project = p.copy(assets = (p.assets + media).distinctBy { it.id })
        val newClips = media.filter { it.kind != MediaKind.Audio }.map { a ->
            val out = if (a.kind == MediaKind.Image) Limits.IMAGE_DEFAULT_US else a.durationUs
            Clip(id = id(), assetId = a.id, sourceInUs = 0, sourceOutUs = max(out, Limits.MIN_CLIP_US))
        }
        media.lastOrNull { it.kind == MediaKind.Audio }?.let { project = setMusic(project, it.id, id = id) }
        if (newClips.isEmpty()) return project
        return updateClips(project) { list ->
            val at = afterClipId?.let { a -> list.indexOfFirst { it.id == a } }?.takeIf { it >= 0 }?.plus(1) ?: list.size
            list.toMutableList().apply { addAll(at, newClips) }
        }
    }

    /**
     * Puts a clip of [media] at [index] of the sequence (0 = first; null or past the end = last), playing its source
     * from [sourceInUs] to [sourceOutUs] (null: to the end, a still its usual length), clamped to the media.
     */
    fun insertClip(p: Project, media: AssetRef, index: Int? = null, sourceInUs: Long = 0, sourceOutUs: Long? = null, id: () -> String = ::newId): Project {
        if (media.kind == MediaKind.Audio) return p
        val out = sourceOutUs ?: if (media.kind == MediaKind.Image) sourceInUs + Limits.IMAGE_DEFAULT_US else media.durationUs
        val clip = Clip(id = id(), assetId = media.id, sourceInUs = 0, sourceOutUs = max(out, Limits.MIN_CLIP_US))
        val withClip = updateClips(p.copy(assets = (p.assets + media).distinctBy { it.id })) { list ->
            list.toMutableList().apply { add((index ?: size).coerceIn(0, size), clip) }
        }
        return trimClip(withClip, clip.id, sourceInUs, out)
    }

    fun moveClip(p: Project, fromIndex: Int, toIndex: Int): Project = updateClips(p) { list ->
        if (fromIndex !in list.indices) return@updateClips list
        val to = toIndex.coerceIn(0, list.lastIndex)
        list.toMutableList().apply { add(to, removeAt(fromIndex)) }
    }

    /** Sets the source window; clamped to the media and to [Limits.MIN_CLIP_US] of timeline time. */
    fun trimClip(p: Project, clipId: String, sourceInUs: Long, sourceOutUs: Long): Project = mapClip(p, clipId) { c ->
        val maxOut = sourceMaxUs(p, c)
        val inUs = sourceInUs.coerceIn(0, latestIn(c, maxOut))
        val minOut = earliestOut(c, inUs)
        c.copy(sourceInUs = inUs, sourceOutUs = sourceOutUs.coerceIn(minOut, max(minOut, maxOut)))
    }

    /** The first source time at which a window starting at [inUs] has played for [Limits.MIN_CLIP_US]. */
    private fun earliestOut(r: Retimed, inUs: Long): Long = r.speedCurve?.let { it.sourceUs(it.clockUs(inUs.toDouble()) + Limits.MIN_CLIP_US).toLong() + 1 }
        ?: (inUs + (Limits.MIN_CLIP_US * r.speed).toLong())

    /** The last source time a window ending at [outUs] can start from and still play for [Limits.MIN_CLIP_US]. */
    private fun latestIn(r: Retimed, outUs: Long): Long = max(0, r.speedCurve?.let { it.sourceUs(it.clockUs(outUs.toDouble()) - Limits.MIN_CLIP_US).toLong() - 1 }
        ?: (outUs - (Limits.MIN_CLIP_US * r.speed).toLong()))

    /** Makes a clip last [durationUs] on the timeline by moving its end; it cannot outlast its media. */
    fun setClipLength(p: Project, clipId: String, durationUs: Long): Project {
        val c = clips(p).firstOrNull { it.id == clipId } ?: return p
        val out = if (c.speedCurve != null) c.sourceAt(max(0, durationUs)) else c.sourceInUs + min((max(0, durationUs) * c.speed).roundToLong(), sourceMaxUs(p, c))
        return trimClip(p, clipId, c.sourceInUs, out)
    }

    /** Splits the clip under [atUs]; refuses a cut closer than [Limits.MIN_CLIP_US] to an edge. */
    fun split(p: Project, atUs: Long, id: () -> String = ::newId): Project {
        val (clip, offset) = clipAt(p, atUs) ?: return p
        if (offset < Limits.MIN_CLIP_US || clip.durationUs - offset < Limits.MIN_CLIP_US) return p
        val cutSource = clip.sourceAt(offset)
        val first = clip.copy(sourceOutUs = cutSource, transitionOut = null)
        val second = clip.copy(id = id(), sourceInUs = cutSource)
        return updateClips(p) { list -> list.flatMap { if (it.id == clip.id) listOf(first, second) else listOf(it) } }
    }

    fun delete(p: Project, itemId: String): Project = p.copy(
        tracks = p.tracks.map { t -> t.copy(items = t.items.filterNot { it.id == itemId }) },
    ).let(::normalize)

    /**
     * Where the playhead goes when [itemId] is deleted: what was under it stays there, and from inside
     * a deleted clip it lands on the start of what follows. Only clips of the main track move time.
     */
    fun playheadAfterDelete(p: Project, itemId: String, playheadUs: Long): Long {
        val start = clipStartUs(p, itemId) ?: return playheadUs
        val length = clips(p).first { it.id == itemId }.durationUs
        val moved = if (playheadUs <= start) playheadUs else max(start, playheadUs - length)
        return moved.coerceAtMost(totalDurationUs(delete(p, itemId)))
    }

    fun duplicate(p: Project, clipId: String, id: () -> String = ::newId): Project {
        stickers(p).firstOrNull { it.id == clipId }?.let { s ->
            return addLayerItem(p, STICKER_TRACK_ID, s.copy(id = id(), startUs = s.startUs + s.durationUs))
        }
        fxItems(p).firstOrNull { it.id == clipId }?.let { f ->
            return addLayerItem(p, FX_TRACK_ID, f.copy(id = id(), startUs = f.startUs + f.durationUs))
        }
        val overlay = overlays(p).firstOrNull { it.id == clipId }
        if (overlay != null) {
            val a = asset(p, overlay.assetId) ?: return p
            val added = addOverlay(p, a, overlay.startUs + overlay.durationUs, id)
            val copy = overlays(added).last()
            return updateOverlay(added, copy.id) { overlay.copy(id = copy.id, startUs = copy.startUs) }
        }
        return updateClips(p) { list -> list.flatMap { if (it.id == clipId) listOf(it, it.copy(id = id())) else listOf(it) } }
    }

    fun setSpeed(p: Project, clipId: String, speed: Double): Project = mapClip(p, clipId) { c ->
        val s = speed.coerceIn(Limits.MIN_SPEED, Limits.MAX_SPEED)
        // Keep the clip at least MIN_CLIP_US long on the timeline at the new speed.
        val minSource = (Limits.MIN_CLIP_US * s).toLong()
        val out = max(c.sourceOutUs, min(c.sourceInUs + minSource, sourceMaxUs(p, c)))
        c.copy(speed = s, speedCurve = null, sourceOutUs = out)
    }

    fun hasSpeedCurves(p: Project): Boolean = p.tracks.any { t -> t.items.any { (it as? Retimed)?.speedCurve != null } }

    /** Plays a video clip along [curve]; null puts it back to normal speed. */
    fun setSpeedCurve(p: Project, clipId: String, curve: SpeedCurve?): Project {
        val c = clips(p).firstOrNull { it.id == clipId } ?: return p
        if (curve != null && asset(p, c.assetId)?.kind == MediaKind.Image) return p
        val next = curve?.clamped() ?: return if (c.speedCurve == null) p else setSpeed(p, clipId, 1.0)
        return mapClip(p, clipId) {
            val curved = it.copy(speed = 1.0, speedCurve = next)
            curved.copy(sourceOutUs = max(curved.sourceOutUs, min(earliestOut(curved, curved.sourceInUs), sourceMaxUs(p, curved))))
        }
    }

    fun setVolume(p: Project, itemId: String, volume: Double): Project = mapItems(p) { item ->
        val v = volume.coerceIn(0.0, Limits.MAX_VOLUME)
        when {
            item.id != itemId -> item
            item is Clip -> item.copy(volume = v)
            item is AudioItem -> item.copy(volume = v)
            item is OverlayItem -> item.copy(volume = v)
            else -> item
        }
    }

    fun setMuted(p: Project, itemId: String, muted: Boolean): Project = mapItems(p) { item ->
        when {
            item.id != itemId -> item
            item is Clip -> item.copy(muted = muted)
            item is AudioItem -> item.copy(muted = muted)
            item is OverlayItem -> item.copy(muted = muted)
            else -> item
        }
    }

    /** Sets the transition from [clipId] into the next clip; the last clip cannot have one. */
    fun setTransition(p: Project, clipId: String, kind: TransitionKind, durationUs: Long = Transition.DEFAULT_DURATION_US): Project {
        val list = clips(p)
        val i = list.indexOfFirst { it.id == clipId }
        if (i < 0 || i == list.lastIndex) return p
        val t = if (kind == TransitionKind.Cut) null else Transition(kind, durationUs)
        return normalize(mapClip(p, clipId) { it.copy(transitionOut = t) })
    }

    fun setFormat(p: Project, format: AspectFormat): Project = p.copy(format = format)

    fun rename(p: Project, name: String): Project = p.copy(name = name.trim().ifEmpty { p.name })

    // --- text and music ---------------------------------------------------------------------

    /** A new text layer at [atUs]; it takes the look of the last text added, so a series of titles match. */
    fun addText(p: Project, text: String, atUs: Long, id: () -> String = ::newId): Project {
        val total = max(totalDurationUs(p), Limits.MIN_CLIP_US)
        val start = atUs.coerceIn(0, max(0, total - Limits.MIN_CLIP_US))
        val style = textItems(p).lastOrNull()?.style ?: TextStyle()
        val item = TextItem(id = id(), text = text, startUs = start, durationUs = min(Limits.TEXT_DEFAULT_US, total - start), style = style)
        val tracks = ensureTrack(p.tracks, TEXT_TRACK_ID, TrackKind.Text)
        return p.copy(tracks = tracks.map { if (it.id == TEXT_TRACK_ID) it.copy(items = it.items + item) else it })
    }

    fun updateText(p: Project, itemId: String, change: (TextItem) -> TextItem): Project = mapItems(p) { item ->
        if (item is TextItem && item.id == itemId) clampText(change(item)) else item
    }

    /** One music track in 0.1: replaces what is there, starting at 0 and cut to the video's length. */
    fun setMusic(p: Project, assetId: String, volume: Double = 1.0, id: () -> String = ::newId): Project {
        val tracks = ensureTrack(p.tracks, MUSIC_TRACK_ID, TrackKind.Audio)
        val item = AudioItem(id = id(), assetId = assetId, startUs = 0, sourceInUs = 0, sourceOutUs = 0, volume = volume.coerceIn(0.0, Limits.MAX_VOLUME))
        return normalize(p.copy(tracks = tracks.map { if (it.id == MUSIC_TRACK_ID) it.copy(items = listOf(item)) else it }))
    }

    // --- sounds: voice-over and audio taken out of clips --------------------------------------

    /** A clip whose sound can be taken out: a video with sound that is not muted. */
    fun canExtractAudio(p: Project, clipId: String): Boolean {
        val c = clips(p).firstOrNull { it.id == clipId } ?: return false
        val a = asset(p, c.assetId) ?: return false
        return a.kind == MediaKind.Video && a.hasAudio && !c.muted
    }

    /**
     * Takes a clip's sound out to a sound of its own under it: same place, length, speed and volume, its sound
     * fades with it. The clip is muted, so the sound plays once; the new sound moves, trims and splits by itself.
     */
    fun extractAudio(p: Project, clipId: String, id: () -> String = ::newId): Project {
        if (!canExtractAudio(p, clipId)) return p
        val c = clips(p).first { it.id == clipId }
        val start = clipStartUs(p, clipId) ?: return p
        val sound = AudioItem(
            id = id(), assetId = c.assetId, startUs = start, sourceInUs = c.sourceInUs, sourceOutUs = c.sourceOutUs,
            volume = c.volume, speed = c.speed, speedCurve = c.speedCurve, role = AudioRole.Extracted, effects = c.effects.filterIsInstance<AudioFadeEffect>(),
        )
        val muted = mapClip(p, clipId) { it.copy(muted = true, effects = it.effects.filterNot { e -> e is AudioFadeEffect }) }
        return addSound(muted, sound)
    }

    /** A recorded voice at [atUs] (the playhead when recording started), as long as the take. */
    fun addVoice(p: Project, media: AssetRef, atUs: Long, id: () -> String = ::newId): Project {
        if (media.kind != MediaKind.Audio) return p
        val total = max(totalDurationUs(p), Limits.MIN_CLIP_US)
        val start = atUs.coerceIn(0, max(0, total - Limits.MIN_CLIP_US))
        val sound = AudioItem(id = id(), assetId = media.id, startUs = start, sourceInUs = 0, sourceOutUs = max(media.durationUs, Limits.MIN_CLIP_US), role = AudioRole.Voice)
        return addSound(p.copy(assets = (p.assets.filterNot { it.id == media.id } + media)), sound)
    }

    /**
     * Moves a sound in time and sets its source window, clamped to its media and the video. With [settle], a sound
     * that now overlaps another on its row moves to a row where it fits; a drag on the timeline settles only when
     * the finger lifts ([moveSoundToRow]), so rows do not jump under the finger.
     */
    fun placeSound(p: Project, itemId: String, startUs: Long, sourceInUs: Long, sourceOutUs: Long, settle: Boolean = true): Project {
        if (sounds(p).none { it.id == itemId }) return p
        val placed = mapItems(p) { item -> if (item is AudioItem && item.id == itemId) clampSound(p, item.copy(startUs = startUs, sourceInUs = sourceInUs, sourceOutUs = sourceOutUs)) else item }
        return if (settle) settleSound(placed, itemId) else placed
    }

    /** A sound overlapping another on its row goes to the first row where it fits, or to a new row at the bottom. */
    fun settleSound(p: Project, itemId: String): Project {
        val tracks = soundTracks(p)
        val from = tracks.indexOfFirst { t -> t.items.any { it.id == itemId } }
        if (from < 0) return p
        val item = tracks[from].items.first { it.id == itemId } as AudioItem
        if (fits(tracks[from], item)) return p
        val to = tracks.indexOfFirst { it.id != tracks[from].id && fits(it, item) }
        return moveSoundToRow(p, itemId, if (to >= 0) to else tracks.size)
    }

    /** Sets whether a sound steps down under voice-overs. */
    fun setDuck(p: Project, itemId: String, on: Boolean): Project = mapItems(p) { item ->
        if (item is AudioItem && item.id == itemId) item.copy(duckUnderVoice = on) else item
    }

    /**
     * Rows for documents written before a row could hold more than one sound (schema 4): each sound takes the
     * first row where it overlaps nothing placed before it, in the order they were added, as the timeline drew them.
     */
    fun packSoundRows(p: Project): Project {
        val tracks = soundTracks(p)
        if (tracks.all { it.items.size <= 1 } && tracks.size > 1) {
            val rows = mutableListOf<MutableList<Item>>()
            for (a in tracks.flatMap { it.items }.filterIsInstance<AudioItem>()) {
                val row = rows.firstOrNull { r -> r.none { b -> b is AudioItem && a.startUs < b.startUs + b.durationUs && b.startUs < a.startUs + a.durationUs } }
                if (row != null) row += a else rows += mutableListOf<Item>(a)
            }
            val ids = tracks.map { it.id }
            val packed = rows.mapIndexed { i, items -> Track(ids[i], TrackKind.Audio, items) }
            val firstAt = p.tracks.indexOfFirst { it.id.startsWith(SOUND_TRACK_PREFIX) }
            val others = p.tracks.filterNot { it.id.startsWith(SOUND_TRACK_PREFIX) }.toMutableList()
            others.addAll(firstAt.coerceAtMost(others.size), packed)
            return p.copy(tracks = others)
        }
        return p
    }

    /** Splits a sound at timeline [atUs]; the halves share its row. Refuses a cut closer than [Limits.MIN_CLIP_US] to an edge. */
    fun splitSound(p: Project, itemId: String, atUs: Long, id: () -> String = ::newId): Project {
        val a = sounds(p).firstOrNull { it.id == itemId } ?: return p
        val offset = atUs - a.startUs
        if (offset < Limits.MIN_CLIP_US || a.durationUs - offset < Limits.MIN_CLIP_US) return p
        val cut = a.sourceAt(offset)
        val fade = a.effects.filterIsInstance<AudioFadeEffect>().firstOrNull()
        fun withFade(x: AudioItem, f: AudioFadeEffect?) = x.copy(effects = x.effects.filterNot { it is AudioFadeEffect } + listOfNotNull(f?.takeIf { it.inUs > 0 || it.outUs > 0 }))
        val first = withFade(a.copy(sourceOutUs = cut), fade?.copy(outUs = 0))
        val second = withFade(a.copy(id = id(), startUs = a.startUs + offset, sourceInUs = cut), fade?.copy(inUs = 0))
        // The halves touch, so the second stays on the same row, right after the first.
        return normalize(p.copy(tracks = p.tracks.map { t -> t.copy(items = t.items.flatMap { if (it.id == itemId) listOf(first, second) else listOf(it) }) }))
    }

    /** Puts [sound] on the first row where it overlaps nothing, or on a new row under the others. */
    private fun addSound(p: Project, sound: AudioItem): Project {
        val placed = clampSound(p, sound)
        val row = soundTracks(p).firstOrNull { fits(it, placed) }
        if (row != null) return normalize(p.copy(tracks = p.tracks.map { if (it.id == row.id) it.copy(items = it.items + placed) else it }))
        return normalize(p.copy(tracks = p.tracks + Track(newSoundTrackId(p), TrackKind.Audio, listOf(placed))))
    }

    private fun newSoundTrackId(p: Project): String {
        val used = p.tracks.map { it.id }.toSet()
        return generateSequence(1) { it + 1 }.map { "$SOUND_TRACK_PREFIX$it" }.first { it !in used }
    }

    private fun fits(track: Track, a: AudioItem): Boolean = track.items.none { b ->
        b.id != a.id && b is AudioItem && a.startUs < b.startUs + b.durationUs && b.startUs < a.startUs + a.durationUs
    }

    /**
     * Music or a sound effect from the library or the phone at [atUs] (the playhead), as long as the file or the
     * rest of the video. Music steps down under voices unless the last music added was set not to.
     */
    fun addAudio(p: Project, media: AssetRef, atUs: Long, role: AudioRole, id: () -> String = ::newId): Project {
        if (media.kind != MediaKind.Audio || role == AudioRole.Voice || role == AudioRole.Extracted) return p
        val total = max(totalDurationUs(p), Limits.MIN_CLIP_US)
        val start = (if (atUs >= total - Limits.MIN_CLIP_US) 0L else atUs).coerceIn(0, max(0, total - Limits.MIN_CLIP_US))
        val duck = role == AudioRole.Music && (sounds(p).lastOrNull { it.role == AudioRole.Music }?.duckUnderVoice ?: true)
        val sound = AudioItem(id = id(), assetId = media.id, startUs = start, sourceInUs = 0, sourceOutUs = max(media.durationUs, Limits.MIN_CLIP_US),
            role = role, duckUnderVoice = duck)
        return addSound(p.copy(assets = (p.assets.filterNot { it.id == media.id } + media)), sound)
    }

    /**
     * Moves a sound to row [row] (0 = top; the number of rows makes a new row at the bottom). Where it would overlap
     * a sound already there, a new row opens at that place and the rows under it move down; a row left empty goes.
     */
    fun moveSoundToRow(p: Project, itemId: String, row: Int): Project {
        val tracks = soundTracks(p)
        val from = tracks.indexOfFirst { t -> t.items.any { it.id == itemId } }
        if (from < 0) return p
        val item = tracks[from].items.first { it.id == itemId } as AudioItem
        val target = row.coerceIn(0, tracks.size)
        if (target == from && fits(tracks[from], item)) return p
        // Alone on its row and dropped just under it: it already is a row of its own.
        if (target == from + 1 && tracks[from].items.size == 1 && (target == tracks.size || !fits(tracks[target], item))) return p
        val without = p.tracks.map { t -> if (t.id == tracks[from].id) t.copy(items = t.items.filterNot { it.id == itemId }) else t }
        val dest = tracks.getOrNull(target)?.takeIf { target != from && fits(it, item) }
        val moved = if (dest != null) without.map { if (it.id == dest.id) it.copy(items = it.items + item) else it }
        else {
            // A new row at [target]: before the track now at that place, or after the last sound row.
            val fresh = Track(newSoundTrackId(p), TrackKind.Audio, listOf(item))
            val anchor = tracks.getOrNull(target)?.id
            val at = if (anchor != null) without.indexOfFirst { it.id == anchor } else without.indexOfLast { it.id.startsWith(SOUND_TRACK_PREFIX) } + 1
            without.toMutableList().apply { add(if (at <= 0) size else at, fresh) }
        }
        return normalize(p.copy(tracks = moved))
    }

    // --- clip look: crop, rotation, canvas, effects, keyframes --------------------------------

    /** Changes a clip or overlay through [change], then clamps what it touched to valid values. */
    fun updateClip(p: Project, itemId: String, change: (Clip) -> Clip): Project = mapClip(p, itemId) { clampLook(change(it)) }

    fun updateOverlay(p: Project, itemId: String, change: (OverlayItem) -> OverlayItem): Project = mapItems(p) { item ->
        if (item is OverlayItem && item.id == itemId) clampOverlay(p, change(item)) else item
    }

    /** Applies [change] to the transform of any visual item. */
    fun setTransform(p: Project, itemId: String, change: (Transform) -> Transform): Project = mapItems(p) { item ->
        when {
            item.id != itemId -> item
            item is Clip -> clampLook(item.copy(transform = change(item.transform)))
            item is OverlayItem -> clampOverlay(p, item.copy(transform = change(item.transform)))
            item is TextItem -> clampText(item.copy(transform = change(item.transform)))
            item is StickerItem -> clampSticker(item.copy(transform = change(item.transform)))
            else -> item
        }
    }

    /**
     * Sets the look of a visual item at item-local [localUs] from the preview's gestures. An item with diamonds
     * gets one there (the one under the playhead changes, between two a new one appears), as in a good mobile
     * video editor; an item without changes its own transform.
     */
    fun transformAt(p: Project, itemId: String, localUs: Long, change: (Transform) -> Transform): Project {
        val (base, keys) = look(item(p, itemId)) ?: return p
        if (keyframeTimes(keys).isEmpty()) return setTransform(p, itemId) { change(it) }
        val next = change(transformAt(base, keys, localUs))
        val values = mapOf(AnimatedProperty.X to next.x, AnimatedProperty.Y to next.y, AnimatedProperty.Scale to next.scale,
            AnimatedProperty.Rotation to next.rotation, AnimatedProperty.Opacity to next.opacity)
        // A new diamond between two takes the curve of the one before it, so the motion keeps its feel.
        val easing = easingAt(keys, localUs) ?: keyframeTimes(keys).lastOrNull { it <= localUs }?.let { easingAt(keys, it) } ?: Easing.EaseInOut
        return pasteKeyframe(p, itemId, localUs, values, easing)
    }

    /** Rotates by a quarter turn clockwise, as the Rotate button does. */
    fun rotateQuarter(p: Project, itemId: String): Project = setTransform(p, itemId) { it.copy(rotation = ((it.rotation + 90) % 360 + 360) % 360) }

    /** Adds [effect], replacing one of the same kind; a neutral colour or an empty fade removes it. */
    fun setEffect(p: Project, itemId: String, effect: Effect): Project = mapItems(p) { item ->
        if (item.id != itemId) return@mapItems item
        val neutral = (effect is ColorEffect && effect.isNeutral) || (effect is FadeEffect && effect.inUs == 0L && effect.outUs == 0L) ||
            (effect is AudioFadeEffect && effect.inUs == 0L && effect.outUs == 0L)
        val kept = item.effects.filterNot { it::class == effect::class }
        val next = if (neutral) kept else kept + clampEffect(effect)
        withEffects(item, next)
    }

    fun removeEffect(p: Project, itemId: String, kind: kotlin.reflect.KClass<out Effect>): Project = mapItems(p) { item ->
        if (item.id != itemId) item else withEffects(item, item.effects.filterNot { kind.isInstance(it) })
    }

    inline fun <reified T : Effect> effect(item: Item?): T? = item?.effects?.filterIsInstance<T>()?.firstOrNull()

    /** Sets a keyframe at item-local [atUs]; one closer than [KEYFRAME_SNAP_US] to an existing one replaces it. */
    fun setKeyframe(p: Project, itemId: String, property: AnimatedProperty, atUs: Long, value: Double, easing: Easing = Easing.EaseInOut): Project =
        mapKeyframes(p, itemId) { tracks, length ->
            val at = atUs.coerceIn(0, max(0, length))
            val old = tracks.firstOrNull { it.property == property }?.keyframes ?: emptyList()
            val next = (old.filterNot { abs(it.atUs - at) < KEYFRAME_SNAP_US } + Keyframe(at, value, easing)).sortedBy { it.atUs }
            tracks.filterNot { it.property == property } + KeyframeTrack(property, next)
        }

    /** Removes every keyframe within [KEYFRAME_SNAP_US] of [atUs], on all properties. */
    fun removeKeyframesAt(p: Project, itemId: String, atUs: Long): Project = mapKeyframes(p, itemId) { tracks, _ ->
        tracks.map { t -> t.copy(keyframes = t.keyframes.filterNot { abs(it.atUs - atUs) < KEYFRAME_SNAP_US }) }.filter { it.keyframes.isNotEmpty() }
    }

    /** Replaces the keyframes of one property, e.g. the path an automatic reframe computed. */
    fun setKeyframes(p: Project, itemId: String, property: AnimatedProperty, keyframes: List<Keyframe>): Project = mapKeyframes(p, itemId) { tracks, length ->
        val clamped = keyframes.map { it.copy(atUs = it.atUs.coerceIn(0, max(0, length))) }.sortedBy { it.atUs }.distinctBy { it.atUs }
        tracks.filterNot { it.property == property } + listOfNotNull(KeyframeTrack(property, clamped).takeIf { clamped.isNotEmpty() })
    }

    fun clearKeyframes(p: Project, itemId: String): Project = mapKeyframes(p, itemId) { _, _ -> emptyList() }

    /** The value of [property] at item-local [atUs]: the keyframes when there are any, else [fallback]. */
    fun valueAt(keyframes: List<KeyframeTrack>, property: AnimatedProperty, atUs: Long, fallback: Double): Double {
        val ks = keyframes.firstOrNull { it.property == property }?.keyframes?.takeIf { it.isNotEmpty() } ?: return fallback
        if (atUs <= ks.first().atUs) return ks.first().value
        if (atUs >= ks.last().atUs) return ks.last().value
        val i = ks.indexOfLast { it.atUs <= atUs }
        val a = ks[i]; val b = ks[i + 1]
        val t = (atUs - a.atUs).toDouble() / (b.atUs - a.atUs)
        return a.value + (b.value - a.value) * KeyframeCurves.ease(t, a.easing)
    }

    /** The transform of an item at item-local [atUs], keyframes applied. */
    fun transformAt(transform: Transform, keyframes: List<KeyframeTrack>, atUs: Long): Transform = Transform(
        x = valueAt(keyframes, AnimatedProperty.X, atUs, transform.x),
        y = valueAt(keyframes, AnimatedProperty.Y, atUs, transform.y),
        scale = valueAt(keyframes, AnimatedProperty.Scale, atUs, transform.scale),
        rotation = valueAt(keyframes, AnimatedProperty.Rotation, atUs, transform.rotation),
        opacity = valueAt(keyframes, AnimatedProperty.Opacity, atUs, transform.opacity),
    )

    const val KEYFRAME_SNAP_US = 100_000L

    /** The properties a diamond keys: the whole look of the item at that instant. */
    val KEYED = listOf(AnimatedProperty.X, AnimatedProperty.Y, AnimatedProperty.Scale, AnimatedProperty.Rotation, AnimatedProperty.Opacity)

    /** Transform and keyframes of a visual item (clip, overlay, text); null for anything else. */
    fun look(item: Item?): Pair<Transform, List<KeyframeTrack>>? = when (item) {
        is Clip -> item.transform to item.keyframes
        is OverlayItem -> item.transform to item.keyframes
        is TextItem -> item.transform to item.keyframes
        is StickerItem -> item.transform to item.keyframes
        else -> null
    }

    /** Where a visual item starts on the timeline and how long it lasts; null for anything else. */
    fun span(p: Project, itemId: String): Pair<Long, Long>? = when (val item = item(p, itemId)) {
        is Clip -> clipStartUs(p, itemId)?.let { it to item.durationUs }
        is OverlayItem -> item.startUs to item.durationUs
        is TextItem -> item.startUs to item.durationUs
        is StickerItem -> item.startUs to item.durationUs
        else -> null
    }

    /** The item-local times that hold a keyframe of any property, each once, in order: the diamonds. */
    fun keyframeTimes(keyframes: List<KeyframeTrack>): List<Long> {
        val all = keyframes.flatMap { t -> t.keyframes.map { it.atUs } }.sorted()
        // Keys of different properties set by one tap land on the same time; close ones read as one diamond.
        return all.fold(mutableListOf()) { out, at -> if (out.isEmpty() || at - out.last() >= KEYFRAME_SNAP_US) out += at; out }
    }

    /** The diamond within [KEYFRAME_SNAP_US] of item-local [atUs], if any. */
    fun keyframeNear(keyframes: List<KeyframeTrack>, atUs: Long): Long? =
        keyframeTimes(keyframes).filter { abs(it - atUs) < KEYFRAME_SNAP_US }.minByOrNull { abs(it - atUs) }

    /** The next diamond after item-local [atUs] (or the one before, when not [forward]); a diamond at [atUs] is skipped. */
    fun neighbourKeyframe(keyframes: List<KeyframeTrack>, atUs: Long, forward: Boolean): Long? {
        val times = keyframeTimes(keyframes)
        return if (forward) times.firstOrNull { it - atUs >= KEYFRAME_SNAP_US } else times.lastOrNull { atUs - it >= KEYFRAME_SNAP_US }
    }

    /** The easing of the diamond at [atUs]: the curve that leaves it towards the next one. */
    fun easingAt(keyframes: List<KeyframeTrack>, atUs: Long): Easing? =
        keyframes.flatMap { it.keyframes }.firstOrNull { abs(it.atUs - atUs) < KEYFRAME_SNAP_US }?.easing

    /**
     * The diamond button: with a diamond at item-local [localUs] it removes it; anywhere else it keys the whole
     * look the item has there (position, zoom, rotation, opacity), leaving towards the next one with [easing].
     */
    fun toggleKeyframe(p: Project, itemId: String, localUs: Long, easing: Easing = Easing.EaseInOut): Project {
        val (base, keys) = look(item(p, itemId)) ?: return p
        if (keyframeNear(keys, localUs) != null) return removeKeyframesAt(p, itemId, localUs)
        return pasteKeyframe(p, itemId, localUs, valuesAt(base, keys, localUs), easing)
    }

    /** The look at item-local [atUs] as one value per keyed property, e.g. to copy a diamond. */
    fun valuesAt(base: Transform, keyframes: List<KeyframeTrack>, atUs: Long): Map<AnimatedProperty, Double> {
        val t = transformAt(base, keyframes, atUs)
        return mapOf(AnimatedProperty.X to t.x, AnimatedProperty.Y to t.y, AnimatedProperty.Scale to t.scale,
            AnimatedProperty.Rotation to t.rotation, AnimatedProperty.Opacity to t.opacity)
    }

    /** Keys [values] at item-local [atUs], replacing a diamond already there. */
    fun pasteKeyframe(p: Project, itemId: String, atUs: Long, values: Map<AnimatedProperty, Double>, easing: Easing = Easing.EaseInOut): Project {
        var out = p
        val at = keyframeNear(look(item(p, itemId))?.second.orEmpty(), atUs) ?: atUs
        values.forEach { (prop, v) -> out = setKeyframe(out, itemId, prop, at, clampValue(prop, v), easing) }
        return out
    }

    /** Sets the curve that leaves the diamond at item-local [atUs], on every property it keys. */
    fun setEasingAt(p: Project, itemId: String, atUs: Long, easing: Easing): Project = mapKeyframes(p, itemId) { tracks, _ ->
        tracks.map { t -> t.copy(keyframes = t.keyframes.map { if (abs(it.atUs - atUs) < KEYFRAME_SNAP_US) it.copy(easing = easing) else it }) }
    }

    /**
     * A slow zoom over the whole item (the "Ken Burns" look of a photo): its current look at the start, the same
     * framing zoomed in by [zoom] at the end, at a steady pace. Other diamonds of position and zoom give way to it.
     */
    fun slowZoom(p: Project, itemId: String, zoom: Double = SLOW_ZOOM): Project {
        val (base, keys) = look(item(p, itemId)) ?: return p
        val length = span(p, itemId)?.second ?: return p
        val start = valuesAt(base, keys, 0)
        val end = start + (AnimatedProperty.Scale to start.getValue(AnimatedProperty.Scale) * zoom)
        var out = mapKeyframes(p, itemId) { _, _ -> emptyList() }
        out = pasteKeyframe(out, itemId, 0, start, Easing.Linear)
        return pasteKeyframe(out, itemId, length, end, Easing.Linear)
    }

    const val SLOW_ZOOM = 1.25

    private fun clampValue(prop: AnimatedProperty, v: Double) = when (prop) {
        AnimatedProperty.X, AnimatedProperty.Y -> v.coerceIn(-2.0, 3.0)
        AnimatedProperty.Scale -> v.coerceIn(0.05, 16.0)
        AnimatedProperty.Opacity -> v.coerceIn(0.0, 1.0)
        AnimatedProperty.Volume -> v.coerceIn(0.0, Limits.MAX_VOLUME)
        AnimatedProperty.Rotation -> v
    }

    // --- stickers and video effects ---------------------------------------------------------

    /**
     * A sticker showing [media] (a still picture) at [atUs], selected by the caller. It lasts [Limits.TEXT_DEFAULT_US]
     * or what is left of the video, and is drawn above everything added before it.
     */
    fun addSticker(
        p: Project, media: AssetRef, atUs: Long, stickerId: String? = null, name: String = "", scale: Double = StickerItem.SCALE,
        id: () -> String = ::newId,
    ): Project {
        if (media.kind != MediaKind.Image) return p
        val total = max(totalDurationUs(p), Limits.MIN_CLIP_US)
        val start = atUs.coerceIn(0, max(0, total - Limits.MIN_CLIP_US))
        val item = StickerItem(id = id(), assetId = media.id, startUs = start, durationUs = min(Limits.TEXT_DEFAULT_US, total - start),
            transform = Transform(scale = scale), stickerId = stickerId, name = name)
        return addLayerItem(p.copy(assets = (p.assets + media).distinctBy { it.id }), STICKER_TRACK_ID, item)
    }

    fun updateSticker(p: Project, itemId: String, change: (StickerItem) -> StickerItem): Project = mapItems(p) { item ->
        if (item is StickerItem && item.id == itemId) clampSticker(change(item)) else item
    }

    /**
     * A video effect of [kind] from [atUs] for [lengthUs] (its default length when null), cut to the video. A new effect
     * takes the intensity of the last one added, so a series of them match.
     */
    fun addFx(p: Project, kind: VideoFx, atUs: Long, lengthUs: Long? = null, id: () -> String = ::newId): Project {
        val total = max(totalDurationUs(p), Limits.MIN_CLIP_US)
        val start = atUs.coerceIn(0, max(0, total - VideoFxLook.MIN_US))
        val len = (lengthUs ?: VideoFxLook.defaultLength(kind)).coerceIn(VideoFxLook.MIN_US, max(VideoFxLook.MIN_US, total - start))
        val intensity = fxItems(p).lastOrNull()?.intensity ?: VideoFxLook.DEFAULT_INTENSITY
        return addLayerItem(p, FX_TRACK_ID, VideoFxItem(id = id(), kind = kind, startUs = start, durationUs = len, intensity = intensity))
    }

    fun updateFx(p: Project, itemId: String, change: (VideoFxItem) -> VideoFxItem): Project = mapItems(p) { item ->
        if (item is VideoFxItem && item.id == itemId) change(item).let { it.copy(startUs = max(0, it.startUs), durationUs = max(VideoFxLook.MIN_US, it.durationUs), intensity = it.intensity.coerceIn(0.0, 1.0)) } else item
    }

    /** Moves a sticker or an effect in time and sets its length; the video's end still bounds it. */
    fun placeLayer(p: Project, itemId: String, startUs: Long, durationUs: Long): Project = mapItems(p) { item ->
        when {
            item.id != itemId -> item
            item is StickerItem -> clampSticker(item.copy(startUs = startUs, durationUs = durationUs))
            item is VideoFxItem -> item.copy(startUs = max(0, startUs), durationUs = max(VideoFxLook.MIN_US, durationUs))
            else -> item
        }
    }

    /** Stickers and effects each live on one track that sits above everything else and goes when it is empty. */
    private fun addLayerItem(p: Project, trackId: String, item: Item): Project {
        val tracks = if (p.tracks.any { it.id == trackId }) p.tracks else when (trackId) {
            // Effects change the video, so their row sits under the stickers, which are drawn last.
            FX_TRACK_ID -> p.tracks.toMutableList().apply {
                val at = indexOfFirst { it.id == STICKER_TRACK_ID }.let { if (it < 0) size else it }
                add(at, Track(trackId, TrackKind.Video))
            }
            else -> p.tracks + Track(trackId, TrackKind.Video)
        }
        return normalize(p.copy(tracks = tracks.map { if (it.id == trackId) it.copy(items = it.items + item) else it }))
    }

    private fun clampSticker(s: StickerItem): StickerItem = s.copy(
        startUs = max(0, s.startUs),
        durationUs = max(Limits.MIN_CLIP_US, s.durationUs),
        transform = s.transform.copy(x = s.transform.x.coerceIn(-0.5, 1.5), y = s.transform.y.coerceIn(-0.5, 1.5), scale = s.transform.scale.coerceIn(0.05, 5.0),
            rotation = normalDegrees(s.transform.rotation), opacity = s.transform.opacity.coerceIn(0.0, 1.0)),
    )

    // --- overlays (picture in picture) -------------------------------------------------------

    /** Adds media as an overlay at [atUs], each on its own layer so overlays can overlap. */
    fun addOverlay(p: Project, media: AssetRef, atUs: Long, id: () -> String = ::newId): Project {
        if (media.kind == MediaKind.Audio) return p
        val total = max(totalDurationUs(p), Limits.MIN_CLIP_US)
        val start = atUs.coerceIn(0, max(0, total - Limits.MIN_CLIP_US))
        val len = if (media.kind == MediaKind.Image) Limits.IMAGE_DEFAULT_US else max(media.durationUs, Limits.MIN_CLIP_US)
        val item = OverlayItem(id = id(), assetId = media.id, startUs = start, sourceInUs = 0, sourceOutUs = min(len, total - start))
        val used = p.tracks.map { it.id }.toSet()
        val trackId = generateSequence(1) { it + 1 }.map { "$OVERLAY_TRACK_PREFIX$it" }.first { it !in used }
        // Layers sit above the main track and below text, in the order they were added.
        val textAt = p.tracks.indexOfFirst { it.kind == TrackKind.Text }.let { if (it < 0) p.tracks.size else it }
        val tracks = p.tracks.toMutableList().apply { add(textAt, Track(trackId, TrackKind.Video, listOf(item))) }
        return normalize(p.copy(assets = (p.assets + media).distinctBy { it.id }, tracks = tracks))
    }

    /** Moves an overlay in time and sets its source window, clamped to its media and the video. */
    fun placeOverlay(p: Project, itemId: String, startUs: Long, sourceInUs: Long, sourceOutUs: Long): Project =
        updateOverlay(p, itemId) { it.copy(startUs = startUs, sourceInUs = sourceInUs, sourceOutUs = sourceOutUs) }

    // --- results of server tools ------------------------------------------------------------

    /**
     * Points a clip at another asset (a reversed, flipped, cleaned or slowed copy) with a new source
     * window. Speed is reset when the copy already has the timing baked in; [backwards] when it plays the window from its end.
     */
    fun replaceClipMedia(p: Project, clipId: String, asset: AssetRef, sourceInUs: Long, sourceOutUs: Long, speed: Double? = null, backwards: Boolean = false): Project {
        val withAsset = p.copy(assets = (p.assets.filterNot { it.id == asset.id } + asset))
        return mapClip(withAsset, clipId) { c ->
            val maxOut = if (asset.kind == MediaKind.Image) Limits.IMAGE_MAX_US else max(asset.durationUs, Limits.MIN_CLIP_US)
            val inUs = sourceInUs.coerceIn(0, max(0, maxOut - Limits.MIN_CLIP_US))
            val outUs = sourceOutUs.coerceIn(inUs + Limits.MIN_CLIP_US, maxOut)
            c.copy(assetId = asset.id, sourceInUs = inUs, sourceOutUs = outUs, speed = speed ?: c.speed,
                speedCurve = if (speed != null) null else c.speedCurve?.let {
                    if (backwards) it.mirrored(c.sourceInUs, c.sourceOutUs, inUs, outUs) else it.moved(c.sourceInUs, c.sourceOutUs, inUs, outUs)
                })
        }
    }

    /**
     * Shows [media] in a clip's place: position, speed, look and transition stay. It plays from [sourceInUs] for as long
     * as the clip did; without one, the same stretch of the source when the new file has it, else from its start.
     */
    fun swapClipMedia(p: Project, clipId: String, media: AssetRef, sourceInUs: Long? = null): Project {
        val c = clips(p).firstOrNull { it.id == clipId } ?: return p
        if (media.kind == MediaKind.Audio) return p
        val has = if (media.kind == MediaKind.Image) Limits.IMAGE_MAX_US else media.durationUs
        val from = sourceInUs ?: if (media.kind == MediaKind.Video && c.sourceOutUs <= has) c.sourceInUs else 0
        val placed = replaceClipMedia(p, clipId, media, from, from + c.sourceDurationUs)
        return trimClip(placed, clipId, from, from + c.sourceDurationUs)
    }

    /** The overlay plays [asset] over [sourceInUs, sourceOutUs] from where it starts now. */
    fun replaceOverlayMedia(p: Project, overlayId: String, asset: AssetRef, sourceInUs: Long, sourceOutUs: Long): Project {
        val withAsset = p.copy(assets = (p.assets.filterNot { it.id == asset.id } + asset))
        return mapItems(withAsset) { item ->
            if (item !is OverlayItem || item.id != overlayId) item else {
                val maxOut = if (asset.kind == MediaKind.Image) Limits.IMAGE_MAX_US else max(asset.durationUs, Limits.MIN_CLIP_US)
                val inUs = sourceInUs.coerceIn(0, max(0, maxOut - Limits.MIN_CLIP_US))
                item.copy(assetId = asset.id, sourceInUs = inUs, sourceOutUs = sourceOutUs.coerceIn(inUs + Limits.MIN_CLIP_US, maxOut))
            }
        }
    }

    /** Splits the main track at [atUs] and inserts a still of [image] there, [durationUs] long. */
    fun insertFreeze(p: Project, atUs: Long, image: AssetRef, durationUs: Long = FREEZE_DEFAULT_US, id: () -> String = ::newId): Project {
        val (clip, offset) = clipAt(p, atUs) ?: return p
        val split = if (offset >= Limits.MIN_CLIP_US && clip.durationUs - offset >= Limits.MIN_CLIP_US) split(p, atUs, id) else p
        val withAsset = split.copy(assets = (split.assets.filterNot { it.id == image.id } + image))
        // The still keeps the framing of that instant, animated (keyframes, reframe) or not.
        val freeze = Clip(id = id(), assetId = image.id, sourceInUs = 0, sourceOutUs = durationUs.coerceIn(Limits.MIN_CLIP_US, Limits.IMAGE_MAX_US),
            transform = transformAt(clip.transform, clip.keyframes, offset), crop = clip.crop, blurFill = clip.blurFill, effects = clip.effects.filterNot { it is AudioFadeEffect })
        return updateClips(withAsset) { list ->
            val i = list.indexOfFirst { it.id == clip.id }
            // After the first half when the split happened, else before or after the clip depending on the side.
            val at = when {
                split !== p -> i + 1
                offset < Limits.MIN_CLIP_US -> i
                else -> i + 1
            }
            list.toMutableList().apply { add(at.coerceIn(0, size), freeze) }
        }
    }

    /**
     * Removes source time ranges (silences, filler words) from a clip: the clip is split around each
     * range and the pieces in between are kept, in order. Pieces shorter than [Limits.MIN_CLIP_US] go too.
     */
    fun removeSourceRanges(p: Project, clipId: String, ranges: List<SourceRange>, id: () -> String = ::newId): Project {
        val clip = clips(p).firstOrNull { it.id == clipId } ?: return p
        val cuts = ranges.map { SourceRange(max(it.startUs, clip.sourceInUs), min(it.endUs, clip.sourceOutUs)) }
            .filter { it.endUs > it.startUs }.sortedBy { it.startUs }
        if (cuts.isEmpty()) return p
        val pieces = mutableListOf<Clip>()
        var from = clip.sourceInUs
        for (r in cuts + SourceRange(clip.sourceOutUs, clip.sourceOutUs)) {
            if (r.startUs >= earliestOut(clip, from)) pieces += clip.copy(id = if (pieces.isEmpty()) clip.id else id(), sourceInUs = from, sourceOutUs = r.startUs, transitionOut = null)
            from = max(from, r.endUs)
        }
        if (pieces.isEmpty()) return delete(p, clipId)
        // Keyframes belong to the original timing; they stay only on an untouched clip.
        val withTransition = pieces.mapIndexed { i, c -> if (i == pieces.lastIndex) c.copy(transitionOut = clip.transitionOut) else c }
            .map { if (it.sourceInUs == clip.sourceInUs && it.sourceOutUs == clip.sourceOutUs) it else it.copy(keyframes = emptyList()) }
        val cut = updateClips(p) { list -> list.flatMap { if (it.id == clipId) withTransition else listOf(it) } }
        // Captions follow the words: what was cut goes, what came after moves up.
        val start = clipStartUs(p, clipId) ?: return cut
        val kept = withTransition.map { start + clip.localAt(it.sourceInUs) to start + clip.localAt(it.sourceOutUs) }
        val removed = mutableListOf<Pair<Long, Long>>()
        var at = start
        for ((a, b) in kept + (start + clip.durationUs to start + clip.durationUs)) { if (a > at) removed += at to a; at = max(at, b) }
        return rippleCaptions(cut, removed)
    }

    /** Moves captions as if the timeline ranges [removed] (sorted) had been taken out. */
    private fun rippleCaptions(p: Project, removed: List<Pair<Long, Long>>): Project {
        if (removed.isEmpty()) return p
        fun map(t: Long): Long = t - removed.sumOf { (a, b) -> (min(t, b) - a).coerceAtLeast(0) }
        return p.copy(tracks = p.tracks.map { t ->
            if (t.id != CAPTIONS_TRACK_ID) t else t.copy(items = t.items.mapNotNull { item ->
                if (item !is TextItem) return@mapNotNull item
                val s = map(item.startUs); val e = map(item.startUs + item.durationUs)
                if (e - s < MIN_CAPTION_US) null
                else item.copy(startUs = s, durationUs = e - s, words = item.words.map { w -> w.copy(startUs = map(w.startUs), endUs = map(w.endUs)) })
            })
        })
    }

    /** Replaces the automatic captions with [captions] (timeline times), styled with [style]. */
    fun setCaptions(p: Project, captions: List<TextItem>, style: TextStyle, y: Double = CAPTION_Y): Project {
        val tracks = ensureTrack(p.tracks, CAPTIONS_TRACK_ID, TrackKind.Text)
        val items = captions.map { it.copy(style = style, transform = it.transform.copy(y = y)) }
        return normalize(p.copy(tracks = tracks.map { if (it.id == CAPTIONS_TRACK_ID) it.copy(items = items) else it }))
    }

    /** Restyles every automatic caption at once. */
    fun styleCaptions(p: Project, style: TextStyle): Project = p.copy(tracks = p.tracks.map { t ->
        if (t.id != CAPTIONS_TRACK_ID) t else t.copy(items = t.items.map { if (it is TextItem) it.copy(style = style) else it })
    })

    /**
     * Turns what a server tool produced into one edit of [p]; [req] says where it applies. Unknown or
     * empty results leave the project as it is.
     */
    fun applyTool(p: Project, req: app.clapchat.shared.api.ToolRequest, r: app.clapchat.shared.api.ToolResult, id: () -> String = ::newId): Project = when (req.tool) {
        ToolKind.Freeze -> r.asset?.let { insertFreeze(p, req.atUs ?: 0, it, id = id) } ?: p
        ToolKind.Reverse, ToolKind.FlipH, ToolKind.FlipV, ToolKind.Denoise, ToolKind.SlowMotion -> {
            val clipId = req.clipId
            if (clipId == null || r.asset == null) p else replaceClipMedia(p, clipId, r.asset, r.sourceInUs, r.sourceOutUs, r.speed, backwards = req.tool == ToolKind.Reverse)
        }
        ToolKind.CutSilences -> r.cuts.entries.fold(p) { acc, (clipId, ranges) -> removeSourceRanges(acc, clipId, ranges, id) }
        ToolKind.Captions -> if (r.captions.isEmpty()) p else setCaptions(
            p,
            r.captions.map { c -> TextItem(id = id(), text = c.text, startUs = c.startUs, durationUs = max(Limits.MIN_CLIP_US, c.endUs - c.startUs), words = c.words) },
            req.captionPreset.style,
        )
        ToolKind.Reframe -> {
            // A new framing replaces the old one whole: a leftover position or zoom would uncover the frame's edges.
            fun frame(acc: Project, clipId: String, property: AnimatedProperty, path: List<Keyframe>): Project {
                val plain = setTransform(acc, clipId) { it.copy(x = 0.5, y = 0.5, scale = r.reframeScale) }
                val cleared = listOf(AnimatedProperty.X, AnimatedProperty.Y, AnimatedProperty.Scale).fold(plain) { q, prop -> setKeyframes(q, clipId, prop, emptyList()) }
                return setKeyframes(cleared, clipId, property, path)
            }
            val wide = r.reframe.entries.fold(p) { acc, (clipId, path) -> frame(acc, clipId, AnimatedProperty.X, path) }
            r.reframeY.entries.fold(wide) { acc, (clipId, path) -> frame(acc, clipId, AnimatedProperty.Y, path) }
        }
        ToolKind.Stabilize, ToolKind.RemoveBackground -> {
            val itemId = req.clipId
            if (itemId == null || r.asset == null) p else PictureFixes.apply(p, itemId, r.asset)
        }
    }

    const val FREEZE_DEFAULT_US = 2_000_000L
    private const val MIN_CAPTION_US = 150_000L
    const val CAPTION_Y = 0.78

    // --- internals ---------------------------------------------------------------------------

    private fun withEffects(item: Item, effects: List<Effect>): Item = when (item) {
        is Clip -> item.copy(effects = effects)
        is OverlayItem -> item.copy(effects = effects)
        is TextItem -> item.copy(effects = effects)
        is AudioItem -> item.copy(effects = effects)
        is StickerItem -> item.copy(effects = effects)
        is VideoFxItem -> item.copy(effects = effects)
    }

    private fun clampEffect(e: Effect): Effect = when (e) {
        is ColorEffect -> e.copy(
            brightness = e.brightness.coerceIn(0.0, 2.0), contrast = e.contrast.coerceIn(0.0, 2.0),
            saturation = e.saturation.coerceIn(0.0, 2.0), temperature = e.temperature.coerceIn(-1.0, 1.0),
        )
        is FilterEffect -> e.copy(intensity = e.intensity.coerceIn(0.0, 1.0))
        is FadeEffect -> e.copy(inUs = e.inUs.coerceIn(0, MAX_FADE_US), outUs = e.outUs.coerceIn(0, MAX_FADE_US))
        is AudioFadeEffect -> e.copy(inUs = e.inUs.coerceIn(0, MAX_FADE_US), outUs = e.outUs.coerceIn(0, MAX_FADE_US))
        is UnknownEffect -> e
    }

    const val MAX_FADE_US = 10_000_000L

    private fun mapKeyframes(p: Project, itemId: String, f: (List<KeyframeTrack>, Long) -> List<KeyframeTrack>): Project = mapItems(p) { item ->
        when {
            item.id != itemId -> item
            item is Clip -> item.copy(keyframes = f(item.keyframes, item.durationUs))
            item is OverlayItem -> item.copy(keyframes = f(item.keyframes, item.durationUs))
            item is TextItem -> item.copy(keyframes = f(item.keyframes, item.durationUs))
            item is StickerItem -> item.copy(keyframes = f(item.keyframes, item.durationUs))
            else -> item
        }
    }

    private fun clampTransform(t: Transform) = t.copy(
        x = t.x.coerceIn(-2.0, 3.0), y = t.y.coerceIn(-2.0, 3.0), scale = t.scale.coerceIn(0.05, 16.0),
        opacity = t.opacity.coerceIn(0.0, 1.0),
    )

    private fun clampCrop(c: Crop?): Crop? {
        c ?: return null
        val l = c.left.coerceIn(0.0, 0.95); val t = c.top.coerceIn(0.0, 0.95)
        val r = c.right.coerceIn(l + 0.05, 1.0); val b = c.bottom.coerceIn(t + 0.05, 1.0)
        return Crop(l, t, r, b).takeUnless { it.isFull }
    }

    private fun clampLook(c: Clip): Clip = c.copy(transform = clampTransform(c.transform), crop = clampCrop(c.crop), blurFill = c.blurFill.coerceIn(0, 100), speedCurve = c.speedCurve?.clamped())

    private fun clampOverlay(p: Project, o: OverlayItem): OverlayItem {
        val a = asset(p, o.assetId)
        val maxOut = if (a == null) o.sourceOutUs else if (a.kind == MediaKind.Image) Limits.IMAGE_MAX_US else max(a.durationUs, Limits.MIN_CLIP_US)
        val inUs = o.sourceInUs.coerceIn(0, max(0, maxOut - Limits.MIN_CLIP_US))
        return o.copy(
            startUs = max(0, o.startUs), sourceInUs = inUs, sourceOutUs = o.sourceOutUs.coerceIn(inUs + Limits.MIN_CLIP_US, maxOut),
            volume = o.volume.coerceIn(0.0, Limits.MAX_VOLUME), transform = clampTransform(o.transform), crop = clampCrop(o.crop),
        )
    }

    private fun clampSound(p: Project, a: AudioItem): AudioItem {
        val media = asset(p, a.assetId)
        val maxOut = media?.durationUs?.let { max(it, Limits.MIN_CLIP_US) } ?: a.sourceOutUs
        val timed = a.copy(speed = a.speed.coerceIn(Limits.MIN_SPEED, Limits.MAX_SPEED), speedCurve = a.speedCurve?.clamped())
        val inUs = a.sourceInUs.coerceIn(0, latestIn(timed, maxOut))
        val minOut = earliestOut(timed, inUs)
        return timed.copy(
            startUs = max(0, a.startUs), sourceInUs = inUs, sourceOutUs = a.sourceOutUs.coerceIn(minOut, max(minOut, maxOut)),
            volume = a.volume.coerceIn(0.0, Limits.MAX_VOLUME),
        )
    }

    /** A sound stays inside the video, as an overlay does. */
    private fun fitSound(a: AudioItem, total: Long): AudioItem {
        if (total <= 0) return a
        val start = a.startUs.coerceIn(0, max(0, total - Limits.MIN_CLIP_US))
        val len = a.durationUs.coerceIn(Limits.MIN_CLIP_US, max(Limits.MIN_CLIP_US, total - start))
        return if (start == a.startUs && len == a.durationUs) a else a.copy(startUs = start, sourceOutUs = a.sourceAt(len))
    }

    private fun fitOverlay(o: OverlayItem, total: Long): OverlayItem? {
        if (total <= 0) return o
        val start = o.startUs.coerceIn(0, max(0, total - Limits.MIN_CLIP_US))
        val len = o.durationUs.coerceIn(Limits.MIN_CLIP_US, max(Limits.MIN_CLIP_US, total - start))
        return o.copy(startUs = start, sourceOutUs = o.sourceInUs + len)
    }

    private fun abs(v: Long) = if (v < 0) -v else v


    private fun sourceMaxUs(p: Project, c: Clip): Long {
        val a = asset(p, c.assetId) ?: return c.sourceOutUs
        return if (a.kind == MediaKind.Image) Limits.IMAGE_MAX_US else max(a.durationUs, Limits.MIN_CLIP_US)
    }

    private fun ensureTrack(tracks: List<Track>, id: String, kind: TrackKind): List<Track> =
        if (tracks.any { it.id == id }) tracks else tracks + Track(id, kind)

    private fun updateClips(p: Project, f: (List<Clip>) -> List<Clip>): Project {
        val main = mainTrack(p)
        val others = main.items.filterNot { it is Clip }
        val newMain = main.copy(items = f(clips(p)) + others)
        val tracks = if (p.tracks.any { it.id == main.id }) p.tracks.map { if (it.id == main.id) newMain else it } else listOf(newMain) + p.tracks
        return normalize(p.copy(tracks = tracks))
    }

    private fun mapClip(p: Project, clipId: String, f: (Clip) -> Clip): Project =
        updateClips(p) { list -> list.map { if (it.id == clipId) f(it) else it } }

    private fun mapItems(p: Project, f: (Item) -> Item): Project =
        normalize(p.copy(tracks = p.tracks.map { t -> t.copy(items = t.items.map(f)) }))

    /** The same angle in -180 < a <= 180. */
    fun normalDegrees(a: Double): Double = ((a % 360 + 540) % 360 - 180).let { if (it == -180.0) 180.0 else it }

    private fun clampText(t: TextItem): TextItem = t.copy(
        startUs = max(0, t.startUs),
        durationUs = max(Limits.MIN_CLIP_US, t.durationUs),
        style = t.style.copy(size = t.style.size.coerceIn(0.01, 0.3)),
        transform = t.transform.copy(x = t.transform.x.coerceIn(0.0, 1.0), y = t.transform.y.coerceIn(0.0, 1.0), scale = t.transform.scale.coerceIn(0.2, 5.0),
            rotation = normalDegrees(t.transform.rotation), opacity = t.transform.opacity.coerceIn(0.0, 1.0)),
    )

    /**
     * Restores the invariants after any edit: transitions fit in half of each neighbour and none on
     * the last clip; text stays inside the video; music is as long as the video (or the song).
     */
    fun normalize(p: Project): Project {
        val main = mainTrack(p)
        val list = main.items.filterIsInstance<Clip>()
        val fixed = list.mapIndexed { i, c ->
            val t = c.transitionOut ?: return@mapIndexed c
            if (i == list.lastIndex || t.kind == TransitionKind.Cut) return@mapIndexed c.copy(transitionOut = null)
            val maxLen = min(c.durationUs, list[i + 1].durationUs) / 2
            val len = t.durationUs.coerceIn(min(Transition.MIN_DURATION_US, maxLen), min(Transition.MAX_DURATION_US, maxLen))
            if (len <= 0) c.copy(transitionOut = null) else c.copy(transitionOut = t.copy(durationUs = len))
        }
        val total = fixed.sumOf { it.durationUs }
        val tracks = p.tracks.map { track ->
            when {
                track.id == main.id -> track.copy(items = fixed + track.items.filterNot { it is Clip })
                else -> track.copy(items = track.items.mapNotNull { item ->
                    when (item) {
                        is TextItem -> fitText(item, total)
                        is AudioItem -> if (track.id.startsWith(SOUND_TRACK_PREFIX)) fitSound(item, total) else fitMusic(p, item, total)
                        is OverlayItem -> fitOverlay(item, total)
                        is StickerItem -> fitSpan(item.startUs, item.durationUs, total) { st, d -> item.copy(startUs = st, durationUs = d) }
                        is VideoFxItem -> fitSpan(item.startUs, item.durationUs, total) { st, d -> item.copy(startUs = st, durationUs = d) }
                        else -> item
                    }
                })
            }
        }
        // An overlay layer, a sound track, the stickers or the effects left empty by a delete go away with it.
        return p.copy(tracks = tracks.filterNot {
            (it.id.startsWith(OVERLAY_TRACK_PREFIX) || it.id.startsWith(SOUND_TRACK_PREFIX) || it.id == STICKER_TRACK_ID || it.id == FX_TRACK_ID) && it.items.isEmpty()
        })
    }

    /**
     * Adopts media lengths measured by the server ([durationsUs] by asset id) and pulls every source
     * window back inside them. The phone measures a clip before upload, and Android reports the
     * longest track: a clip whose audio runs past its picture would otherwise ask the renderer for
     * frames that do not exist.
     */
    fun fitToMedia(p: Project, durationsUs: Map<String, Long>): Project {
        val q = p.copy(assets = p.assets.map { a ->
            durationsUs[a.id]?.takeIf { it > 0 && a.kind != MediaKind.Image }?.let { a.copy(durationUs = it) } ?: a
        })
        return normalize(q.copy(tracks = q.tracks.map { t ->
            t.copy(items = t.items.map { item ->
                when (item) {
                    is Clip -> fitClip(q, item)
                    is OverlayItem -> clampOverlay(q, item)
                    is AudioItem -> if (sounds(q).any { it.id == item.id }) clampSound(q, item) else item
                    else -> item
                }
            })
        }))
    }

    private fun fitClip(p: Project, c: Clip): Clip {
        val maxOut = sourceMaxUs(p, c)
        if (c.sourceOutUs <= maxOut) return c
        val inUs = c.sourceInUs.coerceIn(0, latestIn(c, maxOut))
        return c.copy(sourceInUs = inUs, sourceOutUs = max(maxOut, earliestOut(c, inUs)))
    }

    private fun <T> fitSpan(start: Long, length: Long, total: Long, make: (Long, Long) -> T): T {
        if (total <= 0) return make(start, length)
        val s = start.coerceIn(0, max(0, total - Limits.MIN_CLIP_US))
        return make(s, length.coerceIn(Limits.MIN_CLIP_US, max(Limits.MIN_CLIP_US, total - s)))
    }

    private fun fitText(t: TextItem, total: Long): TextItem? {
        if (total <= 0) return t
        val start = t.startUs.coerceIn(0, max(0, total - Limits.MIN_CLIP_US))
        return t.copy(startUs = start, durationUs = t.durationUs.coerceIn(Limits.MIN_CLIP_US, max(Limits.MIN_CLIP_US, total - start)))
    }

    private fun fitMusic(p: Project, a: AudioItem, total: Long): AudioItem {
        val len = asset(p, a.assetId)?.durationUs ?: return a
        val out = min(len, a.sourceInUs + max(total - a.startUs, 0))
        return a.copy(sourceOutUs = max(out, a.sourceInUs))
    }
}
