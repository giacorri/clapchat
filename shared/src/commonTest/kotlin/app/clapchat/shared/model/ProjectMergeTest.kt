package app.clapchat.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The user and an agent edit the same project at once (docs/AGENT-VISUALS.md §4.2). */
class ProjectMergeTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }
    private val S = 1_000_000L
    private val refs = listOf("a", "b", "c", "d").map { AssetRef(it, "$it.mp4", MediaKind.Video, 6 * S) }

    private fun base() = TimelineOps.addMedia(Project(id = "p", name = "Trip", createdAt = 0, updatedAt = 0, revision = 4), refs, id = ids)
    private fun clip(p: Project, i: Int) = TimelineOps.clips(p)[i]
    private fun byId(p: Project, id: String) = TimelineOps.clips(p).first { it.id == id }
    private fun merge(b: Project, m: Project, t: Project) = ProjectMerge.merge(b, m, t)

    @Test fun editsOnDifferentItemsAreBothKept() {
        val b = base()
        val mine = TimelineOps.setSpeed(b, clip(b, 0).id, 2.0)
        val theirs = TimelineOps.trimClip(b, clip(b, 2).id, 0, 3 * S).copy(revision = 5)
        val r = merge(b, mine, theirs)
        assertEquals(2.0, byId(r.project, clip(b, 0).id).speed)
        assertEquals(3 * S, byId(r.project, clip(b, 2).id).sourceOutUs)
        assertEquals(5, r.project.revision, "saved on the server's revision")
        assertFalse(r.keptMine)
    }

    @Test fun differentFieldsOfOneItemAreBothKept() {
        val b = base(); val x = clip(b, 1).id
        val mine = TimelineOps.setVolume(b, x, 0.3)
        val theirs = TimelineOps.setEffect(b, x, FilterEffect(FilterLook.Warm))
        val c = byId(merge(b, mine, theirs).project, x)
        assertEquals(0.3, c.volume)
        assertEquals(FilterLook.Warm, TimelineOps.effect<FilterEffect>(c)?.look)
    }

    @Test fun theSameFieldKeepsTheUsersValue() {
        val b = base(); val x = clip(b, 1).id
        val mine = TimelineOps.setSpeed(b, x, 0.5)
        val theirs = TimelineOps.setSpeed(TimelineOps.setEffect(b, x, ColorEffect(saturation = 0.2)), x, 2.0)
        val r = merge(b, mine, theirs)
        val c = byId(r.project, x)
        assertEquals(0.5, c.speed, "the user's value wins")
        assertEquals(0.2, TimelineOps.effect<ColorEffect>(c)?.saturation, "the agent's other change stays")
        assertTrue(r.keptMine)
    }

    @Test fun aTransitionTheAgentOnlyRefittedToItsLosingSpeedComesBack() {
        val b = TimelineOps.setTransition(base(), "id1", TransitionKind.Crossfade, 2_000_000)
        val mine = TimelineOps.setSpeed(b, "id1", 0.5)
        val theirs = TimelineOps.setSpeed(b, "id1", 4.0) // its crossfade shrank to fit 1.5 s
        val c = byId(merge(b, mine, theirs).project, "id1")
        assertEquals(0.5, c.speed)
        assertEquals(2_000_000, c.transitionOut?.durationUs, "the agent never chose a shorter crossfade")
        // A length the agent set on purpose still lands.
        val chosen = TimelineOps.setTransition(b, "id1", TransitionKind.Crossfade, 800_000)
        assertEquals(800_000, byId(merge(b, mine, chosen).project, "id1").transitionOut?.durationUs)
    }

    @Test fun aTrimNeverMixesTwoHalvesOfAWindow() {
        val b = base(); val x = clip(b, 0).id
        val mine = TimelineOps.trimClip(b, x, 4 * S, 6 * S)
        val theirs = TimelineOps.trimClip(b, x, 0, 3 * S)
        val c = byId(merge(b, mine, theirs).project, x)
        assertEquals(4 * S to 6 * S, c.sourceInUs to c.sourceOutUs)
    }

    @Test fun deletedOnOneSideEditedOnTheOtherStays() {
        val b = base(); val x = clip(b, 2).id
        val mine = TimelineOps.setMuted(b, x, true)
        val theirs = TimelineOps.delete(b, x)
        val r = merge(b, mine, theirs)
        assertTrue(byId(r.project, x).muted)
        assertTrue(r.keptMine)
        // And the other way round: the agent edited what the user deleted.
        val r2 = merge(b, TimelineOps.delete(b, x), TimelineOps.setMuted(b, x, true))
        assertTrue(byId(r2.project, x).muted)
        // Untouched on the other side, a delete is a delete.
        assertTrue(TimelineOps.clips(merge(b, TimelineOps.delete(b, x), b).project).none { it.id == x })
        assertTrue(TimelineOps.clips(merge(b, b, TimelineOps.delete(b, x)).project).none { it.id == x })
    }

    @Test fun mainTrackOrderIsTheServersWithTheUsersMovesAndInsertsReplayed() {
        val b = base()
        val (a, bb, c, d) = TimelineOps.clips(b).map { it.id }
        // The agent deletes b; the user moves d to the front and adds a clip after a.
        val theirs = TimelineOps.delete(b, bb)
        val e = AssetRef("e", "e.mp4", MediaKind.Video, 2 * S)
        val mine = TimelineOps.addMedia(TimelineOps.moveClip(b, 3, 0), listOf(e), a, ids)
        val added = TimelineOps.clips(mine).first { it.assetId == "e" }.id
        val r = merge(b, mine, theirs).project
        assertEquals(listOf(d, a, added, c), TimelineOps.clips(r).map { it.id })
        assertNotNull(r.assets.firstOrNull { it.id == "e" }, "the new clip's media comes along")
    }

    @Test fun theAgentsSplitAndTheUsersFilterBothLand() {
        val b = base(); val x = clip(b, 0).id
        val theirs = TimelineOps.split(b, 3 * S, ids)
        val mine = TimelineOps.setEffect(b, clip(b, 3).id, FilterEffect(FilterLook.Mono))
        val r = merge(b, mine, theirs).project
        assertEquals(5, TimelineOps.clips(r).size)
        assertEquals(3 * S, byId(r, x).sourceOutUs)
        assertEquals(FilterLook.Mono, TimelineOps.effect<FilterEffect>(byId(r, clip(b, 3).id))?.look)
    }

    @Test fun layersAndProjectFieldsMerge() {
        val b = TimelineOps.addText(base(), "Hello", 0, ids)
        val t = TimelineOps.textItems(b).single().id
        val mine = TimelineOps.updateText(TimelineOps.rename(b, "Mine"), t) { it.copy(text = "Hi there") }
        val theirs = TimelineOps.updateText(TimelineOps.setFormat(b, AspectFormat.Square), t) { it.copy(style = it.style.copy(bold = false)) }
        val r = merge(b, mine, theirs).project
        assertEquals("Mine", r.name)
        assertEquals(AspectFormat.Square, r.format)
        val text = TimelineOps.textItems(r).single()
        assertEquals("Hi there", text.text)
        assertFalse(text.style.bold)
    }

    @Test fun undoingATurnSelectivelyKeepsTheUsersLaterEdit() {
        // before -> the agent's turn -> the user edits another clip; Undo turn puts back only the turn.
        val before = base()
        val afterTurn = TimelineOps.setSpeed(TimelineOps.delete(before, clip(before, 1).id), clip(before, 0).id, 2.0)
        val current = TimelineOps.setVolume(afterTurn, clip(before, 3).id, 0.2)
        val r = merge(afterTurn, current, before).project
        assertEquals(TimelineOps.clips(before).map { it.id }, TimelineOps.clips(r).map { it.id })
        assertEquals(1.0, byId(r, clip(before, 0).id).speed)
        assertEquals(0.2, byId(r, clip(before, 3).id).volume)
    }

    @Test fun nothingChangedOnOneSideIsTheOtherSide() {
        val b = base()
        val theirs = TimelineOps.setSpeed(b, clip(b, 0).id, 2.0).copy(revision = 8)
        assertEquals(theirs, merge(b, b, theirs).project)
        val mine = TimelineOps.setSpeed(b, clip(b, 0).id, 2.0)
        assertEquals(mine.copy(revision = 8), merge(b, mine, b.copy(revision = 8)).project)
    }

    @Test fun clashesNameWhatBothSidesChanged() {
        val b = base(); val x = clip(b, 1).id; val y = clip(b, 2).id
        val mine = TimelineOps.rename(TimelineOps.setMuted(TimelineOps.setSpeed(b, x, 0.5), y, true), "Mine")
        val theirs = TimelineOps.rename(TimelineOps.setVolume(TimelineOps.setSpeed(b, x, 2.0), y, 0.3), "Theirs")
        assertEquals(setOf("name", x), merge(b, mine, theirs).clashes)
    }

    @Test fun soundsBothSidesPutOnOneRowDoNotOverlap() {
        val b = base()
        fun sound(id: String) = AssetRef(id, "$id.m4a", MediaKind.Audio, 3 * S, hasAudio = true)
        val mine = TimelineOps.addAudio(b, sound("boom"), 1 * S, AudioRole.Effect, ids)
        val theirs = TimelineOps.addAudio(b, sound("song"), 2 * S, AudioRole.Music, ids)
        val r = merge(b, mine, theirs)
        assertEquals(setOf(1 * S, 2 * S), TimelineOps.sounds(r.project).map { it.startUs }.toSet(), "both stay where they were put")
        assertEquals(listOf(1, 1), TimelineOps.soundRows(r.project).map { it.size }, "on a row each")
        assertFalse(r.keptMine)
    }

    @Test fun overlaysBothSidesAddedGetALayerEach() {
        val b = base()
        val mine = TimelineOps.addOverlay(b, refs[0], 1 * S, ids)
        val theirs = TimelineOps.addOverlay(b, refs[1], 2 * S, ids)
        val r = merge(b, mine, theirs).project
        assertEquals(setOf("a", "b"), TimelineOps.overlays(r).map { it.assetId }.toSet())
        val layers = r.tracks.filter { it.id.startsWith(TimelineOps.OVERLAY_TRACK_PREFIX) }
        assertEquals(listOf(1, 1), layers.map { it.items.size })
        assertEquals(2, layers.map { it.id }.toSet().size)
    }

    @Test fun twoSongsOnTheMusicTrackLeaveMine() {
        val b = base()
        fun song(id: String) = AssetRef(id, "$id.m4a", MediaKind.Audio, 60 * S, hasAudio = true)
        val r = merge(b, TimelineOps.addMedia(b, listOf(song("mine")), id = ids), TimelineOps.addMedia(b, listOf(song("theirs")), id = ids))
        assertEquals(listOf("mine"), r.project.tracks.first { it.id == TimelineOps.MUSIC_TRACK_ID }.items.map { (it as AudioItem).assetId })
        assertTrue(r.keptMine)
    }
}
