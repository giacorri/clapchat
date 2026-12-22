package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.testing.EditorRobot
import app.clapchat.app.testing.FakePlatform
import app.clapchat.app.testing.Fixtures
import app.clapchat.app.testing.Fixtures.SECOND
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.MediaKind
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every gesture row of the feature map as a real touch on the real editor: the test injects the
 * pointer events and checks what the user would see or what the editor stored.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class EditorGesturesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val platform = FakePlatform()
    private val robot = EditorRobot(rule, platform, "p1")

    private fun clips() = TimelineOps.clips(robot.project)
    private fun near(expected: Long, actual: Long, tolerance: Long = 20_000) =
        assertTrue(abs(expected - actual) <= tolerance, "expected $expected ± $tolerance, was $actual")

    @Test fun CC_GEST_01_tapSelectsAClipAndTapAgainDeselects() {
        robot.open(Fixtures.threeClips())
        rule.onNodeWithText("Split").assertDoesNotExist()
        robot.tapClipAt(1 * SECOND)
        rule.onNodeWithText("Split").assertIsDisplayed()
        robot.tapClipAt(1 * SECOND)
        rule.onNodeWithText("Split").assertDoesNotExist()
        rule.onNodeWithText("Add").assertIsDisplayed()
    }

    @Test fun CC_GEST_02_draggingTheLeftEdgeTrimsTheStart() {
        robot.open(Fixtures.threeClips())
        robot.tapClipAt(1 * SECOND)
        // The left edge of the first clip sits under the playhead; drag it one second to the right.
        robot.timeline().performTouchInput {
            down(Offset(centerX + 4f, robot.mainLaneY))
            repeat(8) { moveBy(Offset(robot.pxPerSecond / 8, 0f), delayMillis = 30) }
            up()
        }
        val a = clips()[0]
        near(1 * SECOND, a.sourceInUs)
        near(3 * SECOND, a.durationUs)
        assertEquals(4 * SECOND, a.sourceOutUs)
    }

    @Test fun CC_GEST_03_draggingATextsRightEdgeChangesItsLength() {
        robot.open(Fixtures.threeClips())
        robot.tool("Text")
        rule.onNodeWithContentDescription("Keep changes").performClick()
        val text = TimelineOps.textItems(robot.project).single()
        // Bring the text's end on screen, select it on its lane (the first under the clips), drag its end.
        robot.scrubBy(-2 * robot.pxPerSecond, y = 5f)
        val playhead = platform.players.single().seeks.last()
        robot.timeline().performTouchInput { click(Offset(with(robot) { xAt(text.startUs + text.durationUs / 2, playhead) }, robot.laneY(0))) }
        rule.onNodeWithText("Edit").assertIsDisplayed()
        robot.timeline().performTouchInput {
            down(Offset(with(robot) { xAt(text.startUs + text.durationUs, playhead) }, robot.laneY(0)))
            repeat(6) { moveBy(Offset(-robot.pxPerSecond / 6, 0f), delayMillis = 30) }
            up()
        }
        val after = TimelineOps.textItems(robot.project).single()
        assertEquals(text.startUs, after.startUs)
        near(text.durationUs - SECOND, after.durationUs)
    }

    @Test fun CC_GEST_04_longPressThenDragReordersTheClips() {
        robot.open(Fixtures.threeClips())
        robot.timeline().performTouchInput { down(Offset(centerX + robot.pxPerSecond, robot.mainLaneY)) }
        rule.mainClock.advanceTimeBy(1_000)
        // Clips turn into 56 dp squares 6 dp apart: two slots to the right is 124 dp.
        robot.timeline().performTouchInput {
            repeat(4) { moveBy(Offset(31f * density, 0f), delayMillis = 40) }
            up()
        }
        assertEquals(listOf("b", "c", "a"), clips().map { it.assetId })
        assertTrue(HapticFeedbackType.LongPress in robot.haptics.ticks)
    }

    @Test fun CC_GEST_05_pinchingTheTimelineZoomsIt() {
        robot.open(Fixtures.threeClips())
        robot.timeline().performTouchInput {
            pinch(Offset(centerX - 30f, robot.mainLaneY), Offset(centerX - 90f, robot.mainLaneY),
                Offset(centerX + 30f, robot.mainLaneY), Offset(centerX + 90f, robot.mainLaneY), durationMillis = 400)
        }
        // Three times the zoom: the same finger travel now moves the playhead a third as far.
        robot.scrubBy(-270f)
        near(1_250_000, platform.players.single().seeks.last(), 60_000)
    }

    @Test fun CC_GEST_06_pinchAndDragOnThePreviewZoomAndMoveTheSelectedClip() {
        robot.open(Fixtures.threeClips())
        robot.tapClipAt(1 * SECOND)
        robot.preview().performTouchInput {
            pinch(center - Offset(20f, 0f), center - Offset(60f, 0f), center + Offset(20f, 0f), center + Offset(60f, 0f), durationMillis = 400)
        }
        // Fingers three times as far apart; the gesture only starts zooming past the touch slop.
        val zoomed = clips()[0].transform
        assertTrue(zoomed.scale in 1.8..3.0, "scale ${zoomed.scale}")
        assertEquals(0.0, zoomed.rotation, "a pinch does not tilt the picture")
        robot.preview().performTouchInput {
            down(center); repeat(5) { moveBy(Offset(10f, 0f), delayMillis = 30) }; up()
        }
        assertTrue(clips()[0].transform.x > zoomed.x + 0.05, "x ${clips()[0].transform.x}")
    }

    /** Two fingers 80 px apart around the middle of [node], turned by [degrees] in ten steps. */
    private fun twist(node: androidx.compose.ui.test.SemanticsNodeInteraction, degrees: Double) = node.performTouchInput {
        val c = center
        fun at(deg: Double, sign: Int) = c + Offset((sign * 40 * kotlin.math.cos(Math.toRadians(deg))).toFloat(), (sign * 40 * kotlin.math.sin(Math.toRadians(deg))).toFloat())
        down(0, at(0.0, -1)); down(1, at(0.0, 1))
        for (step in 1..10) { updatePointerTo(0, at(step * degrees / 10, -1)); updatePointerTo(1, at(step * degrees / 10, 1)); move(delayMillis = 30) }
        up(0); up(1)
    }

    @Test fun CC_AI_09_twistingTheSelectedPictureTurnsItAndOnADiamondKeysTheAngle() {
        robot.open(Fixtures.threeClips())
        robot.tapClipAt(1 * SECOND)
        twist(robot.preview(), 40.0)
        // The first 10 degrees only tell a twist from a pinch; the rest turns the picture.
        val turned = clips()[0].transform.rotation
        assertTrue(turned in 30.0..44.0, "rotation $turned")
        // With a diamond under the playhead the twist changes the diamond, not the clip.
        rule.onNodeWithContentDescription("Add keyframe").performClick()
        twist(robot.preview(), -40.0)
        val c = clips()[0]
        assertEquals(turned, c.transform.rotation)
        assertTrue(TimelineOps.transformAt(c.transform, c.keyframes, 0).rotation < turned - 20, "keyed ${TimelineOps.transformAt(c.transform, c.keyframes, 0).rotation}")
    }

    @Test fun CC_AI_09_diamondsOnTheTimelineJumpOnTapAndOpenThePanelOnLongPress() {
        robot.open(Fixtures.threeClips())
        robot.tapClipAt(1 * SECOND)
        rule.onNodeWithContentDescription("Add keyframe").performClick()
        // Two seconds on, a drag in the preview between diamonds makes a new one there.
        robot.scrubBy(-2 * robot.pxPerSecond, y = 5f)
        val at = platform.players.single().seeks.last()
        robot.preview().performTouchInput { down(center); repeat(5) { moveBy(Offset(10f, 0f), delayMillis = 30) }; up() }
        assertEquals(2, TimelineOps.keyframeTimes(clips()[0].keyframes).size)
        near(at, TimelineOps.keyframeTimes(clips()[0].keyframes)[1])
        // The first diamond sits on the clip's bottom edge, just inside its trim handle.
        val diamondY = with(rule.density) { (22f + 60f - 11f).dp.toPx() }
        val inside = with(rule.density) { 22.dp.toPx() }
        robot.timeline().performTouchInput { click(Offset(with(robot) { xAt(0, at) } + inside, diamondY)) }
        assertEquals(0L, platform.players.single().seeks.last())
        // The arrows walk from diamond to diamond.
        rule.onNodeWithContentDescription("Next keyframe").performClick()
        near(at, platform.players.single().seeks.last())
        rule.onNodeWithContentDescription("Next keyframe").assertIsNotEnabled()
        // A long press on a diamond opens its panel there.
        robot.timeline().performTouchInput { longClick(Offset(with(robot) { xAt(0, at) } + inside, diamondY)) }
        assertEquals(0L, platform.players.single().seeks.last())
        rule.onNodeWithText("Keyframes").assertIsDisplayed()
    }

    /** A text typed with the Text tool, its panel closed, so the preview holds it alone. */
    private fun addText(words: String = "Hello") {
        robot.open(Fixtures.threeClips())
        robot.tool("Text")
        rule.onNode(hasSetTextAction()).performTextReplacement(words)
        rule.onNodeWithContentDescription("Keep changes").performClick()
    }

    private fun text() = TimelineOps.textItems(robot.project).single()

    @Test fun CC_GEST_06_pinchAndTwistOnATextResizeAndRotateIt() {
        addText()
        rule.onNodeWithText("Hello").performTouchInput {
            pinch(center - Offset(15f, 0f), center - Offset(45f, 0f), center + Offset(15f, 0f), center + Offset(45f, 0f), durationMillis = 400)
        }
        val pinched = text().transform
        assertTrue(pinched.scale in 1.8..3.2, "scale ${pinched.scale}")
        assertEquals(0.0, pinched.rotation)
        // Two fingers 80 px apart turn 30 degrees about the text's centre.
        rule.onNodeWithText("Hello").performTouchInput {
            val c = center
            fun at(deg: Double, sign: Int) = c + Offset((sign * 40 * kotlin.math.cos(Math.toRadians(deg))).toFloat(), (sign * 40 * kotlin.math.sin(Math.toRadians(deg))).toFloat())
            down(0, at(0.0, -1)); down(1, at(0.0, 1))
            for (step in 1..10) { updatePointerTo(0, at(step * 3.0, -1)); updatePointerTo(1, at(step * 3.0, 1)); move(delayMillis = 30) }
            up(0); up(1)
        }
        val turned = text().transform.rotation
        assertTrue(turned in 22.0..34.0, "rotation $turned")
        // The text stays selected: a pinch whose fingers start beside it still sizes it.
        robot.preview().performTouchInput {
            pinch(Offset(centerX - 40f, height * 0.85f), Offset(centerX - 60f, height * 0.85f), Offset(centerX + 40f, height * 0.85f), Offset(centerX + 60f, height * 0.85f), durationMillis = 400)
        }
        assertTrue(text().transform.scale in pinched.scale * 1.3..pinched.scale * 1.6, "scale ${pinched.scale} -> ${text().transform.scale}")
        assertEquals(1, robot.project.tracks.flatMap { it.items }.count { it is app.clapchat.shared.model.TextItem })
    }

    /** Three clips with a face sticker over the first 3 s, in the middle of the picture, and a glitch from 0 to 2 s. */
    private fun withStickerAndEffect() = Fixtures.threeClips().let { p ->
        val withSticker = TimelineOps.addSticker(p, app.clapchat.shared.model.AssetRef("stk-face-laugh", "Laughing", MediaKind.Image, 0, 512, 486), 0, "face-laugh", "Laughing") { "st" }
        TimelineOps.addFx(withSticker, app.clapchat.shared.model.VideoFx.Glitch, 0) { "fx" }
    }

    private fun sticker() = TimelineOps.stickers(robot.project).single()

    @Test fun CC_GEST_06_aStickerIsDraggedTwistedAndPinchedOnThePreview() {
        robot.open(withStickerAndEffect())
        // A drag on the sticker picks it and moves it, though nothing was selected.
        robot.preview().performTouchInput { down(center); repeat(6) { moveBy(Offset(-6f, 8f), delayMillis = 30) }; up() }
        val moved = sticker().transform
        assertTrue(moved.x < 0.47 && moved.y > 0.53, "moved to ${moved.x}, ${moved.y}")
        rule.onNodeWithText("Animate").assertIsDisplayed()
        fun centre(w: Float, h: Float) = sticker().transform.let { Offset((it.x * w).toFloat(), (it.y * h).toFloat()) }
        // Two fingers on it turn it and size it.
        robot.preview().performTouchInput {
            val c = centre(width.toFloat(), height.toFloat())
            fun pt(deg: Double, sign: Int) = c + Offset((sign * 40 * kotlin.math.cos(Math.toRadians(deg))).toFloat(), (sign * 40 * kotlin.math.sin(Math.toRadians(deg))).toFloat())
            down(0, pt(0.0, -1)); down(1, pt(0.0, 1))
            for (step in 1..10) { updatePointerTo(0, pt(step * 3.0, -1)); updatePointerTo(1, pt(step * 3.0, 1)); move(delayMillis = 30) }
            up(0); up(1)
        }
        assertTrue(sticker().transform.rotation in 22.0..34.0, "rotation ${sticker().transform}")
        robot.preview().performTouchInput {
            val c = centre(width.toFloat(), height.toFloat())
            pinch(c - Offset(10f, 0f), c - Offset(20f, 0f), c + Offset(10f, 0f), c + Offset(20f, 0f), durationMillis = 400)
        }
        val pinched = sticker().transform.scale
        assertTrue(pinched in moved.scale * 1.6..moved.scale * 2.4, "scale ${moved.scale} -> $pinched")
    }

    @Test fun CC_GEST_03_stickersAndEffectsMoveAndStretchOnTheirRows() {
        robot.open(withStickerAndEffect())
        // The effect's row comes first under the clips, the sticker's after it.
        robot.timeline().performTouchInput { click(Offset(with(robot) { xAt(SECOND) }, robot.laneY(0))) }
        robot.timeline().performTouchInput {
            down(Offset(with(robot) { xAt(SECOND) }, robot.laneY(0)))
            repeat(6) { moveBy(Offset(robot.pxPerSecond / 6, 0f), delayMillis = 30) }
            up()
        }
        val fx = TimelineOps.fxItems(robot.project).single()
        near(SECOND, fx.startUs)
        assertEquals(2 * SECOND, fx.durationUs)
        // Its end brought on screen, the sticker is selected on its row and its end dragged a second on.
        robot.scrubBy(-2 * robot.pxPerSecond, y = 5f)
        val playhead = platform.players.single().seeks.last()
        robot.timeline().performTouchInput { click(Offset(with(robot) { xAt(2 * SECOND, playhead) }, robot.laneY(1))) }
        rule.onNodeWithText("Animate").assertIsDisplayed()
        robot.timeline().performTouchInput {
            down(Offset(with(robot) { xAt(3 * SECOND, playhead) } - 4f, robot.laneY(1)))
            repeat(6) { moveBy(Offset(robot.pxPerSecond / 6, 0f), delayMillis = 30) }
            up()
        }
        near(4 * SECOND, sticker().durationUs)
    }

    @Test fun CC_GEST_08_aDraggedTextSnapsToTheCentreWithATick() {
        addText()
        // First move it down, away from every snap line.
        rule.onNodeWithText("Hello").performTouchInput { down(center); repeat(6) { moveBy(Offset(0f, 15f), delayMillis = 30) }; up() }
        assertTrue(text().transform.y > 0.6, "y ${text().transform.y}")
        robot.haptics.ticks.clear()
        // Then 60 px right and back to 3 px from the centre line, inside the snap reach.
        rule.onNodeWithText("Hello").performTouchInput {
            down(center); repeat(5) { moveBy(Offset(12f, 0f), delayMillis = 30) }
            repeat(4) { moveBy(Offset(-12f, 0f), delayMillis = 30) }; moveBy(Offset(-9f, 0f), delayMillis = 30); up()
        }
        assertEquals(0.5, text().transform.x)
        // It started on the centre line, so the tick says it left it and snapped back.
        assertTrue(HapticFeedbackType.SegmentTick in robot.haptics.ticks)
    }

    @Test fun CC_GEST_10_doubleTapOnATextOpensItsPanel() {
        addText()
        rule.onNodeWithTag(TestTags.PANEL).assertDoesNotExist()
        rule.onNodeWithText("Hello").performTouchInput { doubleClick(center) }
        rule.onNodeWithTag(TestTags.PANEL).assertIsDisplayed()
        rule.onNode(hasSetTextAction()).assertTextContains("Hello")
    }

    @Test fun CC_GEST_07_draggingTheTimelineScrubsUnderTheFixedPlayhead() {
        robot.open(Fixtures.threeClips())
        rule.onNodeWithText("0:00.0 / 0:12.0").assertIsDisplayed()
        robot.scrubBy(-270f)
        rule.onNodeWithText("0:03.7 / 0:12.0").assertIsDisplayed()
        near(3_750_000, platform.players.single().seeks.last(), 30_000)
        robot.scrubBy(135f)
        rule.onNodeWithText("0:01.8 / 0:12.0").assertIsDisplayed()
    }

    /** A quick flick to the left that lifts while still moving; the clock is the test's own. */
    private fun flick() {
        robot.timeline().performTouchInput {
            down(Offset(300f, robot.mainLaneY))
            repeat(5) { moveBy(Offset(-40f, 0f), delayMillis = 10) }
            up()
        }
    }

    @Test fun CC_GEST_07_aFlickGlidesWithThePictureLiveAndATouchOnlyStopsIt() {
        robot.open(Fixtures.threeClips())
        val player = platform.players.single()
        rule.mainClock.autoAdvance = false
        flick()
        rule.mainClock.advanceTimeBy(64)
        val early = player.seeks.last()
        assertTrue(player.scrubbing, "the picture follows the glide")
        rule.mainClock.advanceTimeBy(64)
        val later = player.seeks.last()
        assertTrue(later > early, "$early $later")
        // A tap on the moving timeline stops it there and selects nothing.
        robot.timeline().performTouchInput { down(Offset(300f, robot.mainLaneY)); up() }
        rule.mainClock.advanceTimeBy(200)
        val stopped = player.seeks.last()
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals(stopped, player.seeks.last())
        assertTrue(!player.scrubbing, "standing still it plays as usual again")
        rule.mainClock.autoAdvance = true
        rule.onNodeWithText("Split").assertDoesNotExist()
    }

    @Test fun CC_GEST_07_aGlideEndsAtTheEndOfTheVideoAndPlayTakesOver() {
        robot.open(Fixtures.threeClips())
        val player = platform.players.single()
        repeat(4) { flick() }
        rule.waitForIdle()
        assertEquals(12 * SECOND, player.seeks.last())
        assertTrue(!player.scrubbing)
    }

    @Test fun CC_GEST_08_crossingAClipEdgeTicksAndTheTrimEdgeSnapsToThePlayhead() {
        robot.open(Fixtures.threeClips())
        robot.scrubBy(-324f, from = 350f) // 4.5 s, across the cut at 4 s
        assertTrue(HapticFeedbackType.SegmentTick in robot.haptics.ticks)
        robot.scrubBy(108f, from = 100f) // back to 3 s
        val playhead = platform.players.single().seeks.last()
        near(3 * SECOND, playhead)
        robot.haptics.ticks.clear()
        robot.tapClipAt(2 * SECOND, playheadUs = 3 * SECOND)
        // The first clip ends one second right of the playhead; drag that edge to 6 px from it.
        robot.timeline().performTouchInput {
            down(Offset(with(robot) { xAt(4 * SECOND, 3 * SECOND) } - 4f, robot.mainLaneY))
            repeat(6) { moveBy(Offset(-11f, 0f), delayMillis = 30) }
            up()
        }
        assertEquals(playhead, clips()[0].durationUs)
        assertTrue(HapticFeedbackType.SegmentTick in robot.haptics.ticks)
    }

    @Test fun CC_GEST_09_backClosesAToolPanelKeepingItsChange() {
        robot.open(Fixtures.threeClips())
        robot.tapClipAt(1 * SECOND)
        robot.tool("Speed")
        rule.onNodeWithTag(TestTags.PANEL).assertIsDisplayed()
        rule.onNodeWithText("2x").performClick()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithTag(TestTags.PANEL).assertDoesNotExist()
        rule.onNodeWithTag(TestTags.TIMELINE).assertIsDisplayed()
        assertEquals(2.0, clips()[0].speed)
    }

    @Test fun CC_GEST_09_swipingTheExportSheetDownClosesIt() {
        robot.open(Fixtures.threeClips())
        rule.onNodeWithText("Export").performClick()
        rule.onNodeWithText("Export video").assertIsDisplayed()
        rule.onNodeWithText("Rendered on your server, saved to your gallery.").performTouchInput { swipeDown(endY = bottom + 700f, durationMillis = 200) }
        rule.onNodeWithText("Export video").assertDoesNotExist()
    }

    @Test fun CC_GEST_11_swipingTheToolbarRevealsTheLastTools() {
        robot.open(Fixtures.threeClips())
        robot.tapClipAt(1 * SECOND)
        rule.onNodeWithText("Keyframe").assertIsNotDisplayed()
        rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
        rule.onNodeWithText("Keyframe").assertIsDisplayed()
    }

    @Test fun CC_EDIT_11_deleteAndDuplicateShowWithoutSwipingTheToolbar() {
        robot.open(Fixtures.threeClips())
        robot.tapClipAt(1 * SECOND)
        listOf("Split", "Speed", "Delete", "Duplicate").forEach { rule.onNodeWithText(it).assertIsFullyOnScreen() }
        rule.onNodeWithText("Duplicate").performClick()
        assertEquals(listOf("a", "a", "b", "c"), clips().map { it.assetId })
        rule.onNodeWithText("Delete").performClick()
        assertEquals(listOf("a", "b", "c"), clips().map { it.assetId })
    }

    /** Displayed is not enough: a button cut by the screen's edge counts as displayed too. */
    private fun SemanticsNodeInteraction.assertIsFullyOnScreen() {
        val node = assertIsDisplayed().fetchSemanticsNode()
        assertEquals(node.size.width.toFloat(), node.boundsInRoot.width, 0.5f, "the whole button shows")
    }

    @Test fun CC_GEST_12_aToolPanelTakesTheTimelinesPlaceAndThePictureStays() {
        robot.open(Fixtures.threeClips())
        robot.tapClipAt(1 * SECOND)
        robot.tool("Adjust")
        rule.onNodeWithTag(TestTags.PANEL).assertIsDisplayed()
        rule.onNodeWithTag(TestTags.PREVIEW).assertIsDisplayed()
        rule.onNodeWithTag(TestTags.TIMELINE).assertDoesNotExist()
        rule.onNodeWithContentDescription("Keep changes").performClick()
        rule.onNodeWithTag(TestTags.TIMELINE).assertIsDisplayed()
    }
}
