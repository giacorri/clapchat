package app.clapchat.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrossfadesTest {
    private fun project(vararg clips: Clip, lengthUs: Long = 3_000_000, kind: MediaKind = MediaKind.Video) = Project(
        id = "p", name = "P", createdAt = 0, updatedAt = 0,
        assets = listOf(AssetRef("a", "a", kind, lengthUs, 1080, 1440)),
        tracks = listOf(Track(Project.MAIN_TRACK_ID, TrackKind.Video, clips.toList())),
    )
    private fun clip(id: String, from: Long, to: Long, fadeUs: Long = 0, speed: Double = 1.0) = Clip(id, "a", from, to, speed = speed,
        transitionOut = if (fadeUs > 0) Transition(TransitionKind.Crossfade, fadeUs) else null)
    private fun span(p: Project) = Crossfades.windows(p).single().let { Triple(it.startUs, it.cutUs, it.endUs) }

    @Test fun CC_OVER_10_theWindowSitsOnTheCutAndMovesOrShrinksToTheFootageThereIs() {
        val roomy = clip("b", 1_000_000, 2_000_000)
        assertEquals(Triple(800_000L, 1_000_000L, 1_200_000L), span(project(clip("a", 0, 1_000_000, 400_000), roomy)))
        assertEquals(Triple(600_000L, 1_000_000L, 1_000_000L), span(project(clip("a", 2_000_000, 3_000_000, 400_000), roomy)))
        assertEquals(Triple(1_000_000L, 1_000_000L, 1_400_000L), span(project(clip("a", 0, 1_000_000, 400_000), clip("b", 0, 1_000_000))))
        assertEquals(Triple(950_000L, 1_000_000L, 1_050_000L), span(project(clip("a", 1_950_000, 2_950_000, 400_000), clip("b", 50_000, 1_050_000))))
        assertTrue(Crossfades.windows(project(clip("a", 0, 3_000_000, 400_000), clip("b", 0, 3_000_000))).isEmpty())
    }

    @Test fun CC_OVER_10_footageCountsAtTheClipsSpeedAndAPhotoNeverRunsOut() {
        // 0.2 s of film left at 2x is 0.1 s of timeline.
        assertEquals(Triple(1_000_000L, 1_000_000L, 1_100_000L), span(project(clip("a", 800_000, 2_800_000, 400_000, speed = 2.0), clip("b", 0, 1_000_000))))
        assertEquals(Triple(800_000L, 1_000_000L, 1_200_000L), span(project(clip("a", 0, 1_000_000, 400_000), clip("b", 0, 1_000_000), lengthUs = 0, kind = MediaKind.Image)))
    }

    @Test fun CC_OVER_10_CC_EDIT_05_beyondItsEndsAClipWithACurveGoesOnAtTheSpeedItHasThere() {
        val curve = SpeedCurve(listOf(SpeedPoint(800_000, 0.5), SpeedPoint(2_800_000, 2.0)))
        val curved = clip("a", 800_000, 2_800_000).copy(speedCurve = curve)
        val p = project(curved)
        assertEquals(1_600_000L to 100_000L, Crossfades.room(p, curved))
        assertEquals(750_000L, Crossfades.lead(curved, 100_000))
        assertEquals(3_000_000L, Crossfades.runOn(curved, 100_000))
    }

    @Test fun CC_OVER_10_theMixGoesFromOneClipToTheOther() {
        val p = project(clip("a", 0, 1_000_000, 400_000), clip("b", 1_000_000, 2_000_000))
        assertNull(Crossfades.at(p, 799_999)); assertNull(Crossfades.at(p, 1_200_000))
        assertEquals(listOf(0.0, 0.5, 0.75), listOf(800_000L, 1_000_000L, 1_100_000L).map { Crossfades.at(p, it)!!.mix(it) })
    }
}
