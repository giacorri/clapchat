package app.clapchat.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.EditorModel
import app.clapchat.app.MediaSource
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.app.plain
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.LibraryItem
import app.clapchat.shared.api.LibraryKind
import app.clapchat.shared.model.AudioRole
import app.clapchat.shared.model.MediaKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource


/** Where the library stands while the panel is open. */
private sealed interface LibraryState {
    data object Loading : LibraryState
    data class Ready(val items: List<LibraryItem>) : LibraryState
    data class Failed(val message: String) : LibraryState
}

/**
 * Music or sound effects from the built-in library: a mood (or family) to narrow the list, each piece heard with
 * one tap before it is added at the playhead. Music from the phone sits beside the library.
 */
@Composable
fun LibraryPanel(app: AppModel, model: EditorModel, kind: LibraryKind, playheadUs: Long, onAdded: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf<LibraryState>(app.library?.let { LibraryState.Ready(it) } ?: LibraryState.Loading) }
    LaunchedEffect(attempt) {
        val c = app.client() ?: run { if (app.library == null) state = LibraryState.Failed(""); return@LaunchedEffect }
        runCatching { c.library() }
            .onSuccess { app.library = it; state = LibraryState.Ready(it) }
            .onFailure { e -> if (app.library == null) state = LibraryState.Failed(e.plain()) }
    }
    val listener = remember { app.platform.createListener() }
    DisposableEffect(listener) { onDispose { listener?.release() } }
    val playing by (listener?.playing ?: remember { kotlinx.coroutines.flow.MutableStateFlow<String?>(null) }).collectAsState()
    val progress by (listener?.progress ?: remember { kotlinx.coroutines.flow.MutableStateFlow(0f) }).collectAsState()
    var category by remember(kind) { mutableStateOf(app.libraryCategory[kind]) }
    var added by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(added) { if (added != null) { delay(1400); added = null } }

    if (kind == LibraryKind.Music) {
        SecondaryButton(stringResource(Res.string.audio_from_phone), {
            listener?.stop()
            app.platform.pickMedia(setOf(MediaKind.Audio)) { list -> list.firstOrNull()?.let { model.addAudioFile(it, playheadUs, AudioRole.Music); onAdded() } }
        }, Modifier.fillMaxWidth().testTag(TestTags.FROM_PHONE), icon = Icons.FromPhone)
        Spacer(Modifier.height(12.dp))
    }
    failure?.let { Banner(it, color = Palette.danger); Spacer(Modifier.height(8.dp)) }
    when (val s = state) {
        LibraryState.Loading -> repeat(4) { Skeleton(Modifier.fillMaxWidth().height(56.dp).padding(vertical = 4.dp)) }
        is LibraryState.Failed -> {
            Text(stringResource(Res.string.audio_library_offline), style = Type.body.copy(color = Palette.textSecondary))
            Spacer(Modifier.height(8.dp))
            SecondaryButton(stringResource(Res.string.retry), { state = LibraryState.Loading; attempt++ }, icon = Icons.Replay)
        }
        is LibraryState.Ready -> {
            val mine = s.items.filter { it.kind == kind }
            if (mine.isEmpty()) {
                EmptyLibrary(kind)
                return
            }
            val categories = mine.map { it.category }.distinct()
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip(stringResource(Res.string.audio_all), category == null, { category = null; app.libraryCategory.remove(kind) },
                    icon = if (kind == LibraryKind.Music) Icons.Music else Icons.SoundEffect)
                categories.forEach { c ->
                    Chip(c, category == c, { category = c; app.libraryCategory[kind] = c }, icon = categoryIcon(c))
                }
            }
            Spacer(Modifier.height(8.dp))
            // One height whatever the mood picked, so the panel never jumps under the finger; a row cut at the bottom
            // says the list goes on.
            Column(Modifier.fillMaxWidth().height(212.dp).verticalScroll(rememberScrollState())) {
            mine.filter { category == null || it.category == category }.forEach { item ->
                LibraryRow(
                    item, playing == item.id, if (playing == item.id) progress else 0f, added == item.id,
                    onListen = {
                        val l = listener ?: return@LibraryRow
                        if (playing == item.id) l.stop()
                        else app.client()?.let { c -> l.play(item.id, MediaSource(c.url(ApiPaths.libraryAudio(item.id)), app.authHeaders())) }
                    },
                    onAdd = {
                        listener?.stop()
                        failure = null
                        added = item.id
                        // The check shows for a moment, then the panel gives the timeline back with the new sound selected.
                        model.addLibrary(item, playheadUs, onAdded = { scope.launch { delay(450); onAdded() } }) { failure = it; added = null }
                    },
                )
            }
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(Res.string.audio_free_to_use), style = Type.caption)
        }
    }
}


