package app.clapchat.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeyframesTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }
    private val photo = AssetRef("s", "s.jpg", MediaKind.Image, durationUs = 0, width = 1600, height = 1200)
    private val video = AssetRef("a", "a.mp4", MediaKind.Video, durationUs = 6_000_000, width = 1920, height = 1080)

    private fun project() = TimelineOps.addMedia(Project(id = "p", name = "K", createdAt = 0, updatedAt = 0), listOf(video, photo), id = ids)
    private fun clip(p: Project, i: Int = 0) = TimelineOps.clips(p)[i]

    @Test fun CC_AI_09_curvesMatchTheExportRenderersCssTimings() {
        // Reference values of CSS cubic-bezier curves at x = 0.25 / 0.5 / 0.75.
        val inOut = KeyframeCurves.ease(0.5, Easing.EaseInOut)
        assertEquals(0.5, inOut, 1e-6)
        assertEquals(0.129, KeyframeCurves.ease(0.25, Easing.EaseInOut), 2e-3)
        assertEquals(0.315, KeyframeCurves.ease(0.5, Easing.EaseIn), 2e-3)
        assertEquals(0.685, KeyframeCurves.ease(0.5, Easing.EaseOut), 2e-3)
        assertEquals(0.75, KeyframeCurves.ease(0.75, Easing.Linear))
        for (e in KeyframeCurves.ALL) {
            assertEquals(0.0, KeyframeCurves.ease(0.0, e), 1e-6); assertEquals(1.0, KeyframeCurves.ease(1.0, e), 1e-6)
            var last = 0.0
            for (i in 1..100) { val v = KeyframeCurves.ease(i / 100.0, e); assertTrue(v >= last - 1e-9, "$e rises"); last = v }
        }
    }

    @Test fun CC_AI_09_theDiamondKeysTheWholeLookAndTogglesOff() {
        var p = project()
        val id = clip(p).id
        p = TimelineOps.setTransform(p, id) { it.copy(scale = 1.4, rotation = 15.0, opacity = 0.8) }
        p = TimelineOps.toggleKeyframe(p, id, 1_000_000)
        val keys = clip(p).keyframes
        assertEquals(TimelineOps.KEYED.toSet(), keys.map { it.property }.toSet())
        assertEquals(listOf(1_000_000L), TimelineOps.keyframeTimes(keys))
        assertEquals(15.0, TimelineOps.valueAt(keys, AnimatedProperty.Rotation, 1_000_000, 0.0))
        // A tap a little off the diamond still finds it and takes it away.
        p = TimelineOps.toggleKeyframe(p, id, 1_050_000)
        assertTrue(clip(p).keyframes.isEmpty())
    }

    @Test fun CC_AI_09_prevAndNextJumpBetweenDiamonds() {
        var p = project()
        val id = clip(p).id
        listOf(0L, 2_000_000L, 4_000_000L).forEach { p = TimelineOps.toggleKeyframe(p, id, it) }
        val keys = clip(p).keyframes
        assertEquals(2_000_000L, TimelineOps.neighbourKeyframe(keys, 0, forward = true))
        assertEquals(4_000_000L, TimelineOps.neighbourKeyframe(keys, 2_000_000, forward = true))
        assertEquals(2_000_000L, TimelineOps.neighbourKeyframe(keys, 3_000_000, forward = false))
        assertNull(TimelineOps.neighbourKeyframe(keys, 4_000_000, forward = true))
        assertNull(TimelineOps.neighbourKeyframe(keys, 30_000, forward = false), "a diamond under the playhead is not 'before' it")
        assertEquals(2_000_000L, TimelineOps.keyframeNear(keys, 2_060_000))
    }

    @Test fun CC_AI_09_aGestureBetweenTwoDiamondsAddsOneAndOnADiamondChangesIt() {
        var p = project()
        val id = clip(p).id
        p = TimelineOps.toggleKeyframe(p, id, 0)
        p = TimelineOps.toggleKeyframe(p, id, 4_000_000)
        p = TimelineOps.transformAt(p, id, 2_000_000) { it.copy(scale = 2.0, rotation = 45.0) }
        assertEquals(listOf(0L, 2_000_000L, 4_000_000L), TimelineOps.keyframeTimes(clip(p).keyframes))
        p = TimelineOps.transformAt(p, id, 4_030_000) { it.copy(x = 0.2) }
        val c = clip(p)
        assertEquals(3, TimelineOps.keyframeTimes(c.keyframes).size, "on a diamond it changes, no new one")
        assertEquals(0.2, TimelineOps.transformAt(c.transform, c.keyframes, 4_000_000).x, 1e-9)
        assertEquals(45.0, TimelineOps.transformAt(c.transform, c.keyframes, 2_000_000).rotation, 1e-9)
        // Without diamonds a gesture moves the clip itself.
        val fresh = project()
        val plain = TimelineOps.transformAt(fresh, clip(fresh).id, 1_000_000) { it.copy(rotation = 10.0) }
        assertEquals(10.0, clip(plain).transform.rotation); assertTrue(clip(plain).keyframes.isEmpty())
    }

    @Test fun CC_AI_09_easingIsChosenPerDiamondAndCopiedValuesPaste() {
        var p = project()
        val id = clip(p).id
        p = TimelineOps.toggleKeyframe(p, id, 0, Easing.Linear)
        p = TimelineOps.transformAt(p, id, 2_000_000) { it.copy(scale = 3.0) }
        p = TimelineOps.setEasingAt(p, id, 20_000, Easing.EaseIn)
        val c = clip(p)
        assertEquals(Easing.EaseIn, TimelineOps.easingAt(c.keyframes, 0))
        assertEquals(1.0 + 2.0 * KeyframeCurves.ease(0.5, Easing.EaseIn), TimelineOps.valueAt(c.keyframes, AnimatedProperty.Scale, 1_000_000, 1.0), 1e-9)
        val copied = TimelineOps.valuesAt(c.transform, c.keyframes, 2_000_000)
        p = TimelineOps.pasteKeyframe(p, id, 4_000_000, copied)
        assertEquals(3.0, TimelineOps.valueAt(clip(p).keyframes, AnimatedProperty.Scale, 4_000_000, 1.0), 1e-9)
    }

    @Test fun CC_AI_09_slowZoomOnAPhotoIsTwoDiamondsAtItsEnds() {
        var p = project()
        val still = clip(p, 1)
        p = TimelineOps.slowZoom(p, still.id)
        val c = clip(p, 1)
        assertEquals(listOf(0L, c.durationUs), TimelineOps.keyframeTimes(c.keyframes))
        assertEquals(1.0, TimelineOps.transformAt(c.transform, c.keyframes, 0).scale, 1e-9)
        assertEquals(TimelineOps.SLOW_ZOOM, TimelineOps.transformAt(c.transform, c.keyframes, c.durationUs).scale, 1e-9)
        assertEquals(1.0 + (TimelineOps.SLOW_ZOOM - 1) / 2, TimelineOps.transformAt(c.transform, c.keyframes, c.durationUs / 2).scale, 1e-3, "a steady pace")
        assertEquals(clip(p).durationUs to c.durationUs, TimelineOps.span(p, still.id), "the photo starts where the video ends")
    }
}
