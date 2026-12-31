package com.highclaws.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.highclaws.phone.AppLocale
import com.highclaws.phone.ConnState
import com.highclaws.phone.ControlBackend
import com.highclaws.phone.R
import com.highclaws.phone.UiState

/** 日志最多显示最近 200 条。 */
private const val MAX_LOG_LINES = 200

// ---------- 基础容器 ----------

/** 白色圆角卡片（16dp 圆角 + 细阴影），内容为 ColumnScope。 */
@Composable
fun HcCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(elevation = 8.dp, shape = shape, clip = false)
            .background(Color.White, shape)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        content = content,
    )
}

/** 卡片标题：左侧橙色小竖条 + 标题，可选右侧 trailing 内容（RowScope）。 */
@Composable
fun CardTitle(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(16.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(HcColors.Orange500)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium,
            color = HcColors.Ink900,
            maxLines = 1,
        )
        Spacer(Modifier.weight(1f))
        if (trailing != null) {
            trailing()
        }
    }
}

/** 卡片内的细分隔线。 */
@Composable
fun RowDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .height(1.dp)
            .background(HcColors.Sky100)
    )
}

// ---------- 控制档位分段按钮 ----------

@Composable
internal fun backendLabel(backend: ControlBackend): String = when (backend) {
    ControlBackend.AUTO -> stringResource(R.string.backend_auto)
    ControlBackend.ROOT -> stringResource(R.string.backend_root)
    ControlBackend.SHIZUKU -> stringResource(R.string.backend_shizuku)
    ControlBackend.ACCESSIBILITY -> stringResource(R.string.backend_accessibility)
}

/** 档位说明文案（供 HomeScreen 在档位选择下方展示）。 */
@Composable
fun backendSummary(backend: ControlBackend): String = when (backend) {
    ControlBackend.AUTO -> stringResource(R.string.backend_desc_auto)
    ControlBackend.ROOT -> stringResource(R.string.backend_desc_root)
    ControlBackend.SHIZUKU -> stringResource(R.string.backend_desc_shizuku)
    ControlBackend.ACCESSIBILITY -> stringResource(R.string.backend_desc_accessibility)
}

/** 一行四个分段按钮：AUTO / ROOT / SHIZUKU / ACCESSIBILITY，窄屏可横向滚动。 */
@Composable
fun BackendSelector(
    selected: ControlBackend,
    onSelect: (ControlBackend) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ControlBackend.values().forEach { item ->
            val isSelected = item == selected
            val shape = RoundedCornerShape(10.dp)
            Box(
                modifier = Modifier
                    .clip(shape)
                    .background(if (isSelected) ActionOrange else HcColors.Sky100)
                    .clickable { onSelect(item) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = backendLabel(item),
                    color = if (isSelected) Color.White else HcColors.Ink800,
                    fontSize = 11.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

// ---------- 状态与能力 ----------

/** 可用/不可用 状态小圆角胶囊。 */
@Composable
fun StatusPill(ready: Boolean) {
    val bg = if (ready) HcColors.Green100 else HcColors.Orange100
    val fg = if (ready) HcColors.Green600 else HcColors.Orange600
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = stringResource(if (ready) R.string.cap_available else R.string.cap_unavailable),
            color = fg,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/** 小型橙色动作按钮（“授权” / “去开启”）。 */
@Composable
fun PillAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(HcColors.Orange500)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/** 能力状态行：标题+说明 | 状态胶囊 | 可选动作按钮。 */
@Composable
fun CapabilityRow(
    title: String,
    hint: String,
    ready: Boolean,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = HcColors.Ink900,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = hint,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                color = HcColors.Ink800.copy(alpha = 0.7f),
            )
        }
        Spacer(Modifier.width(8.dp))
        StatusPill(ready)
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.width(8.dp))
            PillAction(text = actionLabel, onClick = onAction)
        }
    }
}

// ---------- 连接状态卡片 ----------

