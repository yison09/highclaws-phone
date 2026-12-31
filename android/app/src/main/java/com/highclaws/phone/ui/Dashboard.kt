package com.highclaws.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.highclaws.phone.AppLocale
import com.highclaws.phone.ConnState
import com.highclaws.phone.R
import com.highclaws.phone.UiState

internal enum class Page(val title: Int) {
    HOME(R.string.app_name), SETTINGS(R.string.home_settings), CONNECTION(R.string.section_connect),
    BACKEND(R.string.backend_label), PROXY(R.string.section_egress_proxy),
    ACCESS(R.string.home_access), LOGS(R.string.logs_card_title), LANGUAGE(R.string.home_language)
}

private val Ink = Color(0xFF102C42)
private val Muted = Color(0xFF4B6372)
private val Ocean = Color(0xFF086187)
private val Teal = Color(0xFF076C70)
private val Ice = Color(0xFFE9F5FB)
private val Mint = Color(0xFFE5F6F4)
private val Line = Color(0xFFE3EDF2)
internal val ActionOrange = Color(0xFFCB460E)

@Composable
internal fun Dashboard(
    state: UiState,
    language: String,
    scroll: ScrollState,
    open: (Page) -> Unit,
    onPower: () -> Unit,
    onProxy: () -> Unit,
    onAwake: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxSize().background(Color.White)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .navigationBarsPadding().verticalScroll(scroll),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HomeHero(state) { open(Page.SETTINGS) }
        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
            RemoteCard(state, open, onPower)
            SectionTitle(R.string.home_quick)
            Shortcuts(state, { open(Page.PROXY) }, onProxy, onAwake)
            SectionTitle(R.string.home_device)
            HomePanel {
                val ready = when {
                    state.shizukuReady -> R.string.cap_shizuku
                    state.accessibilityReady && state.accessibilityConsent -> R.string.cap_accessibility
                    state.rootAvailable -> R.string.cap_root
                    else -> null
                }
                MenuRow(HomeSymbol.SHIELD, Page.ACCESS, ready?.let {
                    stringResource(R.string.home_ready, stringResource(it))
                }.orEmpty(), open)
                HorizontalDivider(Modifier.padding(start = 62.dp, end = 16.dp), color = Line)
                MenuRow(HomeSymbol.LOG, Page.LOGS, "", open)
                HorizontalDivider(Modifier.padding(start = 62.dp, end = 16.dp), color = Line)
                val label = when (language) {
                    AppLocale.TAG_EN -> R.string.language_english
                    AppLocale.TAG_ZH_CN -> R.string.language_chinese
                    else -> R.string.language_system
                }
                MenuRow(HomeSymbol.LANGUAGE, Page.LANGUAGE, stringResource(label), open)
            }
        }
    }
}

@Composable
private fun SectionTitle(title: Int) {
    Text(stringResource(title), Modifier.padding(start = 3.dp, top = 16.dp, bottom = 9.dp)
        .semantics { heading() }, style = MaterialTheme.typography.titleMedium, color = Ink)
}

@Composable
internal fun HomePanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), RoundedCornerShape(23.dp), color = Color.White,
        shadowElevation = 4.dp, border = androidx.compose.foundation.BorderStroke(1.dp, Line)) {
        Column(content = content)
    }
}

@Composable
private fun RemoteCard(state: UiState, open: (Page) -> Unit, onPower: () -> Unit) {
    val connecting = state.conn == ConnState.CONNECTING
    HomePanel {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp)) {
            val narrow = maxWidth.value < 280 * LocalDensity.current.fontScale
            val summary: @Composable () -> Unit = {
                Column {
                    Text(stringResource(R.string.home_remote), style = MaterialTheme.typography.titleMedium, color = Ink)
                    Text(stringResource(R.string.home_backend, backendLabel(state.backend)),
                        Modifier.padding(top = 3.dp), style = MaterialTheme.typography.bodyMedium, color = Muted)
                }
            }
            val power: @Composable () -> Unit = {
                Button(onClick = onPower, enabled = !connecting,
                    modifier = Modifier.heightIn(min = 48.dp).then(if (narrow) Modifier.fillMaxWidth() else Modifier.widthIn(min = 130.dp)),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ActionOrange, contentColor = Color.White)) {
                    if (connecting) CircularProgressIndicator(Modifier.size(18.dp), color = Muted, strokeWidth = 2.dp)
                    else HomeIcon(HomeSymbol.POWER, Color.White, Modifier.size(19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(when (state.conn) {
                        ConnState.CONNECTED -> R.string.btn_disconnect
                        ConnState.CONNECTING -> R.string.btn_connecting
                        else -> R.string.btn_connect
                    }), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
            if (narrow) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { summary(); power() }
            else Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).padding(end = 6.dp)) { summary() }
                power()
            }
        }
        if (state.conn == ConnState.ERROR) {
            Text(state.detail.ifBlank { stringResource(R.string.detail_error) },
                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp), color = HcColors.Red600,
                style = MaterialTheme.typography.bodyMedium)
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line)
        Row(verticalAlignment = Alignment.CenterVertically) {
            MenuRow(HomeSymbol.WIFI, Page.CONNECTION, "", open, Modifier.weight(1f), compact = true)
            Box(Modifier.width(1.dp).height(24.dp).background(Line))
            MenuRow(HomeSymbol.SLIDERS, Page.BACKEND, "", open, Modifier.weight(1f), compact = true)
        }
    }
}

