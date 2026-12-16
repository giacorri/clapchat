package app.clapchat.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.clapchat.app.AppModel
import app.clapchat.app.EditorSessions
import app.clapchat.shared.model.Project

sealed interface Screen {
    data object Pairing : Screen
    data object Projects : Screen
    data class Editor(val project: Project, val pickOnOpen: Boolean = false) : Screen
    data object Settings : Screen
}

/**
 * Keeps the current screen across activity recreation (rotation, text size, dark mode). The editor is
 * saved as its project id and comes back as the editor still open on it ([EditorSessions]); the cached
 * copy is only for a process the system restarted, and the editor checks it against the server.
 */
internal fun screenSaver(model: AppModel): Saver<Screen, String> = Saver(
    save = {
        when (it) {
            Screen.Pairing -> "pairing"
            Screen.Projects -> "projects"
            Screen.Settings -> "settings"
            is Screen.Editor -> "editor:${it.project.id}"
        }
    },
    restore = { text ->
        when {
            text == "pairing" -> Screen.Pairing
            text == "settings" -> Screen.Settings
            text.startsWith("editor:") -> {
                val id = text.removePrefix("editor:")
                val project = EditorSessions.live(id) ?: model.cachedProject(id) ?: Project(id = id, name = "", createdAt = 0, updatedAt = 0, revision = -1)
                Screen.Editor(project)
            }
            else -> Screen.Projects
        }
    },
)

/** Shared-element scopes, passed down so any screen can join a transition. */
@OptIn(ExperimentalSharedTransitionApi::class)
class Transitions(val shared: SharedTransitionScope, val visibility: AnimatedVisibilityScope)

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun App(model: AppModel, pendingPairUri: String? = null, onPairUriConsumed: () -> Unit = {}, backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit) {
    val settings by model.settings.collectAsState()
    var screen by rememberSaveable(stateSaver = screenSaver(model)) { mutableStateOf<Screen>(if (settings.paired) Screen.Projects else Screen.Pairing) }
    var pairMessage by remember { mutableStateOf<String?>(null) }
    // The editor lives until its screen is left, not until the activity is rebuilt.
    LaunchedEffect(screen) { EditorSessions.keepOnly((screen as? Screen.Editor)?.project?.id) }

    LaunchedEffect(pendingPairUri) {
        val uri = pendingPairUri ?: return@LaunchedEffect
        model.pairFromUri(uri) { r ->
            pairMessage = r.fold({ null }, { it.message })
            if (r.isSuccess) screen = Screen.Projects
        }
        onPairUriConsumed()
    }

    // Back leaves every screen but the first one; "Pair again" returns to Settings, where it came from.
    backHandler(screen !is Screen.Projects && (screen !is Screen.Pairing || settings.paired)) {
        screen = when {
            screen is Screen.Pairing -> Screen.Settings
            settings.paired -> Screen.Projects
            else -> Screen.Pairing
        }
    }

    ClapchatTheme {
        Box(Modifier.fillMaxSize().background(Palette.background)) {
            SharedTransitionLayout {
                AnimatedContent(
                    targetState = screen,
                    contentKey = { it::class },
                    transitionSpec = {
                        val forward = targetState !is Screen.Projects
                        if (initialState is Screen.Editor || targetState is Screen.Editor) {
                            // The shared cover carries the motion; the rest only fades.
                            fadeIn(tween(Motion.LONG)) togetherWith fadeOut(tween(Motion.MEDIUM))
                        } else {
                            (slideInHorizontally(tween(Motion.LONG)) { if (forward) it / 4 else -it / 4 } + fadeIn(tween(Motion.LONG))) togetherWith
                                (slideOutHorizontally(tween(Motion.LONG)) { if (forward) -it / 4 else it / 4 } + fadeOut(tween(Motion.MEDIUM)))
                        }
                    },
                    label = "screens",
                ) { s ->
                    val tr = Transitions(this@SharedTransitionLayout, this@AnimatedContent)
                    when (s) {
                        Screen.Pairing -> PairingScreen(model, pairMessage, onBack = { screen = Screen.Settings }) { screen = Screen.Projects }
                        Screen.Projects -> ProjectsScreen(
                            model, tr,
                            onOpen = { screen = Screen.Editor(it) },
                            onNew = { screen = Screen.Editor(it, pickOnOpen = true) },
                            onSettings = { screen = Screen.Settings },
                        )
                        is Screen.Editor -> EditorScreen(model, s.project, s.pickOnOpen, tr) { screen = Screen.Projects }
                        Screen.Settings -> SettingsScreen(model, onBack = { screen = Screen.Projects }, onUnpaired = { screen = Screen.Pairing })
                    }
                }
            }
        }
    }
}
