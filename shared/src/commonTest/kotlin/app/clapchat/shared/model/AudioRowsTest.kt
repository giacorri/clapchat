package app.clapchat.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AudioRowsTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }
    private val video = AssetRef("a", "a.mp4", MediaKind.Video, durationUs = 10_000_000, width = 1920, height = 1080, hasAudio = true)
    private val song = AssetRef("lib-music-upbeat-rush", "The Rush.m4a", MediaKind.Audio, durationUs = 36_000_000, hasAudio = true)
    private val whoosh = AssetRef("lib-sfx-whoosh", "Whoosh.m4a", MediaKind.Audio, durationUs = 600_000, hasAudio = true)
    private val take = AssetRef("v", "Voice 1.m4a", MediaKind.Audio, durationUs = 2_000_000, hasAudio = true)

    private fun project() = TimelineOps.addMedia(Project(id = "p", name = "A", createdAt = 0, updatedAt = 0), listOf(video), id = ids)
    private fun rows(p: Project) = TimelineOps.soundRows(p).map { r -> r.map { it.id } }

    @Test fun CC_AUDIO_01_musicLandsAtThePlayheadAsLongAsTheRestOfTheVideo() {
        val p = TimelineOps.addAudio(project(), song, 4_000_000, AudioRole.Music, ids)
        val m = TimelineOps.sounds(p).single()
        assertEquals(AudioRole.Music, m.role)
        assertEquals(4_000_000L to 6_000_000L, m.startUs to m.durationUs, "cut at the end of the video")
        assertTrue(m.duckUnderVoice, "music steps down under voices unless told not to")
        val atEnd = TimelineOps.addAudio(project(), song, 10_000_000, AudioRole.Music, ids)
        assertEquals(0L, TimelineOps.sounds(atEnd).single().startUs, "from the end of the video, music starts at the beginning")
        val q = project()
        assertSame(q, TimelineOps.addAudio(q, video, 0, AudioRole.Music, ids), "only sound files")
        assertSame(q, TimelineOps.addAudio(q, song, 0, AudioRole.Voice, ids), "voices come from the recorder")
    }

    @Test fun CC_AUDIO_01_newMusicRemembersWhetherTheLastOneSteppedDown() {
        var p = TimelineOps.addAudio(project(), song, 0, AudioRole.Music, ids)
        p = TimelineOps.setDuck(p, TimelineOps.sounds(p).single().id, false)
        p = TimelineOps.addAudio(p, song, 0, AudioRole.Music, ids)
        assertEquals(listOf(false, false), TimelineOps.sounds(p).map { it.duckUnderVoice })
    }

    @Test fun CC_AUDIO_02_musicAndEffectsShareRowsWhereTheyDoNotOverlap() {
        var p = TimelineOps.addAudio(project(), song, 0, AudioRole.Music, ids) // 0..10 s
        p = TimelineOps.addAudio(p, whoosh, 1_000_000, AudioRole.Effect, ids)
        p = TimelineOps.addAudio(p, whoosh, 3_000_000, AudioRole.Effect, ids)
        p = TimelineOps.addAudio(p, whoosh, 3_200_000, AudioRole.Effect, ids)
        val (music, w1, w2, w3) = listOf("id2", "id3", "id4", "id5")
        assertEquals(listOf(listOf(music), listOf(w1, w2), listOf(w3)), rows(p), "each sound takes the first row with room")
        assertEquals(AudioRole.Effect, TimelineOps.sounds(p).first { it.id == w1 }.role)
    }

    @Test fun CC_AUDIO_02_aSoundDraggedToAnotherRowMovesThereOrOpensARow() {
        var p = TimelineOps.addAudio(project(), song, 0, AudioRole.Music, ids)
        p = TimelineOps.addAudio(p, whoosh, 1_000_000, AudioRole.Effect, ids)
        p = TimelineOps.addAudio(p, whoosh, 5_000_000, AudioRole.Effect, ids)
        assertEquals(listOf(listOf("id2"), listOf("id3", "id4")), rows(p))

        p = TimelineOps.moveSoundToRow(p, "id4", 2)
        assertEquals(listOf(listOf("id2"), listOf("id3"), listOf("id4")), rows(p), "below the last row a new one opens")
        p = TimelineOps.moveSoundToRow(p, "id4", 1)
        assertEquals(listOf(listOf("id2"), listOf("id3", "id4")), rows(p), "back where there is room; the empty row goes")
        p = TimelineOps.moveSoundToRow(p, "id4", 0)
        assertEquals(listOf(listOf("id4"), listOf("id2"), listOf("id3")), rows(p), "onto a full place a row opens right there")
        assertSame(p, TimelineOps.moveSoundToRow(p, "id4", 1), "a sound alone on its row dropped just under it stays")
        assertSame(p, TimelineOps.moveSoundToRow(p, "missing", 0))
    }

    @Test fun CC_AUDIO_02_aMoveThatOverlapsSettlesOnARowWithRoom() {
        var p = TimelineOps.addAudio(project(), whoosh, 1_000_000, AudioRole.Effect, ids)
        p = TimelineOps.addAudio(p, whoosh, 3_000_000, AudioRole.Effect, ids)
        val second = TimelineOps.sounds(p)[1]
        // A drag moves it live without settling, so rows do not jump under the finger …
        val dragged = TimelineOps.placeSound(p, second.id, 1_200_000, second.sourceInUs, second.sourceOutUs, settle = false)
        assertEquals(listOf(listOf("id2", "id3")), rows(dragged))
        // … and the lift settles it on a row with room.
        assertEquals(listOf(listOf("id2"), listOf("id3")), rows(TimelineOps.settleSound(dragged, second.id)))
        assertEquals(listOf(listOf("id2"), listOf("id3")), rows(TimelineOps.placeSound(p, second.id, 1_200_000, second.sourceInUs, second.sourceOutUs)),
            "an agent's move settles at once")
    }

    @Test fun CC_AUDIO_02_documentsFromBeforeRowsAreReadIntoTheRowsTheyWereDrawnIn() {
        fun sound(id: String, start: Long) = """{"id":"sound-$id","kind":"audio","items":[{"type":"audio","id":"$id","assetId":"v","startUs":$start,"sourceInUs":0,"sourceOutUs":2000000,"role":"voice"}]}"""
        val old = """{"schema":4,"id":"p","name":"Old","createdAt":0,"updatedAt":0,"tracks":[{"id":"main","kind":"video"},
            ${sound("a", 0)},${sound("b", 1_000_000)},${sound("c", 3_000_000)}]}"""
        val p = ProjectJson.decode(old)
        assertEquals(listOf(listOf("a", "c"), listOf("b")), rows(p))
        assertEquals(Project.SCHEMA, p.schema)
        assertEquals(p, ProjectJson.decode(ProjectJson.encode(p)))
    }

    @Test fun CC_AUDIO_02_rowChangesAndEffectsAreNamedForTheAgentsSummary() {
        val base = TimelineOps.addAudio(project(), song, 0, AudioRole.Music, ids)
        val withFx = TimelineOps.addAudio(base, whoosh, 1_000_000, AudioRole.Effect, ids)
        assertEquals("Sound effect added", ProjectDiff.summary(base, withFx))
        val moved = TimelineOps.moveSoundToRow(withFx, "id3", 0)
        assertEquals("Sound moved", ProjectDiff.summary(withFx, moved))
    }
}
