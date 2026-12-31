package com.highclaws.phone.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.highclaws.phone.AppLocale
import com.highclaws.phone.ConnState
import com.highclaws.phone.ControlBackend
import com.highclaws.phone.NodeController
import com.highclaws.phone.R
import com.highclaws.phone.UiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

@Composable
fun HomeScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by NodeController.state.collectAsState()
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    var parent by rememberSaveable { mutableStateOf(Page.HOME) }
    val language = remember(context) { AppLocale.currentTag(context) }
    fun open(next: Page) {
        parent = page
        page = next
    }
    fun back() {
        page = parent
        parent = Page.HOME
    }
    BackHandler(enabled = page != Page.HOME) { back() }
    val homeScroll = rememberScrollState()
    if (page == Page.HOME) {
        Dashboard(state, language, homeScroll, ::open, onPower = {
            when (state.conn) {
                ConnState.CONNECTED -> NodeController.disconnect(context)
                ConnState.CONNECTING -> Unit
                else -> if (state.endpoint.isBlank()) open(Page.CONNECTION) else NodeController.connect(context)
            }
        }, onProxy = {
            when {
                state.proxyRunning -> NodeController.stopProxy(context)
                state.proxyEndpoint.isBlank() || state.proxyServerPublicKey.isBlank() -> open(Page.PROXY)
                else -> NodeController.startProxy(context)
            }
        }, onAwake = NodeController::setKeepScreenOn, modifier = modifier)
        return
    }
    val backLabel = stringResource(R.string.home_back)
    Column(modifier.fillMaxSize().background(Color(0xFFF2F8FC)).safeDrawingPadding().imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = 580.dp).fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::back, modifier = Modifier.semantics { contentDescription = backLabel }) {
                HomeIcon(HomeSymbol.BACK, HcColors.Ink900)
            }
            Text(stringResource(page.title), style = MaterialTheme.typography.titleMedium)
        }
        key(page) {
            Column(Modifier.widthIn(max = 580.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                when (page) {
                    Page.HOME -> Unit
                    Page.SETTINGS -> {
                        StatusCard(state)
                        HomePanel {
                            MenuRow(HomeSymbol.WIFI, Page.CONNECTION, "", ::open)
                            MenuRow(HomeSymbol.SLIDERS, Page.BACKEND, backendLabel(state.backend), ::open)
                            MenuRow(HomeSymbol.GLOBE, Page.PROXY, "", ::open)
                            MenuRow(HomeSymbol.SHIELD, Page.ACCESS, "", ::open)
                            MenuRow(HomeSymbol.LOG, Page.LOGS, "", ::open)
                            MenuRow(HomeSymbol.LANGUAGE, Page.LANGUAGE, "", ::open)
                        }
                        HcCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.keep_screen_on_title),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = HcColors.Ink800,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = stringResource(R.string.keep_screen_on_hint),
                                        fontSize = 11.5.sp,
                                        lineHeight = 16.sp,
                                        color = HcColors.Ink800.copy(alpha = 0.7f),
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Switch(
                                    checked = state.keepScreenOn,
                                    onCheckedChange = { NodeController.setKeepScreenOn(it) },
                                )
                            }
                        }
                    }
                    Page.CONNECTION -> ConnectionForm(state) { page = Page.HOME }
                    Page.BACKEND -> BackendForm(state, ::back)
                    Page.ACCESS -> Permissions(state)
                    Page.PROXY -> ProxyForm(state, ::back)
                    Page.LANGUAGE -> LanguageForm(language)
                    Page.LOGS -> {
                        StatusCard(state)
                        LogCard(state.logs, NodeController::clearLogs)
                    }
                }
            }
        }
    }
}

internal val UiState.proxyRunning: Boolean
    get() = proxyConn == ConnState.CONNECTING || proxyConn == ConnState.CONNECTED

