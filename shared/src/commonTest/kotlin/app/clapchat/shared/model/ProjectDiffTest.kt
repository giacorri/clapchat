package app.clapchat.shared.model

import app.clapchat.shared.api.Caption
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolResult
import app.clapchat.shared.model.ProjectDiff.GroupKind
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every fixture is made with the real operation (TimelineOps, applyTool), so these prove the diff
 * recognises what the code actually produces (docs/AGENT-VISUALS.md §5.1).
 */
class ProjectDiffTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }
    private val S = 1_000_000L

    private val a = AssetRef("a", "a.mp4", MediaKind.Video, durationUs = 6 * S, width = 1920, height = 1080, hasAudio = true)
    private val b = AssetRef("b", "b.mp4", MediaKind.Video, durationUs = 4 * S)
    private val c = AssetRef("c", "c.mp4", MediaKind.Video, durationUs = 5 * S)
    private val song = AssetRef("m", "m.mp3", MediaKind.Audio, durationUs = 60 * S)
    private val song2 = AssetRef("m2", "m2.mp3", MediaKind.Audio, durationUs = 60 * S)
    private val pic = AssetRef("o", "o.jpg", MediaKind.Image, durationUs = 0)

    private fun three() = TimelineOps.addMedia(Project(id = "p", name = "Trip", createdAt = 0, updatedAt = 0, revision = 3), listOf(a, b, c), id = ids)
    private fun clip(p: Project, i: Int) = TimelineOps.clips(p)[i]
    private fun diff(old: Project, new: Project, hints: DiffHints = DiffHints()) = ProjectDiff.diff(old, new, hints)

    private inline fun <reified T : Change> single(changes: List<Change>): T {
        assertEquals(1, changes.size, "exactly one change, got $changes")
        return changes.single() as? T ?: fail("expected ${T::class.simpleName}, got $changes")
    }

    // --- main track -----------------------------------------------------------------------------

    @Test fun nothingChangedIsEmptyEvenWithANewRevision() {
        val p = three()
        assertEquals(emptyList(), diff(p, p.copy(revision = 9, updatedAt = 99)))
    }

    @Test fun trimStartEndAndBoth() {
        val p = three(); val x = clip(p, 0)
        val start = single<Change.Trimmed>(diff(p, TimelineOps.trimClip(p, x.id, S, x.sourceOutUs)))
        assertEquals(TrimSide.Start, start.side)
        assertEquals(6 * S to 5 * S, start.fromUs to start.toUs)
        assertEquals(TrimSide.End, single<Change.Trimmed>(diff(p, TimelineOps.trimClip(p, x.id, 0, 4 * S))).side)
        assertEquals(TrimSide.Both, single<Change.Trimmed>(diff(p, TimelineOps.trimClip(p, x.id, S, 4 * S))).side)
    }

    @Test fun splitIsOneSplitAndTwoSplitsOfOneClipAreTwo() {
        val p = three()
        val once = TimelineOps.split(p, 2 * S, ids)
        val s = single<Change.Split>(diff(p, once))
        assertEquals(clip(p, 0).id, s.clipId)
        assertEquals(2 * S, s.atSourceUs)
        val twice = TimelineOps.split(once, 4 * S, ids)
        val changes = diff(p, twice)
        assertEquals(2, changes.size)
        assertTrue(changes.all { it is Change.Split && it.clipId == clip(p, 0).id })
        assertEquals("Split clip", ProjectDiff.summary(p, twice))
    }

    @Test fun deleteInTheMiddleNamesOnlyThatClip() {
        val p = three()
        val d = single<Change.Deleted>(diff(p, TimelineOps.delete(p, clip(p, 1).id)))
        assertEquals(clip(p, 1).id, d.clipId)
    }

    @Test fun insertNewMediaAndDuplicate() {
        val p = three()
        val d = AssetRef("d", "d.mp4", MediaKind.Video, 2 * S)
        val ins = single<Change.Inserted>(diff(p, TimelineOps.addMedia(p, listOf(d), clip(p, 0).id, ids)))
        assertTrue(ins.newAsset)
        val again = single<Change.Inserted>(diff(p, TimelineOps.addMedia(p, listOf(a), null, ids)))
        assertTrue(!again.newAsset, "media already in the project")
        val dup = single<Change.Duplicated>(diff(p, TimelineOps.duplicate(p, clip(p, 1).id, ids)))
        assertEquals(clip(p, 1).id, dup.ofId)
    }

    @Test fun movesAreTheFewestPossible() {
        val p = three()
        val one = single<Change.Moved>(diff(p, TimelineOps.moveClip(p, 0, 2)))
        assertEquals(clip(p, 0).id, one.clipId)
        assertEquals(0 to 2, one.fromIndex to one.toIndex)
        // Swapping two neighbours is one move, not two.
        single<Change.Moved>(diff(p, TimelineOps.moveClip(p, 0, 1)))
        // Rotating three (a b c -> c a b) is one move too.
        single<Change.Moved>(diff(p, TimelineOps.moveClip(p, 2, 0)))
    }

    @Test fun speedIncludingTheClampThatLengthensTheSource() {
        val img = AssetRef("i", "i.jpg", MediaKind.Image, 0)
        var p = TimelineOps.addMedia(three(), listOf(img), null, ids)
        val still = clip(p, 3).id
        p = TimelineOps.trimClip(p, still, 0, Limits.MIN_CLIP_US)
        val fast = TimelineOps.setSpeed(p, still, 4.0)
        assertTrue(clip(fast, 3).sourceOutUs > clip(p, 3).sourceOutUs, "the clamp pushed the out-point")
        val s = single<Change.SpeedChanged>(diff(p, fast))
        assertEquals(1.0 to 4.0, s.from to s.to)
    }

    @Test fun volumeMuteAndTransitions() {
        val p = three(); val x = clip(p, 0).id
        assertEquals(0.5, single<Change.VolumeChanged>(diff(p, TimelineOps.setVolume(p, x, 0.5))).to)
        assertTrue(single<Change.Muted>(diff(p, TimelineOps.setMuted(p, x, true))).on)
        val faded = TimelineOps.setTransition(p, x, TransitionKind.Crossfade)
        val added = single<Change.TransitionSet>(diff(p, faded))
        assertEquals(null, added.from)
        assertEquals("Crossfade added", ProjectDiff.summary(p, faded))
        assertEquals(TransitionKind.Slide, single<Change.TransitionSet>(diff(faded, TimelineOps.setTransition(faded, x, TransitionKind.Slide))).to?.kind)
        assertEquals(null, single<Change.TransitionSet>(diff(faded, TimelineOps.setTransition(faded, x, TransitionKind.Cut))).to)
    }

    @Test fun aTransitionRefittedToAFasterClipIsPartOfTheSpeedChange() {
        val p = TimelineOps.setTransition(three(), "id1", TransitionKind.Crossfade, 2_000_000)
        val fast = TimelineOps.setSpeed(p, "id1", 4.0) // 1.5 s long: the crossfade shrinks to fit
        assertTrue(clip(fast, 0).transitionOut!!.durationUs < clip(p, 0).transitionOut!!.durationUs)
        single<Change.SpeedChanged>(diff(p, fast))
        // Changing the length on purpose is still a transition change.
        single<Change.TransitionSet>(diff(p, TimelineOps.setTransition(p, "id1", TransitionKind.Crossfade, 1_000_000)))
    }

    @Test fun looksCropRotationPlacementAndBlur() {
        val p = three(); val x = clip(p, 0).id
        assertEquals(LookKind.Filter, single<Change.LookChanged>(diff(p, TimelineOps.setEffect(p, x, FilterEffect(FilterLook.Warm)))).look)
        assertEquals(LookKind.Colour, single<Change.LookChanged>(diff(p, TimelineOps.setEffect(p, x, ColorEffect(brightness = 1.2)))).look)
        assertEquals(LookKind.Fade, single<Change.LookChanged>(diff(p, TimelineOps.setEffect(p, x, FadeEffect(inUs = S)))).look)
        assertEquals(LookKind.AudioFade, single<Change.LookChanged>(diff(p, TimelineOps.setEffect(p, x, AudioFadeEffect(outUs = S)))).look)
        val raw = kotlinx.serialization.json.JsonObject(mapOf("type" to kotlinx.serialization.json.JsonPrimitive("glow")))
        assertEquals(LookKind.Unknown, single<Change.LookChanged>(diff(p, TimelineOps.setEffect(p, x, UnknownEffect("glow", raw)))).look)
        single<Change.Cropped>(diff(p, TimelineOps.updateClip(p, x) { it.copy(crop = Crop(0.1, 0.1, 0.9, 0.9)) }))
        val r = single<Change.Rotated>(diff(p, TimelineOps.rotateQuarter(p, x)))
        assertEquals(90.0, r.to)
        single<Change.Placed>(diff(p, TimelineOps.setTransform(p, x) { it.copy(x = 0.3) }))
        assertEquals(40, single<Change.BlurFill>(diff(p, TimelineOps.updateClip(p, x) { it.copy(blurFill = 40) })).to)
    }

    @Test fun keyframesAddedRemovedMoved() {
        val p = three(); val x = clip(p, 0).id
        val one = TimelineOps.setKeyframe(p, x, AnimatedProperty.Opacity, S, 0.5)
        val add = single<Change.KeyframesChanged>(diff(p, one))
        assertEquals(Triple(1, 0, 0), Triple(add.added, add.removed, add.moved))
        val moved = TimelineOps.setKeyframe(one, x, AnimatedProperty.Opacity, S + 50_000, 0.8)
        assertEquals(1, single<Change.KeyframesChanged>(diff(one, moved)).moved)
        assertEquals(1, single<Change.KeyframesChanged>(diff(one, TimelineOps.removeKeyframesAt(one, x, S))).removed)
    }

    // --- layers ---------------------------------------------------------------------------------

    @Test fun textAddedRemovedEditedTimedPlacedStyled() {
        val p = three()
        val t = TimelineOps.addText(p, "Hello", S, ids)
        val id = single<Change.TextAdded>(diff(p, t)).itemId
        single<Change.TextRemoved>(diff(t, TimelineOps.delete(t, id)))
        assertEquals("Hi", single<Change.TextEdited>(diff(t, TimelineOps.updateText(t, id) { it.copy(text = "Hi") })).to)
        single<Change.TextTimed>(diff(t, TimelineOps.updateText(t, id) { it.copy(startUs = 2 * S) }))
        single<Change.TextPlaced>(diff(t, TimelineOps.updateText(t, id) { it.copy(transform = it.transform.copy(y = 0.2)) }))
        single<Change.TextStyled>(diff(t, TimelineOps.updateText(t, id) { it.copy(style = it.style.copy(bold = false)) }))
    }

    private fun captioned(p: Project): Project = TimelineOps.applyTool(p, ToolRequest(ToolKind.Captions), ToolResult(captions = listOf(
        Caption("one", 0, S), Caption("two", 7 * S, 8 * S), Caption("three", 12 * S, 13 * S),
    )), ids)

    @Test fun captionsAddedRestyledReplaced() {
        val p = three()
        val cap = captioned(p)
        assertEquals(3, single<Change.CaptionsAdded>(diff(p, cap)).ids.size)
        assertEquals("Captions added · 3 lines", ProjectDiff.summary(p, cap))
        single<Change.CaptionsRestyled>(diff(cap, TimelineOps.styleCaptions(cap, CaptionPreset.Bold.style)))
        single<Change.CaptionsReplaced>(diff(cap, captioned(cap)))
    }

    @Test fun captionsRippledByACutAreNotTheirOwnChange() {
        val p = captioned(three())
        // Cut one second out of the middle of the second clip (6..10 s on the timeline).
        val b0 = clip(p, 1)
        val cut = TimelineOps.applyTool(p, ToolRequest(ToolKind.CutSilences), ToolResult(cuts = mapOf(b0.id to listOf(SourceRange(S, 2 * S)))), ids)
        val changes = diff(p, cut)
        assertTrue(changes.none { it is Change.CaptionsAdded || it is Change.CaptionsReplaced || it is Change.CaptionsRestyled }, "$changes")
        assertTrue(changes.any { it is Change.CaptionsRippled })
        val groups = ProjectDiff.group(changes, cut, p)
        assertEquals(listOf(GroupKind.Cut), groups.map { it.kind }, "the captions ride with the cut")
    }

    @Test fun musicAddedReplacedRemovedVolume() {
        val p = three()
        val m = TimelineOps.addMedia(p, listOf(song), null, ids)
        val id = single<Change.MusicAdded>(diff(p, m)).itemId
        single<Change.MusicReplaced>(diff(m, TimelineOps.setMusic(m, song2.id, id = ids).let { it.copy(assets = it.assets + song2) }).filterNot { it is Change.Other })
        single<Change.MusicRemoved>(diff(m, TimelineOps.delete(m, id)))
        val quiet = TimelineOps.setVolume(m, id, 0.4)
        assertTrue(single<Change.VolumeChanged>(diff(m, quiet)).music)
        assertEquals("Music 40 %", ProjectDiff.summary(m, quiet))
    }

    @Test fun overlayAddedTimedPlaced() {
        val p = three()
        val o = TimelineOps.addOverlay(p, pic, S, ids)
        val id = single<Change.OverlayAdded>(diff(p, o)).itemId
        single<Change.OverlayTimed>(diff(o, TimelineOps.placeOverlay(o, id, 2 * S, 0, 2 * S)))
        single<Change.Placed>(diff(o, TimelineOps.setTransform(o, id) { it.copy(x = 0.2) }))
        single<Change.OverlayRemoved>(diff(o, TimelineOps.delete(o, id)))
    }

    @Test fun projectFormatFpsNameAndTracks() {
        val p = TimelineOps.addMedia(three(), listOf(song), null, ids)
        assertEquals(AspectFormat.Square, single<Change.FormatChanged>(diff(p, TimelineOps.setFormat(p, AspectFormat.Square))).to)
        assertEquals(60, single<Change.FpsChanged>(diff(p, p.copy(fps = 60))).to)
        single<Change.Renamed>(diff(p, TimelineOps.rename(p, "Sea")))
        single<Change.TrackMuted>(diff(p, p.copy(tracks = p.tracks.map { if (it.id == TimelineOps.MUSIC_TRACK_ID) it.copy(muted = true) else it })))
        single<Change.TrackHidden>(diff(p, p.copy(tracks = p.tracks.map { if (it.id == TimelineOps.MUSIC_TRACK_ID) it.copy(hidden = true) else it })))
    }

    // --- server tools ---------------------------------------------------------------------------

    private fun derived(id: String, from: String, tool: ToolKind) = AssetRef(id, "$id.mp4", MediaKind.Video, 6 * S, origin = AssetOrigin(from, tool))

    @Test fun reverseFlipDenoiseSlowMotionAndReverseTwice() {
        val p = three(); val x = clip(p, 0)
        for (tool in listOf(ToolKind.Reverse, ToolKind.FlipH, ToolKind.FlipV, ToolKind.Denoise, ToolKind.SlowMotion)) {
            val r = TimelineOps.applyTool(p, ToolRequest(tool, clipId = x.id), ToolResult(asset = derived("r", "a", tool), sourceInUs = 0, sourceOutUs = 6 * S, speed = 1.0))
            assertEquals(tool, single<Change.MediaReplaced>(diff(p, r)).tool)
            // Doing it again points back at the source: the same tool, undoing itself.
            val back = TimelineOps.replaceClipMedia(r, x.id, a, 0, 6 * S)
            assertEquals(tool, single<Change.MediaReplaced>(diff(r, back)).tool)
        }
        assertEquals("Reversed", ProjectDiff.summary(p, TimelineOps.applyTool(p, ToolRequest(ToolKind.Reverse, clipId = x.id),
            ToolResult(asset = derived("r", "a", ToolKind.Reverse), sourceInUs = 0, sourceOutUs = 6 * S))))
    }

    @Test fun freezeIsOneFreezeNotAnInsertAndASplit() {
        val p = three()
        val still = AssetRef("f", "f.jpg", MediaKind.Image, 0, origin = AssetOrigin("a", ToolKind.Freeze))
        val f = TimelineOps.applyTool(p, ToolRequest(ToolKind.Freeze, atUs = 2 * S), ToolResult(asset = still), ids)
        val fr = single<Change.FreezeInserted>(diff(p, f))
        assertEquals(clip(p, 0).id, fr.nextToId)
        assertEquals("Freeze frame added", ProjectDiff.summary(p, f))
    }

    @Test fun cutSilencesOverThreeClipsWithOneRemovedEntirely() {
        val p = three()
        val cuts = mapOf(
            clip(p, 0).id to listOf(SourceRange(S, 2 * S), SourceRange(3 * S, 4 * S)),
            clip(p, 1).id to listOf(SourceRange(0, 4 * S)),
            clip(p, 2).id to listOf(SourceRange(2 * S, 3 * S)),
        )
        val result = ToolResult(cuts = cuts, summary = "Removed 7 s of silence in 4 places")
        val cut = TimelineOps.applyTool(p, ToolRequest(ToolKind.CutSilences), result, ids)
        val hints = DiffHints(ToolKind.CutSilences, cuts, result.summary)
        val changes = diff(p, cut, hints)
        val ranges = changes.filterIsInstance<Change.CutRanges>()
        assertEquals(3, ranges.size, "$changes")
        assertTrue(ranges.single { it.clipId == clip(p, 1).id }.wholeClip)
        assertTrue(changes.none { it is Change.Deleted || it is Change.Split || it is Change.Inserted }, "$changes")
        val groups = ProjectDiff.group(changes, cut, p, hints)
        assertEquals(1, groups.size)
        assertEquals("Removed 7 s of silence in 4 places", groups.single().label)
        // Without the server's hints the whole-clip cut is a delete; the rest still reads as cuts.
        val plain = diff(p, cut)
        assertTrue(plain.any { it is Change.Deleted } && plain.count { it is Change.CutRanges } == 2, "$plain")
        assertEquals("Cut 3 parts · \u22123 s", ProjectDiff.group(plain, cut, p).first { it.kind == GroupKind.Cut }.label)
    }

    @Test fun captionsToolIsCaptionsAdded() {
        val p = three()
        single<Change.CaptionsAdded>(diff(p, captioned(p)))
    }

    @Test fun reframeIsOneReframeNotKeyframesAndPlacement() {
        val p = three(); val x = clip(p, 0).id
        val path = listOf(Keyframe(0, 0.4), Keyframe(S, 0.5), Keyframe(2 * S, 0.6))
        val r = TimelineOps.applyTool(p, ToolRequest(ToolKind.Reframe), ToolResult(reframe = mapOf(x to path), reframeScale = 1.8))
        assertEquals(x, single<Change.Reframed>(diff(p, r)).itemId)
        assertEquals("Reframed to 9:16", ProjectDiff.summary(p, r))
    }

    // --- grouping and words ---------------------------------------------------------------------

    private fun many(count: Int): Project {
        val refs = (1..count).map { AssetRef("v$it", "v$it.mp4", MediaKind.Video, 10 * S) }
        return TimelineOps.addMedia(Project(id = "p", name = "Many", createdAt = 0, updatedAt = 0), refs, id = ids)
    }

    @Test fun fortySevenTrimsAreOneGroupWithTheTimeSaved() {
        val p = many(47)
        val q = TimelineOps.clips(p).fold(p) { acc, cl -> TimelineOps.trimClip(acc, cl.id, 0, 9 * S) }
        val groups = ProjectDiff.group(diff(p, q), q, p)
        assertEquals(1, groups.size)
        assertEquals("Shortened 47 clips · \u221247 s", groups.single().label)
        // Left to right inside the group.
        assertEquals(TimelineOps.clips(q).map { it.id }, groups.single().changes.map { (it as Change.Trimmed).itemId })
    }

    @Test fun speedGroupsNameTheValueWhenTheyShareIt() {
        val p = many(12)
        val same = TimelineOps.clips(p).fold(p) { acc, cl -> TimelineOps.setSpeed(acc, cl.id, 2.0) }
        assertEquals("Speed 2\u00d7 on 12 clips", ProjectDiff.summary(p, same))
        val mixed = TimelineOps.clips(p).withIndex().fold(p) { acc, (i, cl) -> TimelineOps.setSpeed(acc, cl.id, if (i % 2 == 0) 2.0 else 0.5) }
        assertEquals("Speed changed on 12 clips", ProjectDiff.summary(p, mixed))
    }

    @Test fun silenceCutOverNineClipsIsOneGroupWithHints() {
        val p = many(9)
        val cuts = TimelineOps.clips(p).associate { it.id to listOf(SourceRange(4 * S, 5 * S)) }
        val q = TimelineOps.applyTool(p, ToolRequest(ToolKind.CutSilences), ToolResult(cuts = cuts), ids)
        val groups = ProjectDiff.group(diff(p, q, DiffHints(ToolKind.CutSilences, cuts)), q, p, DiffHints(ToolKind.CutSilences, cuts))
        assertEquals(1, groups.size)
        assertEquals("Cut 9 silences · \u22129 s", groups.single().label)
    }

    @Test fun beatsFollowTheStoryOrder() {
        val p = TimelineOps.addMedia(three(), listOf(song), null, ids)
        var q = TimelineOps.setVolume(p, TimelineOps.music(p)!!.id, 0.3)        // 14 music
        q = TimelineOps.addText(q, "Hi", 0, ids)                                // 12 text
        q = TimelineOps.setEffect(q, clip(q, 2).id, FilterEffect(FilterLook.Mono)) // 9 look
        q = TimelineOps.moveClip(q, 0, 1)                                       // 5 move
        q = TimelineOps.trimClip(q, clip(q, 2).id, 0, 3 * S)                    // 4 trim
        q = TimelineOps.delete(q, clip(q, 1).id)                                // 2 delete
        q = TimelineOps.setFormat(q, AspectFormat.Square)                       // 1 format
        val beats = ProjectDiff.group(diff(p, q), q, p).filter { it.kind != GroupKind.MusicTimed }.map { it.kind }
        assertEquals(listOf(GroupKind.Format, GroupKind.Deleted, GroupKind.Trimmed, GroupKind.Filter, GroupKind.TextAdded, GroupKind.Volume), beats)
        val summary = ProjectDiff.summary(p, q)!!
        assertTrue(summary.startsWith("Format 1:1 · Deleted clip · "), summary)
        assertTrue(summary.endsWith("more changes"), summary)
    }

    // --- properties -----------------------------------------------------------------------------

    private fun randomEdit(p: Project, r: Random): Project {
        val clips = TimelineOps.clips(p)
        val any = clips.randomOrNull(r)
        val total = TimelineOps.totalDurationUs(p)
        return when (r.nextInt(24)) {
            0 -> if (any != null) TimelineOps.trimClip(p, any.id, any.sourceInUs + r.nextLong(0, S), any.sourceOutUs - r.nextLong(0, S)) else p
            1 -> TimelineOps.split(p, r.nextLong(0, total + 1), ids)
            2 -> if (any != null && clips.size > 1) TimelineOps.delete(p, any.id) else p
            3 -> any?.let { TimelineOps.duplicate(p, it.id, ids) } ?: p
            4 -> if (clips.size > 1) TimelineOps.moveClip(p, r.nextInt(clips.size), r.nextInt(clips.size)) else p
            5 -> any?.let { TimelineOps.setSpeed(p, it.id, listOf(0.5, 1.0, 2.0, 4.0).random(r)) } ?: p
            6 -> any?.let { TimelineOps.setVolume(p, it.id, r.nextInt(0, 20) / 10.0) } ?: p
            7 -> any?.let { TimelineOps.setMuted(p, it.id, r.nextBoolean()) } ?: p
            8 -> any?.let { TimelineOps.setTransition(p, it.id, TransitionKind.entries.random(r)) } ?: p
            9 -> any?.let { TimelineOps.setEffect(p, it.id, FilterEffect(FilterLook.entries.random(r))) } ?: p
            10 -> any?.let { TimelineOps.setEffect(p, it.id, ColorEffect(brightness = r.nextInt(5, 15) / 10.0)) } ?: p
            11 -> any?.let { TimelineOps.updateClip(p, it.id) { c -> c.copy(crop = Crop(0.1, 0.0, 0.9, 1.0)) } } ?: p
            12 -> any?.let { TimelineOps.rotateQuarter(p, it.id) } ?: p
            13 -> any?.let { TimelineOps.setKeyframe(p, it.id, AnimatedProperty.Scale, r.nextLong(0, it.durationUs + 1), 1.5) } ?: p
            14 -> TimelineOps.addText(p, "t${r.nextInt(100)}", r.nextLong(0, total + 1), ids)
            15 -> TimelineOps.textItems(p).randomOrNull(r)?.let { t -> TimelineOps.updateText(p, t.id) { it.copy(text = it.text + "!") } } ?: p
            16 -> TimelineOps.setMusic(p.copy(assets = (p.assets + song).distinctBy { it.id }), song.id, id = ids)
            17 -> TimelineOps.addOverlay(p, pic, r.nextLong(0, total + 1), ids)
            18 -> TimelineOps.setFormat(p, AspectFormat.entries.random(r))
            19 -> TimelineOps.rename(p, "n${r.nextInt(10)}")
            20 -> any?.let { cl -> TimelineOps.applyTool(p, ToolRequest(ToolKind.CutSilences), ToolResult(cuts = mapOf(cl.id to listOf(SourceRange(cl.sourceInUs + 200_000, cl.sourceInUs + 900_000)))), ids) } ?: p
            21 -> TimelineOps.applyTool(p, ToolRequest(ToolKind.Freeze, atUs = r.nextLong(0, total + 1)),
                ToolResult(asset = AssetRef("f${r.nextInt(1000)}", "f.jpg", MediaKind.Image, 0, origin = AssetOrigin(any?.assetId ?: "a", ToolKind.Freeze))), ids)
            22 -> any?.let { cl -> TimelineOps.applyTool(p, ToolRequest(ToolKind.Reverse, clipId = cl.id),
                ToolResult(asset = derived("r${r.nextInt(1000)}", cl.assetId, ToolKind.Reverse), sourceInUs = 0, sourceOutUs = 3 * S)) } ?: p
            else -> captioned(p)
        }
    }

    private fun items(p: Project) = p.tracks.flatMap { it.items }.associateBy { it.id }

    @Test fun randomSequencesAreDiffedCompletelyAndHonestly() {
        val r = Random(20261217)
        repeat(500) { run ->
            val start = three()
            var end = start
            repeat(r.nextInt(1, 21)) { end = randomEdit(end, r) }
            val changes = diff(start, end)
            val same = start.copy(revision = 0, updatedAt = 0) == end.copy(revision = 0, updatedAt = 0)
            assertEquals(same, changes.isEmpty(), "run $run: empty exactly when equal, got $changes")
            val a = items(start); val b = items(end)
            for (ch in changes) {
                assertTrue(ch.oldIds.all { it in a }, "run $run: $ch names removed ids of the old project")
                assertTrue(ch.newIds.all { it in b }, "run $run: $ch names ids of the new project")
            }
            val named = changes.flatMap { it.oldIds + it.newIds }.toSet()
            for (id in (a.keys + b.keys)) if (a[id] != b[id]) assertTrue(id in named, "run $run: item $id differs but no change names it: $changes")
            // Grouping accounts for every change exactly once.
            assertEquals(changes.size, ProjectDiff.group(changes, end, start).sumOf { it.changes.size }, "run $run")
        }
    }
}
