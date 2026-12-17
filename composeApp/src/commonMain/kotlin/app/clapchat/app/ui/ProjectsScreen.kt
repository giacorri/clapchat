package app.clapchat.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.ProjectSummary
import app.clapchat.shared.model.Project
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalFoundationApi::class)
@Composable
fun ProjectsScreen(model: AppModel, tr: Transitions, onOpen: (Project) -> Unit, onNew: (Project) -> Unit, onSettings: () -> Unit) {
    val projects by model.projects.collectAsState()
    val error by model.listError.collectAsState()
    val haptics = LocalHapticFeedback.current
    var confirmDelete by remember { mutableStateOf<ProjectSummary?>(null) }
    var undoable by remember { mutableStateOf<Pair<ProjectSummary, Int>?>(null) }
    var opening by remember { mutableStateOf<String?>(null) }
    val newName = stringResource(Res.string.projects_default_name, "")

    LaunchedEffect(Unit) { model.refreshProjects() }

    // Deleting is undoable for a few seconds; only then the server is told.
    LaunchedEffect(undoable) {
        val (s, _) = undoable ?: return@LaunchedEffect
        delay(4_000)
        model.deleteProject(s.id)
        undoable = null
    }

    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 120.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(span = { GridItemSpan(2) }) {
                Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(Res.string.projects_title), style = Type.title, modifier = Modifier.weight(1f))
                    val reach by model.reach.collectAsState()
                    ConnectionDot(reach, Modifier.padding(end = 4.dp))
                    IconButton(Icons.Settings, stringResource(Res.string.settings_title), onSettings)
                }
            }
            val list = projects
            // With nothing to show, the problem is the whole screen: a picture and Retry instead of a banner on emptiness.
            val unreachable = error != null && list != null && list.isEmpty() && undoable == null
            if (!unreachable) error?.let { e -> item(span = { GridItemSpan(2) }) { Banner(e, action = stringResource(Res.string.retry), actionIcon = Icons.Replay, onAction = { model.refreshProjects() }) } }
            when {
                unreachable -> item(span = { GridItemSpan(2) }) { Unreachable(error.orEmpty()) { model.refreshProjects() } }
                list == null -> items(4) { Column { Skeleton(Modifier.fillMaxWidth().aspectRatio(0.8f)); Spacer(Modifier.height(8.dp)); Skeleton(Modifier.width(90.dp).height(14.dp)) } }
                list.isEmpty() && undoable == null -> item(span = { GridItemSpan(2) }) { EmptyState() }
                else -> itemsIndexed(list.filterNot { it.id == undoable?.first?.id }, key = { _, it -> it.id }) { i, p ->
                    ProjectCard(
                        model, p, tr,
                        modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = Motion.bouncy()),
                        onClick = {
                            opening = p.id
                            onOpen(model.cachedProject(p.id)?.takeIf { it.revision >= p.revision } ?: placeholder(p))
                        },
                        onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); confirmDelete = p },
                    )
                }
            }
        }

        PrimaryButton(
            stringResource(Res.string.projects_new), icon = Icons.Plus,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 28.dp),
            onClick = { onNew(model.newProject(newName.trim() + " " + (list(projects).size + 1))) },
        )

        AnimatedVisibility(
            undoable != null, Modifier.align(Alignment.BottomCenter).padding(16.dp, 0.dp, 16.dp, 96.dp),
            enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut(),
        ) {
            Banner(stringResource(Res.string.projects_deleted), color = Palette.accent, icon = Icons.Delete, action = stringResource(Res.string.undo), actionIcon = Icons.Undo, onAction = {
                undoable = null
                model.refreshProjects()
            })
        }
    }

    confirmDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            containerColor = Palette.surfaceRaised,
            title = { Text(stringResource(Res.string.delete_project_title), style = Type.heading) },
            text = { Text(stringResource(Res.string.delete_project_body), style = Type.body) },
            confirmButton = {
                TextButton({ undoable = p to 0; confirmDelete = null }) { IconLabel(Icons.Delete, stringResource(Res.string.delete), Palette.danger) }
            },
            dismissButton = { TextButton({ confirmDelete = null }) { IconLabel(Icons.Close, stringResource(Res.string.cancel), Palette.text) } },
        )
    }
}

private fun list(p: List<ProjectSummary>?) = p ?: emptyList()

/** Opens instantly from the summary; the editor fetches the full project from the server. */
private fun placeholder(s: ProjectSummary) = Project(id = s.id, name = s.name, createdAt = s.updatedAt, updatedAt = s.updatedAt, revision = -1)

@Composable
private fun EmptyState() {
    Column(Modifier.fillMaxWidth().padding(top = 80.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        EmptyArt(Art.NoProjects, width = 200.dp)
        Spacer(Modifier.height(12.dp))
        Text(stringResource(Res.string.projects_empty_title), style = Type.heading)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(Res.string.projects_empty_body), style = Type.caption)
    }
}

@Composable
private fun Unreachable(message: String, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 64.dp, start = 16.dp, end = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        EmptyArt(Art.Offline, width = 200.dp)
        Spacer(Modifier.height(12.dp))
        Text(message, style = Type.body.copy(color = Palette.textSecondary), textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        SecondaryButton(stringResource(Res.string.retry), onRetry, icon = Icons.Replay)
    }
}

@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalFoundationApi::class)
@Composable
private fun ProjectCard(model: AppModel, p: ProjectSummary, tr: Transitions, modifier: Modifier, onClick: () -> Unit, onLongClick: () -> Unit) {
    val cover by produceState<ImageBitmap?>(null, p.coverAssetId) {
        value = p.coverAssetId?.let { model.images.server(ApiPaths.assetThumbnail(it)) }
    }
    with(tr.shared) {
        Column(modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)) {
            Box(
                Modifier
                    .sharedBounds(rememberSharedContentState("cover-${p.id}"), tr.visibility)
                    .fillMaxWidth().aspectRatio(0.8f).clip(RoundedCornerShape(16.dp)).background(Palette.surfaceRaised)
                    .border(1.dp, Palette.border, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                val img = cover
                if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Icon(Icons.Film, null, tint = Palette.textSecondary, modifier = Modifier.size(32.dp))
                Text(
                    formatTime(p.durationUs, withTenths = false), style = Type.timecode,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).clip(RoundedCornerShape(8.dp)).background(Palette.background.copy(alpha = 0.7f)).padding(horizontal = 6.dp, vertical = 2.dp),
                )
                Text(
                    p.format, style = Type.caption,
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp).clip(RoundedCornerShape(8.dp)).background(Palette.background.copy(alpha = 0.7f)).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(p.name, style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.sharedBounds(rememberSharedContentState("title-${p.id}"), tr.visibility))
            Text(stringResource(Res.string.projects_clips, p.clipCount), style = Type.caption)
        }
    }
}

