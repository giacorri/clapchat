package app.clapchat.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextLookTest {
    private fun video(): Project {
        val a = AssetRef("a", "a.mp4", MediaKind.Video, 10_000_000, 1080, 1920)
        return TimelineOps.addMedia(Project(id = "p", name = "p", createdAt = 0, updatedAt = 0), listOf(a)) { "clip" }
    }

    private fun withText(p: Project = video(), id: String = "t"): Pair<Project, String> = TimelineOps.addText(p, "Hi", 0) { id } to id

    private fun text(p: Project, id: String) = TimelineOps.textItems(p).single { it.id == id }

    @Test fun CC_OVER_03_aFontRoundTripsThroughJsonAndAnUnknownOneFallsBack() {
        val (p0, id) = withText()
        val p = TimelineOps.updateText(p0, id) { it.copy(style = it.style.copy(fontFamily = "Bangers")) }
        assertEquals("Bangers", text(ProjectJson.decode(ProjectJson.encode(p)), id).style.fontFamily)
        assertEquals("Bangers", TextFonts.resolve("bangers").family)
        assertEquals(TextFonts.DEFAULT, TextFonts.resolve("Comic Sans").family)
        assertEquals(TextFonts.DEFAULT, TextFonts.resolve(null).family)
    }

    @Test fun CC_OVER_03_aSchema2DocumentReadsWithTheDefaultFont() {
        val (p, id) = withText()
        val old = ProjectJson.encode(p).replace("\"schema\":${Project.SCHEMA}", "\"schema\":2").replace(",\"fontFamily\":null", "")
        val read = ProjectJson.decode(old)
        assertEquals(Project.SCHEMA, read.schema)
        assertNull(text(read, id).style.fontFamily)
    }

    @Test fun CC_OVER_03_fontsCoverEveryKindForShortVideo() {
        assertEquals(TextFonts.Kind.entries.toSet(), TextFonts.all.map { it.kind }.toSet())
        assertTrue(TextFonts.all.size in 12..20, "a curated set, not a catalogue")
        assertEquals(TextFonts.all.size, TextFonts.all.map { it.family }.distinct().size)
    }

    @Test fun CC_OVER_03_aFillTooCloseToItsBoxOrOutlineFlipsThemSoTheTextStaysReadable() {
        val boxed = TextStyle(color = "#FFFFFF", background = "#FFFFFF80", outline = "#FFFFFF")
        val s = TextColors.pick(boxed, TextColors.Part.Fill, "#FFE082")
        assertEquals("#FFE082", s.color)
        assertEquals("#00000080", s.background, "the box turns dark and keeps its transparency")
        assertEquals("#000000", s.outline)
        assertTrue(TextColors.contrast(s.color, s.background!!) >= TextColors.MIN_CONTRAST)

        // Picking a box close to the fill changes the fill instead.
        val yellowBox = TextColors.pick(TextStyle(color = "#FFFFFF"), TextColors.Part.Box, "#FFD600")
        assertEquals("#FFD600B3", yellowBox.background)
        assertEquals("#000000", yellowBox.color)

        // A readable pair is left alone.
        val fine = TextColors.pick(TextStyle(color = "#FFFFFF", outline = "#000000"), TextColors.Part.Fill, "#FFD600")
        assertEquals("#000000", fine.outline)
    }

    @Test fun CC_OVER_03_theFreePickerRoundTripsColours() {
        listOf("#FF0000", "#00C853", "#304FFE", "#FFE082", "#3A3A3A", "#FFFFFF", "#000000").forEach { hex ->
            assertEquals(hex, TextColors.fromHsv(TextColors.toHsv(hex)), hex)
        }
        assertEquals("#FF0000", TextColors.fromHsv(TextColors.Hsv(360.0, 1.0, 1.0)))
        val hsv = TextColors.toHsv("#00FFFF")
        assertEquals(180.0, hsv.h, 1e-6); assertEquals(1.0, hsv.s, 1e-6); assertEquals(1.0, hsv.v, 1e-6)
    }

    @Test fun CC_OVER_03_recentColoursAreTheProjectsOwnNewestFirst() {
        var (p, a) = withText(id = "a")
        p = TimelineOps.updateText(p, a) { it.copy(style = it.style.copy(color = "#ff5252", background = "#000000B3")) }
        p = TimelineOps.addText(p, "two", 0) { "b" }
        p = TimelineOps.updateText(p, "b") { it.copy(style = it.style.copy(color = "#76FF03", outline = "#000000", background = null)) }
        assertEquals(listOf("#76FF03", "#000000", "#FF5252"), TextColors.recent(p))
        assertEquals(emptyList(), TextColors.recent(video()))
    }

    @Test fun CC_OVER_03_aNewTextTakesTheLookOfTheLastOne() {
        var (p, a) = withText(id = "a")
        p = TimelineOps.updateText(p, a) { it.copy(style = TextPreset.Comic.applyTo(it.style)) }
        p = TimelineOps.addText(p, "next", 1_000_000) { "b" }
        assertEquals(text(p, a).style, text(p, "b").style)
        assertEquals(TextStyle(), text(TimelineOps.addText(video(), "first", 0) { "c" }, "c").style)
    }

    @Test fun CC_OVER_04_aPresetSetsFontColoursOutlineAndBoxButKeepsTheSize() {
        val start = TextStyle(size = 0.09)
        val s = TextPreset.Sign.applyTo(start)
        assertEquals("Archivo Black", s.fontFamily)
        assertEquals("#E53935FF", s.background)
        assertEquals(0.09, s.size)
        assertEquals(TextPreset.Sign, TextPreset.of(s))
        assertEquals(TextPreset.Classic, TextPreset.of(TextStyle(size = 0.2)), "the default look is the Classic preset")
        assertNull(TextPreset.of(s.copy(color = "#123456")))
        TextPreset.entries.forEach { pre ->
            assertEquals(pre.style.fontFamily, TextFonts.resolve(pre.style.fontFamily).family, "$pre uses a shipped font")
            pre.style.background?.let { assertTrue(TextColors.contrast(pre.style.color, it) >= TextColors.MIN_CONTRAST, "$pre box") }
            pre.style.outline?.let { assertTrue(TextColors.contrast(pre.style.color, it) >= TextColors.MIN_CONTRAST, "$pre outline") }
        }
    }

    @Test fun CC_GEST_06_pinchAndRotateOnATextChangeItsSizeAndAngle() {
        val (p0, id) = withText()
        val p = TimelineOps.transformAt(p0, id, 0) { it.copy(x = 0.3, y = 0.7, scale = it.scale * 2, rotation = it.rotation + 200) }
        val t = text(p, id).transform
        assertEquals(0.3, t.x); assertEquals(0.7, t.y); assertEquals(2.0, t.scale)
        assertEquals(-160.0, t.rotation, 1e-9, "angles stay in -180..180")
        // Clamped like every other text edit.
        val far = text(TimelineOps.transformAt(p, id, 0) { it.copy(x = 4.0, scale = 99.0) }, id).transform
        assertEquals(1.0, far.x); assertEquals(5.0, far.scale)
    }

    @Test fun CC_GEST_06_aGestureOnAnAnimatedTextSetsAKeyframeAtThePlayhead() {
        val (p0, id) = withText()
        val p1 = TimelineOps.setKeyframe(p0, id, AnimatedProperty.Rotation, 0, 0.0)
        val p = TimelineOps.transformAt(p1, id, 1_000_000) { it.copy(rotation = 30.0, scale = 1.5) }
        val t = text(p, id)
        assertEquals(0.0, t.transform.rotation, "the base stays; the angle is keyframed")
        assertEquals(30.0, TimelineOps.transformAt(t.transform, t.keyframes, 1_000_000).rotation, 1e-9)
        assertEquals(1.0, t.transform.scale, "the whole look is keyed in one diamond, not only the animated property")
        assertEquals(1.5, TimelineOps.transformAt(t.transform, t.keyframes, 1_000_000).scale, 1e-9)
        assertEquals(listOf(0L, 1_000_000L), TimelineOps.keyframeTimes(t.keyframes))
    }
}
