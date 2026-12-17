package app.clapchat.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SoundsTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }
    private val video = AssetRef("a", "a.mp4", MediaKind.Video, durationUs = 6_000_000, width = 1920, height = 1080, hasAudio = true)
    private val silent = AssetRef("s", "s.mp4", MediaKind.Video, durationUs = 4_000_000, width = 1920, height = 1080, hasAudio = false)
    private val photo = AssetRef("i", "i.jpg", MediaKind.Image, durationUs = 0, width = 1600, height = 1200)
    private val take = AssetRef("v", "voice.m4a", MediaKind.Audio, durationUs = 2_500_000, hasAudio = true)

    private fun project(vararg media: AssetRef = arrayOf(video, video.copy(id = "b"))) =
        TimelineOps.addMedia(Project(id = "p", name = "S", createdAt = 0, updatedAt = 0), media.toList(), id = ids)

    @Test fun CC_EDIT_09_extractingMakesASoundAtTheClipsPlaceAndMutesTheClip() {
        var p = project()
        val second = TimelineOps.clips(p)[1]
        p = TimelineOps.trimClip(p, second.id, 1_000_000, 5_000_000)
        p = TimelineOps.setSpeed(p, second.id, 2.0)
        p = TimelineOps.setVolume(p, second.id, 0.7)
        p = TimelineOps.setEffect(p, second.id, AudioFadeEffect(inUs = 300_000))
        p = TimelineOps.extractAudio(p, second.id, ids)

        val sound = TimelineOps.sounds(p).single()
        assertEquals(AudioRole.Extracted, sound.role)
        assertEquals("b", sound.assetId)
        assertEquals(6_000_000L, sound.startUs, "starts where the clip starts")
        assertEquals(1_000_000L to 5_000_000L, sound.sourceInUs to sound.sourceOutUs)
        assertEquals(2.0, sound.speed)
        assertEquals(TimelineOps.clips(p)[1].durationUs, sound.durationUs, "as long as the clip on the timeline")
        assertEquals(0.7, sound.volume)
        assertEquals(listOf<Effect>(AudioFadeEffect(inUs = 300_000)), sound.effects, "the sound's fade goes with the sound")
        val clip = TimelineOps.clips(p)[1]
        assertTrue(clip.muted, "the clip is muted so the sound plays once")
        assertTrue(clip.effects.none { it is AudioFadeEffect })
        assertFalse(TimelineOps.canExtractAudio(p, clip.id), "a muted clip has nothing left to take out")
        assertTrue(p.tracks.any { it.id == "${TimelineOps.SOUND_TRACK_PREFIX}1" && it.kind == TrackKind.Audio })
    }

    @Test fun CC_EDIT_09_onlyVideosWithSoundCanBeExtracted() {
        val p = project(silent, photo)
        TimelineOps.clips(p).forEach { c ->
            assertFalse(TimelineOps.canExtractAudio(p, c.id))
            assertSame(p, TimelineOps.extractAudio(p, c.id, ids))
        }
    }

    @Test fun CC_EDIT_09_theExtractedSoundMovesTrimsSplitsAndDeletesByItself() {
        var p = project()
        val clip = TimelineOps.clips(p)[0]
        p = TimelineOps.extractAudio(p, clip.id, ids)
        val id = TimelineOps.sounds(p).single().id

        p = TimelineOps.placeSound(p, id, 2_000_000, 500_000, 3_500_000)
        val moved = TimelineOps.sounds(p).single()
        assertEquals(2_000_000L to 3_000_000L, moved.startUs to moved.durationUs)
        assertEquals(clip, TimelineOps.clips(p)[0].copy(muted = false), "the clip itself does not move")

        p = TimelineOps.splitSound(p, id, 3_000_000, ids)
        val (a, b) = TimelineOps.sounds(p)
        assertEquals(2_000_000L to 1_000_000L, a.startUs to a.durationUs)
        assertEquals(3_000_000L to 2_000_000L, b.startUs to b.durationUs)
        assertEquals(1_500_000L, b.sourceInUs, "the second half carries on where the first stops")
        assertEquals(listOf(listOf(a, b)), TimelineOps.soundRows(p), "the halves touch, so they share a row")

        p = TimelineOps.delete(p, a.id)
        p = TimelineOps.delete(p, b.id)
        assertTrue(TimelineOps.sounds(p).isEmpty())
        assertTrue(p.tracks.none { it.id.startsWith(TimelineOps.SOUND_TRACK_PREFIX) }, "empty sound tracks go")
    }

    @Test fun CC_AUDIO_03_aVoiceTakeLandsAtThePlayheadAndStaysInsideTheVideo() {
        var p = project()
        p = TimelineOps.addVoice(p, take, 4_000_000, ids)
        val voice = TimelineOps.sounds(p).single()
        assertEquals(AudioRole.Voice, voice.role)
        assertEquals(4_000_000L to 2_500_000L, voice.startUs to voice.durationUs)
        assertTrue(p.assets.any { it.id == take.id })

        p = TimelineOps.addVoice(p, take.copy(id = "v2", durationUs = 5_000_000), 10_000_000, ids)
        val late = TimelineOps.sounds(p)[1]
        assertEquals(12_000_000L, late.startUs + late.durationUs, "a take past the end is cut at the end of the video")

        p = TimelineOps.addVoice(p, take.copy(id = "v3"), 5_000_000, ids)
        assertEquals(listOf(listOf(voice.id, late.id), listOf(TimelineOps.sounds(p)[2].id)), TimelineOps.soundRows(p).map { r -> r.map { it.id } },
            "an overlapping take opens a second row")
        assertSame(p, TimelineOps.addVoice(p, video, 0, ids), "only sound files are voices")
    }

    @Test fun CC_AUDIO_03_soundsKeepTheirVolumeMuteAndFades() {
        var p = TimelineOps.addVoice(project(), take, 0, ids)
        val id = TimelineOps.sounds(p).single().id
        p = TimelineOps.setVolume(p, id, 1.6)
        p = TimelineOps.setMuted(p, id, true)
        p = TimelineOps.setEffect(p, id, AudioFadeEffect(inUs = 200_000, outUs = 400_000))
        val s = TimelineOps.sounds(p).single()
        assertEquals(1.6, s.volume); assertTrue(s.muted); assertEquals(listOf<Effect>(AudioFadeEffect(200_000, 400_000)), s.effects)
        // Fades split with the sound: the first half keeps the fade in, the second the fade out.
        p = TimelineOps.splitSound(p, id, 1_000_000, ids)
        val (a, b) = TimelineOps.sounds(p)
        assertEquals(listOf<Effect>(AudioFadeEffect(200_000, 0)), a.effects)
        assertEquals(listOf<Effect>(AudioFadeEffect(0, 400_000)), b.effects)
    }

    @Test fun CC_AUDIO_03_soundsRoundTripAndOldDocumentsReadAsMusic() {
        val p = TimelineOps.extractAudio(TimelineOps.addVoice(project(), take, 0, ids), "id1", ids)
        assertEquals(p, ProjectJson.decode(ProjectJson.encode(p)))
        val old = """{"schema":3,"id":"p","name":"Old","createdAt":0,"updatedAt":0,"tracks":[{"id":"music","kind":"audio","items":[
            {"type":"audio","id":"m","assetId":"x","startUs":0,"sourceInUs":0,"sourceOutUs":1000000}]}]}"""
        val music = TimelineOps.music(ProjectJson.decode(old))!!
        assertEquals(AudioRole.Music, music.role); assertEquals(1.0, music.speed)
    }

    @Test fun CC_EDIT_09_CC_AUDIO_03_anAgentsSoundsAreNamedForWhatTheyAre() {
        val p = project()
        val extracted = TimelineOps.extractAudio(p, TimelineOps.clips(p)[0].id, ids)
        assertEquals("Muted clip · Audio extracted", ProjectDiff.summary(p, extracted))
        val voiced = TimelineOps.addVoice(p, take, 0, ids)
        assertEquals("Voice-over added", ProjectDiff.summary(p, voiced))
        val gone = TimelineOps.delete(voiced, TimelineOps.sounds(voiced).single().id)
        assertEquals("Sound removed", ProjectDiff.summary(voiced, gone))
    }
}