@Composable
private fun EmptyLibrary(kind: LibraryKind) {
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(if (kind == LibraryKind.Music) Icons.Music else Icons.SoundEffect, null, tint = Palette.textSecondary, modifier = Modifier.size(32.dp))
        Spacer(Modifier.height(8.dp))
        Text(stringResource(Res.string.audio_library_empty), style = Type.body.copy(color = Palette.textSecondary))
    }
}

/** One piece: a round button to hear it (its ring fills as it plays), its name, mood and length, and Add. */
@Composable
private fun LibraryRow(item: LibraryItem, playing: Boolean, progress: Float, justAdded: Boolean, onListen: () -> Unit, onAdd: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).testTag(TestTags.libraryRow(item.id)), verticalAlignment = Alignment.CenterVertically) {
        PressScale(onListen) { m ->
            Box(m.size(48.dp), contentAlignment = Alignment.Center) {
                val bg by animateColorAsState(if (playing) Palette.accent.copy(alpha = 0.18f) else Palette.control, label = "listen")
                Box(Modifier.size(44.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
                    AnimatedContent(playing, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "listenIcon") { on ->
                        Icon(if (on) Icons.Pause else Icons.Play, stringResource(if (on) Res.string.audio_stop_listening else Res.string.audio_listen),
                            tint = if (on) Palette.accent else Palette.text, modifier = Modifier.size(20.dp))
                    }
                }
                if (playing) ProgressRing(progress, Modifier.size(44.dp), stroke = 2.5.dp)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(item.title, style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${item.category} · ${formatTime(item.durationUs, withTenths = item.durationUs < 10_000_000)} · ${item.author}", style = Type.caption,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        PressScale(onAdd, Modifier.testTag(TestTags.libraryAdd(item.id))) { m ->
            val bg by animateColorAsState(if (justAdded) Palette.success else Palette.accent, label = "add")
            Row(m.heightIn(min = 40.dp).clip(RoundedCornerShape(12.dp)).background(bg).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                AnimatedContent(justAdded, transitionSpec = { scaleIn() + fadeIn() togetherWith fadeOut() }, label = "addIcon") { done ->
                    if (done) DrawnCheck(Modifier.size(16.dp), color = Palette.onAccent)
                    else Icon(Icons.Plus, null, tint = Palette.onAccent, modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.width(6.dp))
                Text(stringResource(if (justAdded) Res.string.audio_added else Res.string.audio_add), style = Type.label, color = Palette.onAccent)
            }
        }
    }
}

/** The library's moods and families drawn as icons; a name this build does not know gets the plain note or burst. */
fun categoryIcon(category: String): ImageVector = when (category.lowercase()) {
    "upbeat" -> Icons.Upbeat
    "chill" -> Icons.Chill
    "happy" -> Icons.Happy
    "epic" -> Icons.Epic
    "dreamy" -> Icons.Dreamy
    "funky" -> Icons.Funky
    "emotional" -> Icons.Emotional
    "suspense" -> Icons.Suspense
    "whoosh" -> Icons.Whoosh
    "pop" -> Icons.Pop
    "click" -> Icons.Click
    "bell" -> Icons.Bell
    "crowd" -> Icons.Crowd
    "impact" -> Icons.Impact
    "fun" -> Icons.Happy
    "tech" -> Icons.Tech
    else -> Icons.Music
}