/** 状态行卡片：连接状态（枚举原名）+ detail + activeBackend（当前通道）。 */
@Composable
fun StatusCard(state: UiState, modifier: Modifier = Modifier) {
    val connUi = when (state.conn) {
        ConnState.STOPPED -> R.string.status_stopped to HcColors.Slate500
        ConnState.CONNECTING -> R.string.status_connecting to HcColors.Amber500
        ConnState.CONNECTED -> R.string.status_connected to HcColors.Green600
        ConnState.ERROR -> R.string.status_error to HcColors.Red600
    }
    val fallback = when (state.conn) {
        ConnState.STOPPED -> stringResource(R.string.detail_stopped)
        ConnState.CONNECTING -> stringResource(R.string.detail_connecting)
        ConnState.CONNECTED -> stringResource(R.string.detail_connected)
        ConnState.ERROR -> stringResource(R.string.detail_error)
    }
    val detail = state.detail.ifBlank { fallback }
    val backendNone = stringResource(R.string.status_backend_none)
    val backendValue = state.activeBackend.ifBlank { backendNone }
    val backendColor =
        if (state.activeBackend.isBlank()) HcColors.Ink800.copy(alpha = 0.5f)
        else HcColors.Orange600

    HcCard(modifier = modifier) {
        CardTitle(text = stringResource(R.string.status_title))
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(connUi.second)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(connUi.first),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = HcColors.Ink900,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = state.conn.name,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = HcColors.Ink800.copy(alpha = 0.55f),
            )
            Spacer(Modifier.weight(1f))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = stringResource(R.string.status_active_backend),
                    fontSize = 10.sp,
                    color = HcColors.Ink800.copy(alpha = 0.55f),
                )
                Text(
                    text = backendValue,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = backendColor,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = detail,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = HcColors.Ink800.copy(alpha = 0.85f),
        )
    }
}

// ---------- 日志卡片 ----------

/** 运行日志卡片：等宽字体、自动滚到底、最多最近 200 条、可清空。 */
@Composable
fun LogCard(
    logs: List<String>,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shown = remember(logs) { logs.takeLast(MAX_LOG_LINES) }
    val scroll = rememberScrollState()

    LaunchedEffect(shown.size, shown.lastOrNull()) {
        if (shown.isNotEmpty()) {
            withFrameNanos { }
            scroll.animateScrollTo(scroll.maxValue)
        }
    }

    HcCard(modifier = modifier) {
        CardTitle(text = stringResource(R.string.logs_card_title)) {
            Text(
                text = stringResource(R.string.logs_count, shown.size),
                fontSize = 11.sp,
                color = HcColors.Ink800.copy(alpha = 0.55f),
            )
            Spacer(Modifier.width(4.dp))
            TextButton(
                onClick = onClear,
                modifier = Modifier.heightIn(min = 40.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = HcColors.Orange600),
            ) {
                Text(
                    text = stringResource(R.string.btn_clear_logs),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(210.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(HcColors.LogBg)
        ) {
            if (shown.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(R.string.logs_empty),
                        color = HcColors.LogText.copy(alpha = 0.45f),
                        fontSize = 12.sp,
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scroll)
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    shown.forEach { line ->
                        Text(
                            text = line,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = HcColors.LogText,
                        )
                    }
                }
            }
        }
    }
}


// ---------- 语言选择 ----------

/** 语言选择：跟随系统 / English / 简体中文（与档位分段按钮同样的胶囊样式）。 */
@Composable
fun LanguageSelector(
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppLocale.choices.forEach { tag ->
            val label = when (tag) {
                AppLocale.TAG_SYSTEM -> stringResource(R.string.language_system)
                AppLocale.TAG_EN -> stringResource(R.string.language_english)
                AppLocale.TAG_ZH_CN -> stringResource(R.string.language_chinese)
                else -> tag
            }
            val isSelected = tag == selected
            val shape = RoundedCornerShape(10.dp)
            Box(
                modifier = Modifier
                    .clip(shape)
                    .background(if (isSelected) ActionOrange else HcColors.Sky100)
                    .clickable { onSelect(tag) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (isSelected) Color.White else HcColors.Ink800,
                    fontSize = 11.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}
