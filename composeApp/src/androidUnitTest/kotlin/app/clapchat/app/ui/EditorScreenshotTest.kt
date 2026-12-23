package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.click
import androidx.compose.ui.geometry.Offset
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.testing.EditorRobot
import app.clapchat.app.testing.FakePlatform
import app.clapchat.app.testing.FakeServer
import app.clapchat.app.testing.Fixtures
import app.clapchat.app.testing.Fixtures.SECOND
import app.clapchat.shared.api.ExportPreset
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.TextPreset
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.ToolKind
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Visual regression on the key screens. Goldens live in src/androidUnitTest/screenshots (mdpi, so
 * they stay small); `./gradlew :composeApp:recordRoborazziDebug` rewrites them after a wanted change,
 * `verifyRoborazziDebug` fails on any other.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class EditorScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val allTools = listOf(ToolKind.Reverse, ToolKind.Freeze, ToolKind.SlowMotion, ToolKind.Denoise, ToolKind.Reframe,
        ToolKind.Captions, ToolKind.CutSilences, ToolKind.FlipH, ToolKind.FlipV, ToolKind.Stabilize, ToolKind.RemoveBackground)

    private fun editor(paired: Boolean = false, setUp: (FakeServer) -> Unit = {}): EditorRobot {
        val project = Fixtures.threeClips()
        val server = if (paired) FakeServer(allTools, holdsSubject = true, keepsStill = true).also { it.projects[project.id] = project; setUp(it) } else null
        val robot = EditorRobot(rule, FakePlatform(server), project.id)
        if (paired) robot.connect()
        robot.open(project)
        return robot
    }

    private fun shot(name: String) = rule.onRoot().captureRoboImage("src/androidUnitTest/screenshots/$name.png")

    @Test fun editorIdle() { editor(); shot("editor") }

    /** Two overlays at the same time, a short one inside a long one: a row each, so their names never print over each other. */
    @Test fun CC_OVER_01_overlaysAtTheSameTimeTakeARowEach() {
        var p = Fixtures.threeClips()
        p = TimelineOps.addOverlay(p, AssetRef("o1", "raccoon in front.mov", MediaKind.Video, 3 * SECOND, 1080, 1920), 0, id = { "short" })
        p = TimelineOps.addOverlay(p, AssetRef("o2", "raccoon, eyes and yawn.mov", MediaKind.Video, 10 * SECOND, 1080, 1920), 0, id = { "long" })
        val robot = EditorRobot(rule, FakePlatform(null), p.id)
        robot.open(p)
        shot("timeline_overlays")
        // Each is dragged on its own row; the other stays.
        robot.timeline().performTouchInput { click(Offset(centerX + 1f * robot.pxPerSecond, robot.laneY(0))) }
        robot.timeline().performTouchInput {
            down(Offset(centerX + 1f * robot.pxPerSecond, robot.laneY(0))); repeat(6) { moveBy(Offset(robot.pxPerSecond / 6, 0f), delayMillis = 30) }; up()
        }
        val starts = TimelineOps.overlays(robot.project).associate { it.id to it.startUs }
        kotlin.test.assertTrue(starts.getValue("short") in 900_000L..1_100_000L, "$starts")
        kotlin.test.assertEquals(0L, starts["long"])
    }

    @Test fun editorClipSelected() { editor(paired = true).tapClipAt(1 * SECOND); shot("editor_clip_selected") }

    /** The agent's chat after one answer: the request, the reply with its change count and Replay. */
    @Test fun chatAfterAnAnswer() {
        val project = Fixtures.threeClips()
        val server = FakeServer(allTools).also { it.projects[project.id] = project }
        server.agentEdits = listOf("set_clip_speed" to { p -> app.clapchat.shared.model.TimelineOps.setSpeed(p, app.clapchat.shared.model.TimelineOps.clips(p)[1].id, 2.0) })
        server.agentReply = "The second clip now plays twice as fast, so the video is 2 seconds shorter."
        val robot = EditorRobot(rule, FakePlatform(server), project.id)
        robot.connect()
        robot.open(project)
        robot.tool("Agent")
        robot.work.awaitUntil(what = "the suggestions") { rule.onAllNodesWithText("Make the second clip twice as fast").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Make the second clip twice as fast").performClick()
        robot.work.awaitUntil(what = "the answer") { rule.onAllNodesWithText("1 change").fetchSemanticsNodes().isNotEmpty() }
        rule.mainClock.advanceTimeBy(1_000)
        shot("chat_answer")
    }

    /** Before the first message: the hint and three requests to try. */
    @Test fun chatEmpty() {
        val project = Fixtures.threeClips()
        val server = FakeServer(allTools).also { it.projects[project.id] = project }
        val robot = EditorRobot(rule, FakePlatform(server), project.id)
        robot.connect()
        robot.open(project)
        robot.tool("Agent")
        robot.work.awaitUntil(what = "the suggestions") { rule.onAllNodesWithText("Try").fetchSemanticsNodes().isNotEmpty() }
        rule.mainClock.advanceTimeBy(1_000)
        shot("chat_empty")
    }

    @Test @Config(qualifiers = "w760dp-h360dp-mdpi") fun editorLandscape() { editor(); shot("editor_landscape") }

    private fun clipPanel(tool: String, name: String, paired: Boolean = false) {
        val robot = editor(paired)
        robot.tapClipAt(1 * SECOND)
        robot.tool(tool)
        shot(name)
    }

    @Test fun panelSpeed() = clipPanel("Speed", "panel_speed")
    /** Montage on the clip, a point of it picked; the small curve on the clip in the timeline. */
    @Test fun panelSpeedCurve() {
        val robot = editor()
        robot.tapClipAt(1 * SECOND)
        robot.tool("Speed")
        rule.onNodeWithText("Curve").performClick()
        rule.onNodeWithText("Montage").performClick()
        robot.idle()
        shot("panel_speed_curve")
    }
    @Test fun panelVolume() = clipPanel("Volume", "panel_volume")
    @Test fun panelAdjust() = clipPanel("Adjust", "panel_adjust")
    @Test fun panelCrop() = clipPanel("Crop", "panel_crop", paired = true)
    @Test fun panelTransition() = clipPanel("Transition", "panel_transition")
    @Test fun panelSlowMotion() = clipPanel("Slow-mo", "panel_slowmo", paired = true)
    @Test fun panelStabilize() = clipPanel("Stabilize", "panel_stabilize", paired = true)

    /** Subject picked: the box over the preview, its corners, the hint and the button in the panel. */
    @Test fun panelStabilizeSubject() {
        val robot = editor(paired = true)
        robot.tapClipAt(1 * SECOND)
        robot.tool("Stabilize")
        rule.onNodeWithText("Subject").performClick()
        robot.idle()
        shot("panel_stabilize_subject")
    }

    /** Medium picked while the server works: the ring on its tile, real progress and Stop, the thin bar on the clip. */
    @Test fun panelStabilizeWorking() {
        val robot = editor(paired = true) { it.holdTools = true; it.toolResult = { _, _ -> null } }
        robot.tapClipAt(1 * SECOND)
        robot.tool("Stabilize")
        rule.onNodeWithText("Medium").performClick()
        robot.idle()
        shot("panel_stabilize_working")
    }

    /** A colour behind the person: the four backdrops drawn, the swatches, the compare button once it is done. */
    @Test fun panelRemoveBackground() {
        val robot = editor(paired = true) { s ->
            s.toolResult = { req, _ ->
                app.clapchat.shared.api.ToolResult(
                    asset = app.clapchat.shared.model.AssetRef("a-cut", "a-cut.mov", app.clapchat.shared.model.MediaKind.Video, 4 * SECOND, 1920, 1080, true,
                        origin = app.clapchat.shared.model.AssetOrigin("a", req.tool, 0, 4 * SECOND, fix = req.fix)),
                    sourceInUs = 0, sourceOutUs = 4 * SECOND)
            }
        }
        robot.tapClipAt(1 * SECOND)
        robot.tool("Remove BG")
        rule.onNodeWithText("Colour").performClick()
        robot.awaitProject { p -> app.clapchat.shared.model.TimelineOps.clips(p)[0].assetId == "a-cut" }
        shot("panel_remove_bg")
    }

    /** What stands still kept over nothing: the choice of what to keep, and each backdrop drawn with a toy on a ledge. */
    @Test fun panelRemoveBackgroundStill() {
        val robot = editor(paired = true) { s ->
            s.toolResult = { req, _ ->
                app.clapchat.shared.api.ToolResult(
                    asset = app.clapchat.shared.model.AssetRef("a-cut", "a-cut.mov", app.clapchat.shared.model.MediaKind.Video, 4 * SECOND, 1920, 1080, true,
                        origin = app.clapchat.shared.model.AssetOrigin("a", req.tool, 0, 4 * SECOND, fix = req.fix)),
                    sourceInUs = 0, sourceOutUs = 4 * SECOND)
            }
        }
        robot.tapClipAt(1 * SECOND)
        robot.tool("Remove BG")
        rule.onNodeWithText("What stands still").performClick()
        robot.idle()
        rule.onNodeWithText("None").performClick()
        robot.awaitProject { p -> app.clapchat.shared.model.TimelineOps.clips(p)[0].assetId == "a-cut" }
        shot("panel_remove_bg_still")
    }

    /**
     * The first clip selected with three keyframes, the playhead walked onto the last by the arrows: the diamonds
     * on its tile (the one under the playhead lit) and the crossfade into the next clip over the stretch it takes.
     */
    @Test fun timelineKeyframesAndTransition() {
        var p = Fixtures.threeClips()
        val first = app.clapchat.shared.model.TimelineOps.clips(p)[0].id
        listOf(1_500_000L, 2_500_000L, 3_500_000L).forEach { p = app.clapchat.shared.model.TimelineOps.toggleKeyframe(p, first, it) }
        p = app.clapchat.shared.model.TimelineOps.setTransition(p, first, app.clapchat.shared.model.TransitionKind.Crossfade, 1_000_000)
        val robot = EditorRobot(rule, FakePlatform(), p.id)
        robot.open(p)
        robot.tapClipAt(1 * SECOND)
        repeat(3) { rule.onNodeWithContentDescription("Next keyframe").performClick() }
        shot("timeline_keyframes")
    }

    /**
     * Sounds on their rows: the first clip's sound taken out under it with a pop after it, library music across the
     * video, a voice-over further on; each in its colour with its labelled pill and the server's waveform, and the
     * clips' own sound along their bottom. The voice-over is selected.
     */
    private fun soundsEditor(): EditorRobot {
        val server = FakeServer(allTools)
        var p = Fixtures.threeClips()
        val first = TimelineOps.clips(p)[0].id
        p = TimelineOps.extractAudio(p, first, id = { "s1" })
        val song = AssetRef("lib-music-upbeat-sunny", "Sunny steps.m4a", MediaKind.Audio, 32 * SECOND, hasAudio = true)
        val voice = AssetRef("v1", "Voice 1.m4a", MediaKind.Audio, 5 * SECOND, hasAudio = true)
        val pop = AssetRef("lib-sfx-pop", "Pop.m4a", MediaKind.Audio, SECOND / 2, hasAudio = true)
        p = TimelineOps.addAudio(p, song, 0, app.clapchat.shared.model.AudioRole.Music, id = { "m1" })
        p = TimelineOps.setVolume(p, "m1", 0.6)
        p = TimelineOps.addVoice(p, voice, 2 * SECOND, id = { "s2" })
        p = TimelineOps.addAudio(p, pop, 5 * SECOND, app.clapchat.shared.model.AudioRole.Effect, id = { "s3" })
        listOf("a", "b", "c").forEach { server.addAsset(it, Fixtures.media("$it.mp4", seconds = 4)) }
        listOf(song, voice, pop).forEach { server.addAsset(it.id, Fixtures.media(it.name, MediaKind.Audio, seconds = (it.durationUs / SECOND).coerceAtLeast(1L))) }
        server.projects[p.id] = p
        val robot = EditorRobot(rule, FakePlatform(server), p.id)
        robot.connect()
        robot.open(p)
        robot.idle()
        return robot
    }

    @Test fun timelineSounds() {
        val robot = soundsEditor()
        robot.timeline().performTouchInput { click(Offset(centerX + 2.3f * robot.pxPerSecond, robot.laneY(2))) }
        rule.mainClock.advanceTimeBy(2_000)
        shot("timeline_sounds")
    }

    /** A selected sound dragged down: lifted under the finger, a dashed outline where it will land. */
    @Test fun timelineSoundDrag() {
        val robot = soundsEditor()
        robot.scrubBy(-4 * robot.pxPerSecond, y = 5f)
        robot.timeline().performTouchInput { click(Offset(robot.run { xAt(5_200_000, 4 * SECOND) }, robot.laneY(0))) }
        robot.timeline().performTouchInput {
            down(Offset(robot.run { xAt(5_200_000, 4 * SECOND) }, robot.laneY(0)))
            repeat(8) { moveBy(Offset(-robot.pxPerSecond / 16, (robot.laneY(3) - robot.laneY(0)) / 8), delayMillis = 30) }
        }
        rule.mainClock.advanceTimeBy(500)
        shot("timeline_sound_drag")
    }

    /** The Audio tools: music, sound effects, voice-over and extract, each with its icon. */
    @Test fun audioTools() { editor().tool("Audio"); shot("audio_tools") }

    /** The music library: moods drawn as icons, a piece being heard with its ring filling, Add on each. */
    /** The Stickers panel on its first family, each drawing loaded from the server. */
    @Test fun panelStickers() {
        val robot = editor(paired = true)
        robot.tool("Stickers")
        robot.work.awaitUntil(what = "the sticker drawings") { rule.onAllNodesWithContentDescription("Laughing").fetchSemanticsNodes().isNotEmpty() }
        robot.idle(); rule.mainClock.advanceTimeBy(1_000)
        shot("panel_stickers")
    }

    /** Effects, each tile playing on the clip's frame (a plain colour here: the test player has no picture). */
    @Test fun panelEffects() {
        val robot = editor(paired = true)
        robot.tool("Effects")
        rule.mainClock.advanceTimeBy(1_000)
        shot("panel_effects")
    }

    /** A face sticker over the picture, selected, and a glitch over the first two seconds on its own row. */
    private fun stickerEditor(): EditorRobot {
        val server = FakeServer(allTools)
        var p = Fixtures.threeClips()
        p = app.clapchat.shared.model.TimelineOps.addSticker(p, AssetRef("stk-face-laugh", "Laughing", MediaKind.Image, 0, 512, 486), 0, "face-laugh", "Laughing") { "st" }
        p = app.clapchat.shared.model.TimelineOps.updateSticker(p, "st") { it.copy(transform = it.transform.copy(x = 0.62, y = 0.4, rotation = -12.0)) }
        p = app.clapchat.shared.model.TimelineOps.addFx(p, app.clapchat.shared.model.VideoFx.Glitch, 0) { "fx" }
        server.projects[p.id] = p
        server.addAsset("stk-face-laugh", app.clapchat.app.LocalMedia("file:///stk.png", "Laughing.png", "image/png", 1000, MediaKind.Image, 0, 512, 486, false))
        val robot = EditorRobot(rule, FakePlatform(server), p.id)
        robot.connect()
        robot.app.knowAsset(app.clapchat.shared.api.Asset("stk-face-laugh", "Laughing.png", MediaKind.Image, 1000, app.clapchat.shared.api.AssetState.Ready, 0, 512, 486))
        robot.open(p)
        robot.preview().performTouchInput { click(Offset(width * 0.62f, height * 0.4f)) }
        robot.work.awaitUntil(what = "the sticker picture") { rule.onAllNodesWithText("Animate").fetchSemanticsNodes().isNotEmpty() }
        robot.idle(); rule.mainClock.advanceTimeBy(1_000)
        return robot
    }

    @Test fun editorStickerAndEffect() { stickerEditor(); shot("editor_sticker_effect") }

    @Test fun panelStickerAnimate() {
        val robot = stickerEditor()
        robot.tool("Animate")
        rule.onNodeWithTag(TestTags.motion("in", "Pop")).performClick()
        rule.mainClock.advanceTimeBy(1_000)
        shot("panel_sticker_animate")
    }

    /** The originals on the server: the camera's folder with a picture, date and length for each, one not read yet. */
    @Test fun panelOriginals() {
        val day = app.clapchat.shared.api.ServerFolder("/disk/2026-01-31", "2026-01-31")
        fun video(n: Int, us: Long?) = app.clapchat.shared.api.ServerVideo("/disk/2026-01-31/VID_000$n.mp4", "VID_000$n.mp4", 7_000_000_000, "2026-01-31T1$n:07:24", us, 3840, 2880, true)
        val robot = editor(paired = true) { it.originals = mapOf("" to app.clapchat.shared.api.OriginalsList(day, "",
            folders = listOf(app.clapchat.shared.api.ServerFolder("/disk/2026-01-31/evening", "evening")), videos = listOf(video(4, 728 * SECOND), video(3, 22 * SECOND), video(2, null)))) }
        robot.tool("Originals")
        robot.idle(); rule.mainClock.advanceTimeBy(1_000)
        shot("panel_originals")
    }

    @Test fun panelOriginalsOffline() {
        val robot = editor(paired = true) { it.originals = mapOf("" to app.clapchat.shared.api.OriginalsList(folders = listOf(app.clapchat.shared.api.ServerFolder("/disk", "Camera disk", offline = true)))) }
        robot.tool("Originals")
        robot.idle(); rule.mainClock.advanceTimeBy(1_000)
        shot("panel_originals_offline")
    }

    /** A tool of minutes says so and waits for Start. */
    @Test fun toolAsk() {
        val robot = editor(paired = true) { it.estimate = app.clapchat.shared.api.ToolEstimate(260) }
        robot.tapClipAt(1 * SECOND)
        rule.onNodeWithTag(TestTags.TOOLS).performTouchInput { swipeLeft() }
        robot.tool("Reverse")
        robot.idle(); rule.mainClock.advanceTimeBy(1_000)
        shot("tool_ask")
    }

    @Test fun panelMusicLibrary() {
        val robot = editor(paired = true)
        robot.tool("Audio"); robot.tool("Music")
        robot.platform.listener.play("music-chill-tide", app.clapchat.app.MediaSource("x"))
        robot.platform.listener.progress.value = 0.4f
        rule.mainClock.advanceTimeBy(1_000)
        shot("panel_music_library")
    }

    @Test fun panelSoundEffects() {
        val robot = editor(paired = true)
        robot.tool("Audio"); robot.tool("Sound effects")
        rule.mainClock.advanceTimeBy(1_000)
        shot("panel_sound_effects")
    }

    /** Voice-over: the big record button, the mute choice and the one line of help, over the timeline. */
    @Test fun voiceOverBar() { editor().apply { tool("Audio") }.tool("Voice-over"); rule.mainClock.advanceTimeBy(1_000); shot("voice_over") }

    /** The microphone was refused: the agent beside a struck microphone and the way to the settings. */
    @Test fun voiceOverNoMicrophone() {
        val robot = editor()
        robot.platform.recorder.allowed = false
        robot.tool("Audio"); robot.tool("Voice-over")
        rule.onNodeWithContentDescription("Record").performClick()
        rule.mainClock.advanceTimeBy(1_000)
        shot("voice_over_no_microphone")
    }

    @Test fun panelKeyframe() {
        val robot = editor()
        robot.tapClipAt(1 * SECOND)
        rule.onNodeWithContentDescription("Add keyframe").performClick()
        robot.tool("Keyframe")
        shot("panel_keyframe")
    }

    private fun textPanel(tab: String, name: String, then: () -> Unit = {}) {
        editor().tool("Text")
        rule.onNodeWithText(tab).performClick()
        then()
        shot(name)
    }

    @Test fun panelText() = textPanel("Styles", "panel_text")
    @Test fun panelTextFont() = textPanel("Font", "panel_text_font")
    @Test fun panelTextColour() = textPanel("Colour", "panel_text_colour") { rule.onNodeWithText("Letters").performClick() }
    @Test fun panelTextPicker() = textPanel("Colour", "panel_text_picker") {
        rule.onNodeWithText("Letters").performClick()
        rule.onNodeWithContentDescription("Pick any colour").performClick()
    }

    /** Three looks on the picture: a font, an outline, a box, a turned text. */
    @Test fun previewStyledTexts() {
        var p = Fixtures.threeClips()
        listOf(Triple(TextPreset.Poster, 0.25, -8.0), Triple(TextPreset.Sign, 0.5, 0.0), Triple(TextPreset.Note, 0.75, 6.0)).forEachIndexed { i, (look, y, angle) ->
            p = TimelineOps.addText(p, look.name, 0) { "t$i" }
            p = TimelineOps.updateText(p, "t$i") { it.copy(style = look.applyTo(it.style).copy(size = 0.06), transform = it.transform.copy(y = y, rotation = angle)) }
        }
        EditorRobot(rule, FakePlatform(null), p.id).open(p)
        shot("preview_styled_texts")
    }
    @Test fun panelFormat() { editor().tool("Format"); shot("panel_format") }
    @Test fun panelCaptions() { editor(paired = true).tool("Captions"); shot("panel_captions") }
    @Test fun panelSilences() { editor(paired = true).tool("Silences"); shot("panel_silences") }

    @Test fun exportSheet() {
        editor()
        rule.onNodeWithText("Export").performClick()
        rule.waitForIdle()
        captureScreenRoboImage("src/androidUnitTest/screenshots/export_sheet.png")
    }

    @Test fun CC_EXPORT_03_exportSheetWith4KSelected() {
        val project = Fixtures.three4KClips()
        val preset = ExportPreset.FourK
        val server = FakeServer(maxExportShortSide = preset.request.shortSide).also { it.projects[project.id] = project }
        val robot = EditorRobot(rule, FakePlatform(server), project.id)
        robot.connect()
        robot.open(project)
        rule.onNodeWithText("Export").performClick()
        rule.onNodeWithText(preset.label).performScrollTo().performClick()
        rule.onNodeWithText("2160 × 3840").assertExists()
        rule.waitForIdle()
        captureScreenRoboImage("src/androidUnitTest/screenshots/export_sheet_4k.png")
    }
}
