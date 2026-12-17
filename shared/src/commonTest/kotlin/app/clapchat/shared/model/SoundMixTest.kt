package app.clapchat.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SoundMixTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }
    private val video = AssetRef("a", "a.mp4", MediaKind.Video, durationUs = 10_000_000, width = 1920, height = 1080, hasAudio = true)
    private val song = AssetRef("m", "Song.m4a", MediaKind.Audio, durationUs = 36_000_000, hasAudio = true)
    private val take = AssetRef("v", "Voice 1.m4a", MediaKind.Audio, durationUs = 2_000_000, hasAudio = true)

    private fun withMusicAndVoice(): Project {
        var p = TimelineOps.addMedia(Project(id = "p", name = "M", createdAt = 0, updatedAt = 0), listOf(video), id = ids)
        p = TimelineOps.addAudio(p, song, 0, AudioRole.Music, ids)
        p = TimelineOps.setVolume(p, TimelineOps.sounds(p).single().id, 0.8)
        return TimelineOps.addVoice(p, take, 4_000_000, ids) // voice 4..6 s
    }

    private fun near(expected: Double, actual: Double) = assertTrue(kotlin.math.abs(expected - actual) < 1e-6, "expected $expected, was $actual")

    @Test fun CC_AUDIO_10_musicStepsDownWhileAVoiceSpeaksAndBackAfter() {
        val p = withMusicAndVoice()
        val music = TimelineOps.sounds(p).first { it.role == AudioRole.Music }
        val low = 0.8 * Limits.DUCK_LEVEL
        near(0.8, SoundMix.gainAt(p, music, 1_000_000))
        near(0.8, SoundMix.gainAt(p, music, 4_000_000 - Limits.DUCK_RAMP_US))
        near((0.8 + low) / 2, SoundMix.gainAt(p, music, 4_000_000 - Limits.DUCK_RAMP_US / 2))
        near(low, SoundMix.gainAt(p, music, 5_000_000))
        near(0.8, SoundMix.gainAt(p, music, 6_000_000 + Limits.DUCK_RAMP_US))
        assertEquals(listOf(3_700_000L to 0.8, 4_000_000L to low, 6_000_000L to low, 6_300_000L to 0.8).let { listOf(0L to 0.8) + it + (10_000_000L to 0.8) },
            SoundMix.duckCurve(p, music), "the curve the export sends, in the music's own time")
    }

    @Test fun CC_AUDIO_10_switchedOffMutedVoicesAndTheVoiceItselfDoNotDuck() {
        var p = withMusicAndVoice()
        val music = TimelineOps.sounds(p).first { it.role == AudioRole.Music }
        val voice = TimelineOps.sounds(p).first { it.role == AudioRole.Voice }
        assertTrue(SoundMix.duckCurve(p, voice).isEmpty())
        val off = TimelineOps.setDuck(p, music.id, false)
        assertTrue(SoundMix.duckCurve(off, TimelineOps.sounds(off).first { it.id == music.id }).isEmpty())
        p = TimelineOps.setMuted(p, voice.id, true)
        assertTrue(SoundMix.duckCurve(p, TimelineOps.sounds(p).first { it.id == music.id }).isEmpty(), "a muted voice is not heard, so nothing steps down")
    }

    @Test fun CC_AUDIO_10_voicesCloseTogetherHoldTheMusicDown() {
        var p = withMusicAndVoice()
        p = TimelineOps.addVoice(p, take.copy(id = "v2"), 6_400_000, ids) // 0.4 s after the first ends
        val music = TimelineOps.sounds(p).first { it.role == AudioRole.Music }
        near(0.8 * Limits.DUCK_LEVEL, SoundMix.gainAt(p, music, 6_200_000))
        assertEquals(1, SoundMix.voiceSpans(p).size)
    }

    @Test fun CC_AUDIO_07_fadesShapeTheGainLikeTheBackend() {
        var p = withMusicAndVoice()
        val id = TimelineOps.sounds(p).first { it.role == AudioRole.Music }.id
        p = TimelineOps.setDuck(p, id, false)
        p = TimelineOps.setEffect(p, id, AudioFadeEffect(inUs = 1_000_000, outUs = 2_000_000))
        val m = TimelineOps.sounds(p).first { it.id == id }
        near(0.0, SoundMix.gainAt(p, m, 0))
        near(0.4, SoundMix.gainAt(p, m, 500_000))
        near(0.8, SoundMix.gainAt(p, m, 5_000_000))
        near(0.2, SoundMix.gainAt(p, m, 9_500_000))
        near(0.0, SoundMix.gainAt(p, TimelineOps.setMuted(p, id, true).let { q -> TimelineOps.sounds(q).first { it.id == id } }, 5_000_000))
    }
}
