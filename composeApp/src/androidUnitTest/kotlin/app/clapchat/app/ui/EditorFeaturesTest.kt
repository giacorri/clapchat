package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.testing.EditorRobot
import app.clapchat.app.testing.FakePlatform
import app.clapchat.app.testing.FakeServer
import app.clapchat.app.testing.Fixtures
import app.clapchat.app.testing.Fixtures.SECOND
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.OriginalsList
import app.clapchat.shared.api.ServerFolder
import app.clapchat.shared.api.ServerVideo
import app.clapchat.shared.api.ToolEstimate
import app.clapchat.shared.api.Caption
import app.clapchat.shared.model.SourceRange
import app.clapchat.shared.api.ToolResult
import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.AudioRole
import app.clapchat.shared.model.Easing
import app.clapchat.shared.model.FilterEffect
import app.clapchat.shared.model.FilterLook
import app.clapchat.shared.model.Keyframe
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.TextColors
import app.clapchat.shared.model.TextFonts
import app.clapchat.shared.model.TextPreset
import app.clapchat.shared.model.TextStyle
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.model.AssetOrigin
import app.clapchat.shared.model.StabilizeLevel
import app.clapchat.shared.model.Backdrop
import app.clapchat.shared.model.Keep
import app.clapchat.shared.model.PictureFix
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.StickerItem
import app.clapchat.shared.model.StickerMotion
import app.clapchat.shared.model.StickerMotions
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.SpeedPreset
import app.clapchat.shared.model.VideoFx
import app.clapchat.shared.model.VideoFxLook
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.TransitionKind
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The feature rows of the feature map through the editor's own controls: tap the tool, use its
 * panel, check the stored project. Server tools go through an in-memory server whose answer the test
 * sets, so the whole path (request, wait, undoable edit) runs.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class EditorFeaturesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun editor(server: FakeServer? = null): EditorRobot {
        val project = Fixtures.threeClips()
        server?.projects?.put(project.id, project)
        val robot = EditorRobot(rule, FakePlatform(server), project.id)
        if (server != null) robot.connect()
        robot.open(project)
        return robot
    }

    private fun EditorRobot.clips() = TimelineOps.clips(project)
    private fun EditorRobot.keep() = rule.onNodeWithContentDescription("Keep changes").performClick()
    private fun EditorRobot.selectFirst() = tapClipAt(1 * SECOND)

    // --- 1. Editing basics

    @Test fun CC_EDIT_01_splitCutsTheSelectedClipAtThePlayhead() = with(editor()) {
        scrubBy(-2 * pxPerSecond, y = 5f)
        val playhead = platform.players.single().seeks.last()
        tapClipAt(1 * SECOND, playheadUs = playhead)
        tool("Split")
        assertEquals(listOf("a", "a", "b", "c"), clips().map { it.assetId })
        assertEquals(playhead, clips()[0].durationUs)
    }

    @Test fun CC_EDIT_15_theClipUnderThePlayheadIsNamedByItsPlaceInTheSequence(): Unit = with(editor()) {
        rule.onNodeWithText("Clip 1").assertExists()
        repeat(3) { scrubBy(-1.5f * pxPerSecond, y = 5f) } // each clip is 4 s long
        rule.onNodeWithText("Clip 2").assertExists()
        rule.onNodeWithText("Clip 1").assertDoesNotExist()
    }

    @Test fun CC_EDIT_04_speedPanelSetsTheClipSpeed() = with(editor()) {
        selectFirst()
        tool("Speed")
        rule.onNodeWithText("2x").performClick()
        // The chip, not the big readout that now also says 2x.
        rule.onNode(androidx.compose.ui.test.hasText("2x") and androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Selected)).assertIsSelected()
        keep()
        assertEquals(2.0, clips()[0].speed)
        assertEquals(2 * SECOND, clips()[0].durationUs)
    }

    private fun graph() = rule.onNodeWithTag(TestTags.SPEED_GRAPH)

    @Test fun CC_EDIT_05_aPresetPutsItsCurveOnTheClipAndLookingAtTheTabDoesNot() = with(editor()) {
        selectFirst()
        tool("Speed")
        rule.onNodeWithText("Curve").performClick()
        idle()
        assertEquals(null, platform.readFile("project-$projectId.json"), "looking saves nothing")
        rule.onNodeWithText("Montage").performClick()
        val c = clips()[0]
        assertEquals(SpeedPreset.Montage, c.speedCurve?.preset)
        assertEquals(TimelineOps.clipStartUs(project, clips()[1].id), c.durationUs)
        rule.onNodeWithText("Reset").performClick()
        assertEquals(TimelineOps.clips(Fixtures.threeClips()), clips())
    }

    @Test fun CC_EDIT_05_aPointDraggedUpSpeedsThatPartUpInOneUndoStep() = with(editor()) {
        selectFirst()
        tool("Speed")
        rule.onNodeWithText("Curve").performClick()
        rule.onNodeWithText("Hero").performClick()
        val hero = assertNotNull(clips()[0].speedCurve)
        val slow = 2
        val c = clips()[0]
        val inset = 14f
        val at = androidx.compose.ui.geometry.Offset(
            inset + (hero.points[slow].atUs - c.sourceInUs).toFloat() / c.sourceDurationUs * (graph().fetchSemanticsNode().size.width - 2 * inset),
            inset + (132f - 2 * inset) / 2 * (1 - (kotlin.math.ln(hero.points[slow].speed) / -kotlin.math.ln(Limits.MIN_CURVE_SPEED)).toFloat()))
        graph().performTouchInput { down(at); repeat(6) { moveBy(androidx.compose.ui.geometry.Offset(0f, -10f), delayMillis = 30) }; up() }
        val mine = assertNotNull(clips()[0].speedCurve)
        assertTrue(mine.points[slow].speed > 1.0, "${mine.points}")
        assertEquals(hero.points - hero.points[slow], mine.points - mine.points[slow])
        assertEquals(null, mine.preset)
        assertTrue(clips()[0].durationUs < c.durationUs)
        rule.onNodeWithText("Delete point").performClick()
        assertEquals(hero.points.size - 1, clips()[0].speedCurve?.points?.size)
        rule.onNodeWithContentDescription("Undo").performClick()
        rule.onNodeWithContentDescription("Undo").performClick()
        assertEquals(hero, clips()[0].speedCurve)
    }

    @Test fun CC_EDIT_05_theSoundOfACurvedClipCanBeTurnedOffInPlace(): Unit = with(editor()) {
        selectFirst()
        tool("Speed")
        rule.onNodeWithText("Curve").performClick()
        rule.onNodeWithText("Bullet").performClick()
        rule.onNodeWithText("Sound on").performClick()
        assertTrue(clips()[0].muted)
        rule.onNodeWithText("Sound off").assertExists()
    }

    @Test fun CC_EDIT_06_freezeAsksTheServerForTheStillAndInsertsIt() {
        val server = FakeServer(tools = listOf(ToolKind.Freeze))
        server.toolResult = { req, _ -> ToolResult(asset = AssetRef("still", "still.jpg", MediaKind.Image, 0, 1920, 1080, false)).takeIf { req.tool == ToolKind.Freeze } }
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Freeze")
            awaitProject { p -> TimelineOps.clips(p).any { it.assetId == "still" } }
            assertEquals(ToolKind.Freeze, server.toolRequests.single().tool)
            assertEquals(TimelineOps.FREEZE_DEFAULT_US, clips().first { it.assetId == "still" }.durationUs)
        }
    }

    @Test fun CC_EDIT_07_reverseReplacesTheClipWithTheServersReversedCopy() {
        val server = FakeServer(tools = listOf(ToolKind.Reverse))
        server.toolResult = { req, _ -> ToolResult(asset = AssetRef("a-rev", "a-rev.mp4", MediaKind.Video, 4 * SECOND, 1920, 1080, true), sourceInUs = 0, sourceOutUs = 4 * SECOND) }
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Reverse")
            awaitProject { p -> TimelineOps.clips(p)[0].assetId == "a-rev" }
            assertEquals(clips()[0].id, server.toolRequests.single().clipId)
            // One undoable step: undo brings the original back.
            rule.onNodeWithContentDescription("Undo").performClick()
            assertEquals("a", clips()[0].assetId)
        }
    }

    @Test fun CC_EDIT_08_volumePanelMutesTheClip() = with(editor()) {
        selectFirst()
        tool("Volume")
        rule.onNodeWithText("Mute").performClick()
        keep()
        assertTrue(clips()[0].muted)
    }

    @Test fun CC_EDIT_11_duplicateAddsACopyAfterTheClip() = with(editor()) {
        selectFirst()
        tool("Duplicate")
        assertEquals(listOf("a", "a", "b", "c"), clips().map { it.assetId })
    }

    @Test fun CC_EDIT_11_deletingTheFirstHalfOfASplitStaysAtTheStartOfTheSecond() = with(editor()) {
        scrubBy(-2 * pxPerSecond, y = 5f)
        val cut = platform.players.single().seeks.last()
        tapClipAt(1 * SECOND, playheadUs = cut)
        tool("Split")
        val second = clips()[1].id
        tool("Delete")
        rule.waitForIdle()
        assertEquals(second, clips()[0].id)
        assertEquals(0L, platform.players.single().seeks.last())
    }

    @Test fun CC_EDIT_12_undoAndRedoInTheTopBar() = with(editor()) {
        selectFirst()
        tool("Delete")
        assertEquals(2, clips().size)
        rule.onNodeWithContentDescription("Undo").performClick()
        assertEquals(3, clips().size)
        rule.onNodeWithContentDescription("Redo").performClick()
        assertEquals(2, clips().size)
    }

    // --- 2. Canvas

    @Test fun CC_CANVAS_01_formatPanelSwitchesTheProjectToSquare() = with(editor()) {
        tool("Format")
        rule.onNodeWithText("Square").performClick()
        keep()
        assertEquals(AspectFormat.Square, project.format)
    }

    @Test fun CC_CANVAS_01_formatPanelSwitchesTheProjectToThreeFour() = with(editor()) {
        tool("Format")
        rule.onNodeWithText("Portrait").performClick()
        keep()
        assertEquals(AspectFormat.ThreeFour, project.format)
    }

    @Test fun CC_CANVAS_01_cancellingThePanelPutsTheFormatBack() = with(editor()) {
        tool("Format")
        rule.onNodeWithText("Wide").performClick()
        assertEquals(AspectFormat.Landscape, project.format)
        rule.onNodeWithContentDescription("Cancel changes").performClick()
        assertEquals(AspectFormat.Portrait, project.format)
    }

    @Test fun CC_CANVAS_03_draggingACropCornerOnThePictureCuts() = with(editor()) {
        selectFirst()
        tool("Crop")
        // The crop frame takes the preview's place; drag its top-left corner towards the centre.
        rule.onNodeWithContentDescription("Crop area: drag a corner or a side to cut, drag inside to move").performTouchInput {
            // The 1920x1080 picture fits the frame less a 24 dp margin for the handles (CropFrame).
            val margin = 2 * 24f * density
            val k = minOf((width - margin) / 1920f, (height - margin) / 1080f)
            val pw = 1920f * k; val ph = 1080f * k
            val corner = Offset(centerX - pw / 2, centerY - ph / 2)
            down(corner); repeat(6) { moveBy(Offset(pw * 0.2f / 6, ph * 0.2f / 6), delayMillis = 30) }; up()
        }
        val crop = assertNotNull(clips()[0].crop)
        // A fifth of the picture, less the touch slop the drag spends before it starts.
        assertTrue(crop.left in 0.1..0.2 && crop.top in 0.1..0.2, "crop $crop")
        assertEquals(1.0, crop.right); assertEquals(1.0, crop.bottom)
    }

    @Test fun CC_CANVAS_02_blurredBackgroundSliderSetsTheFill() = with(editor()) {
        selectFirst()
        tool("Crop")
        rule.onNodeWithText("Blurred background").performScrollTo()
        // The slider right under its label.
        rule.onNode(androidx.compose.ui.test.hasProgressBarRangeInfo(androidx.compose.ui.semantics.ProgressBarRangeInfo(0f, 0f..100f)))
            .performSemanticsAction(SemanticsActions.SetProgress) { it(60f) }
        keep()
        assertEquals(60, clips()[0].blurFill)
    }

    @Test fun CC_CANVAS_04_rotateTurnsTheClipAQuarter() = with(editor()) {
        selectFirst()
        tool("Crop")
        rule.onNodeWithText("Rotate").performScrollTo().performClick()
        keep()
        assertEquals(90.0, clips()[0].transform.rotation)
    }

    @Test fun CC_CANVAS_05_mirrorAsksTheServerForAFlippedCopy() {
        val server = FakeServer(tools = listOf(ToolKind.FlipH, ToolKind.FlipV))
        server.toolResult = { _, _ -> ToolResult(asset = AssetRef("a-flip", "a-flip.mp4", MediaKind.Video, 4 * SECOND, 1920, 1080, true), sourceInUs = 0, sourceOutUs = 4 * SECOND) }
        with(editor(server)) {
            selectFirst()
            tool("Crop")
            rule.onNodeWithText("Mirror").performScrollTo().performClick()
            awaitProject { p -> TimelineOps.clips(p)[0].assetId == "a-flip" }
            assertEquals(ToolKind.FlipH, server.toolRequests.single().tool)
        }
    }

    // --- 3. Overlays

    @Test fun CC_OVER_01_overlayToolAddsPictureInPictureAndSelectsIt() = with(editor()) {
        platform.nextPick = listOf(Fixtures.media("pip.mp4"))
        tool("Overlay")
        val overlay = TimelineOps.overlays(project).single()
        assertEquals("pip.mp4", TimelineOps.asset(project, overlay.assetId)?.name)
        assertEquals(setOf(MediaKind.Video, MediaKind.Image), platform.pickRequests.single())
        // Selected: its own tools show, and dragging its bar on the lane moves it in time.
        rule.onNodeWithText("Keyframe").assertIsDisplayed()
        timeline().performTouchInput {
            down(Offset(centerX + 0.5f * pxPerSecond, laneY(0))); repeat(6) { moveBy(Offset(pxPerSecond / 6, 0f), delayMillis = 30) }; up()
        }
        val moved = TimelineOps.overlays(project).single()
        assertTrue(moved.startUs in 900_000L..1_100_000L, "start ${moved.startUs}")
    }

    @Test fun CC_OVER_03_textToolAddsTextThatIsTypedAndDraggedOnThePreview() = with(editor()) {
        tool("Text")
        rule.onNode(hasSetTextAction()).performTextReplacement("Hello")
        rule.onNodeWithText("Colour").performScrollTo().performClick()
        rule.onNodeWithText("Box").performScrollTo().performClick()
        rule.onNodeWithContentDescription("#000000").performScrollTo().performClick()
        keep()
        val t = TimelineOps.textItems(project).single()
        assertEquals("Hello", t.text)
        assertNotNull(t.style.background, "box behind the text")
        rule.onNodeWithText("Hello").performTouchInput { down(center); repeat(5) { moveBy(Offset(0f, -12f), delayMillis = 30) }; up() }
        val y = TimelineOps.textItems(project).single().transform.y
        assertTrue(y < t.transform.y - 0.03, "y ${t.transform.y} -> $y")
    }

    private fun EditorRobot.textStyle() = TimelineOps.textItems(project).single().style

    @Test fun CC_OVER_03_theFontTabShowsEachFontAndSetsIt() = with(editor()) {
        tool("Text")
        rule.onNodeWithText("Font").performScrollTo().performClick()
        TextFonts.all.forEach { rule.onNodeWithText(it.family).performScrollTo().assertIsDisplayed() }
        rule.onNodeWithText("Bangers").performScrollTo().performClick()
        rule.onNode(hasText("Bangers") and isSelectable()).assertIsSelected()
        keep()
        assertEquals("Bangers", textStyle().fontFamily)
    }

    @Test fun CC_OVER_03_colourComesFromThePaletteTheFreePickerAndStaysReadable() = with(editor()) {
        tool("Text")
        rule.onNodeWithText("Colour").performScrollTo().performClick()
        rule.onNodeWithText("Letters").performScrollTo().performClick()
        rule.onNodeWithContentDescription("#FF5252").performScrollTo().performClick()
        rule.onNodeWithText("Outline").performScrollTo().performClick()
        rule.onNodeWithContentDescription("#000000").performScrollTo().performClick()
        assertEquals("#FF5252", textStyle().color)
        assertEquals("#000000", textStyle().outline)
        // A red outline on red letters: the letters turn black or white to stay readable.
        rule.onNodeWithContentDescription("#E53935").performScrollTo().performClick()
        assertTrue(textStyle().color in setOf("#000000", "#FFFFFF"), textStyle().color)
        // The free picker: drag on the shade square to a colour the palette does not have.
        rule.onNodeWithText("Letters").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Pick any colour").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Hue").performScrollTo().performTouchInput { click(Offset(width * 0.6f, centerY)) }
        rule.onNodeWithContentDescription("Shade and brightness").performScrollTo().performTouchInput {
            down(Offset(width * 0.2f, height * 0.2f)); moveTo(Offset(width * 0.7f, height * 0.15f)); up()
        }
        val picked = textStyle().color
        assertTrue(picked !in TextColors.palette, picked)
        val hsv = TextColors.toHsv(picked)
        assertTrue(hsv.h in 200.0..235.0 && hsv.s in 0.6..0.8 && hsv.v in 0.8..0.9, "$picked $hsv")
        // Colours used in the project come back as recent ones.
        rule.onNodeWithContentDescription("Pick any colour").performScrollTo().performClick()
        rule.onNodeWithText("Recent").performScrollTo().assertIsDisplayed()
        Unit
    }

    @Test fun CC_OVER_04_aStyleTileAppliesItsLookAndKeepsTheSize() = with(editor()) {
        tool("Text")
        rule.onNodeWithText("Styles").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Sign").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Sign").assertIsSelected()
        keep()
        assertEquals(TextPreset.Sign.applyTo(TextStyle()), textStyle())
    }

    @Test fun CC_OVER_02_stickersComeInFamiliesWithSearchRecentsAndThePhone() {
        val server = FakeServer()
        with(editor(server)) {
            tool("Stickers")
            listOf("Faces", "Reactions", "Labels", "Arrows", "Shapes", "Frames").forEach { rule.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
            // Nothing used yet: no Recent, the first family open.
            assertTrue(rule.onAllNodes(hasText("Recent")).fetchSemanticsNodes().isEmpty())
            rule.onNodeWithTag(TestTags.sticker("face-laugh")).assertIsDisplayed()
            rule.onNodeWithText("Labels").performScrollTo().performClick()
            rule.onNodeWithTag(TestTags.sticker("label-wow")).performClick()
            awaitProject { TimelineOps.stickers(it).isNotEmpty() }
            val st = TimelineOps.stickers(project).single()
            assertEquals(listOf("stk-label-wow", "label-wow", "Wow"), listOf(st.assetId, st.stickerId, st.name))
            assertEquals(0L, st.startUs)
            assertEquals(StickerItem.SCALE, st.transform.scale)
            assertEquals(listOf("label-wow"), server.stickerUses)
            // A frame starts as wide as the picture.
            rule.onNodeWithText("Frames").performScrollTo().performClick()
            rule.onNodeWithTag(TestTags.sticker("frame-film")).performClick()
            awaitProject { TimelineOps.stickers(it).size == 2 }
            assertEquals(1.0, TimelineOps.stickers(project)[1].transform.scale)
            // Search reads names and tags across families; nothing found says so.
            rule.onNodeWithTag(TestTags.STICKER_SEARCH).performTextReplacement("heart")
            rule.onNodeWithTag(TestTags.sticker("react-heart")).assertIsDisplayed()
            rule.onNodeWithTag(TestTags.sticker("face-love")).assertIsDisplayed()
            assertTrue(rule.onAllNodes(hasTestTag(TestTags.sticker("label-wow"))).fetchSemanticsNodes().isEmpty())
            // Picking a found sticker puts the keyboard away, so the sticker is seen on the picture.
            rule.onNodeWithTag(TestTags.STICKER_SEARCH).performClick().assertIsFocused()
            rule.onNodeWithTag(TestTags.sticker("react-heart")).performClick()
            awaitProject { TimelineOps.stickers(it).size == 3 }
            rule.onNodeWithTag(TestTags.STICKER_SEARCH).assertIsNotFocused()
            rule.onNodeWithTag(TestTags.STICKER_SEARCH).performTextReplacement("zebra")
            rule.onNodeWithText("No sticker for “zebra”. Try a feeling, a shape or a word like wow.").assertIsDisplayed()
            rule.onNodeWithContentDescription("Clear search").performClick()
            // A picture from the phone becomes a sticker of its own.
            platform.nextPick = listOf(Fixtures.media("cat.png", MediaKind.Image))
            rule.onNodeWithTag(TestTags.FROM_PHONE).performClick()
            assertEquals(setOf(MediaKind.Image), platform.pickRequests.last())
            assertEquals("cat", TimelineOps.stickers(project).last().name)
            keep()
            // The next time the panel opens on the family left open; Recent holds what was used, newest first.
            tool("Stickers")
            rule.onNodeWithText("Frames").performScrollTo().assertIsSelected()
            rule.onNodeWithText("Recent").performScrollTo().performClick()
            rule.onNodeWithTag(TestTags.sticker("frame-film")).assertIsDisplayed()
            rule.onNodeWithTag(TestTags.sticker("label-wow")).assertIsDisplayed()
            assertEquals(listOf("react-heart", "frame-film", "label-wow"), app.recentStickers)
        }
    }

    @Test fun CC_OVER_02_aStickerAnimatesInAndOutAndFades() {
        val server = FakeServer()
        with(editor(server)) {
            tool("Stickers")
            rule.onNodeWithTag(TestTags.sticker("face-laugh")).performClick()
            awaitProject { TimelineOps.stickers(it).isNotEmpty() }
            keep()
            // The new sticker is selected, its tools at hand.
            tool("Animate")
            rule.onNodeWithTag(TestTags.motion("in", "Pop")).performClick()
            rule.onNodeWithTag(TestTags.motion("out", "Slide")).performClick()
            rule.onNodeWithTag(TestTags.STICKER_OPACITY).performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
            val st = TimelineOps.stickers(project).single()
            assertEquals(StickerMotion.Pop, st.motionIn)
            assertEquals(StickerMotion.Slide, st.motionOut)
            assertEquals(0.5, st.transform.opacity, 1e-6)
            // Picking the way out shows it: the playhead goes to where it starts.
            assertEquals(st.startUs + st.durationUs - StickerMotions.outLength(st), platform.players.single().seeks.last())
            keep()
            tool("Delete")
            assertTrue(TimelineOps.stickers(project).isEmpty())
        }
    }

    @Test fun CC_OVER_06_anEffectIsAddedSwappedTunedAndTakenAway() {
        val server = FakeServer()
        with(editor(server)) {
            tool("Effects")
            VideoFxLook.ALL.forEach { rule.onNodeWithTag(TestTags.effect(it.name)).performScrollTo().assertIsDisplayed() }
            rule.onNodeWithText("Tap an effect to add it at the playhead, on its own row. Drag its ends on the timeline.").performScrollTo().assertIsDisplayed()
            rule.onNodeWithTag(TestTags.effect("Glitch")).performScrollTo().performClick()
            val fx = TimelineOps.fxItems(project).single()
            assertEquals(listOf(VideoFx.Glitch, 0L, VideoFxLook.DEFAULT_US), listOf(fx.kind, fx.startUs, fx.durationUs))
            assertEquals(VideoFxLook.DEFAULT_INTENSITY, fx.intensity)
            // With the effect selected another tile swaps it in place, and the slider sets its strength.
            rule.onNodeWithTag(TestTags.effect("Vhs")).performScrollTo().performClick()
            rule.onNodeWithTag(TestTags.FX_INTENSITY).performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(0.9f) }
            val swapped = TimelineOps.fxItems(project).single()
            assertEquals(listOf(fx.id, VideoFx.Vhs), listOf(swapped.id, swapped.kind))
            assertEquals(0.9, swapped.intensity, 1e-6)
            rule.onNodeWithTag(TestTags.effect("Vhs")).assertIsSelected()
            keep()
            // The next effect takes the strength used last; with a clip selected it covers that clip.
            selectFirst()
            scrubBy(-5 * pxPerSecond, y = 5f)
            tapClipAt(5 * SECOND, platform.players.single().seeks.last())
            tool("Effects")
            rule.onNodeWithText("Tap an effect to put it over the selected clip.").performScrollTo().assertIsDisplayed()
            rule.onNodeWithTag(TestTags.effect("Shake")).performScrollTo().performClick()
            val shake = TimelineOps.fxItems(project).last()
            assertEquals(listOf(VideoFx.Shake, 4 * SECOND, 4 * SECOND), listOf(shake.kind, shake.startUs, shake.durationUs))
            assertEquals(0.9, shake.intensity, 1e-6)
            // None takes the selected effect away.
            rule.onNodeWithTag(TestTags.effect("none")).performScrollTo().performClick()
            assertEquals(listOf(VideoFx.Vhs), TimelineOps.fxItems(project).map { it.kind })
        }
    }

    @Test fun CC_OVER_05_captionsPanelAsksTheServerAndAddsTimedCaptions() {
        val server = FakeServer(tools = listOf(ToolKind.Captions))
        server.toolResult = { _, _ -> ToolResult(captions = listOf(Caption("hello there", 500_000, 1_500_000), Caption("again", 2_000_000, 2_600_000))) }
        with(editor(server)) {
            tool("Captions")
            rule.onNodeWithText("English").performScrollTo().performClick()
            rule.onNodeWithText("Make captions").performScrollTo().performClick()
            awaitProject { p -> TimelineOps.captions(p).size == 2 }
            assertEquals("en", server.toolRequests.single().language)
            assertEquals(listOf("hello there", "again"), TimelineOps.captions(project).map { it.text })
        }
    }

    @Test fun CC_OVER_07_tappingAFilterTileAppliesTheLook() = with(editor()) {
        selectFirst()
        tool("Adjust")
        rule.onNodeWithText("Mono").performClick()
        rule.onNodeWithText("Mono").assertIsSelected()
        keep()
        assertEquals(FilterLook.Mono, clips()[0].effects.filterIsInstance<FilterEffect>().single().look)
    }

    @Test fun CC_OVER_08_adjustSliderChangesTheBrightness() = with(editor()) {
        selectFirst()
        tool("Adjust")
        rule.onNode(androidx.compose.ui.test.hasProgressBarRangeInfo(androidx.compose.ui.semantics.ProgressBarRangeInfo(1f, 0.5f..1.5f)))
            .performSemanticsAction(SemanticsActions.SetProgress) { it(1.3f) }
        keep()
        val color = clips()[0].effects.filterIsInstance<app.clapchat.shared.model.ColorEffect>().single()
        assertEquals(1.3, color.brightness, 0.011)
    }

    @Test fun CC_OVER_10_tappingTheMarkBetweenClipsOpensTransitions() = with(editor()) {
        // The mark sits on the cut at 4 s; scrub so it is on screen, then tap it.
        scrubBy(-3 * pxPerSecond, y = 5f)
        val playhead = platform.players.single().seeks.last()
        timeline().performTouchInput { click(Offset(with(this@with) { xAt(4 * SECOND, playhead) }, mainLaneY)) }
        rule.onNodeWithText("Crossfade").performClick()
        keep()
        assertEquals(TransitionKind.Crossfade, clips()[0].transitionOut?.kind)
    }

    // --- 4. Audio

    private fun editorWith(server: FakeServer, change: (app.clapchat.shared.model.Project) -> app.clapchat.shared.model.Project): EditorRobot {
        val project = change(Fixtures.threeClips())
        server.projects[project.id] = project
        val robot = EditorRobot(rule, FakePlatform(server), project.id)
        robot.connect()
        robot.open(project)
        return robot
    }

    @Test fun CC_AUDIO_01_theAudioToolHoldsMusicEffectsVoiceOverAndExtract() = with(editor()) {
        tool("Audio")
        listOf("Music", "Sound effects", "Voice-over", "Extract audio").forEach { rule.onNodeWithText(it).assertIsDisplayed() }
        // Extract works on the clip under the playhead.
        tool("Extract audio")
        assertEquals(AudioRole.Extracted, TimelineOps.sounds(project).single().role)
        assertTrue(clips()[0].muted)
    }

    @Test fun CC_AUDIO_01_libraryMusicIsHeardThenAddedAtThePlayhead() {
        val server = FakeServer()
        with(editor(server)) {
            scrubBy(-2 * pxPerSecond, y = 5f)
            val at = platform.players.last().positionUs.value
            tool("Audio"); tool("Music")
            rule.onNodeWithText("Sunny steps").assertIsDisplayed()
            rule.onNodeWithText("Every piece is free to use in your videos (CC0 or public domain). Sources and authors ship with the server.").performScrollTo().assertIsDisplayed()
            // A mood narrows the list; the last one picked is remembered.
            rule.onNodeWithText("Chill").performClick()
            rule.onNodeWithText("Low tide").assertIsDisplayed()
            assertTrue(rule.onAllNodes(hasText("Sunny steps")).fetchSemanticsNodes().isEmpty())
            rule.onNodeWithText("All").performClick()
            rule.onNodeWithTag(TestTags.libraryRow("music-upbeat-sunny")).onChildren().filterToOne(hasContentDescription("Listen")).performClick()
            assertEquals(listOf("music-upbeat-sunny"), platform.listener.played)
            rule.onNodeWithTag(TestTags.libraryAdd("music-upbeat-sunny")).performClick()
            awaitProject { TimelineOps.sounds(it).isNotEmpty() }
            val m = TimelineOps.sounds(project).single()
            assertEquals("lib-music-upbeat-sunny", m.assetId)
            assertEquals(AudioRole.Music, m.role)
            assertEquals(at, m.startUs)
            assertTrue(m.duckUnderVoice)
            assertEquals(null, platform.listener.playing.value, "adding stops the listening")
            // The panel gives the timeline back, the new music selected with its tools.
            rule.mainClock.advanceTimeBy(1_000); idle()
            rule.onNodeWithText("Split").assertIsDisplayed()
            Unit
        }
    }

    @Test fun CC_AUDIO_02_soundEffectsComeFromTheirOwnFamilies() {
        val server = FakeServer()
        with(editor(server)) {
            tool("Audio"); tool("Sound effects")
            rule.onNodeWithText("Crowd").performClick()
            rule.onNodeWithText("Applause").assertIsDisplayed()
            assertTrue(rule.onAllNodes(hasTestTag(TestTags.libraryRow("sfx-whoosh"))).fetchSemanticsNodes().isEmpty(), "other families are not listed")
            assertTrue(rule.onAllNodes(hasText("Sunny steps")).fetchSemanticsNodes().isEmpty(), "music is not among the effects")
            rule.onNodeWithTag(TestTags.libraryAdd("sfx-applause")).performClick()
            awaitProject { TimelineOps.sounds(it).isNotEmpty() }
            val fx = TimelineOps.sounds(project).single()
            assertEquals(AudioRole.Effect, fx.role)
            assertEquals(3_000_000L, fx.durationUs)
            assertEquals(listOf("sfx-applause"), server.libraryUses)
        }
    }

    @Test fun CC_AUDIO_01_addMusicOnTheTimelineOpensTheLibraryWithTheDevicesSongsBeside() {
        val server = FakeServer()
        with(editor(server)) {
            platform.nextPick = listOf(Fixtures.media("song.m4a", MediaKind.Audio, seconds = 60))
            timeline().performTouchInput { click(Offset(40f * density, laneY(0))) }
            rule.onNodeWithTag(TestTags.FROM_PHONE).performClick()
            assertEquals(setOf(MediaKind.Audio), platform.pickRequests.single())
            val music = TimelineOps.sounds(project).single()
            assertEquals(AudioRole.Music, music.role)
            assertEquals(TimelineOps.totalDurationUs(project), music.durationUs, "as long as the video")
            assertEquals("song.m4a", platform.uploaded.single().second.name)
        }
    }

    @Test fun CC_AUDIO_01_anOfflineLibrarySaysSoAndRetries() {
        val server = FakeServer().apply { libraryDown = true }
        with(editor(server)) {
            tool("Audio"); tool("Music")
            rule.onNodeWithText("The library lives on your server and cannot be reached right now. Check the connection and try again.").assertIsDisplayed()
            server.libraryDown = false
            rule.onNodeWithText("Retry").performClick()
            idle()
            rule.onNodeWithText("Sunny steps").assertIsDisplayed()
            Unit
        }
    }

    @Test fun CC_AUDIO_02_aSoundDraggedDownOpensARowAndSnapsToAClipEdge() {
        val pop = AssetRef("lib-sfx-pop", "Pop.m4a", MediaKind.Audio, 600_000, hasAudio = true)
        with(editorWith(FakeServer()) { p ->
            val a = TimelineOps.addAudio(p, pop, 1_000_000, AudioRole.Effect) { "fx1" }
            TimelineOps.addAudio(a, pop, 3_000_000, AudioRole.Effect) { "fx2" }
        }) {
            timeline().performTouchInput { click(Offset(xAt(1_300_000), laneY(0))) }
            // Down one lane and right towards the end of the first clip (4 s): its start catches on the edge.
            timeline().performTouchInput {
                down(Offset(xAt(1_300_000), laneY(0)))
                val dx = xAt(4_040_000) - xAt(1_000_000); val dy = laneY(1) - laneY(0)
                repeat(10) { moveBy(Offset(dx / 10, dy / 10), delayMillis = 30) }
                up()
            }
            idle()
            assertEquals(listOf(listOf("fx2"), listOf("fx1")), TimelineOps.soundRows(project).map { r -> r.map { it.id } }, "a new row under the others")
            assertEquals(TimelineOps.edgesUs(project)[1], TimelineOps.sounds(project).first { it.id == "fx1" }.startUs, "snapped to the clip edge")
            assertTrue(haptics.ticks.isNotEmpty(), "a tick on the snap and on the new row")
            // One undo puts it back where it was, on its old row.
            rule.onNodeWithContentDescription("Undo").performClick()
            assertEquals(listOf(listOf("fx1", "fx2")), TimelineOps.soundRows(project).map { r -> r.map { it.id } })
        }
    }

    @Test fun CC_AUDIO_10_musicCanStopSteppingDownUnderVoices() {
        val song = AssetRef("lib-music-upbeat-sunny", "Sunny steps.m4a", MediaKind.Audio, 32_000_000, hasAudio = true)
        with(editorWith(FakeServer()) { TimelineOps.addAudio(it, song, 0, AudioRole.Music) { "m1" } }) {
            timeline().performTouchInput { click(Offset(centerX + pxPerSecond, laneY(0))) }
            tool("Volume")
            rule.onNodeWithText("Lower under voice-overs").performScrollTo().assertIsDisplayed().performClick()
            keep()
            assertEquals(false, TimelineOps.sounds(project).single().duckUnderVoice)
        }
    }

    @Test fun CC_EDIT_09_extractAudioPutsTheClipsSoundUnderItAndMutesIt() = with(editor()) {
        selectFirst()
        rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
        tool("Extract audio")
        val sound = TimelineOps.sounds(project).single()
        assertEquals(AudioRole.Extracted, sound.role)
        assertEquals(0L to clips()[0].durationUs, sound.startUs to sound.durationUs)
        assertTrue(clips()[0].muted)
        // The new sound is selected, with its own tools; one undo puts the clip back as it was.
        rule.onNodeWithText("Split").assertIsDisplayed()
        rule.onNodeWithContentDescription("Undo").performClick()
        assertTrue(TimelineOps.sounds(project).isEmpty())
        assertTrue(!clips()[0].muted)
    }

    @Test fun CC_EDIT_09_anExtractedSoundMovesOnItsOwnLane() = with(editor()) {
        selectFirst()
        rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
        tool("Extract audio")
        // Its lane sits right under the main track; drag it a second to the right.
        scrubBy(pxPerSecond, y = laneY(0), from = rule.onNodeWithTag(TestTags.TIMELINE).fetchSemanticsNode().size.width / 2f + pxPerSecond)
        val sound = TimelineOps.sounds(project).single()
        assertTrue(sound.startUs in 900_000L..1_100_000L, "moved to ${sound.startUs}")
        assertEquals(0L, TimelineOps.clipStartUs(project, clips()[0].id))
    }

    @Test fun CC_AUDIO_03_voiceOverRecordsFromThePlayheadAndLandsThere() = with(editor()) {
        scrubBy(-2 * pxPerSecond, y = 5f)
        val at = platform.players.last().positionUs.value
        tool("Audio"); tool("Voice-over")
        rule.onNodeWithText("Records from the playhead while the video plays.").assertIsDisplayed()
        rule.onNodeWithContentDescription("Record").performClick()
        // The 3-2-1 countdown, then a moment of recording.
        rule.mainClock.advanceTimeBy(VoiceOverSession.COUNT * VoiceOverSession.COUNT_STEP_MS + 500)
        rule.onNodeWithContentDescription("Stop recording").performClick()
        idle()
        val voice = TimelineOps.sounds(project).single()
        assertEquals(AudioRole.Voice, voice.role)
        assertEquals(at, voice.startUs)
        assertEquals(platform.recorder.takeUs, voice.durationUs)
        assertEquals("Voice 1.m4a", platform.uploaded.single().second.name)
        // The next take follows straight away.
        rule.onNodeWithText("Take added. Tap to record another.").assertIsDisplayed()
        Unit
    }

    @Test fun CC_AUDIO_03_aRefusedMicrophoneGetsACalmWayToSettings() = with(editor()) {
        platform.recorder.allowed = false
        tool("Audio"); tool("Voice-over")
        rule.onNodeWithContentDescription("Record").performClick()
        rule.onNodeWithText("Voice-over needs the microphone. Allow it in the app settings.").assertIsDisplayed()
        rule.onNodeWithText("Open settings").assertIsDisplayed()
        assertTrue(platform.uploaded.isEmpty())
    }

    @Test fun CC_AUDIO_03_theVideosSoundChoiceIsRemembered() = with(editor()) {
        tool("Audio"); tool("Voice-over")
        rule.onNodeWithText("Mute video").assertIsSelected().performClick()
        assertEquals("Low", platform.files["voice-over-sound.txt"])
    }

    @Test fun CC_AUDIO_05_cleanAudioSendsTheClipToTheServer() {
        val server = FakeServer(tools = listOf(ToolKind.Denoise))
        server.toolResult = { _, _ -> ToolResult(asset = AssetRef("a-clean", "a-clean.mp4", MediaKind.Video, 4 * SECOND, 1920, 1080, true), sourceInUs = 0, sourceOutUs = 4 * SECOND) }
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Clean audio")
            awaitProject { p -> TimelineOps.clips(p)[0].assetId == "a-clean" }
        }
    }

    @Test fun CC_AUDIO_07_soundFadeSliderSetsTheAudioFade() = with(editor()) {
        selectFirst()
        tool("Volume")
        // Two 0-5 s sliders, "Sound fades in" then "Sound fades out".
        rule.onAllNodes(androidx.compose.ui.test.hasProgressBarRangeInfo(androidx.compose.ui.semantics.ProgressBarRangeInfo(0f, 0f..5f)))[0]
            .performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(1.5f) }
        keep()
        val fade = clips()[0].effects.filterIsInstance<app.clapchat.shared.model.AudioFadeEffect>().single()
        assertEquals(1_500_000, fade.inUs)
    }

    @Test fun CC_AUDIO_08_cutSilencesAppliesTheServersCuts() {
        val server = FakeServer(tools = listOf(ToolKind.CutSilences))
        server.toolResult = { _, p -> ToolResult(cuts = mapOf(TimelineOps.clips(p)[0].id to listOf(SourceRange(1 * SECOND, 2 * SECOND)))) }
        with(editor(server)) {
            tool("Silences")
            rule.onNodeWithText("Also cut “ehm” and “uh”").performScrollTo().performClick()
            // The panel's title and its button read the same; the button comes last.
            rule.onAllNodes(androidx.compose.ui.test.hasText("Cut silences")).let { it[it.fetchSemanticsNodes().size - 1] }.performScrollTo().performClick()
            awaitProject { p -> TimelineOps.totalDurationUs(p) == 11 * SECOND }
            assertTrue(server.toolRequests.single().fillers)
        }
    }

    // --- 5. AI and pro tools

    @Test fun CC_AI_05_reframeAppliesTheSubjectPath() {
        val server = FakeServer(tools = listOf(ToolKind.Reframe))
        server.toolResult = { _, p -> ToolResult(reframe = mapOf(TimelineOps.clips(p)[0].id to listOf(Keyframe(0, 0.3), Keyframe(2 * SECOND, 0.7))), reframeScale = 1.0) }
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Reframe")
            awaitProject { p -> TimelineOps.clips(p)[0].keyframes.any { it.property == AnimatedProperty.X } }
        }
    }

    @Test fun CC_EDIT_14_longWorkSaysItsTimeAndWaitsForAYes() {
        val server = FakeServer(tools = listOf(ToolKind.Reverse))
        server.toolResult = { _, _ -> ToolResult(asset = AssetRef("a-back", "a-back.mp4", MediaKind.Video, 4 * SECOND, 1920, 1080, true), sourceInUs = 0, sourceOutUs = 4 * SECOND) }
        server.estimate = ToolEstimate(260)
        server.holdTools = true
        server.toolEta = 190
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Reverse"); idle()
            rule.onNodeWithText("This takes about 4 min on the server. You can go on editing.").assertIsDisplayed()
            assertEquals(0, server.toolRequests.size)
            rule.onNodeWithContentDescription("Not now").performClick(); idle()
            assertTrue(rule.onAllNodes(hasTestTag(TestTags.TOOL_ASK)).fetchSemanticsNodes().isEmpty())
            tool("Reverse"); idle()
            rule.onNodeWithText("Start").performClick(); idle()
            assertEquals(1, server.toolRequests.size)
            rule.onNodeWithText("Working · 3 min left").assertIsDisplayed()
            rule.onNodeWithTag(TestTags.TOOL_STOP).performClick(); idle()
            assertEquals(1, server.cancelledTools.size)
            // The disk cannot hold it: said before anything starts.
            server.estimate = ToolEstimate(260, 1, "Not enough space on the server: free 3.0 GB more.")
            tool("Reverse"); idle()
            rule.onNodeWithText("Not enough space on the server: free 3.0 GB more.").assertExists()
            assertEquals(1, server.toolRequests.size)
        }
    }

    @Test fun CC_EDIT_13_originalsOnTheServerAreBrowsedAndAddedInARow() {
        val server = FakeServer()
        val day = "/disk/day"
        fun shot(n: Int, us: Long? = 90 * SECOND) = ServerVideo("$day/VID_$n.mp4", "VID_$n.mp4", 7_000_000_000, "2026-01-31T14:0$n:24", us, 3840, 2880, true)
        server.originals = mapOf(
            "" to OriginalsList(ServerFolder("/disk", "disk"), folders = listOf(ServerFolder(day, "day"))),
            "/disk" to OriginalsList(ServerFolder("/disk", "disk"), folders = listOf(ServerFolder(day, "day"))),
            day to OriginalsList(ServerFolder(day, "day"), "/disk", videos = listOf(shot(1), shot(2), shot(3, null).copy(readable = false))),
        )
        with(editor(server)) {
            val before = TimelineOps.clips(Fixtures.threeClips()).map { it.assetId }
            tool("Originals"); idle()
            rule.onNodeWithTag(TestTags.original("day")).performClick(); idle()
            rule.onNodeWithText("31 Jan 2026, 14:01").assertIsDisplayed()
            rule.onNodeWithText("1:30 · VID_1.mp4").assertIsDisplayed()
            assertTrue(rule.onAllNodes(hasTestTag(TestTags.originalAdd("VID_3.mp4"))).fetchSemanticsNodes().isEmpty(), "a broken file cannot be added")
            rule.onNodeWithTag(TestTags.originalAdd("VID_2.mp4")).performClick()
            awaitProject { TimelineOps.clips(it).size == before.size + 1 }
            rule.onNodeWithTag(TestTags.originalAdd("VID_1.mp4")).performClick()
            awaitProject { TimelineOps.clips(it).size == before.size + 2 }
            assertEquals(listOf(before[0], "orig-VID_2.mp4", "orig-VID_1.mp4") + before.drop(1), clips().map { it.assetId }, "after the clip at the playhead, then one after the other")
            assertEquals(90 * SECOND, clips()[1].durationUs)
            assertEquals(0, platform.pickRequests.size)
            // The disk goes: said in words, with a way out.
            server.originals = mapOf("" to OriginalsList(folders = listOf(ServerFolder("/disk", "disk", offline = true))))
            rule.onNodeWithContentDescription("Up one folder").performClick(); idle()
            rule.onNodeWithText("There is nothing at that path. If it is on an external disk, connect it.").assertIsDisplayed()
            rule.onNodeWithText("Up one folder").performScrollTo().performClick(); idle()
            rule.onNodeWithText("Not connected").assertExists()
            Unit
        }
    }

    @Test fun CC_EDIT_13_whileItsLightCopyIsMadeThePreviewSaysSo() {
        val server = FakeServer()
        server.assets["a"] = Asset("a", "a.mp4", MediaKind.Video, 7_000_000_000, AssetState.Processing)
        with(editor(server)) {
            work.awaitUntil(what = "the preview's words") { runCatching { rule.onNodeWithText("Preparing the preview of this clip").assertExists() }.isSuccess }
            server.assets["a"] = Asset("a", "a.mp4", MediaKind.Video, 7_000_000_000, AssetState.Ready, 4 * SECOND, 1920, 1080, true)
            work.awaitUntil(what = "the picture") { runCatching { rule.onNodeWithText("Preparing the preview of this clip").assertDoesNotExist() }.isSuccess }
        }
    }

    @Test fun CC_EDIT_13_withoutAllowedFoldersThereIsNoOriginalsButton() {
        with(editor(FakeServer())) { assertTrue(rule.onAllNodes(hasText("Originals")).fetchSemanticsNodes().isEmpty()) }
    }

    @Test fun CC_AI_08_slowMotionAsksForFourTimesSlower() {
        val server = FakeServer(tools = listOf(ToolKind.SlowMotion))
        server.toolResult = { _, _ -> ToolResult(asset = AssetRef("a-slow", "a-slow.mp4", MediaKind.Video, 16 * SECOND, 1920, 1080, true), sourceInUs = 0, sourceOutUs = 16 * SECOND, speed = 1.0) }
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Slow-mo")
            rule.onNodeWithText("0.25x").performClick()
            rule.onNodeWithText("Make it slow").performScrollTo().performClick()
            awaitProject { p -> TimelineOps.clips(p)[0].assetId == "a-slow" }
            assertEquals(4.0, server.toolRequests.single().factor)
            assertEquals(16 * SECOND, clips()[0].durationUs)
        }
    }

    /** A fixed file for the first clip, cut from its 4 s source with the handles around it, as the server makes it. */
    private fun fixedFile(req: ToolRequest, id: String) = ToolResult(
        asset = AssetRef(id, "$id.mp4", MediaKind.Video, 4 * SECOND + PictureFixes.HANDLE_US, 1920, 1080, true,
            origin = AssetOrigin("a", req.tool, 0, 4 * SECOND + PictureFixes.HANDLE_US, fix = req.fix)),
        sourceInUs = 0, sourceOutUs = 4 * SECOND)

    @Test fun CC_AI_07_stabilizeShowsItsProgressKeepsTheEditorFreeAndOffPutsTheClipBack() {
        val server = FakeServer(tools = listOf(ToolKind.Stabilize))
        server.toolResult = { req, _ -> fixedFile(req, "a-steady") }
        server.holdTools = true
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Stabilize")
            rule.onNodeWithText("Medium").performClick()
            idle()
            // The server works: real progress in the panel and on the clip, Stop beside it, and the rest still edits.
            rule.onNodeWithText("Working · 40%").performScrollTo().assertIsDisplayed()
            assertEquals(StabilizeLevel.Medium, server.toolRequests.single().fix?.stabilize)
            rule.onNodeWithContentDescription("Keep changes").performClick()
            tool("Duplicate")
            awaitProject { p -> TimelineOps.clips(p).size == 4 }
            rule.onNodeWithTag(TestTags.TOOL_STOP).assertIsDisplayed()
            server.finishTools()
            awaitProject { p -> TimelineOps.clips(p)[0].assetId == "a-steady" }
            assertEquals(4 * SECOND, clips()[0].durationUs)
            tool("Stabilize")
            rule.onNodeWithText("Medium").assertIsSelected()
            // Off needs no server: the clip is back on its own file at once.
            rule.onNodeWithText("Off").performClick()
            assertEquals("a", clips()[0].assetId)
            assertEquals(1, server.toolRequests.size)
        }
    }

    @Test fun CC_AI_07_aTapPicksTheSubjectAndHoldItStillSendsItsBox() {
        val server = FakeServer(tools = listOf(ToolKind.Stabilize), holdsSubject = true)
        server.toolResult = { req, _ -> fixedFile(req, "a-held") }
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Stabilize")
            rule.onNodeWithText("Subject").performClick()
            idle()
            // Nothing is sent before the box is confirmed; the tap moves the box, the corner drag fits it.
            assertEquals(0, server.toolRequests.size)
            val picture = rule.onNodeWithTag(TestTags.SUBJECT)
            picture.performTouchInput { click(Offset(width * 0.7f, height * 0.6f)) }
            idle()
            // The box is a square of 0.4 of the frame's width: its bottom right corner goes 0.05 further each way.
            picture.performTouchInput {
                down(Offset(width * 0.9f, height * (0.6f + 0.2f * 9 / 16)))
                repeat(5) { moveBy(Offset(width * 0.01f, height * 0.01f)) }
                up()
            }
            idle()
            rule.onNodeWithText("Hold it still").performScrollTo().performClick()
            awaitProject { p -> TimelineOps.clips(p)[0].assetId == "a-held" }
            val fix = server.toolRequests.single().fix!!
            assertEquals(StabilizeLevel.Subject, fix.stabilize)
            // A 16:9 source fills the 9:16 frame: the frame shows its middle 81/256, so half the frame is 0.158 of the picture.
            val box = fix.subject!!.box
            assertEquals(0.5, box.left, 0.01)
            assertEquals(0.5 + 0.45 * 81 / 256, box.right, 0.01)
            assertEquals(0.6 - 0.2 * 9 / 16, box.top, 0.01)
            assertEquals(0.6 + 0.2 * 9 / 16 + 0.05, box.bottom, 0.01)
            assertTrue(fix.subject!!.atUs in 0..4 * SECOND)
            rule.onNodeWithTag(TestTags.SUBJECT).assertDoesNotExist()
            rule.onNodeWithText("Subject").assertIsSelected()
        }
    }

    @Test fun CC_AI_07_leavingTheBoxChangesNothing() {
        val server = FakeServer(tools = listOf(ToolKind.Stabilize), holdsSubject = true)
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Stabilize")
            rule.onNodeWithText("Subject").performClick()
            rule.onNodeWithTag(TestTags.SUBJECT).assertIsDisplayed()
            rule.onNodeWithContentDescription("Cancel changes").performClick()
            idle()
            rule.onNodeWithTag(TestTags.SUBJECT).assertDoesNotExist()
            assertEquals(0, server.toolRequests.size)
            tool("Stabilize")
            rule.onNodeWithText("Off").assertIsSelected()
        }
    }

    @Test fun CC_AI_07_aServerThatCannotHoldASubjectDoesNotOfferIt() = with(editor(FakeServer(tools = listOf(ToolKind.Stabilize)))) {
        selectFirst()
        rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
        tool("Stabilize")
        rule.onNodeWithText("Strong").assertIsDisplayed()
        rule.onNodeWithText("Subject").assertDoesNotExist()
    }

    @Test fun CC_AI_07_stopEndsTheServerWorkAndLeavesTheClipAsItWas() {
        val server = FakeServer(tools = listOf(ToolKind.Stabilize))
        server.toolResult = { req, _ -> fixedFile(req, "a-steady") }
        server.holdTools = true
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Stabilize")
            rule.onNodeWithText("Strong").performClick()
            idle()
            rule.onNodeWithText("Stop").performScrollTo().performClick()
            idle()
            assertEquals(listOf("t1"), server.cancelledTools)
            // Nothing was edited: the clip never left its own file.
            rule.onNodeWithText("Off").assertIsSelected()
        }
    }

    @Test fun CC_AI_02_removeBackgroundOnAColourAndHoldToSeeTheOriginal() {
        val server = FakeServer(tools = listOf(ToolKind.Stabilize, ToolKind.RemoveBackground))
        server.toolResult = { req, _ -> fixedFile(req, "a-cut") }
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Remove BG")
            rule.onNodeWithText("Colour").performClick()
            awaitProject { p -> TimelineOps.clips(p)[0].assetId == "a-cut" }
            assertEquals(PictureFix(backdrop = Backdrop.Color, color = PictureFixes.COLORS.first()), server.toolRequests.last().fix)
            // Another colour is a new file from the same original; the last colour is remembered.
            rule.onNodeWithTag("backdrop-#22C55E").performClick()
            awaitProject { server.toolRequests.size == 2 }
            assertEquals("#22C55E", server.toolRequests.last().fix?.color)
            // Held, the preview plays the clip's own file; the project itself never changes.
            rule.onNodeWithTag(TestTags.COMPARE).performScrollTo().performTouchInput { down(center) }
            rule.onNodeWithText("Original").assertIsDisplayed()
            rule.onNodeWithTag(TestTags.COMPARE).performTouchInput { up() }
            rule.onNodeWithText("Hold to compare").assertIsDisplayed()
            assertEquals("a-cut", clips()[0].assetId)
        }
    }

    @Test fun CC_AI_02_whatToKeepIsPickedFirstAndRemembered() {
        val server = FakeServer(tools = listOf(ToolKind.Stabilize, ToolKind.RemoveBackground), keepsStill = true)
        server.toolResult = { req, _ -> fixedFile(req, "a-${req.fix?.keep}-${req.fix?.backdrop}") }
        with(editor(server)) {
            selectFirst()
            rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
            tool("Remove BG")
            rule.onNodeWithText("Person").assertIsSelected()
            // With the background still there it is only a choice for later.
            rule.onNodeWithText("What stands still").performClick()
            idle()
            rule.onNodeWithText("What stands still").assertIsSelected()
            assertEquals(0, server.toolRequests.size)
            rule.onNodeWithText("None").performClick()
            awaitProject { p -> TimelineOps.clips(p)[0].assetId == "a-Still-Clear" }
            assertEquals(PictureFix(backdrop = Backdrop.Clear, keep = Keep.Still), server.toolRequests.last().fix)
            // Without a background the other choice is made at once, with the same nothing behind.
            rule.onNodeWithText("Person").performClick()
            awaitProject { p -> TimelineOps.clips(p)[0].assetId == "a-Person-Clear" }
            assertEquals(PictureFix(backdrop = Backdrop.Clear), server.toolRequests.last().fix)
        }
    }

    @Test fun CC_AI_02_aServerThatOnlyFindsPeopleOffersNoChoice() = with(editor(FakeServer(tools = listOf(ToolKind.RemoveBackground)))) {
        selectFirst()
        rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
        tool("Remove BG")
        rule.onNodeWithText("Blur").assertIsDisplayed()
        rule.onNodeWithText("What stands still").assertDoesNotExist()
    }

    @Test fun CC_AI_09_theDiamondByThePlayheadAddsAndRemovesAKeyframe() = with(editor()) {
        // Nothing selected: no diamond.
        rule.onNodeWithContentDescription("Add keyframe").assertDoesNotExist()
        selectFirst()
        rule.onNodeWithContentDescription("Add keyframe").performClick()
        assertEquals(TimelineOps.KEYED.toSet(), clips()[0].keyframes.map { it.property }.toSet())
        // On the keyframe the diamond is lit and the tool says so too.
        rule.onNodeWithContentDescription("Remove keyframe").assertIsSelected().performClick()
        rule.onNodeWithContentDescription("Add keyframe").assertIsDisplayed()
        assertTrue(clips()[0].keyframes.isEmpty())
    }

    @Test fun CC_AI_09_aSlowZoomOnAPictureTakesThreeTaps() = with(editor()) {
        selectFirst()                                        // 1
        tool("Keyframe")                                     // 2
        rule.onNodeWithText("Slow zoom").performClick()      // 3
        val c = clips()[0]
        assertEquals(listOf(0L, c.durationUs), TimelineOps.keyframeTimes(c.keyframes))
        assertEquals(TimelineOps.SLOW_ZOOM, TimelineOps.transformAt(c.transform, c.keyframes, c.durationUs).scale, 1e-9)
        // ✕ puts the panel's work back.
        rule.onNodeWithContentDescription("Cancel changes").performClick()
        assertTrue(clips()[0].keyframes.isEmpty())
    }

    @Test fun CC_AI_09_theCurveIsPickedPerKeyframeAndRemembered() = with(editor()) {
        selectFirst()
        rule.onNodeWithContentDescription("Add keyframe").performClick()
        tool("Keyframe")
        rule.onNodeWithText("Curve to the next keyframe").assertIsDisplayed()
        rule.onNodeWithText("Ease in").performClick()
        assertEquals(Easing.EaseIn, TimelineOps.easingAt(clips()[0].keyframes, 0))
        rule.onNodeWithText("Copy look").performClick()
        rule.onNodeWithText("Clear all").performClick()
        assertTrue(clips()[0].keyframes.isEmpty())
        rule.onNodeWithText("Curve for new keyframes").assertIsDisplayed()
        rule.onNodeWithText("Paste look").performClick()
        assertEquals(listOf(0L), TimelineOps.keyframeTimes(clips()[0].keyframes))
        keep()
        assertEquals(Easing.EaseIn, TimelineOps.easingAt(clips()[0].keyframes, 0), "a new keyframe takes the last curve picked")
    }

    @Test fun CC_AI_11_anEditMadeByAnAgentOnTheServerShowsUpAsAnUndoableStep() {
        val server = FakeServer()
        with(editor(server)) {
            // Two polls (every 2.5 s) confirm the copy against the server first; an edit that lands before that is adopted, not an agent turn.
            work.elapse(5_000)
            // The chip dismisses itself after 4 s of the Compose clock, which waitForIdle would run past: freeze it while the edit arrives.
            rule.mainClock.autoAdvance = false
            val agentEdit = TimelineOps.setFormat(server.projects.getValue("p1"), AspectFormat.Square).let { it.copy(revision = it.revision + 1) }
            synchronized(server) { server.projects["p1"] = agentEdit }
            work.awaitUntil(what = "the agent summary chip") {
                rule.mainClock.advanceTimeByFrame()
                runCatching { rule.onNodeWithText("Agent · Format 1:1").assertExists() }.isSuccess
            }
            rule.mainClock.autoAdvance = true
            awaitProject { it.format == AspectFormat.Square }
            // The turn's summary chip says what changed, and its Undo takes the turn back.
            rule.onNodeWithText("Undo").performClick()
            awaitProject { it.format == AspectFormat.Portrait }
        }
    }
}
