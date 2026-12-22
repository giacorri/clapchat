package app.clapchat.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.EditorModel
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.app.plain
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.OriginalsList
import app.clapchat.shared.api.ServerFolder
import app.clapchat.shared.api.ServerVideo
import app.clapchat.shared.model.TimelineOps
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

private sealed interface OriginalsState {
    data object Loading : OriginalsState
    data class Ready(val list: OriginalsList) : OriginalsState
    data class Failed(val message: String) : OriginalsState
}

/**
 * The videos on the server's own disks, folder by folder. Adding one puts it after the clip at the playhead and leaves the
 * panel open: the next one goes after it, so a day's shots are added in a row.
 */
@Composable
fun OriginalsPanel(app: AppModel, model: EditorModel, playheadUs: Long) {
    var folder by remember { mutableStateOf(app.originalsFolder) }
    var attempt by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf<OriginalsState>(OriginalsState.Loading) }
    var added by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var after by remember { mutableStateOf<String?>(null) }
    fun open(path: String?) { folder = path; app.originalsFolder = path; failure = null; state = OriginalsState.Loading; attempt++ }

    LaunchedEffect(folder, attempt) {
        while (true) {
            val c = app.client() ?: return@LaunchedEffect
            val list = runCatching { c.originals(folder) }.getOrElse { state = OriginalsState.Failed(it.plain()); return@LaunchedEffect }
            state = OriginalsState.Ready(list)
            // The server goes on reading long folders after its first answer.
            if (list.videos.none { it.readable && it.durationUs == null }) break
            delay(2_000)
        }
    }
    LaunchedEffect(added) { if (added != null) { delay(1400); added = null } }

    failure?.let { Banner(it, color = Palette.danger); Spacer(Modifier.height(8.dp)) }
    val list = (state as? OriginalsState.Ready)?.list
    list?.folder?.let { here ->
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            list.parent?.let { up -> IconButton(Icons.Back, stringResource(Res.string.originals_up), { open(up.ifEmpty { null }) }) }
            Icon(Icons.Folder, null, tint = Palette.textSecondary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(here.name, style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    // One height in every folder, so the panel never jumps under the finger.
    Column(Modifier.fillMaxWidth().height(248.dp)) {
        when (val s = state) {
            OriginalsState.Loading -> repeat(3) { Skeleton(Modifier.fillMaxWidth().height(72.dp).padding(vertical = 4.dp)) }
            is OriginalsState.Failed -> {
                Text(s.message, style = Type.body.copy(color = Palette.textSecondary))
                Spacer(Modifier.height(8.dp))
                SecondaryButton(stringResource(Res.string.retry), { state = OriginalsState.Loading; attempt++ }, icon = Icons.Replay)
                if (folder != null) {
                    Spacer(Modifier.height(8.dp))
                    SecondaryButton(stringResource(Res.string.originals_up), { open(null) }, icon = Icons.Folder)
                }
            }
            is OriginalsState.Ready -> {
                val offline = s.list.folders.isNotEmpty() && s.list.folders.all { it.offline }
                if (offline) {
                    Text(stringResource(Res.string.originals_offline_body), style = Type.body.copy(color = Palette.textSecondary))
                    Spacer(Modifier.height(8.dp))
                    SecondaryButton(stringResource(Res.string.retry), { state = OriginalsState.Loading; attempt++ }, icon = Icons.Replay)
                    Spacer(Modifier.height(8.dp))
                }
                if (s.list.folders.isEmpty() && s.list.videos.isEmpty())
                    Text(stringResource(Res.string.originals_empty), style = Type.body.copy(color = Palette.textSecondary))
                LazyColumn(Modifier.fillMaxWidth()) {
                    items(s.list.folders, key = { "f" + it.path }) { f -> FolderRow(f) { open(f.path) } }
                    items(s.list.videos, key = { "v" + it.path }) { v ->
                        VideoRow(app, v, added == v.path) {
                            failure = null
                            added = v.path
                            val at = after?.takeIf { id -> TimelineOps.clips(model.project).any { it.id == id } } ?: TimelineOps.clipAt(model.project, playheadUs)?.first?.id
                            model.addOriginal(v, at, onAdded = { after = it }) { failure = it; added = null }
                        }
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    Text(stringResource(Res.string.originals_note), style = Type.caption)
}

@Composable
private fun FolderRow(folder: ServerFolder, onOpen: () -> Unit) {
    PressScale(onOpen, Modifier.testTag(TestTags.original(folder.name)), enabled = !folder.offline) { m ->
        Row(m.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(64.dp, 48.dp).clip(RoundedCornerShape(10.dp)).background(Palette.control), contentAlignment = Alignment.Center) {
                Icon(Icons.Folder, null, tint = Palette.text, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(12.dp))
            Text(folder.name, style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (folder.offline) Text(stringResource(Res.string.originals_offline), style = Type.caption.copy(color = Palette.warning))
        }
    }
}

@Composable
private fun VideoRow(app: AppModel, video: ServerVideo, justAdded: Boolean, onAdd: () -> Unit) {
    val picture by produceState<ImageBitmap?>(null, video.path, video.date) {
        if (video.readable) value = runCatching { app.images.server("${ApiPaths.ORIGINAL_THUMBNAIL}?path=${video.path.encodeURLParameter()}") }.getOrNull()
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).testTag(TestTags.original(video.name)), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(64.dp, 48.dp).clip(RoundedCornerShape(10.dp)).background(Palette.control), contentAlignment = Alignment.Center) {
            val p = picture
            if (p != null) Image(p, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(Icons.Play, null, tint = Palette.textSecondary, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(shotAt(video.date), style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val length = video.durationUs
            Text(
                when {
                    !video.readable -> stringResource(Res.string.originals_unreadable)
                    length == null -> stringResource(Res.string.originals_reading)
                    else -> "${formatTime(length, withTenths = false)} · ${video.name}"
                },
                style = Type.caption.copy(fontFeatureSettings = "tnum"), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (!video.readable) return@Row
        Spacer(Modifier.width(8.dp))
        PressScale(onAdd, Modifier.testTag(TestTags.originalAdd(video.name)), enabled = video.durationUs != null) { m ->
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

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** `2026-01-31T14:07:24` as "31 Jan 2026, 14:07"; anything else as it came. */
internal fun shotAt(date: String): String {
    val (day, time) = date.split('T').takeIf { it.size == 2 } ?: return date
    val (y, m, d) = day.split('-').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 3 } ?: return date
    return "$d ${MONTHS.getOrNull(m - 1) ?: return date} $y, ${time.take(5)}"
}
