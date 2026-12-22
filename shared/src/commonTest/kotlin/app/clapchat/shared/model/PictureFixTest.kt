package app.clapchat.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class PictureFixTest {
    private var n = 0
    private val ids: () -> String = { "id${++n}" }
    private val video = AssetRef("a", "a.mp4", MediaKind.Video, durationUs = 10_000_000, width = 1920, height = 1080, hasAudio = true)

    private fun project() = TimelineOps.addMedia(Project(id = "p", name = "F", createdAt = 0, updatedAt = 0), listOf(video), id = ids)

    /** A fixed file as the server makes it: the work window of the item's source, handles included. */
    private fun fixed(id: String, fix: PictureFix, tool: ToolKind, inUs: Long, outUs: Long) =
        AssetRef(id, "$id.mp4", MediaKind.Video, outUs - inUs, 1920, 1080, true, AssetOrigin("a", tool, inUs, outUs, fix = fix))

    @Test fun CC_AI_07_aFixedFilePlaysTheSameMomentsAndOffPutsTheOwnFileBack() {
        var p = project()
        val clip = TimelineOps.clips(p).single()
        p = TimelineOps.trimClip(p, clip.id, 2_000_000, 6_000_000)
        val src = PictureFixes.source(p, clip.id)!!
        assertEquals(Triple("a", 2_000_000L, 6_000_000L), Triple(src.asset.id, src.inUs, src.outUs))
        val (wIn, wOut) = PictureFixes.workWindow(src.inUs, src.outUs, video.durationUs)
        assertEquals(1_500_000L to 6_500_000L, wIn to wOut, "half a second of handle each side, for later trims")

        val steady = PictureFix(stabilize = StabilizeLevel.Medium)
        p = PictureFixes.apply(p, clip.id, fixed("a-st", steady, ToolKind.Stabilize, wIn, wOut))
        val c = TimelineOps.clips(p).single()
        assertEquals("a-st", c.assetId)
        assertEquals(500_000L to 4_500_000L, c.sourceInUs to c.sourceOutUs)
        assertEquals(steady, PictureFixes.fixOf(p, c.id))
        // The fixed file still points at the very same moments of the original.
        assertEquals(Triple("a", 2_000_000L, 6_000_000L), PictureFixes.source(p, c.id)!!.let { Triple(it.asset.id, it.inUs, it.outUs) })

        val back = PictureFixes.original(p, c.id)
        val o = TimelineOps.clips(back).single()
        assertEquals(Triple("a", 2_000_000L, 6_000_000L), Triple(o.assetId, o.sourceInUs, o.sourceOutUs))
        assertEquals(PictureFix(), PictureFixes.fixOf(back, o.id))
    }

    @Test fun CC_AI_07_CC_AI_02_aSecondFixIsMadeFromTheOriginalAndKeepsTheFirst() {
        var p = project()
        val id = TimelineOps.clips(p).single().id
        p = PictureFixes.apply(p, id, fixed("a-st", PictureFix(StabilizeLevel.Light), ToolKind.Stabilize, 0, 10_000_000))
        // The panel asks for both fixes at once; the server bakes them from "a", never from the stabilized file.
        val both = PictureFixes.fixOf(p, id).copy(backdrop = Backdrop.Blur)
        p = PictureFixes.apply(p, id, fixed("a-both", both, ToolKind.RemoveBackground, 0, 10_000_000))
        assertEquals("a-both", TimelineOps.clips(p).single().assetId)
        assertEquals(PictureFix(StabilizeLevel.Light, Backdrop.Blur), PictureFixes.fixOf(p, id))
    }

    @Test fun CC_AI_07_aResultForAnotherSourceOrAGoneItemChangesNothing() {
        val p = project()
        val id = TimelineOps.clips(p).single().id
        val other = AssetRef("x-st", "x.mp4", MediaKind.Video, 1_000_000, origin = AssetOrigin("x", ToolKind.Stabilize, 0, 1_000_000, fix = PictureFix(StabilizeLevel.Strong)))
        assertSame(p, PictureFixes.apply(p, id, other))
        assertSame(p, PictureFixes.apply(p, "gone", fixed("a-st", PictureFix(StabilizeLevel.Strong), ToolKind.Stabilize, 0, 10_000_000)))
        assertNull(PictureFixes.source(p, "gone"))
    }

    @Test fun CC_AI_02_aColourIsKeptOnlyForTheColourBackdrop() {
        assertEquals(PictureFix(backdrop = Backdrop.Color, color = PictureFixes.COLORS.first()), PictureFix(backdrop = Backdrop.Color).normalized())
        assertEquals(PictureFix(backdrop = Backdrop.Blur), PictureFix(backdrop = Backdrop.Blur, color = "#22c55e").normalized())
        assertEquals("#22C55E", PictureFix(backdrop = Backdrop.Color, color = "#22c55e").normalized().color)
    }

    @Test fun CC_AI_02_whatIsKeptIsPartOfTheRecipeOnlyWithoutTheBackground() {
        val still = PictureFix(StabilizeLevel.Medium, Backdrop.Clear, keep = Keep.Still)
        assertEquals(still, still.normalized())
        assertEquals(PictureFix(StabilizeLevel.Medium), still.copy(backdrop = Backdrop.Original).normalized())
        var p = project()
        val id = TimelineOps.clips(p).single().id
        p = PictureFixes.apply(p, id, fixed("a-still", still, ToolKind.RemoveBackground, 0, 10_000_000))
        assertEquals(still, PictureFixes.fixOf(ProjectJson.decode(ProjectJson.encode(p)), id))
        assertEquals(true, "\"keep\":\"still\"" in ProjectJson.encode(p))
    }

    @Test fun CC_AI_02_schemaTenDocumentsKeepThePerson() {
        val p = PictureFixes.apply(project(), TimelineOps.clips(project()).single().id, fixed("a-cut", PictureFix(backdrop = Backdrop.Blur), ToolKind.RemoveBackground, 0, 10_000_000))
        val v10 = ProjectJson.encode(p).replace("\"schema\":${Project.SCHEMA}", "\"schema\":10").replace(",\"keep\":\"person\"", "")
        assertEquals(false, "keep" in v10)
        assertEquals(p, ProjectJson.decode(v10))
    }

    @Test fun CC_AI_07_schemaSixDocumentsReadWithoutFixes() {
        val v6 = ProjectJson.encode(project()).replace("\"schema\":${Project.SCHEMA}", "\"schema\":6")
        val p = ProjectJson.decode(v6)
        assertEquals(Project.SCHEMA, p.schema)
        assertEquals(PictureFix(), PictureFixes.fixOf(p, TimelineOps.clips(p).single().id))
        val fixed = PictureFixes.apply(p, TimelineOps.clips(p).single().id, fixed("a-st", PictureFix(StabilizeLevel.Medium), ToolKind.Stabilize, 0, 10_000_000))
        assertEquals(fixed, ProjectJson.decode(ProjectJson.encode(fixed)))
    }

    @Test fun CC_AI_07_theSubjectIsPartOfTheRecipeOnlyWhileItIsHeld() {
        val subject = Subject(Crop(0.6, 0.65, 0.95, 0.85), 3_000_000)
        val held = PictureFix(StabilizeLevel.Subject, subject = subject)
        assertEquals(held, held.normalized())
        assertEquals(PictureFix(StabilizeLevel.Strong), held.copy(stabilize = StabilizeLevel.Strong).normalized())
        var p = project()
        val id = TimelineOps.clips(p).single().id
        p = PictureFixes.apply(p, id, fixed("a-held", held, ToolKind.Stabilize, 0, 10_000_000))
        assertEquals(held, PictureFixes.fixOf(ProjectJson.decode(ProjectJson.encode(p)), id))
        assertEquals(PictureFix(), PictureFixes.fixOf(PictureFixes.original(p, id), id))
        assertEquals(false, Subject(Crop(0.6, 0.6, 0.61, 0.9), 0).isValid)
        assertEquals(false, Subject(Crop(-0.1, 0.0, 0.5, 0.5), 0).isValid)
    }

    @Test fun CC_AI_07_schemaSevenDocumentsKeepTheirFixes() {
        val p = PictureFixes.apply(project(), TimelineOps.clips(project()).single().id, fixed("a-st", PictureFix(StabilizeLevel.Medium), ToolKind.Stabilize, 0, 10_000_000))
        val v7 = ProjectJson.encode(p).replace("\"schema\":${Project.SCHEMA}", "\"schema\":7").replace(",\"subject\":null", "")
        assertEquals(p, ProjectJson.decode(v7))
    }

    @Test fun CC_AI_07_theChangeListNamesTheFix() {
        val p = project()
        val id = TimelineOps.clips(p).single().id
        val after = PictureFixes.apply(p, id, fixed("a-st", PictureFix(StabilizeLevel.Medium), ToolKind.Stabilize, 0, 10_000_000))
        assertEquals(listOf("Stabilized"), ProjectDiff.group(ProjectDiff.diff(p, after), after, p).map { it.label })
    }
}
