package app.clapchat.shared.model

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StickersFxTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }
    private val video = AssetRef("a", "a.mp4", MediaKind.Video, durationUs = 4_000_000, width = 1920, height = 1080, hasAudio = true)
    private val star = AssetRef("stk-star", "Star.png", MediaKind.Image, durationUs = 0, width = 512, height = 490)

    private fun project() =
        TimelineOps.addMedia(Project(id = "p", name = "S", createdAt = 0, updatedAt = 0), listOf(video, video.copy(id = "b")), id = ids)

    private fun near(a: Double, b: Double, eps: Double = 1e-6) = assertTrue(abs(a - b) < eps, "$a != $b")

    @Test fun CC_OVER_02_aStickerLandsAtThePlayheadOnTopAndStaysInsideTheVideo() {
        var p = TimelineOps.addText(project(), "Hi", 0, ids)
        p = TimelineOps.addSticker(p, star, 6_500_000, stickerId = "star", name = "Star", id = ids)
        val s = TimelineOps.stickers(p).single()
        assertEquals(6_500_000L, s.startUs)
        assertEquals(1_500_000L, s.durationUs, "cut to the end of the video")
        assertEquals(TimelineOps.STICKER_TRACK_ID, p.tracks.last().id, "drawn above the texts")
        assertTrue(p.assets.any { it.id == "stk-star" }, "the picture is part of the project")

        p = TimelineOps.placeLayer(p, s.id, 7_800_000, 5_000_000)
        val moved = TimelineOps.stickers(p).single()
        assertEquals(7_800_000L to 200_000L, moved.startUs to moved.durationUs)

        p = TimelineOps.setTransform(p, s.id) { it.copy(scale = 40.0, rotation = 270.0, x = 9.0) }
        val t = TimelineOps.stickers(p).single().transform
        assertEquals(5.0, t.scale); assertEquals(-90.0, t.rotation); assertEquals(1.5, t.x)

        p = TimelineOps.duplicate(p, s.id, ids)
        assertEquals(2, TimelineOps.stickers(p).size)
        TimelineOps.stickers(p).forEach { p = TimelineOps.delete(p, it.id) }
        assertTrue(p.tracks.none { it.id == TimelineOps.STICKER_TRACK_ID }, "an empty sticker row goes")
        assertTrue(TimelineOps.addSticker(project(), video, 0, id = ids).tracks.none { it.id == TimelineOps.STICKER_TRACK_ID }, "only stills")
    }

    @Test fun CC_OVER_02_stickerKeyframesAndMotionsAreTheSameNumbersForPreviewAndExport() {
        var p = TimelineOps.addSticker(project(), star, 1_000_000, id = ids)
        val id = TimelineOps.stickers(p).single().id
        p = TimelineOps.toggleKeyframe(p, id, 0)
        p = TimelineOps.transformAt(p, id, 2_000_000) { it.copy(x = 0.8) }
        p = TimelineOps.updateSticker(p, id) { it.copy(motionIn = StickerMotion.Pop, motionOut = StickerMotion.Slide) }
        val s = TimelineOps.stickers(p).single()

        // Fully there between the motions: its own keyframes.
        near(StickerMotions.at(s, 1_000_000).x, TimelineOps.transformAt(s.transform, s.keyframes, 1_000_000).x)
        // A pop starts small and transparent and overshoots before settling.
        assertEquals(0.0, StickerMotions.at(s, 0).opacity)
        near(StickerMotions.at(s, 0).scale, 0.35 * 0.3)
        assertTrue(StickerMotions.at(s, 250_000).scale > 0.35, "it grows past its size")
        near(StickerMotions.at(s, 400_000).scale, 0.35)
        // The slide leaves to the right.
        assertTrue(StickerMotions.at(s, 2_950_000).x > StickerMotions.at(s, 2_600_000).x)

        // The keyframes the export gets pass through the same look at every sample, and straight lines between
        // samples stay within a hair of the curve.
        val keys = StickerMotions.keyframes(s)
        for (at in listOf(0L, 133_333L, 400_000L, 1_000_000L, 2_000_000L, 2_700_000L, 3_000_000L)) {
            val a = StickerMotions.at(s, at); val b = TimelineOps.transformAt(s.transform, keys, at)
            near(a.x, b.x, 0.01); near(a.scale, b.scale, 0.01); near(a.opacity, b.opacity, 0.02)
        }
        assertEquals(s.keyframes, StickerMotions.keyframes(s.copy(motionIn = StickerMotion.None, motionOut = StickerMotion.None)))
    }

    @Test fun CC_OVER_02_CC_OVER_06_stickersAndEffectsRoundTripTheDocument() {
        var p = TimelineOps.addSticker(project(), star, 0, stickerId = "star", name = "Star", id = ids)
        p = TimelineOps.updateSticker(p, TimelineOps.stickers(p).single().id) { it.copy(motionIn = StickerMotion.Fade) }
        p = TimelineOps.addFx(p, VideoFx.Glitch, 1_000_000, id = ids)
        val text = ProjectJson.encode(p)
        assertTrue("\"type\":\"sticker\"" in text && "\"type\":\"fx\"" in text && "\"kind\":\"glitch\"" in text)
        assertEquals(p, ProjectJson.decode(text))
        assertEquals(Project.SCHEMA, ProjectJson.decode(text).schema)
    }

    @Test fun CC_OVER_06_anEffectSitsOnItsOwnRowAndTakesTheLastIntensity() {
        var p = TimelineOps.addFx(project(), VideoFx.Shake, 7_500_000, id = ids)
        val shake = TimelineOps.fxItems(p).single()
        assertEquals(7_500_000L to 500_000L, shake.startUs to shake.durationUs, "cut to the video")
        assertEquals(VideoFxLook.DEFAULT_INTENSITY, shake.intensity)
        p = TimelineOps.updateFx(p, shake.id) { it.copy(intensity = 3.0) }
        p = TimelineOps.addFx(p, VideoFx.Flash, 0, id = ids)
        val flash = TimelineOps.fxItems(p).last()
        assertEquals(1.0, flash.intensity, "a new effect takes the last look")
        assertEquals(VideoFxLook.FLASH_DEFAULT_US, flash.durationUs)
        p = TimelineOps.addSticker(p, star, 0, id = ids)
        val order = p.tracks.map { it.id }
        assertTrue(order.indexOf(TimelineOps.FX_TRACK_ID) < order.indexOf(TimelineOps.STICKER_TRACK_ID), "stickers draw over the effects")
    }

    @Test fun CC_OVER_06_theExportCutsTheVideoWhereEffectsStartAndEachPieceHasItsClock() {
        var p = project()
        val first = TimelineOps.clips(p)[0]
        p = TimelineOps.setEffect(p, first.id, FadeEffect(inUs = 500_000, outUs = 500_000))
        p = TimelineOps.setTransition(p, first.id, TransitionKind.Crossfade)
        p = TimelineOps.addFx(p, VideoFx.Glitch, 1_000_000, 2_000_000, ids)
        p = TimelineOps.addFx(p, VideoFx.Flash, 2_000_000, id = ids)

        assertEquals(listOf(1_000_000L, 3_000_000L), VideoFxLook.cuts(p), "a flash is drawn on top and cuts nothing")
        val pieces = VideoFxLook.pieces(p)
        assertEquals(listOf(0L, 1_000_000L, 3_000_000L, 4_000_000L), pieces.map { it.startUs })
        assertEquals(listOf(0, 1, 0, 0), pieces.map { it.fx.count { f -> f.kind == VideoFx.Glitch } })
        val (a, b, c) = pieces
        assertEquals(listOf(0L to 1_000_000L, 1_000_000L to 3_000_000L, 3_000_000L to 4_000_000L),
            listOf(a, b, c).map { it.clip.sourceInUs to it.clip.sourceOutUs })
        assertEquals(listOf<Effect>(FadeEffect(inUs = 500_000)), a.clip.effects, "the fade in stays at the clip's start")
        assertEquals(listOf<Effect>(FadeEffect(outUs = 500_000)), c.clip.effects, "and the fade out at its end")
        assertNull(b.clip.transitionOut)
        assertEquals(TransitionKind.Crossfade, c.clip.transitionOut?.kind, "the transition leaves from the last piece")

        assertEquals(500_000L, VideoFxLook.timeUs(p, 1_500_000), "the glitch's clock starts where it starts")
        assertEquals(200_000L, VideoFxLook.timeUs(p, 4_200_000), "a new clip starts a new piece")
        assertEquals(TimelineOps.clips(p).size, VideoFxLook.pieces(TimelineOps.delete(p, TimelineOps.fxItems(p).first().id)).size)
    }

    @Test fun CC_OVER_06_aCutThroughACurvedKeyframeKeepsTheCurve() {
        val keys = listOf(KeyframeTrack(AnimatedProperty.Scale, listOf(Keyframe(0, 1.0, Easing.EaseInOut), Keyframe(2_000_000, 2.0, Easing.Linear))))
        val second = VideoFxLook.sliceKeyframes(keys, 1_000_000, 1_000_000)
        for (at in listOf(0L, 300_000L, 650_000L, 1_000_000L)) {
            near(TimelineOps.valueAt(second, AnimatedProperty.Scale, at, 0.0), TimelineOps.valueAt(keys, AnimatedProperty.Scale, 1_000_000 + at, 0.0), 0.01)
        }
        val linear = listOf(KeyframeTrack(AnimatedProperty.X, listOf(Keyframe(0, 0.2), Keyframe(2_000_000, 0.8))))
        assertEquals(listOf(0L, 1_000_000L), VideoFxLook.sliceKeyframes(linear, 1_000_000, 1_000_000).single().keyframes.map { it.atUs }, "straight lines need only their ends")
    }

    @Test fun CC_OVER_06_pulseAndFlashFollowTheirBeat() {
        val pulse = VideoFxItem("z", VideoFx.ZoomPulse, 0, 1_800_000, intensity = 1.0)
        assertEquals(1.0, VideoFxLook.zoom(pulse, 0))
        near(VideoFxLook.zoom(pulse, VideoFxLook.PULSE_US / 4), 1.3, 1e-3)
        near(VideoFxLook.zoom(pulse, VideoFxLook.PULSE_US + VideoFxLook.PULSE_US / 4), 1.3, 1e-3)
        val flash = VideoFxItem("f", VideoFx.Flash, 0, 600_000, intensity = 0.0)
        assertEquals(0.0, VideoFxLook.flash(flash, 0))
        near(VideoFxLook.flash(flash, 90_000), 0.5)
        assertEquals(0.0, VideoFxLook.flash(flash, 600_000))
        assertTrue(VideoFxLook.ALL.all { k -> (k == VideoFx.ZoomPulse || k == VideoFx.Flash) != VideoFxLook.passes(k, 0.5).isNotEmpty() },
            "every effect is either a shader or drawn by the app and the export alike")
    }
}
