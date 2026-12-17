package app.clapchat.app.ui

import app.clapchat.app.generated.*
import app.clapchat.app.ScanResult
import app.clapchat.shared.api.Pairing
import app.clapchat.shared.api.PairingProblem
import app.clapchat.shared.api.PairingRead
import app.clapchat.shared.api.Reach

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.generated.Res
import app.clapchat.app.generated.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

@Composable
fun PairingScreen(model: AppModel, initialError: String?, onBack: (() -> Unit)? = null, onPaired: () -> Unit) {
    val scope = rememberCoroutineScope()
    val settings by model.settings.collectAsState()
    val forgotten by model.forgotten.collectAsState()
    // Saveable: the app can be recreated behind the scanner, and the form must survive it.
    var manual by rememberSaveable { mutableStateOf(false) }
    var url by rememberSaveable { mutableStateOf(settings.url) }
    var token by remember { mutableStateOf(settings.token) }
    var busy by remember { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf(initialError) }
    // A deep link (or a scan that outlived its screen) is read after this screen first shows: take its error late.
    LaunchedEffect(initialError) { if (initialError != null) error = initialError }
    var errorAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    // In landscape the message sits below the fold: scroll to it, or it looks like nothing happened.
    val errorInView = remember { BringIntoViewRequester() }
    LaunchedEffect(error) { if (error != null) { delay(Motion.MEDIUM.toLong()); errorInView.bringIntoView() } }
    val cameraDenied = stringResource(Res.string.pair_camera_denied)
    val noCamera = stringResource(Res.string.pair_no_camera)

    fun onScan(result: ScanResult) {
        errorAction = null
        when (result) {
            ScanResult.Cancelled -> {}
            ScanResult.NoCamera -> { error = noCamera; manual = true }
            ScanResult.NoCameraPermission -> { error = cameraDenied; errorAction = { model.platform.openAppSettings() }; manual = true }
            is ScanResult.Scanned -> {
                val read = Pairing.read(result.text)
                // A bare server address is half of what pairing needs: put it in the form, the token goes next to it.
                if (read is PairingRead.Bad && read.problem == PairingProblem.WebAddress) { url = result.text.trim(); manual = true }
                busy = true; error = null
                model.pairFromUri(result.text) { r -> busy = false; r.fold({ onPaired() }, { error = it.message }) }
            }
        }
    }

    fun connect(u: String, t: String) {
        busy = true; error = null; errorAction = null
        scope.launch {
            model.testAndPair(u.split(',', ' ', '\n'), t).fold({ onPaired() }, { error = it.message })
            busy = false
        }
    }

    Box(Modifier.fillMaxSize()) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Image(painterResource(Res.drawable.clapchat_logo), null, Modifier.size(64.dp))
        Spacer(Modifier.height(20.dp))
        Text(stringResource(Res.string.app_name), style = Type.title)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(Res.string.tagline), style = Type.body.copy(color = Palette.textSecondary))
        Spacer(Modifier.height(32.dp))
        Text(stringResource(Res.string.pair_title), style = Type.heading)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(Res.string.pair_body), style = Type.caption)
        Spacer(Modifier.height(20.dp))
        PrimaryButton(stringResource(Res.string.pair_scan), icon = Icons.Scan, modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
            model.platform.scanQr(::onScan)
        })
        Spacer(Modifier.height(10.dp))
        SecondaryButton(stringResource(Res.string.pair_manual), icon = Icons.Server, modifier = Modifier.fillMaxWidth(), onClick = { manual = !manual })

        // Right under the buttons, so it is on screen even when the form below opens.
        AnimatedVisibility(error != null) {
            Banner(
                error.orEmpty(), Modifier.padding(top = 16.dp).fillMaxWidth().bringIntoViewRequester(errorInView), color = Palette.danger,
                action = errorAction?.let { stringResource(Res.string.pair_open_settings) }, actionIcon = Icons.Settings, onAction = { errorAction?.invoke() },
            )
        }
        AnimatedVisibility(manual, enter = expandVertically(Motion.snappy()) + fadeIn(), exit = shrinkVertically(Motion.snappy()) + fadeOut()) {
            Column(Modifier.padding(top = 16.dp)) {
                Field(url, { url = it }, stringResource(Res.string.pair_url), stringResource(Res.string.pair_url_hint), KeyboardType.Uri)
                Spacer(Modifier.height(10.dp))
                Field(token, { token = it }, stringResource(Res.string.pair_token), "", KeyboardType.Password, secret = true)
                Spacer(Modifier.height(14.dp))
                PrimaryButton(
                    stringResource(if (busy) Res.string.pair_connecting else Res.string.pair_connect),
                    enabled = !busy && url.isNotBlank() && token.isNotBlank(), modifier = Modifier.fillMaxWidth(), icon = Icons.Plug,
                    onClick = { connect(url, token) },
                )
            }
        }
        AnimatedVisibility(forgotten != null && !settings.paired) {
            Banner(
                stringResource(Res.string.settings_forgotten), Modifier.padding(top = 16.dp).fillMaxWidth(), color = Palette.accent,
                icon = Icons.Delete, action = stringResource(Res.string.undo), actionIcon = Icons.Undo, onAction = { model.undoUnpair(); onPaired() },
            )
        }
    }
    if (onBack != null && settings.paired) {
        IconButton(Icons.Back, stringResource(Res.string.back), onBack, Modifier.safeDrawingPadding().padding(8.dp))
    }
    }
}

