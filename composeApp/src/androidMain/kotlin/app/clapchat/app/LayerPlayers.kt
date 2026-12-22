package app.clapchat.app

import android.view.Surface
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.clapchat.shared.model.OverlayItem
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The videos laid over the main track, each on a player of its own that follows the playhead: readied a little before its
 * overlay comes, let go once it is far, and kept in step with the main video, frame by frame where it has no sound.
 */
@OptIn(UnstableApi::class)
internal class LayerPlayers(private val newPlayer: () -> ExoPlayer) {
    internal class Slot(val player: ExoPlayer, var item: OverlayItem, var stacked: Boolean) {
        var signature: Any? = null
        var prepared = false
        var silent = false
        /** A picture of its own is on the surface, as snapshot state. */
        var shows by mutableStateOf(false)
        var surface: Surface? = null
    }

    private val slots = LinkedHashMap<String, Slot>()
    private var known by mutableStateOf<Map<String, Slot>>(emptyMap())
    private var ticks = 0

    fun slot(id: String): Slot? = known[id]

    fun set(items: List<OverlayItem>, factory: () -> DefaultMediaSourceFactory, source: (OverlayItem) -> MediaSource?, hasSound: (OverlayItem) -> Boolean) {
        val wanted = items.mapNotNull { o -> source(o)?.takeUnless { it.isImage }?.let { o to it } }
        val ids = wanted.mapTo(HashSet()) { it.first.id }
        slots.keys.filter { it !in ids }.forEach { slots.remove(it)?.player?.release() }
        for ((o, s) in wanted) {
            val slot = slots.getOrPut(o.id) { Slot(newPlayer(), o, s.stacked) }
            slot.item = o
            slot.silent = o.muted || !hasSound(o)
            val signature = listOf(o.assetId, o.sourceInUs, o.sourceOutUs, s.uri)
            if (slot.signature != signature) {
                slot.signature = signature
                slot.stacked = s.stacked
                slot.prepared = false
                slot.shows = false
                slot.player.setMediaSource(factory().createMediaSource(MediaItem.Builder().setUri(s.uri).setMediaId(o.id).setTag(PreviewPicture(o.id, o.assetId))
                    .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(o.sourceInUs / 1000).setEndPositionMs(o.sourceOutUs / 1000).build()).build()))
            }
            slot.player.trackSelectionParameters = slot.player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, slot.silent).build()
        }
        known = LinkedHashMap(slots)
    }

    fun setLevel(level: Float) = slots.values.forEach { it.player.volume = if (it.silent) 0f else min(1.0, it.item.volume).toFloat() * level }

    fun setScrubbing(on: Boolean) = slots.values.forEach { it.player.setScrubbingModeEnabled(on) }

    /** Puts every overlay where the playhead [atUs] is; [reseek] after a jump or a start, else only one that strayed moves. */
    fun sync(atUs: Long, play: Boolean, reseek: Boolean) {
        val check = reseek || ticks++ % CHECK_EVERY == 0
        for (slot in slots.values) {
            val o = slot.item
            val p = slot.player
            val local = atUs - o.startUs
            if (slot.prepared && (local < -RELEASE_US || local > o.durationUs + RELEASE_US)) { p.stop(); slot.prepared = false; slot.shows = false; continue }
            val near = local >= -READY_US && local < o.durationUs
            if (!near) { if (p.playWhenReady) p.pause(); continue }
            val target = local.coerceIn(0, max(0, o.durationUs - LAST_US)) / 1000
            val fresh = !slot.prepared || p.playbackState == Player.STATE_IDLE
            if (fresh) { p.prepare(); slot.prepared = true }
            val run = play && local >= 0
            if (fresh || reseek || run && !p.playWhenReady) p.seekTo(target)
            else if (run && check && p.playbackState == Player.STATE_READY) {
                val late = target - p.currentPosition
                if (abs(late) > (if (slot.silent) JUMP_MS else SOUND_JUMP_MS)) p.seekTo(target)
                // A little faster or slower closes a small gap without a jump; with sound it would be heard.
                val pace = if (!slot.silent || abs(late) < CLOSE_MS) 1f else (1f + late / PACE_MS).coerceIn(1 - PACE_MOST, 1 + PACE_MOST)
                if (p.playbackParameters.speed != pace) p.playbackParameters = PlaybackParameters(pace)
            }
            if (p.playWhenReady != run) p.playWhenReady = run
        }
    }

    fun pause() = slots.values.forEach { it.player.pause() }

    /** Lets go of the decoders; the next [sync] takes them again. */
    fun stop() = slots.values.forEach { it.player.stop(); it.prepared = false; it.shows = false }

    fun release() {
        slots.values.forEach { it.player.release() }
        slots.clear()
        known = emptyMap()
    }

    fun show(slot: Slot, surface: Surface?) {
        slot.surface = surface
        slot.shows = false
        // Deleted meanwhile: its player is gone.
        if (slots[slot.item.id] === slot) slot.player.setVideoSurface(surface)
    }

    private companion object {
        const val READY_US = 1_500_000L
        const val RELEASE_US = 4_000_000L
        /** The end of a file shows nothing: the last picture is a little before it. */
        const val LAST_US = 20_000L
        const val CHECK_EVERY = 4
        const val CLOSE_MS = 8L
        const val JUMP_MS = 250L
        const val SOUND_JUMP_MS = 120L
        const val PACE_MS = 400f
        const val PACE_MOST = 0.15f
    }
}
