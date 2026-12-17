package app.clapchat.server

import app.clapchat.server.backend.OccMapping
import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.model.AudioFadeEffect
import app.clapchat.shared.model.ColorEffect
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.Easing
import app.clapchat.shared.model.FilterEffect
import app.clapchat.shared.model.FilterLook
import app.clapchat.shared.model.Keyframe
import app.clapchat.shared.model.KeyframeTrack
import app.clapchat.shared.model.TextFonts
import app.clapchat.shared.model.TextMetrics
import app.clapchat.shared.model.TextStyle
import app.clapchat.shared.model.Transform
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OccMappingTest {
    // A vertical 1080x1920 canvas at 30 fps; sources are 1920x1080 unless said otherwise.
    private val m = OccMapping(1080, 1920, 30)
    private val wide = OccMapping.Source(1920, 1080)
    private val eps = 1e-6

    @Test fun mainClipCoversTheCanvasFromTheContainedSize() {
        val p = m.place(Transform(), null, wide)
        // Contained it is 1080 wide; covering 1920 high needs 1920/607.5 = 3.16x that.
        assertEquals((1920.0 / 1080) / (1080.0 / 1920), p.scale, eps)
        assertEquals(0.0, p.x, eps); assertEquals(0.0, p.y, eps)
    }

    @Test fun CC_OVER_01_overlaysAreContainedThenScaled() {
        val p = m.place(Transform(x = 0.7, y = 0.25, scale = 0.4), null, wide, contain = true)
        assertEquals(0.4, p.scale, eps)
        assertEquals(20.0, p.x, eps); assertEquals(-25.0, p.y, eps)
    }

    @Test fun CC_CANVAS_03_cropZoomsTheRegionToFillAndCentresIt() {
        // Right half of a wide source: 960x1080, to cover 1080x1920 it must be 1920/1080 = 1.778x.
        val p = m.place(Transform(), Crop(left = 0.5), wide)
        val total = 1920.0 / 1080
        assertEquals(total / (1080.0 / 1920), p.scale, eps)
        // The region's centre (0.75 of the source) moves to the canvas centre: left by 0.25 * 1920 * total px.
        assertEquals(-0.25 * 1920 * total / 1080 * 100, p.x, eps)
        assertEquals(0.0, p.y, eps)
    }

    @Test fun CC_CANVAS_04_quarterTurnCoversWithSwappedSides() {
        val p = m.place(Transform(rotation = 90.0), null, wide)
        // Turned, the 1920 side is vertical: 1920/1920 = 1x covers the height and 1080/1080 the width.
        assertEquals(1.0 / (1080.0 / 1920), p.scale, eps)
        assertEquals(90.0, p.rotation)
    }

    @Test fun CC_AI_09_keyframesAreSampledWithTheCropApplied() {
        val out = buildJsonObject {
            m.visual(this, Transform(), Crop(left = 0.5), listOf(KeyframeTrack(AnimatedProperty.Scale, listOf(Keyframe(0, 1.0), Keyframe(1_000_000, 2.0)))),
                wide, 2_000_000, 1.0, emptyList())
        }
        val k = out["keyframes"]!!.jsonObject
        val scale = k["scale"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(0, 30), scale.map { it["frame"]!!.jsonPrimitive.double.toInt() })
        assertEquals(2.0, scale[1]["value"]!!.jsonPrimitive.double / scale[0]["value"]!!.jsonPrimitive.double, 1e-3)
        // x follows the scale so the crop stays centred.
        val x = k["x"]!!.jsonArray.map { it.jsonObject["value"]!!.jsonPrimitive.double }
        assertEquals(2.0, x[1] / x[0], 1e-3)
    }

    @Test fun CC_AI_09_rotationAndEasingReachTheRenderer() {
        val keys = listOf(
            KeyframeTrack(AnimatedProperty.Rotation, listOf(Keyframe(0, 0.0, Easing.EaseIn), Keyframe(1_000_000, 90.0))),
            KeyframeTrack(AnimatedProperty.Opacity, listOf(Keyframe(0, 1.0, Easing.EaseOut), Keyframe(1_000_000, 0.25))),
        )
        val k = buildJsonObject { m.visual(this, Transform(), null, keys, wide, 2_000_000, 1.0, emptyList(), contain = true) }["keyframes"]!!.jsonObject
        val rot = k["rotation"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(0.0, 90.0), rot.map { it["value"]!!.jsonPrimitive.double })
        assertEquals("easeIn", rot[0]["easing"]!!.jsonPrimitive.content)
        assertEquals("easeOut", k["opacity"]!!.jsonArray[0].jsonObject["easing"]!!.jsonPrimitive.content)
    }

    @Test fun CC_AI_09_textKeyframesAreSentRelativeToItsFontSize() {
        val keys = listOf(
            KeyframeTrack(AnimatedProperty.Scale, listOf(Keyframe(0, 2.0, Easing.EaseInOut), Keyframe(1_000_000, 4.0))),
            KeyframeTrack(AnimatedProperty.X, listOf(Keyframe(0, 0.5), Keyframe(1_000_000, 0.75))),
            KeyframeTrack(AnimatedProperty.Rotation, listOf(Keyframe(500_000, 30.0))),
        )
        val k = buildJsonObject { m.textKeyframes(this, Transform(scale = 2.0), keys) }["keyframes"]!!.jsonObject
        assertEquals(listOf(1.0, 2.0), k["scale"]!!.jsonArray.map { it.jsonObject["value"]!!.jsonPrimitive.double }, "the base scale is in the font size")
        assertEquals("easeInOut", k["scale"]!!.jsonArray[0].jsonObject["easing"]!!.jsonPrimitive.content)
        assertEquals(listOf(0.0, 25.0), k["x"]!!.jsonArray.map { it.jsonObject["value"]!!.jsonPrimitive.double })
        assertEquals(15, k["rotation"]!!.jsonArray[0].jsonObject["frame"]!!.jsonPrimitive.double.toInt())
        assertTrue(buildJsonObject { m.textKeyframes(this, Transform(), emptyList()) }.isEmpty())
    }

    @Test fun CC_AUDIO_07_audioFadeBecomesVolumeKeyframes() {
        val keys = m.volumeKeyframes(emptyList(), 0.8, listOf(AudioFadeEffect(1_000_000, 500_000)), 4_000_000)
        assertEquals(listOf(0L to 0.0, 1_000_000L to 0.8, 3_500_000L to 0.8, 4_000_000L to 0.0), keys)
        // Fades longer than half the clip are shortened to meet in the middle.
        assertEquals(1_000_000L to 0.8, m.volumeKeyframes(emptyList(), 0.8, listOf(AudioFadeEffect(5_000_000, 0)), 2_000_000)[1])
    }

    @Test fun CC_OVER_07_CC_OVER_08_coloursAndLooks() {
        var looks: List<String> = emptyList()
        val out = buildJsonObject { looks = m.colour(this, listOf(FilterEffect(FilterLook.Vintage), ColorEffect(temperature = 0.1))) }
        val f = out["filters"]!!.jsonObject
        assertTrue(f["saturate"]!!.jsonPrimitive.double < 1.0)
        assertEquals(listOf("builtin:look-warm", "builtin:fx-sepia", "builtin:fx-vignette"), looks)
        val plain = buildJsonObject { m.colour(this, emptyList()) }
        assertTrue("filters" !in plain)
    }

    @Test fun CC_OVER_03_aTextsFontGoesToTheExportAndAnUnknownOneFallsBack() {
        fun font(f: String?) = buildJsonObject { m.textProps(this, TextStyle(fontFamily = f), 1.0) }["fontFamily"]!!.jsonPrimitive.content
        assertEquals("Bangers", font("Bangers"))
        assertEquals("Playfair Display", font("playfair display"))
        assertEquals(TextFonts.DEFAULT, font("Wingdings"))
        assertEquals(TextFonts.DEFAULT, font(null))
    }

    @Test fun CC_OVER_03_outlineAndShadowScaleWithTheFont() {
        // 0.05 of 1920 = 96 px letters, doubled by the pinch.
        val out = buildJsonObject { m.textProps(this, TextStyle(size = 0.05, outline = "#FF0000"), 2.0) }
        val shadows = out["textShadow"]!!.jsonPrimitive.content.split(", ")
        assertEquals(16 + 8 + 1, shadows.size, "two outline rings and the soft shadow")
        assertEquals("${Math.round(192 * TextMetrics.OUTLINE * 1000) / 1000.0}px 0.0px 0 rgba(255,0,0,1.0)", shadows.first())
        assertTrue(shadows.last().startsWith("0 ${Math.round(192 * TextMetrics.SHADOW_Y * 1000) / 1000.0}px"), shadows.last())
        assertEquals(false, out["bgEnabled"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test fun CC_OVER_03_theBoxIsDrawnByTheTextItselfAroundItsLetters() {
        val out = buildJsonObject { m.textProps(this, TextStyle(size = 0.05, background = "#00000080"), 1.0) }
        assertEquals(true, out["bgEnabled"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("rgba(0,0,0,0.502)", out["bgColor"]!!.jsonPrimitive.content)
        assertEquals(96 * TextMetrics.BOX_PAD_X, out["bgPaddingX"]!!.jsonPrimitive.double, 1e-3)
        assertEquals("none", out["bgShadow"]!!.jsonPrimitive.content)
        assertEquals("", out["textShadow"]!!.jsonPrimitive.content, "no soft shadow inside a box")
    }
}