@Composable
private fun ConnectionForm(state: UiState, done: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    // Credentials and any import URL live only while this editor is open.
    var endpoint by remember { mutableStateOf(state.endpoint) }
    var password by remember { mutableStateOf(state.password) }
    var backend by remember { mutableStateOf(state.backend) }
    var passwordVisible by remember { mutableStateOf(false) }
    var importUrl by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val active = state.conn == ConnState.CONNECTED || state.conn == ConnState.CONNECTING
    HcCard {
        OutlinedTextField(
            value = endpoint,
            enabled = !importing,
            onValueChange = { endpoint = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.endpoint_label)) },
            placeholder = {
                Text(
                    text = stringResource(R.string.placeholder_endpoint),
                    color = HcColors.Slate500,
                    fontSize = 12.5.sp,
                )
            },
            textStyle = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            ),
            minLines = 3,
            maxLines = 5,
            trailingIcon = {
                IconButton(enabled = !importing, onClick = {
                    val text = clipboard.getText()?.text ?: return@IconButton
                    endpoint = text.filterNot { it.isWhitespace() }
                }) {
                    Text(
                        text = stringResource(R.string.btn_paste),
                        color = HcColors.Orange600,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            shape = RoundedCornerShape(12.dp),
            colors = hcFieldColors(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        )
        if (endpoint.isNotBlank()) {
            Text(
                text = stringResource(
                    R.string.endpoint_chars_entered,
                    endpoint.count { !it.isWhitespace() },
                ),
                fontSize = 11.sp,
                color = HcColors.Ink800.copy(alpha = 0.6f),
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = importUrl,
                enabled = !importing,
                onValueChange = { importUrl = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text(stringResource(R.string.import_url_label)) },
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                shape = RoundedCornerShape(12.dp),
                colors = hcFieldColors(),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                enabled = !importing && importUrl.isNotBlank(),
                onClick = {
                    val url = importUrl.trim()
                    importing = true
                    failed = false
                    scope.launch {
                        try {
                            endpoint = withContext(Dispatchers.IO) {
                                val connection = URL(url).openConnection() as HttpURLConnection
                                try {
                                    connection.connectTimeout = 10_000
                                    connection.readTimeout = 10_000
                                    connection.inputStream.bufferedReader().use { it.readText() }
                                        .filterNot { it.isWhitespace() }.also { require(it.isNotEmpty()) }
                                } finally {
                                    connection.disconnect()
                                }
                            }
                            NodeController.log("Imported ${endpoint.length} characters from link")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failed = true
                            NodeController.log("Link import failed: ${e.javaClass.simpleName}")
                        } finally {
                            importing = false
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = ActionOrange),
            ) { Text(stringResource(if (importing) R.string.home_importing else R.string.btn_import)) }
        }
        if (failed) Text(stringResource(R.string.home_import_failed), color = HcColors.Red600)
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.password_label)) },
            placeholder = {
                Text(
                    text = stringResource(R.string.placeholder_password),
                    color = HcColors.Slate500,
                    fontSize = 12.5.sp,
                )
            },
            singleLine = true,
            visualTransformation = if (passwordVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                    Text(
                        text = stringResource(
                            if (passwordVisible) R.string.password_hide else R.string.password_show
                        ),
                        color = HcColors.Orange600,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            shape = RoundedCornerShape(12.dp),
            colors = hcFieldColors(),
        )
        Spacer(Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.backend_label),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = HcColors.Ink800,
        )
        Spacer(Modifier.height(8.dp))
        BackendSelector(
            selected = backend,
            onSelect = { backend = it },
        )
        Spacer(Modifier.height(7.dp))
        Text(
            text = backendSummary(backend),
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            color = HcColors.Ink800.copy(alpha = 0.7f),
        )
        Spacer(Modifier.height(16.dp))
        if (active) Text(stringResource(R.string.home_next), style = MaterialTheme.typography.bodyMedium)
        if (endpoint.isBlank()) Text(stringResource(R.string.endpoint_missing), color = HcColors.Ink600)
        fun save(connect: Boolean) {
            NodeController.saveConfig(endpoint, password, backend)
            if (connect) NodeController.connect(context)
            done()
        }
        if (!active) {
            FormButton(R.string.home_save_connect, !importing && endpoint.isNotBlank()) { save(true) }
        }
        OutlinedButton(onClick = { save(false) }, enabled = !importing && endpoint.isNotBlank(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.home_save), color = HcColors.Ink800)
        }
    }
}

@Composable
private fun FormButton(label: Int, enabled: Boolean = true, action: () -> Unit) {
    Button(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(containerColor = ActionOrange)) {
        Text(stringResource(label))
    }
}