@Composable
fun Field(value: String, onChange: (String) -> Unit, label: String, placeholder: String, type: KeyboardType, secret: Boolean = false, modifier: Modifier = Modifier.fillMaxWidth()) {
    OutlinedTextField(
        value, onChange, modifier = modifier, singleLine = true,
        label = { Text(label) }, placeholder = { Text(placeholder, color = Palette.textSecondary) },
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Palette.accent, unfocusedBorderColor = Palette.border,
            focusedLabelColor = Palette.accent, unfocusedLabelColor = Palette.textSecondary, cursorColor = Palette.accent,
        ),
    )
}

@Composable
fun SettingsScreen(model: AppModel, onBack: () -> Unit, onUnpaired: () -> Unit) {
    val settings by model.settings.collectAsState()
    val info by model.info.collectAsState()
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(Icons.Back, stringResource(Res.string.back), onBack)
            Spacer(Modifier.width(4.dp))
            Text(stringResource(Res.string.settings_title), style = Type.title)
        }
        Spacer(Modifier.height(16.dp))
        Section(stringResource(Res.string.settings_server), Icons.Server) {
            val reach by model.reach.collectAsState()
            ConnectionDot(reach)
            Spacer(Modifier.height(8.dp))
            // Every address the server can be reached at; the one in use is highlighted.
            settings.urls.forEach { u ->
                Text(u, style = Type.body.copy(color = if (u == settings.url && reach != Reach.Offline) Palette.text else Palette.textSecondary))
            }
            info?.let { Text("${it.name} ${it.version}", style = Type.caption) }
            Spacer(Modifier.height(8.dp))
            SecondaryButton(stringResource(Res.string.settings_check), icon = Icons.Server, modifier = Modifier.fillMaxWidth(), onClick = { model.reconnect() })
        }
        Section(stringResource(Res.string.settings_backend), Icons.Reel) {
            val b = info?.backend
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(if (b?.ready == true) Palette.success else Palette.warning))
                Spacer(Modifier.width(10.dp))
                Text(b?.detail ?: "…", style = Type.body)
            }
        }
        Section(stringResource(Res.string.settings_mcp), Icons.Plug) {
            Text(settings.url + (info?.mcpPath ?: "/mcp"), style = Type.timecode)
        }
        Section(stringResource(Res.string.settings_agent), Icons.Agent) {
            val show by model.showAgentActions.collectAsState()
            ToggleRow(stringResource(Res.string.settings_show_agent), show, { model.setShowAgentActions(it) }, Modifier.fillMaxWidth())
            Text(stringResource(Res.string.settings_show_agent_hint), style = Type.caption)
        }
        Spacer(Modifier.height(8.dp))
        SecondaryButton(stringResource(Res.string.settings_repair), icon = Icons.Scan, modifier = Modifier.fillMaxWidth(), onClick = onUnpaired)
        Spacer(Modifier.height(10.dp))
        SecondaryButton(stringResource(Res.string.settings_unpair), icon = Icons.Delete, color = Palette.danger, modifier = Modifier.fillMaxWidth(), onClick = { model.unpair(); onUnpaired() })
        Spacer(Modifier.height(24.dp))
        Text(stringResource(Res.string.settings_about, model.platform.appVersion), style = Type.caption)
    }
}

@Composable
private fun Section(title: String, icon: ImageVector, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 12.dp).clip(RoundedCornerShape(16.dp)).background(Palette.surface)
            .border(1.dp, Palette.border, RoundedCornerShape(16.dp)).padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(28.dp).clip(RoundedCornerShape(9.dp)).background(Palette.accent.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = Palette.accent, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(10.dp))
            Text(title, style = Type.caption)
        }
        Spacer(Modifier.height(10.dp))
        content()
    }
}
