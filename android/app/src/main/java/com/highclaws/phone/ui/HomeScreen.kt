package com.highclaws.phone.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * HighClaws Phone 唯一页面（可滚动）：
 * 品牌区 → 连接卡片 → 状态行卡片 → 能力状态卡片 → 日志卡片。
 */
@Composable
fun HomeScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val state: UiState by NodeController.state.collectAsState()
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var importUrl by rememberSaveable { mutableStateOf("") }

    // 本地输入状态（endpoint / 密码 / 代理密钥都属于凭据，不写进 saved state）
    var endpoint by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var backend by rememberSaveable { mutableStateOf(ControlBackend.AUTO) }
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    var seeded by rememberSaveable { mutableStateOf(false) }

    // 界面语言（跟随系统 / English / 简体中文）
    var languageTag by rememberSaveable { mutableStateOf(AppLocale.currentTag(context)) }

    // 出网代理（WireGuard egress proxy）输入状态（凭据字段不写进 saved state）
    var proxyEndpoint by remember { mutableStateOf("") }
    var proxyServerKey by remember { mutableStateOf("") }
    var proxyPresharedKey by remember { mutableStateOf("") }
    var proxyPskVisible by remember { mutableStateOf(false) }

    // 风险确认弹窗
    var showShellDialog by remember { mutableStateOf(false) }
    var showAccessibilityDialog by remember { mutableStateOf(false) }

    // 首次进入时初始化控制器，并把已保存的配置回填到输入框。
    LaunchedEffect(Unit) {
        NodeController.init(context.applicationContext)
        val s = NodeController.state.value
        if (endpoint.isBlank()) endpoint = s.endpoint
        if (password.isBlank()) password = s.password
        backend = s.backend
        if (proxyEndpoint.isBlank()) proxyEndpoint = s.proxyEndpoint
        if (proxyServerKey.isBlank()) proxyServerKey = s.proxyServerPublicKey
        if (proxyPresharedKey.isBlank()) proxyPresharedKey = s.proxyPresharedKey
    }

    // 若 init 是异步加载配置，则在配置到达时再回填一次（仅一次，不覆盖用户输入）。
    LaunchedEffect(state.endpoint, state.password, state.backend) {
        if (!seeded && (state.endpoint.isNotEmpty() || state.password.isNotEmpty())) {
            if (endpoint.isBlank()) endpoint = state.endpoint
            if (password.isBlank()) password = state.password
            backend = state.backend
            seeded = true
        }
    }

    val connected = state.conn == ConnState.CONNECTED
    val connecting = state.conn == ConnState.CONNECTING
    val buttonLabel = when {
        connecting -> stringResource(R.string.btn_connecting)
        connected -> stringResource(R.string.btn_disconnect)
        state.conn == ConnState.ERROR -> stringResource(R.string.btn_connect)
        else -> stringResource(R.string.btn_connect)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(HcColors.Sky400, HcColors.Sky300)))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(10.dp))
            BrandHeader()
            Spacer(Modifier.height(18.dp))

            // ---- 连接卡片 ----
            HcCard {
                CardTitle(text = stringResource(R.string.section_connect))
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = endpoint,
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
                        IconButton(onClick = {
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
                        onClick = {
                            val u = importUrl.trim()
                            if (u.isEmpty()) return@Button
                            scope.launch {
                                try {
                                    val text = withContext(Dispatchers.IO) {
                                        val conn = URL(u).openConnection() as HttpURLConnection
                                        conn.connectTimeout = 10_000
                                        conn.readTimeout = 10_000
                                        conn.inputStream.bufferedReader().use { it.readText() }
                                    }
                                    endpoint = text.filterNot { it.isWhitespace() }
                                    NodeController.log("Imported ${endpoint.length} characters from link")
                                } catch (t: Throwable) {
                                    NodeController.log("Link import failed: ${t.message}")
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = HcColors.Orange600),
                    ) {
                        Text(stringResource(R.string.btn_import))
                    }
                }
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
                Spacer(Modifier.height(12.dp))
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
                Spacer(Modifier.height(12.dp))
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
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = {
                        if (connected) {
                            NodeController.disconnect(context)
                        } else {
                            NodeController.saveConfig(endpoint.trim(), password, backend)
                            NodeController.connect(context)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    enabled = !connecting,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (connected) HcColors.Ink800 else HcColors.Orange500,
                        contentColor = Color.White,
                        disabledContainerColor = HcColors.Orange500.copy(alpha = 0.55f),
                        disabledContentColor = Color.White.copy(alpha = 0.9f),
                    ),
                ) {
                    if (connecting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = Color.White,
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        text = buttonLabel,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (!connected && !connecting && endpoint.isBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.endpoint_missing),
                        fontSize = 11.5.sp,
                        color = HcColors.Orange600,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // ---- 状态行卡片 ----
            StatusCard(state = state)

            Spacer(Modifier.height(14.dp))

            // ---- 能力状态卡片 ----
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
            }

            Spacer(Modifier.height(14.dp))

            // ---- 出网代理卡片（hc-proxy） ----
            HcCard {
                CardTitle(text = stringResource(R.string.section_egress_proxy))
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.egress_proxy_desc),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = HcColors.Ink800.copy(alpha = 0.7f),
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = proxyEndpoint,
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
                val proxyRunning = state.proxyConn == ConnState.CONNECTED || state.proxyConn == ConnState.CONNECTING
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
                        containerColor = if (proxyRunning) HcColors.Ink800 else HcColors.Orange500,
                        contentColor = Color.White,
                    ),
                ) {
                    Text(
                        text = stringResource(if (proxyRunning) R.string.btn_proxy_stop else R.string.btn_proxy_start),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // ---- 语言卡片 ----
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

            Spacer(Modifier.height(14.dp))

            // ---- 日志卡片 ----
            LogCard(
                logs = state.logs,
                onClear = { NodeController.clearLogs() },
            )

            Spacer(Modifier.height(28.dp))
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
}

@Composable
private fun BrandHeader() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(62.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color.White)
                .padding(7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_logo),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineSmall,
                color = HcColors.Ink900,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(R.string.brand_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = HcColors.Ink800.copy(alpha = 0.85f),
            )
        }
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