@Composable
private fun BackendForm(state: UiState, done: () -> Unit) {
    var selected by remember { mutableStateOf(state.backend) }
    HcCard {
        ControlBackend.entries.forEach { item ->
            Row(Modifier.fillMaxWidth().selectable(selected == item, role = Role.RadioButton,
                onClick = { selected = item }).padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected == item, onClick = null)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(backendLabel(item), fontWeight = FontWeight.Bold)
                    Text(backendSummary(item), style = MaterialTheme.typography.bodyMedium, color = HcColors.Ink800)
                }
            }
        }
        Text(stringResource(R.string.home_mode_hint), Modifier.padding(vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium)
        FormButton(R.string.home_save) {
            if (selected != state.backend) NodeController.saveConfig(state.endpoint, state.password, selected)
            done()
        }
    }
}

@Composable
private fun Permissions(state: UiState) {
    val context = LocalContext.current
    val activity = context.findActivity()
    var showShellDialog by remember { mutableStateOf(false) }
    var showAccessibilityDialog by remember { mutableStateOf(false) }
    HcCard {
        CardTitle(text = stringResource(R.string.capability_title))
        Spacer(Modifier.height(4.dp))
        CapabilityRow(
            title = stringResource(R.string.cap_root),
            hint = stringResource(R.string.cap_root_hint),
            ready = state.rootAvailable,
        )
        RowDivider()
        CapabilityRow(
            title = stringResource(R.string.cap_shizuku),
            hint = stringResource(R.string.cap_shizuku_hint),
            ready = state.shizukuReady,
            actionLabel = stringResource(R.string.btn_grant_shizuku),
            onAction = {
                activity?.let { NodeController.requestShizukuPermission(it) }
            },
        )
        RowDivider()
        CapabilityRow(
            title = stringResource(R.string.cap_accessibility),
            hint = stringResource(R.string.cap_accessibility_hint),
            ready = state.accessibilityReady,
            actionLabel = stringResource(R.string.btn_open_accessibility),
            onAction = {
                NodeController.openAccessibilitySettings(context)
            },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.accessibility_consent_title),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = HcColors.Ink800,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.accessibility_consent_hint),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = HcColors.Ink800.copy(alpha = 0.7f),
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = state.accessibilityConsent,
                onCheckedChange = { checked ->
                    if (checked) {
                        showAccessibilityDialog = true
                    } else {
                        NodeController.setAccessibilityConsent(false)
                    }
                },
            )
        }
        RowDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.shell_allow_title),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = HcColors.Ink800,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.shell_allow_hint),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = HcColors.Ink800.copy(alpha = 0.7f),
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = state.allowArbitraryShell,
                onCheckedChange = { checked ->
                    if (checked) {
                        showShellDialog = true
                    } else {
                        NodeController.setAllowArbitraryShell(false)
                    }
                },
            )
        }
    }
    if (showShellDialog) {
        AlertDialog(
            onDismissRequest = { showShellDialog = false },
            title = { Text(stringResource(R.string.shell_allow_dialog_title)) },
            text = { Text(stringResource(R.string.shell_allow_dialog_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showShellDialog = false
                    NodeController.setAllowArbitraryShell(true)
                }) {
                    Text(stringResource(R.string.btn_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showShellDialog = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    if (showAccessibilityDialog) {
        AlertDialog(
            onDismissRequest = { showAccessibilityDialog = false },
            title = { Text(stringResource(R.string.accessibility_consent_dialog_title)) },
            text = { Text(stringResource(R.string.accessibility_consent_dialog_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showAccessibilityDialog = false
                    NodeController.setAccessibilityConsent(true)
                }) {
                    Text(stringResource(R.string.btn_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAccessibilityDialog = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

@Composable
private fun ProxyForm(state: UiState, done: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var proxyEndpoint by remember { mutableStateOf(state.proxyEndpoint) }
    var proxyServerKey by remember { mutableStateOf(state.proxyServerPublicKey) }
    var proxyPresharedKey by remember { mutableStateOf(state.proxyPresharedKey) }
    var proxyPskVisible by remember { mutableStateOf(false) }
    val proxyRunning = state.proxyRunning
    HcCard {
        Text(
            text = stringResource(R.string.egress_proxy_desc),
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            color = HcColors.Ink800.copy(alpha = 0.7f),
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = proxyEndpoint,
            enabled = !proxyRunning,
            onValueChange = { proxyEndpoint = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text(stringResource(R.string.proxy_endpoint_label)) },
            placeholder = {
                Text(
                    text = stringResource(R.string.placeholder_proxy_endpoint),
                    color = HcColors.Slate500,
                    fontSize = 12.5.sp,
                )
            },
            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp),
            shape = RoundedCornerShape(12.dp),
            colors = hcFieldColors(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = proxyServerKey,
            enabled = !proxyRunning,
            onValueChange = { proxyServerKey = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text(stringResource(R.string.proxy_server_key_label)) },
            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            shape = RoundedCornerShape(12.dp),
            colors = hcFieldColors(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = proxyPresharedKey,
            enabled = !proxyRunning,
            onValueChange = { proxyPresharedKey = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text(stringResource(R.string.proxy_preshared_key_label)) },
            visualTransformation = if (proxyPskVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                IconButton(onClick = { proxyPskVisible = !proxyPskVisible }) {
                    Text(
                        text = stringResource(
                            if (proxyPskVisible) R.string.password_hide else R.string.password_show
                        ),
                        color = HcColors.Orange600,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            shape = RoundedCornerShape(12.dp),
            colors = hcFieldColors(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
        )
        if (state.proxyClientPublicKey.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.proxy_client_key_title),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = HcColors.Ink800,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = state.proxyClientPublicKey,
                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp),
                color = HcColors.Ink900,
            )
            Spacer(Modifier.height(6.dp))
            Button(
                onClick = {
                    clipboard.setText(AnnotatedString(state.proxyClientPublicKey))
                    NodeController.log("Client public key copied")
                },
                colors = ButtonDefaults.buttonColors(containerColor = HcColors.Orange600),
            ) {
                Text(stringResource(R.string.btn_copy_public_key))
            }
        }
        Spacer(Modifier.height(12.dp))
        val proxyStatus = when (state.proxyConn) {
            ConnState.CONNECTED -> stringResource(R.string.proxy_status_running)
            ConnState.CONNECTING -> stringResource(R.string.proxy_status_starting)
            ConnState.ERROR -> stringResource(R.string.proxy_status_error)
            ConnState.STOPPED -> stringResource(R.string.proxy_status_stopped)
        }
        Text(
            text = if (state.proxyDetail.isNotBlank()) {
                stringResource(R.string.proxy_status_line_detail, proxyStatus, state.proxyDetail)
            } else {
                stringResource(R.string.proxy_status_line, proxyStatus)
            },
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = HcColors.Ink800.copy(alpha = 0.85f),
        )
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = {
                if (proxyRunning) {
                    NodeController.stopProxy(context)
                } else {
                    NodeController.saveProxyConfig(proxyEndpoint, proxyServerKey, proxyPresharedKey)
                    NodeController.startProxy(context)
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (proxyRunning) HcColors.Ink800 else ActionOrange,
                contentColor = Color.White,
            ),
        ) {
            Text(
                text = stringResource(if (proxyRunning) R.string.btn_proxy_stop else R.string.btn_proxy_start),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        if (!proxyRunning) {
            OutlinedButton(onClick = {
                NodeController.saveProxyConfig(proxyEndpoint, proxyServerKey, proxyPresharedKey)
                done()
            }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.home_proxy_save), color = HcColors.Ink800)
            }
        }
    }
}

@Composable
private fun LanguageForm(current: String) {
    val context = LocalContext.current
    val activity = context.findActivity()
    var languageTag by remember { mutableStateOf(current) }
    HcCard {
        CardTitle(text = stringResource(R.string.language_title))
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.language_hint),
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            color = HcColors.Ink800.copy(alpha = 0.7f),
        )
        Spacer(Modifier.height(10.dp))
        LanguageSelector(
            selected = languageTag,
            onSelect = { tag ->
                if (tag != languageTag) {
                    AppLocale.setLanguage(context, tag)
                    languageTag = tag
                    // Android 13+ 由系统 per-app locale 触发重建；
                    // 旧版本手动重建 Activity，让 attachBaseContext 重新套用语言。
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        activity?.recreate()
                    }
                }
            },
        )
    }
}

@Composable
private fun hcFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedTextColor = HcColors.Ink900,
    unfocusedTextColor = HcColors.Ink900,
    cursorColor = HcColors.Orange500,
    focusedBorderColor = HcColors.Orange500,
    unfocusedBorderColor = HcColors.Sky300,
    focusedLabelColor = HcColors.Orange600,
    unfocusedLabelColor = HcColors.Ink600,
)

private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}
