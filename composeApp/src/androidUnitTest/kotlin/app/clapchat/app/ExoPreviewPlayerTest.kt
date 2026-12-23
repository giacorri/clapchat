package app.clapchat.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.test.core.app.ApplicationProvider
import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ExoPreviewPlayerTest {
    private val video = FakeExoPlayer()
    private val project = Project(
        id = "preview",
        name = "Preview",
        createdAt = 0,
        updatedAt = 0,
        tracks = listOf(Track("main", TrackKind.Video, listOf(
            Clip("a", "first", 0, 2_000_000, volume = 0.5),
            Clip("b", "second", 0, 4_000_000, speed = 2.0, muted = true),
        ))),
    )

    private fun source(id: String) = MediaSource("https://example.test/$id.mp4")

    private val music = FakeExoPlayer()

    /**
     * The first player of a JVM loads Media3's real source factories, which is slow under load. runTest's
     * limit is wall clock, so that cost is paid here, outside it, and the tests only run virtual time.
     */
    @Before fun loadMedia3Classes() {
        val player = ExoPreviewPlayer(ApplicationProvider.getApplicationContext(), FakeExoPlayer().player, FakeExoPlayer().player,
            StandardTestDispatcher())
        player.setTimeline(project, ::source)
        player.release()
    }

    private inline fun TestScope.withPlayer(video: FakeExoPlayer = this@ExoPreviewPlayerTest.video, pictures: PreviewPictures = PreviewPictures(), test: (ExoPreviewPlayer) -> Unit) {
        val player = ExoPreviewPlayer(ApplicationProvider.getApplicationContext(), video.player, music.player,
            StandardTestDispatcher(testScheduler), pictures)
        try {
            test(player)
        } finally {
            player.release()
        }
    }

    @Test fun networkDropRetriesWithBackoffAndPreservesPlaybackIntentAndPosition() = runTest {
        withPlayer { player ->
            player.setTimeline(project, ::source)
            player.play()
            video.changeState(Player.STATE_READY)
            video.positionMs = 800
            video.failNetwork()
            assertTrue(player.isReconnecting.value)
            assertTrue(player.isPlaying.value)
            assertEquals(800_000L, player.positionUs.value)
            advanceTimeBy(499)
            assertEquals(1, video.prepares.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(Prepare(0, 800, true), video.prepares.last())

            video.failNetwork()
            player.pause()
            player.seekTo(2_500_000)
            advanceTimeBy(999)
            assertEquals(2, video.prepares.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(Prepare(1, 1000, false), video.prepares.last())
            video.changeState(Player.STATE_READY)
            assertFalse(player.isReconnecting.value)
            assertFalse(player.isPlaying.value)
            assertEquals(2_500_000L, player.positionUs.value)

            video.failNetwork()
            advanceTimeBy(500)
            runCurrent()
            assertEquals(4, video.prepares.size)
        }
    }

    @Test fun musicComesBackWithTheVideoAfterANetworkDrop() = runTest {
        val withMusic = project.copy(tracks = project.tracks + Track(TimelineOps.MUSIC_TRACK_ID, TrackKind.Audio,
            listOf(AudioItem("m", "song", 0, 0, 6_000_000))))
        withPlayer { player ->
            player.setTimeline(withMusic, ::source)
            assertEquals(1, music.prepares.size)
            player.play()
            video.changeState(Player.STATE_READY)
            music.failNetwork()
            video.failNetwork()
            advanceTimeBy(500)
            runCurrent()
            assertEquals(2, video.prepares.size)
            assertEquals(2, music.prepares.size)
        }
    }

    @Test fun CC_AUDIO_03_aSoundStartsUnderThePlayheadAtItsOwnPointAndStopsWithTheVideo() = runTest {
        val voice = FakeExoPlayer()
        val withVoice = project.copy(tracks = project.tracks + Track("${TimelineOps.SOUND_TRACK_PREFIX}1", TrackKind.Audio,
            listOf(AudioItem("v", "take", 3_000_000, 500_000, 2_500_000, volume = 0.8, role = app.clapchat.shared.model.AudioRole.Voice))))
        val player = ExoPreviewPlayer(ApplicationProvider.getApplicationContext(), video.player, music.player,
            StandardTestDispatcher(testScheduler)) { voice.player }
        try {
            player.setTimeline(withVoice, ::source)
            assertTrue(voice.prepares.isEmpty(), "a sound far from the playhead waits")
            player.play()
            video.changeState(Player.STATE_READY)
            video.discontinuityTo(1, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
            // Clip b starts at 2 s and plays at 2x: its source 0.4 s is the timeline's 2.2 s, 2 s is 3 s.
            video.positionMs = 400
            advanceTimeBy(32)
            assertEquals(1, voice.prepares.size, "readied just before it starts")
            assertFalse(voice.playingNow)
            video.positionMs = 2000
            advanceTimeBy(32)
            assertTrue(voice.playingNow)
            assertEquals(0.8f, voice.volume)
            player.setProjectLevel(0f)
            assertEquals(0f, voice.volume, "recording a voice-over silences the project")
            player.pause()
            assertFalse(voice.playingNow)
        } finally {
            player.release()
        }
    }

    @Test fun anErrorRetryingCannotFixStopsCalmlyAndPlayPreparesAgain() = runTest {
        withPlayer { player ->
            player.setTimeline(project, ::source)
            player.play()
            video.changeState(Player.STATE_READY)
            video.fail(PlaybackException.ERROR_CODE_DECODING_FAILED)
            assertTrue(player.isStopped.value)
            assertFalse(player.isReconnecting.value)
            assertFalse(player.isPlaying.value)
            advanceTimeBy(10_000)
            assertEquals(1, video.prepares.size)
            player.play()
            assertFalse(player.isStopped.value)
            assertEquals(2, video.prepares.size)
        }
    }

    @Test fun positionDiscontinuityAppliesIncomingClipSpeedAndVolumeInBothDirections() = runTest {
        withPlayer { player ->
            player.setTimeline(project, ::source)
            assertEquals(PlaybackParameters(1f), video.parameters)
            assertEquals(0.5f, video.volume)
            video.discontinuityTo(1, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
            assertEquals(PlaybackParameters(2f), video.parameters)
            assertEquals(0f, video.volume)
            video.discontinuityTo(0, Player.DISCONTINUITY_REASON_SEEK)
            assertEquals(PlaybackParameters(1f), video.parameters)
            assertEquals(0.5f, video.volume)
        }
    }

    @Test fun CC_EDIT_05_aCurvedClipSeeksAndReadsItsPositionThroughTheCurveAndChangesSpeedAsItPlays() = runTest { curvedClip(muted = true) }

    /** With sound, each sample carries its own speed (PreviewSpeeds): the player's must not fight it. */
    @Test fun CC_EDIT_05_theSpeedOfACurvedClipWithSoundIsLeftToItsSound() = runTest { curvedClip(muted = false) }

    private fun TestScope.curvedClip(muted: Boolean) {
        val p = TimelineOps.setSpeedCurve(TimelineOps.updateClip(project, "a") { it.copy(muted = muted) }, "a", app.clapchat.shared.model.SpeedCurve(listOf(
            app.clapchat.shared.model.SpeedPoint(0, 1.0), app.clapchat.shared.model.SpeedPoint(1_000_000, 4.0), app.clapchat.shared.model.SpeedPoint(2_000_000, 0.5))))
        val c = TimelineOps.clips(p).first()
        withPlayer { player ->
            player.setTimeline(p, ::source)
            val half = c.localAt(1_000_000)
            player.seekTo(half)
            assertEquals(0, video.seeks.last().first)
            assertEquals(1_000.0, video.seeks.last().second.toDouble(), 1.0)
            assertEquals(4.0, video.parameters.speed.toDouble(), 0.2)
            player.play()
            video.changeState(Player.STATE_READY)
            video.positionMs = 1_990
            advanceTimeBy(100); runCurrent()
            assertEquals(if (muted) 0.5 else 4.0, video.parameters.speed.toDouble(), if (muted) 0.03 else 0.2)
            assertEquals(c.localAt(1_990_000).toDouble(), player.positionUs.value.toDouble(), 2_000.0)
            // The next clip starts where the curve ends.
            player.seekTo(c.durationUs + 500_000)
            assertEquals(1 to 1_000L, video.seeks.last())
            player.pause()
        }
    }

    @Test fun aClipOnAProxyKeyframePlaysStraightOnAndAMutedClipBringsNoSound() = runTest {
        val clips = Project(id = "cuts", name = "Cuts", createdAt = 0, updatedAt = 0, tracks = listOf(Track("main", TrackKind.Video, listOf(
            Clip("onGrid", "proxy", 1_000_000, 2_000_000),
            Clip("between", "proxy", 350_000, 1_950_000, muted = true),
            Clip("local", "phone", 1_000_000, 2_000_000),
        ))))
        val sources = { id: String ->
            if (id == "proxy") MediaSource("https://example.test/proxy.mp4", keyframeEveryUs = Limits.PROXY_KEYFRAME_US)
            else MediaSource("file:///phone.mp4")
        }
        withPlayer { player ->
            player.setTimeline(clips, sources)
            val (onGrid, between, local) = video.sources
            // Media3 would restart the decoders where a clip starts between keyframes: only a file without regular ones lets it.
            assertEquals(listOf(true, true, false), video.sources.map { it.mediaItem.clippingConfiguration.startsAtKeyFrame })
            assertFalse(onGrid is FilteringMediaSource)
            assertTrue(between is FilteringMediaSource)
            assertFalse(local is FilteringMediaSource)

            val unmuted = clips.copy(tracks = listOf(clips.tracks[0].copy(items = clips.tracks[0].items.map { (it as Clip).copy(muted = false) })))
            player.setTimeline(unmuted, sources)
            assertEquals(2, video.playlists)
            assertFalse(video.sources[1] is FilteringMediaSource)
        }
    }

    @Test fun seekBeforeTimelineSurvivesUntilTheRequestedClipHasLoaded() = runTest {
        withPlayer { player ->
            player.seekTo(500_000)
            player.seekTo(2_750_000)
            player.setTimeline(project) { null }
            player.setTimeline(project) { if (it == "first") source(it) else null }
            player.pause()
            assertEquals(2_750_000L, player.positionUs.value)
            assertTrue(video.seeks.isEmpty())
            player.setTimeline(project, ::source)
            assertEquals(listOf(1 to 1500L), video.seeks)
            assertEquals(Prepare(1, 1500, false), video.prepares.last())
        }
    }

    @Test fun endOfPlaylistStopsSamplingAndClearsPlayingState() = runTest {
        withPlayer { player ->
            player.setTimeline(project, ::source)
            player.play()
            video.changeState(Player.STATE_READY)
            video.positionMs = 1500
            advanceTimeBy(32)
            assertEquals(1_500_000L, player.positionUs.value)
            video.discontinuityTo(1, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
            video.positionMs = 4000
            video.changeState(Player.STATE_ENDED, notifyIsPlaying = false)
            assertEquals(4_000_000L, player.positionUs.value)
            assertFalse(player.isPlaying.value)
            val samplesAtEnd = video.positionReads
            advanceTimeBy(100)
            assertEquals(samplesAtEnd, video.positionReads)
        }
    }

    @Test fun activityRecreationResumesTheSameClipAndPosition() {
        // Activities are built outside runTest: its 60 s limit is wall clock and Robolectric's real work would count.
        val before = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val saved = Bundle()
        runTest {
            withPlayer { player ->
                player.usePlaybackStateRegistry(before.get().savedStateRegistry)
                player.setTimeline(project, ::source)
                player.seekTo(2_750_000)
                player.play()
                video.changeState(Player.STATE_READY)
                before.pause().saveInstanceState(saved)
            }
        }
        before.stop().destroy()

        val after = Robolectric.buildActivity(ComponentActivity::class.java).create(saved)
        val recreatedVideo = FakeExoPlayer()
        runTest {
            withPlayer(recreatedVideo) { player ->
                player.usePlaybackStateRegistry(after.get().savedStateRegistry)
                player.setTimeline(project, ::source)
                assertEquals(Prepare(1, 1500, true), recreatedVideo.prepares.single())
                assertEquals(2_750_000L, player.positionUs.value)
                assertTrue(player.isPlaying.value)
            }
        }
        after.destroy()
    }

    /**
     * A hardware decoder lives in another process and keeps asking the app for picture buffers. Once Android freezes the
     * hidden app those calls fail, and a Qualcomm Codec2 decoder then fills the preview with green and black blocks
     * (seen on a Redmi Note 10 Pro, Android 16). So no decoder may outlive the screen being shown.
     */
    @Test fun aHiddenEditorHoldsNoDecoderAndComesBackPausedAtTheSamePicture() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        runTest {
            withPlayer { player ->
                player.followLifecycle(activity.get().lifecycle)
                player.setTimeline(project, ::source)
                player.seekTo(2_750_000)
                player.play()
                video.changeState(Player.STATE_READY)
                assertTrue(player.isPlaying.value)

                activity.pause().stop()
                assertEquals(1, video.stops)
                assertEquals(1, music.stops)
                assertEquals(Player.STATE_IDLE, video.player.playbackState)
                assertFalse(player.isPlaying.value)

                // An edit synced while hidden loads the new clips but no decoder.
                val prepared = video.prepares.size
                player.setTimeline(project.copy(tracks = listOf(project.tracks.single().copy(items = project.tracks.single().items.reversed()))), ::source)
                player.play()
                assertEquals(prepared, video.prepares.size)
                assertFalse(video.player.playWhenReady)

                activity.start().resume()
                assertEquals(Prepare(1, 750, false), video.prepares.last())
                assertEquals(2_750_000L, player.positionUs.value)
                assertFalse(player.isPlaying.value)
            }
        }
        activity.pause().stop().destroy()
    }

    @Test fun aRotationWhilePlayingPlaysOnButLeavingTheAppDoesNot() {
        for (rotating in listOf(true, false)) {
            val before = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val saved = Bundle()
            runTest {
                withPlayer(FakeExoPlayer()) { player ->
                    player.usePlaybackStateRegistry(before.get().savedStateRegistry)
                    player.setTimeline(project, ::source)
                    player.play()
                    player.onBackground(rotating)
                    before.pause().stop().saveInstanceState(saved)
                }
            }
            before.destroy()
            val after = Robolectric.buildActivity(ComponentActivity::class.java).create(saved)
            val recreated = FakeExoPlayer()
            runTest {
                withPlayer(recreated) { player ->
                    player.usePlaybackStateRegistry(after.get().savedStateRegistry)
                    player.setTimeline(project, ::source)
                    assertEquals(rotating, recreated.prepares.single().playWhenReady, "rotating=$rotating")
                }
            }
            after.destroy()
        }
    }

    private data class Prepare(val index: Int, val positionMs: Long, val playWhenReady: Boolean)

    @Test fun CC_GEST_07_aFastDragAimsAtKeyframesAndTheFingerStopsOnTheExactPicture() = runTest {
        withPlayer { player ->
            player.setTimeline(project, ::source)
            player.setScrubbing(true)
            assertTrue(video.scrubbing)
            player.seekTo(33_000)
            assertEquals(SeekParameters.EXACT, video.aim)
            player.seekTo(700_000)
            assertEquals(SeekParameters.CLOSEST_SYNC, video.aim)
            val before = video.seeks.size
            player.setScrubbing(false)
            assertFalse(video.scrubbing)
            assertEquals(SeekParameters.EXACT, video.aim)
            assertEquals(listOf(0 to 700L), video.seeks.drop(before))
            // Outside a drag every jump, however long, lands on its own picture.
            player.seekTo(2_600_000)
            assertEquals(SeekParameters.EXACT, video.aim)
            player.setScrubbing(true)
            player.play()
            assertFalse(video.scrubbing)
        }
    }

    @Test fun CC_GEST_07_aLatePictureIsStoodInForByTheTimelinesOwn() = runTest {
        val pictures = PreviewPictures()
        withPlayer(pictures = pictures) { player ->
            val asked = ArrayList<Pair<String, Long>>()
            val still = Still(androidx.compose.ui.graphics.ImageBitmap(10, 10), androidx.compose.ui.unit.IntRect(0, 0, 1, 10))
            player.stills = { id, at -> asked += id to at; still }
            player.setTimeline(project, ::source)
            player.seekTo(100_000)
            player.setScrubbing(true)
            player.seekTo(200_000)
            assertEquals(null, pictures.still)
            android.os.SystemClock.sleep(250)
            player.seekTo(3_000_000)
            assertEquals(listOf("second" to 2_000_000L), asked)
            assertEquals(still, pictures.still)
            assertEquals(PreviewPicture("b", "second"), pictures.onScreen)
            // The view redraws with nothing new, then the video's own picture comes up.
            pictures.show(null, videoArrived = true)
            assertEquals(still, pictures.still)
            pictures.sending(PreviewPicture("b", "second"))
            pictures.show(null, videoArrived = true)
            assertEquals(null, pictures.still)
            // A finger that rested moves on: nothing has been late since.
            android.os.SystemClock.sleep(250)
            player.seekTo(3_100_000)
            assertEquals(null, pictures.still)
            pictures.sending(PreviewPicture("b", "second"))
            pictures.show(null, videoArrived = true)
            // Pulling on at the start asks at most twice, roughly and exactly: a jump to where the player is brings no picture.
            player.seekTo(0)
            val jumps = video.seeks.size
            pictures.sending(PreviewPicture("a", "first"))
            pictures.show(null, videoArrived = true)
            repeat(3) { android.os.SystemClock.sleep(150); player.seekTo(0) }
            assertTrue(video.seeks.size <= jumps + 1)
            player.seekTo(300_000)
            assertEquals(null, pictures.still)
        }
    }

    @Test fun CC_EDIT_05_aNewSpeedShowsThePictureUnderThePausedPlayhead() = runTest {
        withPlayer { player ->
            player.setTimeline(project, ::source)
            player.seekTo(400_000)
            val c = TimelineOps.clips(project).first()
            player.setTimeline(TimelineOps.setSpeed(project, c.id, 2.0), ::source)
            assertEquals(0 to 800L, video.seeks.last())
            assertEquals(400_000L, player.positionUs.value)
        }
    }

    private class FakeExoPlayer {
        private var listener: Player.Listener? = null
        private var state = Player.STATE_IDLE
        private var index = 0
        private var playWhenReady = false
        private val playing get() = playWhenReady && state == Player.STATE_READY
        /** Playing, or would be once loaded: a sound player is never made ready by the test. */
        val playingNow get() = playWhenReady && state != Player.STATE_IDLE
        var positionMs = 0L
        var positionReads = 0
        var parameters = PlaybackParameters.DEFAULT
        var volume = 1f
        val prepares = mutableListOf<Prepare>()
        var stops = 0
        var scrubbing = false
        var aim: SeekParameters = SeekParameters.EXACT
        private var items = 0
        var sources: List<androidx.media3.exoplayer.source.MediaSource> = emptyList()
        var playlists = 0
        val seeks = mutableListOf<Pair<Int, Long>>()

        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
            when (method.name) {
                "addListener" -> listener = args[0] as Player.Listener
                "setRepeatMode", "release", "setTrackSelectionParameters" -> Unit
                "getTrackSelectionParameters" -> androidx.media3.common.TrackSelectionParameters.DEFAULT
                "stop" -> { stops++; changeState(Player.STATE_IDLE) }
                "setMediaSources" -> {
                    @Suppress("UNCHECKED_CAST")
                    sources = args[0] as List<androidx.media3.exoplayer.source.MediaSource>
                    playlists++
                    items = sources.size
                    index = 0
                    positionMs = 0
                }
                "setMediaSource" -> items = 1
                "clearMediaItems" -> items = 0
                "isScrubbingModeEnabled" -> scrubbing
                "setScrubbingModeEnabled" -> scrubbing = args[0] as Boolean
                "setSeekParameters" -> aim = args[0] as SeekParameters
                "setPlayWhenReady" -> Unit.also { setPlayWhenReady(args[0] as Boolean) }
                "seekTo" -> {
                    if (args.size == 1) positionMs = args[0] as Long
                    else {
                        index = args[0] as Int
                        positionMs = args[1] as Long
                        seeks += index to positionMs
                    }
                }
                "prepare" -> {
                    prepares += Prepare(index, positionMs, playWhenReady)
                    changeState(Player.STATE_BUFFERING)
                }
                "getPlayWhenReady" -> playWhenReady
                "getPlaybackState" -> state
                "isPlaying" -> playing
                "getCurrentMediaItemIndex" -> index
                "getCurrentPosition" -> {
                    positionReads++
                    positionMs
                }
                "getMediaItemCount" -> items
                "getPlaybackParameters" -> parameters
                "setPlaybackParameters" -> parameters = args[0] as PlaybackParameters
                "setVolume" -> volume = args[0] as Float
                "pause" -> setPlayWhenReady(false)
                else -> error("Unexpected player method: ${method.name}")
            }
        } as ExoPlayer

        private fun setPlayWhenReady(next: Boolean) {
            val wasPlaying = playing
            if (next != playWhenReady) {
                playWhenReady = next
                listener?.onPlayWhenReadyChanged(next, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                if (wasPlaying != playing && state != Player.STATE_ENDED) listener?.onIsPlayingChanged(playing)
            }
        }

        fun changeState(next: Int, notifyIsPlaying: Boolean = true) {
            val wasPlaying = playing
            state = next
            listener?.onPlaybackStateChanged(next)
            if (notifyIsPlaying && wasPlaying != playing) listener?.onIsPlayingChanged(playing)
        }

        fun failNetwork() = fail(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)

        fun fail(code: Int) {
            listener?.onPlayerError(PlaybackException("Failed", IOException(), code))
            changeState(Player.STATE_IDLE)
        }

        fun discontinuityTo(next: Int, reason: Int) {
            val old = positionInfo()
            index = next
            positionMs = 0
            listener!!.onPositionDiscontinuity(old, positionInfo(), reason)
        }

        private fun positionInfo() = Player.PositionInfo(null, index, null, null, index, positionMs, positionMs, C.INDEX_UNSET, C.INDEX_UNSET)
    }
}
