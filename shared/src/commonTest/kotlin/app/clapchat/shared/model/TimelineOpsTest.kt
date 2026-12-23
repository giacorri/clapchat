package app.clapchat.shared.model

import app.clapchat.shared.api.Pairing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimelineOpsTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }

    private val a = AssetRef("a", "a.mp4", MediaKind.Video, durationUs = 6_000_000, width = 1920, height = 1080, hasAudio = true)
    private val b = AssetRef("b", "b.mp4", MediaKind.Video, durationUs = 4_000_000)
    private val img = AssetRef("i", "i.jpg", MediaKind.Image, durationUs = 0)
    private val song = AssetRef("m", "m.mp3", MediaKind.Audio, durationUs = 20_000_000)

    private fun empty() = Project(id = "p", name = "Test", createdAt = 0, updatedAt = 0)
    private fun withTwo() = TimelineOps.addMedia(empty(), listOf(a, b), id = ids)

    @Test fun addMediaAppendsClipsInOrder() {
        val p = withTwo()
        assertEquals(listOf("a", "b"), TimelineOps.clips(p).map { it.assetId })
        assertEquals(10_000_000, TimelineOps.totalDurationUs(p))
    }

    @Test fun CC_AUDIO_01_imageGetsDefaultLengthAndAudioBecomesMusic() {
        val p = TimelineOps.addMedia(empty(), listOf(img, song), id = ids)
        assertEquals(Limits.IMAGE_DEFAULT_US, TimelineOps.totalDurationUs(p))
        val music = assertNotNull(TimelineOps.music(p))
        // Music is cut to the video's length.
        assertEquals(Limits.IMAGE_DEFAULT_US, music.durationUs)
    }

    @Test fun CC_EDIT_02_trimClampsToMediaAndMinimumLength() {
        var p = withTwo()
        val id = TimelineOps.clips(p)[0].id
        p = TimelineOps.trimClip(p, id, 1_000_000, 4_000_000)
        assertEquals(3_000_000, TimelineOps.clips(p)[0].durationUs)
        p = TimelineOps.trimClip(p, id, -5, 99_000_000)
        assertEquals(0, TimelineOps.clips(p)[0].sourceInUs)
        assertEquals(6_000_000, TimelineOps.clips(p)[0].sourceOutUs)
        p = TimelineOps.trimClip(p, id, 3_000_000, 3_000_010)
        assertEquals(Limits.MIN_CLIP_US, TimelineOps.clips(p)[0].durationUs)
    }

    @Test fun fitToMediaPullsWindowsInsideTheMeasuredLength() {
        // The phone measured 2.023 s (its audio); the picture the server measured is 2.000 s.
        val phone = AssetRef("v", "VID.mp4", MediaKind.Video, durationUs = 2_023_000, hasAudio = true)
        var p = TimelineOps.addMedia(empty(), listOf(phone, phone.copy(id = "w")), id = ids)
        p = TimelineOps.split(p, 1_500_000, id = ids)
        p = TimelineOps.addOverlay(p, phone.copy(id = "o"), 0, id = ids)
        val clips = TimelineOps.clips(p)
        assertEquals(2_023_000, clips[1].sourceOutUs)

        val fitted = TimelineOps.fitToMedia(p, mapOf("v" to 2_000_000, "w" to 2_000_000, "o" to 2_000_000))
        val after = TimelineOps.clips(fitted)
        assertEquals(listOf(0L to 1_500_000L, 1_500_000L to 2_000_000L, 0L to 2_000_000L), after.map { it.sourceInUs to it.sourceOutUs })
        assertEquals(2_000_000, fitted.assets.first { it.id == "v" }.durationUs)
        assertTrue(TimelineOps.overlays(fitted).single().sourceOutUs <= 2_000_000)
        // Windows already inside the media are left alone.
        assertEquals(fitted, TimelineOps.fitToMedia(fitted, mapOf("v" to 2_000_000, "w" to 2_000_000, "o" to 2_000_000)))
    }

    @Test fun fitToMediaKeepsTheMinimumLengthAtTheEnd() {
        val phone = AssetRef("v", "VID.mp4", MediaKind.Video, durationUs = 3_000_000)
        var p = TimelineOps.addMedia(empty(), listOf(phone), id = ids)
        p = TimelineOps.trimClip(p, TimelineOps.clips(p)[0].id, 2_950_000, 3_000_000)
        val c = TimelineOps.clips(TimelineOps.fitToMedia(p, mapOf("v" to 2_900_000))).single()
        assertEquals(2_900_000, c.sourceOutUs)
        assertEquals(Limits.MIN_CLIP_US, c.durationUs)
    }

    @Test fun CC_EDIT_01_splitCutsAtPlayheadRespectingSpeed() {
        var p = withTwo()
        val first = TimelineOps.clips(p)[0].id
        p = TimelineOps.setSpeed(p, first, 2.0) // 6 s of source -> 3 s on the timeline
        assertEquals(7_000_000, TimelineOps.totalDurationUs(p))
        p = TimelineOps.split(p, 1_000_000, ids)
        val clips = TimelineOps.clips(p)
        assertEquals(3, clips.size)
        assertEquals(2_000_000, clips[0].sourceOutUs) // 1 s at 2x = 2 s of source
        assertEquals(2_000_000, clips[1].sourceInUs)
        assertEquals(7_000_000, TimelineOps.totalDurationUs(p))
    }

    @Test fun CC_EDIT_01_splitTooCloseToAnEdgeIsRefused() {
        val p = withTwo()
        assertEquals(p, TimelineOps.split(p, 50_000, ids))
        assertEquals(p, TimelineOps.split(p, 5_990_000, ids))
    }

    @Test fun CC_EDIT_04_speedIsClampedAndChangesDuration() {
        var p = withTwo()
        val id = TimelineOps.clips(p)[1].id
        p = TimelineOps.setSpeed(p, id, 10.0)
        assertEquals(Limits.MAX_SPEED, TimelineOps.clips(p)[1].speed)
        assertEquals(1_000_000, TimelineOps.clips(p)[1].durationUs)
        p = TimelineOps.setSpeed(p, id, 0.1)
        assertEquals(Limits.MIN_SPEED, TimelineOps.clips(p)[1].speed)
        assertEquals(16_000_000, TimelineOps.clips(p)[1].durationUs)
    }

    @Test fun CC_EDIT_03_CC_EDIT_11_reorderDeleteDuplicate() {
        var p = withTwo()
        p = TimelineOps.moveClip(p, 1, 0)
        assertEquals(listOf("b", "a"), TimelineOps.clips(p).map { it.assetId })
        val bId = TimelineOps.clips(p)[0].id
        p = TimelineOps.duplicate(p, bId, ids)
        assertEquals(listOf("b", "b", "a"), TimelineOps.clips(p).map { it.assetId })
        assertEquals(14_000_000, TimelineOps.totalDurationUs(p))
        p = TimelineOps.delete(p, bId)
        assertEquals(listOf("b", "a"), TimelineOps.clips(p).map { it.assetId })
        assertEquals(p, TimelineOps.moveClip(p, 7, 0))
    }

    @Test fun CC_EDIT_15_aClipIsCalledByItsPlaceAndTheNumberFollowsTheOrder() {
        val p = withTwo()
        assertEquals(listOf(1, 1, 2, 2), listOf(0L, 5_999_999, 6_000_000, 99_000_000).map { TimelineOps.clipNumberAt(p, it) })
        val twin = TimelineOps.duplicate(p, TimelineOps.clips(p)[0].id, ids)
        assertEquals(2, TimelineOps.clipNumberAt(twin, 7_000_000))
        assertEquals(0, TimelineOps.clipNumberAt(p.copy(tracks = p.tracks.map { it.copy(items = emptyList()) }), 0))
    }

    @Test fun CC_EDIT_08_volumeAndMute() {
        var p = withTwo()
        val id = TimelineOps.clips(p)[0].id
        p = TimelineOps.setVolume(p, id, 3.0)
        assertEquals(Limits.MAX_VOLUME, TimelineOps.clips(p)[0].volume)
        p = TimelineOps.setMuted(p, id, true)
        assertTrue(TimelineOps.clips(p)[0].muted)
    }

    @Test fun CC_OVER_10_transitionsAreClampedAndNeverOnLastClip() {
        var p = withTwo()
        val (c1, c2) = TimelineOps.clips(p)
        p = TimelineOps.setTransition(p, c1.id, TransitionKind.Crossfade, 9_000_000)
        assertEquals(Transition.MAX_DURATION_US, TimelineOps.clips(p)[0].transitionOut?.durationUs)
        assertEquals(p, TimelineOps.setTransition(p, c2.id, TransitionKind.Zoom))
        // Moving the clip with a transition to the end drops it.
        p = TimelineOps.moveClip(p, 0, 1)
        assertNull(TimelineOps.clips(p).last().transitionOut)
        // A short neighbour shrinks the transition to half its length.
        p = TimelineOps.setTransition(p, TimelineOps.clips(p)[0].id, TransitionKind.Slide, 2_000_000)
        val short = TimelineOps.clips(p)[1].id
        p = TimelineOps.trimClip(p, short, 0, 1_000_000)
        assertEquals(500_000, TimelineOps.clips(p)[0].transitionOut?.durationUs)
        // Splitting keeps the outgoing transition on the second half.
        p = TimelineOps.split(p, 1_000_000, ids)
        assertNull(TimelineOps.clips(p)[0].transitionOut)
        assertEquals(TransitionKind.Slide, TimelineOps.clips(p)[1].transitionOut?.kind)
    }

    @Test fun CC_OVER_03_textStaysInsideTheVideo() {
        var p = TimelineOps.addText(withTwo(), "Hello", 9_500_000, ids)
        val t = TimelineOps.textItems(p).single()
        assertEquals(9_500_000, t.startUs)
        assertEquals(500_000, t.durationUs) // cut at the end of the video
        p = TimelineOps.updateText(p, t.id) { it.copy(startUs = 1_000_000, durationUs = 2_000_000, transform = it.transform.copy(y = 2.0)) }
        assertEquals(1.0, TimelineOps.textItems(p).single().transform.y)
        // Shortening the video pulls the text back in.
        p = TimelineOps.delete(p, TimelineOps.clips(p)[0].id)
        assertTrue(TimelineOps.textItems(p).single().let { it.startUs + it.durationUs <= 4_000_000 })
    }

    @Test fun CC_AUDIO_01_musicFollowsTheVideoLength() {
        var p = TimelineOps.setMusic(withTwo().copy(assets = withTwo().assets + song), "m", 0.5, ids)
        assertEquals(10_000_000, TimelineOps.music(p)?.durationUs)
        p = TimelineOps.setSpeed(p, TimelineOps.clips(p)[0].id, 0.25)
        assertEquals(20_000_000, TimelineOps.music(p)?.durationUs) // capped by the song
    }

    @Test fun CC_EDIT_12_undoRedoRestoresEveryStep() {
        val h = History()
        var p = withTwo()
        val start = p
        h.record(p); p = TimelineOps.split(p, 2_000_000, ids)
        val afterSplit = p
        h.record(p); p = TimelineOps.delete(p, TimelineOps.clips(p)[0].id)
        assertEquals(afterSplit, h.undo(p).also { p = it!! })
        assertEquals(start, h.undo(p).also { p = it!! })
        assertNull(h.undo(p))
        assertEquals(afterSplit, h.redo(p).also { p = it!! })
        // A new edit clears the redo stack.
        h.record(p); p = TimelineOps.setFormat(p, AspectFormat.Square)
        assertFalse(h.canRedo)
    }

    @Test fun CC_EDIT_12_coalescedGestureUndoesAsOneStep() {
        val h = History()
        var p = withTwo()
        val start = p
        val id = TimelineOps.clips(p)[0].id
        for (v in listOf(0.9, 0.8, 0.7)) { h.record(p, "volume:$id"); p = TimelineOps.setVolume(p, id, v) }
        h.seal()
        assertEquals(start, h.undo(p))
    }

    @Test fun jsonRoundTripKeepsEverythingIncludingUnknownEffects() {
        var p = TimelineOps.addMedia(withTwo(), listOf(song, img), id = ids)
        p = TimelineOps.addText(p, "Ciao", 0, ids)
        p = TimelineOps.setTransition(p, TimelineOps.clips(p)[0].id, TransitionKind.Zoom, 300_000)
        val withEffects = p.copy(tracks = p.tracks.map { t ->
            t.copy(items = t.items.map { if (it is Clip) it.copy(effects = listOf(FadeEffect(inUs = 1), ColorEffect(saturation = 0.5))) else it })
        })
        val text = ProjectJson.encode(withEffects)
        assertEquals(withEffects, ProjectJson.decode(text))
        assertTrue("\"type\":\"clip\"" in text && "\"type\":\"fade\"" in text && "\"format\":\"9:16\"" in text)

        val future = text.replaceFirst("{\"type\":\"fade\",\"inUs\":1,\"outUs\":0}", "{\"type\":\"lut\",\"name\":\"film\"}")
            .replaceFirst("\"name\":\"Test\"", "\"name\":\"Test\",\"addedLater\":true")
        val read = ProjectJson.decode(future)
        val effect = TimelineOps.clips(read)[0].effects[0]
        assertTrue(effect is UnknownEffect && effect.type == "lut")
        assertTrue("\"type\":\"lut\"" in ProjectJson.encode(read))
    }

    @Test fun newerSchemaIsRefused() {
        val text = ProjectJson.encode(empty()).replace("\"schema\":${Project.SCHEMA}", "\"schema\":99")
        assertFailsWith<Exception> { ProjectJson.decode(text) }
    }

    @Test fun pairingUriRoundTrip() {
        val p = Pairing("https://edit.example.org:8443/base", "t0k&n=/x")
        assertEquals(p, Pairing.parse(p.toUri()))
        assertNull(Pairing.parse("clapchat://pair?url=ftp://x&token=a"))
        assertNull(Pairing.parse("https://example.org"))
    }

    @Test fun formatSizes() {
        assertEquals(1080 to 1920, AspectFormat.Portrait.size(1080))
        assertEquals(1920 to 1080, AspectFormat.Landscape.size(1080))
        assertEquals(1080 to 1080, AspectFormat.Square.size(1080))
        assertEquals(1080 to 1440, AspectFormat.ThreeFour.size(1080))
    }

    @Test fun CC_CANVAS_01_schemaEightDocumentsKeepTheirFormatAndThreeFourRoundTrips() {
        val v8 = ProjectJson.encode(withTwo()).replace("\"schema\":${Project.SCHEMA}", "\"schema\":8")
        assertEquals(AspectFormat.Portrait, ProjectJson.decode(v8).format)
        val p = TimelineOps.setFormat(withTwo(), AspectFormat.ThreeFour)
        assertTrue("\"format\":\"3:4\"" in ProjectJson.encode(p))
        assertEquals(p, ProjectJson.decode(ProjectJson.encode(p)))
    }

    @Test fun CC_AI_11_insertClipPutsAStretchOfAFileAtItsPlace() {
        val p = withTwo()
        val (first, second) = TimelineOps.clips(p).map { it.id }
        val media = AssetRef("new", "new.mp4", MediaKind.Video, 5_000_000)
        val q = TimelineOps.insertClip(p, media, 1, 1_000_000, 3_000_000) { "x" }
        assertEquals(listOf(first, "x", second), TimelineOps.clips(q).map { it.id })
        assertEquals(1_000_000L to 3_000_000L, TimelineOps.clips(q)[1].let { it.sourceInUs to it.sourceOutUs })
        assertEquals(media, TimelineOps.asset(q, "new"))
        val whole = TimelineOps.clips(TimelineOps.insertClip(p, media) { "x" }).last()
        assertEquals("x" to 5_000_000L, whole.id to whole.sourceOutUs)
        assertEquals("x", TimelineOps.clips(TimelineOps.insertClip(p, media, 0) { "x" }).first().id)
        val photo = TimelineOps.insertClip(p, AssetRef("i", "i.jpg", MediaKind.Image, 0)) { "x" }
        assertEquals(Limits.IMAGE_DEFAULT_US, TimelineOps.clips(photo).last().durationUs)
        assertEquals(p, TimelineOps.insertClip(p, AssetRef("s", "s.m4a", MediaKind.Audio, 5_000_000)))
    }

    @Test fun CC_AI_11_setClipLengthMovesTheEndAtTheClipsSpeed() {
        val media = AssetRef("m", "m.mp4", MediaKind.Video, 10_000_000)
        val p = TimelineOps.setSpeed(TimelineOps.insertClip(empty(), media, null, 1_000_000, 9_000_000) { "x" }, "x", 2.0)
        val c = TimelineOps.clips(TimelineOps.setClipLength(p, "x", 1_500_000)).single()
        assertEquals(listOf(1_000_000L, 4_000_000L, 1_500_000L), listOf(c.sourceInUs, c.sourceOutUs, c.durationUs))
        for (long in listOf(60_000_000L, Long.MAX_VALUE)) assertEquals(10_000_000, TimelineOps.clips(TimelineOps.setClipLength(p, "x", long)).single().sourceOutUs)
        assertEquals(Limits.MIN_CLIP_US, TimelineOps.clips(TimelineOps.setClipLength(p, "x", -5)).single().durationUs)
    }

    @Test fun CC_AI_11_swapClipMediaKeepsTheClipsPlaceAndLook() {
        val long = AssetRef("l", "l.mp4", MediaKind.Video, 10_000_000)
        var p = TimelineOps.addMedia(empty(), listOf(long, long.copy(id = "z")), id = listOf("x", "y").iterator()::next)
        p = TimelineOps.trimClip(p, "x", 6_000_000, 9_000_000)
        p = TimelineOps.setTransition(TimelineOps.setVolume(p, "x", 0.4), "x", TransitionKind.Crossfade)
        fun swap(len: Long, from: Long? = null) = TimelineOps.clips(TimelineOps.swapClipMedia(p, "x", AssetRef("n", "n.mp4", MediaKind.Video, len), from)).first()

        val regraded = swap(10_000_000)
        assertEquals(TimelineOps.clips(p).first().copy(assetId = "n"), regraded, "only the file changed")
        assertEquals(0L to 3_000_000L, swap(5_000_000).let { it.sourceInUs to it.sourceOutUs }, "the old stretch is not in the new file")
        assertEquals(1_000_000L to 4_000_000L, swap(5_000_000, 1_000_000).let { it.sourceInUs to it.sourceOutUs })
        assertEquals(0L to 2_000_000L, swap(2_000_000).let { it.sourceInUs to it.sourceOutUs }, "a shorter file ends sooner")
    }

    @Test fun trimmingAFastClipOfAVeryShortFileDoesNotThrow() {
        val p = TimelineOps.addMedia(empty(), listOf(AssetRef("s", "s.mp4", MediaKind.Video, 200_000)), id = { "x" })
        assertEquals(1, TimelineOps.clips(TimelineOps.trimClip(TimelineOps.setSpeed(p, "x", 4.0), "x", 0, 100_000)).size)
    }

    @Test fun CC_OVER_01_overlaysShareARowOnlyWhereTheyDoNotOverlap() {
        fun o(id: String, start: Long, length: Long) = Track("overlay-$id", TrackKind.Video, listOf(OverlayItem(id = id, assetId = "x", startUs = start, sourceInUs = 0, sourceOutUs = length)))
        val p = Project(id = "p", name = "A", createdAt = 0, updatedAt = 0, tracks = listOf(o("a", 0, 3), o("b", 0, 10), o("c", 3, 4)))
        assertEquals(listOf(listOf("a", "c"), listOf("b")), TimelineOps.overlayRows(p).map { r -> r.map { it.id } }, "touching ends share a row")
        assertEquals(emptyList(), TimelineOps.overlayRows(p.copy(tracks = emptyList())))
    }
}
