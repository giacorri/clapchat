package app.clapchat.shared.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExportQualityTest {
    private val source = AssetRef("source", "4K", MediaKind.Video, 4_000_000, 2160, 3840)
    private val lower = AssetRef("lower", "HD", MediaKind.Video, 4_000_000, 1080, 1920)
    private val clip = Clip("clip", source.id, 0, 2_000_000)
    private fun project(vararg clips: Clip, assets: List<AssetRef> = listOf(source, lower)) = Project(
        id = "test", name = "Quality", createdAt = 0, updatedAt = 0,
        tracks = listOf(Track(Project.MAIN_TRACK_ID, TrackKind.Video, clips.toList())),
        assets = assets,
    )
    private fun holds(project: Project) = ExportQuality.supports4K(project)

    @Test fun CC_EXPORT_03_usesTimelineTimeAfterTrimmingAndSpeed() {
        val hd = clip.copy(id = "hd", assetId = lower.id)
        assertTrue(holds(project(clip, hd)))
        assertFalse(holds(project(clip.copy(speed = 2.0), hd)))
        assertTrue(holds(project(clip.copy(sourceInUs = 1_000_000), hd.copy(speed = 2.0))))
        assertFalse(holds(project()))
    }

    @Test fun CC_EXPORT_03_accountsForCropZoomAndTolerance() {
        assertTrue(holds(project(clip, assets = listOf(source.copy(width = 1944, height = 3456)))))
        assertFalse(holds(project(clip, assets = listOf(source.copy(width = 1943, height = 3456)))))
        assertFalse(holds(project(clip.copy(crop = Crop(left = 0.1, right = 0.9)))))
        assertFalse(holds(project(clip.copy(transform = Transform(scale = 1.25)))))
        assertFalse(holds(project(clip.copy(transform = Transform(scale = 0.5), assetId = lower.id))))
        assertFalse(holds(project(clip.copy(transform = Transform(x = 2.0)))))
    }

    @Test fun CC_EXPORT_03_respectsFitAndQuarterTurns() {
        val landscape = source.copy(width = 3840, height = 2160)
        assertFalse(holds(project(clip, assets = listOf(landscape))))
        assertTrue(holds(project(clip.copy(blurFill = 50), assets = listOf(landscape))))
        assertTrue(holds(project(clip.copy(transform = Transform(rotation = 90.0)), assets = listOf(landscape))))
        val narrow = source.copy(width = 1080, height = 3840)
        assertFalse(holds(project(clip.copy(blurFill = 50), assets = listOf(narrow))))
    }

    @Test fun CC_EXPORT_03_countsPhotosAndReadsTheActualDerivedFile() {
        assertTrue(holds(project(clip, assets = listOf(source.copy(kind = MediaKind.Image, durationUs = 0)))))
        val derived = lower.copy(origin = AssetOrigin(source.id, ToolKind.Stabilize))
        assertFalse(holds(project(clip.copy(assetId = derived.id), assets = listOf(source, derived))))
        assertFalse(holds(project(clip, assets = listOf(source.copy(width = 0)))))
        assertFalse(holds(project(clip, assets = emptyList())))
    }

    @Test fun CC_EXPORT_03_weightsAnimatedZoomByTime() {
        fun zoom(atUs: Long) = clip.copy(keyframes = listOf(
            KeyframeTrack(AnimatedProperty.Scale, listOf(Keyframe(0, 1.0, Easing.Linear), Keyframe(atUs, 2.0))),
        ))
        assertFalse(holds(project(zoom(400_000))))
        val zoomOut = clip.copy(keyframes = listOf(
            KeyframeTrack(AnimatedProperty.Scale, listOf(Keyframe(0, 2.0, Easing.Linear), Keyframe(400_000, 1.0))),
        ))
        assertTrue(holds(project(zoomOut)))
    }
}
