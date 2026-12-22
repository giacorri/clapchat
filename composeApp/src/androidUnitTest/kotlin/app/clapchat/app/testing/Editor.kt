package app.clapchat.app.testing

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import app.clapchat.app.AppModel
import app.clapchat.app.LocalMedia
import app.clapchat.app.ui.ClapchatTheme
import app.clapchat.app.ui.EditorScreen
import app.clapchat.app.ui.Palette
import app.clapchat.app.ui.Transitions
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps

/**
 * Compose resources find their strings through a content provider the app's manifest declares;
 * Robolectric does not start providers, so tests start this one before any string is read.
 */
fun initComposeResources() {
    // The provider class is internal to the library, hence the lookup by name.
    @Suppress("UNCHECKED_CAST")
    val provider = Class.forName("org.jetbrains.compose.resources.AndroidContextProvider") as Class<android.content.ContentProvider>
    org.robolectric.Robolectric.setupContentProvider(provider)
}

/**
 * The open editor outlives its screen (it survives rotation, see EditorSessions) and only leaving the
 * editor in App closes it. Tests share one process and often the same project id, so each one closes
 * what an earlier test left open; otherwise it would get that test's editor, edits and history back.
 */
fun closeEditorSessions() {
    app.clapchat.app.EditorSessions.keepOnly(null)
    app.clapchat.app.ChatSessions.clear()
}

/** Records the haptic ticks the UI asks for. */
class RecordingHaptics : HapticFeedback {
    val ticks = mutableListOf<HapticFeedbackType>()
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { ticks += hapticFeedbackType }
}

object Fixtures {
    const val SECOND = 1_000_000L

    /** Three 4 s landscape clips, a b c, on a 9:16 project; revision 1 so the editor opens it at once. */
    fun threeClips(): Project {
        val refs = listOf("a", "b", "c").map { AssetRef(it, "$it.mp4", MediaKind.Video, 4 * SECOND, 1920, 1080, true) }
        var n = 0
        return TimelineOps.addMedia(Project(id = "p1", name = "Holiday", createdAt = 0, updatedAt = 0, revision = 1), refs, id = { "id${++n}" })
    }

    fun three4KClips(): Project {
        val project = threeClips()
        val (width, height) = project.format.size(app.clapchat.shared.api.ExportPreset.FourK.request.shortSide)
        return project.copy(assets = project.assets.map { it.copy(width = width, height = height) })
    }

    fun media(name: String, kind: MediaKind = MediaKind.Video, seconds: Long = 3) =
        LocalMedia("file:///sdcard/$name", name, if (kind == MediaKind.Audio) "audio/mp4" else "video/mp4", 100_000, kind,
            if (kind == MediaKind.Image) 0 else seconds * SECOND, if (kind == MediaKind.Audio) 0 else 1080, if (kind == MediaKind.Audio) 0 else 1920, kind != MediaKind.Image)
}

/** The editor as the app shows it, with the shared-element scopes it needs and recorded haptics. */
@OptIn(ExperimentalSharedTransitionApi::class)
fun ComposeContentTestRule.setEditor(app: AppModel, project: Project, haptics: HapticFeedback = RecordingHaptics(), onClose: () -> Unit = {}) {
    initComposeResources()
    closeEditorSessions()
    setContent { EditorHost(app, project, haptics, onClose) }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun EditorHost(app: AppModel, project: Project, haptics: HapticFeedback = RecordingHaptics(), onClose: () -> Unit = {}) {
    CompositionLocalProvider(LocalHapticFeedback provides haptics) {
        ClapchatTheme {
            Box(Modifier.fillMaxSize().background(Palette.background)) {
                SharedTransitionLayout {
                    // Only for the AnimatedVisibilityScope the editor's shared elements need, as in App.
                    AnimatedContent(project, label = "test") { shown ->
                        EditorScreen(app, shown, pickOnOpen = false, tr = Transitions(this@SharedTransitionLayout, this@AnimatedContent), onClose = onClose)
                    }
                }
            }
        }
    }
}