@Composable
internal fun MenuRow(symbol: HomeSymbol, page: Page, value: String, open: (Page) -> Unit,
                     modifier: Modifier = Modifier, compact: Boolean = false) {
    val mint = symbol == HomeSymbol.WIFI || symbol == HomeSymbol.LOG
    Row(modifier.fillMaxWidth().clickable(role = Role.Button) { open(page) }
        .heightIn(min = if (compact) 60.dp else 54.dp)
        .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(if (compact) 31.dp else 34.dp).background(if (mint) Mint else Ice, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center) {
            HomeIcon(symbol, if (mint) Teal else Ocean, Modifier.size(19.dp))
        }
        Spacer(Modifier.width(if (compact) 8.dp else 12.dp))
        val label = if (compact && page == Page.BACKEND) R.string.home_mode else page.title
        BoxWithConstraints(Modifier.weight(1f)) {
            val title: @Composable () -> Unit = {
                Text(stringResource(label), color = Ink, fontSize = if (compact) 14.sp else 15.sp,
                    fontWeight = FontWeight.Medium, lineHeight = 20.sp)
            }
            val detail: @Composable () -> Unit = {
                Text(value, color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
            }
            if (value.isEmpty()) title()
            else if (maxWidth.value < 237 * LocalDensity.current.fontScale) Column { title(); detail() }
            else Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).padding(end = 5.dp)) { title() }
                detail()
            }
        }
        HomeIcon(HomeSymbol.CHEVRON, Color(0xFF67818D), Modifier.size(16.dp))
    }
}

@Composable
private fun Shortcuts(state: UiState, openProxy: () -> Unit, onProxy: () -> Unit, onAwake: (Boolean) -> Unit) {
    val proxy = stringResource(R.string.home_proxy)
    val awake = stringResource(R.string.home_awake)
    val running = state.proxyRunning
    val status = stringResource(when (state.proxyConn) {
        ConnState.CONNECTED -> R.string.proxy_status_running
        ConnState.CONNECTING -> R.string.proxy_status_starting
        ConnState.STOPPED -> R.string.proxy_status_stopped
        ConnState.ERROR -> R.string.proxy_status_error
    })
    Row(Modifier.height(IntrinsicSize.Min).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val tile = Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(21.dp))
        Column(tile.background(HcColors.Sky100).clickable(role = Role.Button,
            onClickLabel = stringResource(R.string.section_egress_proxy), onClick = openProxy)
            .padding(start = 15.dp, end = 10.dp, top = 4.dp, bottom = 11.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                HomeIcon(HomeSymbol.GLOBE, Ocean, Modifier.size(23.dp))
                MiniSwitch(running, Modifier.size(48.dp).semantics { contentDescription = proxy }
                    .toggleable(running, role = Role.Switch) { onProxy() })
            }
            TileText(proxy, status)
        }
        val hint = stringResource(R.string.keep_screen_on_hint)
        Column(tile.background(Color(0xFFFFEFDF))
            .toggleable(state.keepScreenOn, role = Role.Switch, onValueChange = onAwake)
            .semantics { contentDescription = hint }
            .padding(start = 15.dp, end = 10.dp, top = 4.dp, bottom = 11.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                HomeIcon(HomeSymbol.SUN, Color(0xFFAC4116), Modifier.size(23.dp))
                MiniSwitch(state.keepScreenOn, Modifier.size(48.dp))
            }
            TileText(awake, stringResource(if (state.keepScreenOn) R.string.home_on else R.string.home_off))
        }
    }
}

@Composable
private fun TileText(title: String, status: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = Ink)
    Text(status, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodyMedium, color = Muted)
}

@Composable
private fun MiniSwitch(checked: Boolean, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.size(42.dp, 24.dp).background(if (checked) Teal else Color(0xFFB8CDD8), CircleShape)
            .padding(3.dp), contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart) {
            Box(Modifier.size(18.dp).background(Color.White, CircleShape))
        }
    }
}
