package app.clapchat.shared.model

import app.clapchat.shared.api.Addresses
import app.clapchat.shared.api.Caption
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolResult
import app.clapchat.shared.api.Pairing
import app.clapchat.shared.api.Reach
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FeaturesTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }
    private val a = AssetRef("a", "a.mp4", MediaKind.Video, durationUs = 6_000_000, width = 1920, height = 1080, hasAudio = true)
    private val b = AssetRef("b", "b.mp4", MediaKind.Video, durationUs = 4_000_000)
    private val still = AssetRef("s", "s.jpg", MediaKind.Image, durationUs = 0)

    private fun two() = TimelineOps.addMedia(Project(id = "p", name = "T", createdAt = 0, updatedAt = 0), listOf(a, b), id = ids)
    private fun first(p: Project) = TimelineOps.clips(p)[0]

    @Test fun CC_CANVAS_03_cropIsClampedAndFullCropIsRemoved() {
        var p = two()
        val id = first(p).id
        p = TimelineOps.updateClip(p, id) { it.copy(crop = Crop(0.9, -1.0, 0.2, 2.0)) }
        val c = assertNotNull(first(p).crop)
        assertTrue(c.right > c.left && c.left <= 0.95 && c.top == 0.0 && c.bottom == 1.0)
        p = TimelineOps.updateClip(p, id) { it.copy(crop = Crop()) }
        assertNull(first(p).crop)
    }

    @Test fun CC_CANVAS_04_rotateGoesRoundInQuarterTurns() {
        var p = two()
        val id = first(p).id
        repeat(5) { p = TimelineOps.rotateQuarter(p, id) }
        assertEquals(90.0, first(p).transform.rotation)
    }

    @Test fun CC_OVER_08_effectsReplaceTheirKindAndNeutralRemoves() {
        var p = two()
        val id = first(p).id
        p = TimelineOps.setEffect(p, id, ColorEffect(saturation = 1.5))
        p = TimelineOps.setEffect(p, id, ColorEffect(saturation = 9.0, temperature = -4.0))
        p = TimelineOps.setEffect(p, id, FilterEffect(FilterLook.Warm, 0.5))
        assertEquals(2, first(p).effects.size)
        assertEquals(ColorEffect(saturation = 2.0, temperature = -1.0), TimelineOps.effect<ColorEffect>(first(p)))
        p = TimelineOps.setEffect(p, id, ColorEffect())
        assertNull(TimelineOps.effect<ColorEffect>(first(p)))
        p = TimelineOps.setEffect(p, id, AudioFadeEffect(1_000_000, 99_000_000))
        assertEquals(AudioFadeEffect(1_000_000, TimelineOps.MAX_FADE_US), TimelineOps.effect<AudioFadeEffect>(first(p)))
    }

    @Test fun CC_OVER_07_filterLookAndOwnAdjustmentsCombine() {
        val look = Looks.combined(listOf(FilterEffect(FilterLook.Mono), ColorEffect(brightness = 1.2)))
        assertEquals(0.0, look.color.saturation)
        assertEquals(1.2, look.color.brightness)
        val half = Looks.scaled(FilterLook.Warm, 0.5)
        assertEquals(Looks.of(FilterLook.Warm).color.temperature / 2, half.color.temperature)
    }

    @Test fun CC_AI_09_keyframesInterpolateWithEasing() {
        var p = two()
        val id = first(p).id
        p = TimelineOps.setKeyframe(p, id, AnimatedProperty.Scale, 0, 1.0, Easing.Linear)
        p = TimelineOps.setKeyframe(p, id, AnimatedProperty.Scale, 2_000_000, 2.0, Easing.Linear)
        // A keyframe next to an existing one replaces it instead of stacking.
        p = TimelineOps.setKeyframe(p, id, AnimatedProperty.Scale, 2_050_000, 3.0, Easing.Linear)
        val ks = first(p).keyframes.single().keyframes
        assertEquals(2, ks.size)
        assertEquals(2.0, TimelineOps.valueAt(first(p).keyframes, AnimatedProperty.Scale, 1_025_000, 1.0), 1e-9)
        assertEquals(1.0, TimelineOps.valueAt(first(p).keyframes, AnimatedProperty.Scale, -5, 9.0))
        assertEquals(7.0, TimelineOps.valueAt(first(p).keyframes, AnimatedProperty.X, 0, 7.0))
        val t = TimelineOps.transformAt(first(p).transform, first(p).keyframes, 99_000_000)
        assertEquals(3.0, t.scale)
        p = TimelineOps.removeKeyframesAt(p, id, 0)
        assertEquals(1, first(p).keyframes.single().keyframes.size)
        p = TimelineOps.clearKeyframes(p, id)
        assertTrue(first(p).keyframes.isEmpty())
    }

    @Test fun CC_OVER_01_overlaysGetTheirOwnLayerAndStayInsideTheVideo() {
        var p = two()
        p = TimelineOps.addOverlay(p, b, 8_000_000, ids)
        p = TimelineOps.addOverlay(p, still, 0, ids)
        val o = TimelineOps.overlays(p)
        assertEquals(2, o.size)
        assertEquals(2, p.tracks.count { it.id.startsWith(TimelineOps.OVERLAY_TRACK_PREFIX) })
        // 10 s of video: an overlay starting at 8 s is cut to 2 s.
        assertEquals(2_000_000, o[0].durationUs)
        // Deleting the main clips shortens the video and the overlays follow.
        p = TimelineOps.delete(p, first(p).id)
        assertTrue(TimelineOps.overlays(p).all { it.startUs + it.durationUs <= 4_000_000 })
        p = TimelineOps.delete(p, TimelineOps.overlays(p)[0].id)
        assertEquals(1, p.tracks.count { it.id.startsWith(TimelineOps.OVERLAY_TRACK_PREFIX) })
        p = TimelineOps.duplicate(p, TimelineOps.overlays(p)[0].id, ids)
        assertEquals(2, TimelineOps.overlays(p).size)
    }

    @Test fun CC_EDIT_10_replaceMediaKeepsThePlaceAndCanBakeSpeed() {
        var p = two()
        val id = first(p).id
        p = TimelineOps.setSpeed(p, id, 2.0)
        val slow = AssetRef("slow", "a-slow.mp4", MediaKind.Video, 24_000_000, origin = AssetOrigin("a", ToolKind.SlowMotion, 0, 6_000_000, 4.0))
        p = TimelineOps.replaceClipMedia(p, id, slow, 0, 24_000_000, speed = 1.0)
        assertEquals("slow", first(p).assetId)
        assertEquals(24_000_000, first(p).durationUs)
        assertEquals(ToolKind.SlowMotion, TimelineOps.asset(p, "slow")?.origin?.tool)
    }

    @Test fun CC_EDIT_06_freezeSplitsAndInsertsAStill() {
        var p = two()
        p = TimelineOps.insertFreeze(p, 3_000_000, still, id = ids)
        val clips = TimelineOps.clips(p)
        assertEquals(listOf("a", "s", "a", "b"), clips.map { it.assetId })
        assertEquals(12_000_000, TimelineOps.totalDurationUs(p))
        // At the very start the still goes before the clip.
        p = TimelineOps.insertFreeze(two(), 0, still, id = ids)
        assertEquals(listOf("s", "a", "b"), TimelineOps.clips(p).map { it.assetId })
    }

    @Test fun CC_AUDIO_08_removingSilencesKeepsTheSpokenParts() {
        var p = two()
        val id = first(p).id
        p = TimelineOps.removeSourceRanges(p, id, listOf(SourceRange(1_000_000, 2_000_000), SourceRange(4_000_000, 4_050_000), SourceRange(5_950_000, 9_000_000)), ids)
        val clips = TimelineOps.clips(p)
        assertEquals(listOf(0L to 1_000_000L, 2_000_000L to 4_000_000L, 4_050_000L to 5_950_000L), clips.dropLast(1).map { it.sourceInUs to it.sourceOutUs })
        assertEquals(id, clips[0].id)
        // A range covering everything removes the clip.
        val fresh = two()
        p = TimelineOps.removeSourceRanges(fresh, first(fresh).id, listOf(SourceRange(0, 6_000_000)), ids)
        assertEquals(listOf("b"), TimelineOps.clips(p).map { it.assetId })
    }

    @Test fun CC_OVER_05_captionsLiveOnTheirOwnTrackAndRestyle() {
        var p = two()
        p = TimelineOps.addText(p, "Title", 0, ids)
        val caps = listOf(TextItem("c1", "ciao a tutti", 0, 1_000_000), TextItem("c2", "come va", 1_000_000, 800_000))
        p = TimelineOps.setCaptions(p, caps, CaptionPreset.Classic.style)
        assertEquals(listOf("Title"), TimelineOps.textItems(p).map { it.text })
        assertEquals(2, TimelineOps.captions(p).size)
        assertEquals(3, TimelineOps.allTexts(p).size)
        p = TimelineOps.styleCaptions(p, CaptionPreset.Bold.style)
        assertTrue(TimelineOps.captions(p).all { it.style.uppercase })
        assertEquals(TimelineOps.CAPTION_Y, TimelineOps.captions(p)[0].transform.y)
    }

    @Test fun schemaOneDocumentsStillRead() {
        val v1 = """{"schema":1,"id":"p","name":"Old","createdAt":0,"updatedAt":0,"tracks":[{"id":"main","kind":"video","items":[
            {"type":"clip","id":"c","assetId":"a","sourceInUs":0,"sourceOutUs":1000000,"effects":[{"type":"color","brightness":1.2}]}]}],
            "assets":[{"id":"a","name":"a.mp4","kind":"video","durationUs":1000000}]}"""
        val p = ProjectJson.decode(v1)
        assertEquals(Project.SCHEMA, p.schema)
        assertEquals(0, first(p).blurFill)
        assertEquals(1.2, TimelineOps.effect<ColorEffect>(first(p))?.brightness)
        assertEquals(p, ProjectJson.decode(ProjectJson.encode(p)))
    }

    @Test fun newFieldsRoundTrip() {
        var p = two()
        val id = first(p).id
        p = TimelineOps.updateClip(p, id) { it.copy(crop = Crop(0.1, 0.1, 0.9, 0.8), blurFill = 60) }
        p = TimelineOps.setEffect(p, id, FilterEffect(FilterLook.Film))
        p = TimelineOps.setEffect(p, id, AudioFadeEffect(500_000, 500_000))
        p = TimelineOps.addOverlay(p, still, 1_000_000, ids)
        p = TimelineOps.setCaptions(p, listOf(TextItem("c", "hi", 0, 500_000, words = listOf(Word("hi", 0, 400_000)))), CaptionPreset.Box.style)
        assertEquals(p, ProjectJson.decode(ProjectJson.encode(p)))
    }

    @Test fun pairingCarriesSeveralAddressesAndReadsOldCodes() {
        val p = Pairing(listOf("http://192.168.1.10:8790", "http://box.tailnet.ts.net:8790", "https://edit.example.org"), "t&k")
        assertEquals(p, Pairing.parse(p.toUri()))
        val old = assertNotNull(Pairing.parse("clapchat://pair?url=http%3A%2F%2F10.0.0.2%3A8790&token=abc"))
        assertEquals(listOf("http://10.0.0.2:8790"), old.serverUrls)
    }

    @Test fun homeAddressesAreRecognised() {
        assertEquals(Reach.Home, Addresses.reachOf("http://192.168.1.20:8790"))
        assertEquals(Reach.Home, Addresses.reachOf("http://172.20.0.1"))
        assertEquals(Reach.Home, Addresses.reachOf("http://nas.local:8790/x"))
        assertEquals(Reach.Remote, Addresses.reachOf("http://100.70.1.2:8790"))
        assertEquals(Reach.Remote, Addresses.reachOf("http://box.tailnet.ts.net:8790"))
        assertEquals(Reach.Remote, Addresses.reachOf("http://172.32.0.1"))
        assertEquals(listOf("http://v", "http://10.0.0.1", "http://w"), Addresses.ordered(listOf("http://w", "http://10.0.0.1", "http://v"), "http://v"))
    }

    @Test fun pickPrefersHomeButDoesNotWaitForADeadOne() = runTest {
        val home = "http://192.168.1.10:8790"; val vpn = "http://100.70.0.1:8790"; val public = "https://edit.example.org"
        // At home: the home address answers fast and wins even though the VPN answers too.
        assertEquals(home, Addresses.pick(listOf(vpn, home), null) { delay(if (it == home) 20 else 200); true })
        // Away: the home address hangs; the VPN wins once the home probe times out.
        val start = testScheduler.currentTime
        assertEquals(vpn, Addresses.pick(listOf(home, vpn, public), null, timeoutMs = 1_000) { url ->
            when (url) { home -> { delay(10_000); true }; vpn -> { delay(150); true }; else -> { delay(400); true } }
        })
        assertTrue(testScheduler.currentTime - start <= 1_000)
        // A failing home address does not wait for the timeout.
        val t0 = testScheduler.currentTime
        assertEquals(vpn, Addresses.pick(listOf(home, vpn), null) { url -> delay(50); url == vpn })
        assertTrue(testScheduler.currentTime - t0 < 100)
        // Last good is preferred over home.
        assertEquals(vpn, Addresses.pick(listOf(home, vpn), vpn) { true })
        assertNull(Addresses.pick(listOf(home, vpn), null) { false })
    }

    @Test fun CC_CANVAS_06_geometryCoversContainsAndCrops() {
        // A 1920x1080 source on a 1080x1920 frame.
        val cover = Geometry.place(1080.0, 1920.0, 1920.0, 1080.0, Transform(), null, contain = false)
        assertEquals(1920.0, cover.height, 1e-6); assertEquals(540.0, cover.centerX, 1e-6)
        val fit = Geometry.place(1080.0, 1920.0, 1920.0, 1080.0, Transform(), null, contain = true)
        assertEquals(1080.0, fit.width, 1e-6)
        // Right half cropped: the region (960x1080) covers the frame, the picture's centre moves left.
        val crop = Geometry.place(1080.0, 1920.0, 1920.0, 1080.0, Transform(), Crop(left = 0.5), contain = false)
        assertEquals(1920.0 / 1080 * 1080, crop.height, 1e-6)
        assertEquals(540.0 - 0.25 * crop.width, crop.centerX, 1e-6)
        val m = Geometry.colorMatrix(ColorEffect(saturation = 0.0))
        // Grey: every output channel takes the same mix of inputs.
        assertEquals(m[0], m[5], 1e-6f); assertEquals(m[1], m[6], 1e-6f)
    }

    @Test fun CC_EDIT_07_CC_OVER_05_CC_AI_05_toolResultsBecomeEdits() {
        val p = two()
        val clip = TimelineOps.clips(p).first()
        val copy = AssetRef("rev", "rev.mp4", MediaKind.Video, 4_000_000, 1920, 1080, true,
            origin = AssetOrigin(clip.assetId, ToolKind.Reverse, clip.sourceInUs, clip.sourceOutUs))
        val reversed = TimelineOps.applyTool(p, ToolRequest(ToolKind.Reverse, clipId = clip.id), ToolResult(asset = copy, sourceInUs = 0, sourceOutUs = 4_000_000))
        assertEquals("rev", TimelineOps.clips(reversed).first().assetId)
        assertTrue(reversed.assets.any { it.id == "rev" })

        val captioned = TimelineOps.applyTool(p, ToolRequest(ToolKind.Captions, captionPreset = CaptionPreset.Bold),
            ToolResult(captions = listOf(Caption("hello there", 500_000, 1_500_000))))
        val cap = TimelineOps.captions(captioned).single()
        assertEquals(CaptionPreset.Bold.style, cap.style)
        assertEquals(1_000_000, cap.durationUs)

        val reframed = TimelineOps.applyTool(p, ToolRequest(ToolKind.Reframe, clipId = clip.id),
            ToolResult(reframe = mapOf(clip.id to listOf(Keyframe(0, 0.3), Keyframe(1_000_000, 0.7))), reframeScale = 1.0))
        val kf = TimelineOps.clips(reframed).first().keyframes.single { it.property == AnimatedProperty.X }
        assertEquals(2, kf.keyframes.size)
        // Reframed again for a square frame: the old sideways path goes, or the frame's edges would show.
        val tall = TimelineOps.applyTool(reframed, ToolRequest(ToolKind.Reframe, clipIds = listOf(clip.id)), ToolResult(reframeY = mapOf(clip.id to listOf(Keyframe(0, 0.4)))))
        assertEquals(listOf(AnimatedProperty.Y), TimelineOps.clips(tall).first().keyframes.map { it.property })

        // An empty result changes nothing.
        assertEquals(p, TimelineOps.applyTool(p, ToolRequest(ToolKind.CutSilences), ToolResult()))
    }

    @Test fun CC_AUDIO_08_cuttingSilencesMovesCaptionsWithTheWords() {
        val p = two()
        val clip = TimelineOps.clips(p).first()
        val captioned = TimelineOps.applyTool(p, ToolRequest(ToolKind.Captions), ToolResult(captions = listOf(
            Caption("before", clip.sourceInUs + 200_000, clip.sourceInUs + 800_000),
            Caption("inside", clip.sourceInUs + 1_200_000, clip.sourceInUs + 1_700_000),
            Caption("after", clip.sourceInUs + 2_500_000, clip.sourceInUs + 3_000_000),
        )))
        val cut = TimelineOps.removeSourceRanges(captioned, clip.id, listOf(SourceRange(clip.sourceInUs + 1_000_000, clip.sourceInUs + 2_000_000)))
        val caps = TimelineOps.captions(cut)
        assertEquals(listOf("before", "after"), caps.map { it.text })
        assertEquals(200_000, caps[0].startUs)
        assertEquals(1_500_000, caps[1].startUs)
    }

    @Test fun undoKeepsTheServerRevision() {
        val h = History()
        val a = two().copy(revision = 3)
        h.record(a)
        val b = TimelineOps.split(a, 1_000_000).copy(revision = 4)
        val back = h.undo(b)!!
        assertEquals(4, back.revision)
        assertEquals(TimelineOps.clips(a).size, TimelineOps.clips(back).size)
        assertEquals(5, h.redo(back.copy(revision = 5))!!.revision)
    }

    @Test fun CC_EDIT_06_freezeKeepsTheAnimatedFraming() {
        val p = two()
        val clip = TimelineOps.clips(p).first()
        val moving = TimelineOps.setKeyframes(p, clip.id, AnimatedProperty.X, listOf(Keyframe(0, 0.2), Keyframe(2_000_000, 0.8)))
        val still = AssetRef("still", "still.jpg", MediaKind.Image, 0, 1920, 1080)
        val frozen = TimelineOps.insertFreeze(moving, 1_000_000, still)
        val f = TimelineOps.clips(frozen).single { it.assetId == "still" }
        assertEquals(0.5, f.transform.x, 1e-6)
    }
}
