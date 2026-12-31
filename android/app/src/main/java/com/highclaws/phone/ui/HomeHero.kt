package com.highclaws.phone.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.highclaws.phone.ConnState
import com.highclaws.phone.R
import com.highclaws.phone.UiState
import kotlin.math.min
import kotlin.math.pow

/** A5 天空和云浪贴着底边绘制。长文案会撑高上部，为插画留出足够空间。 */
@Composable
internal fun HomeHero(
    state: UiState,
    modifier: Modifier = Modifier,
    onSettings: () -> Unit,
) {
    val connected = state.conn == ConnState.CONNECTED
    val titleText = stringResource(
        when (state.conn) {
            ConnState.STOPPED -> R.string.status_stopped
            ConnState.CONNECTING -> R.string.status_connecting
            ConnState.CONNECTED -> R.string.status_connected
            ConnState.ERROR -> R.string.status_error
        }
    )
    val dotColor = when (state.conn) {
        ConnState.STOPPED -> HcColors.Slate500
        ConnState.CONNECTING -> HcColors.Amber500
        ConnState.CONNECTED -> HeroGreen
        ConnState.ERROR -> HcColors.Red600
    }
    val channel = when (if (connected) state.activeBackend.lowercase() else "") {
        "shizuku" -> stringResource(R.string.cap_shizuku)
        "root" -> stringResource(R.string.cap_root)
        "accessibility" -> stringResource(R.string.cap_accessibility)
        "" -> stringResource(R.string.status_backend_none)
        else -> state.activeBackend
    }
    val channelText = stringResource(R.string.status_active_backend) + "  " + channel
    val brandName = stringResource(R.string.app_name)
    val settingsLabel = stringResource(R.string.home_settings)
    // 已连接 → 碰钳；其余状态 → 张开
    val mascot = ImageBitmap.imageResource(if (connected) R.drawable.claws_together else R.drawable.claws_apart)

    val skyBrush = remember {
        Brush.verticalGradient(listOf(HeroSkyTop, HeroSkyMid, HeroSkyBottom))
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds()
            .background(skyBrush)
            .drawBehind { drawHeroSky(mascot) }
            .statusBarsPadding()
            .heightIn(min = HeroContentMinHeight)
    ) {
        val width = minOf(maxWidth, HeroStageMaxWidth)
        val scale = width.value / HeroDesignWidth.value
        val wordmarkSp = ((width.value - 148f) / 9f).coerceIn(10f, 19f) / LocalDensity.current.fontScale
        val titleSize = if (titleText.length > 5) 26f else 36f
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = HeroStageMaxWidth)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
            ) {
                // ---- 品牌胶囊 + 设置按钮 ----
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 19.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .clip(RoundedCornerShape(percent = 50))
                            .background(Color.White.copy(alpha = 0.92f))
                            .padding(start = 4.dp, end = 22.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.ic_logo),
                            contentDescription = null,
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(12.dp)),
                            contentScale = ContentScale.Crop,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = buildWordmark(brandName, wordmarkSp),
                            style = TextStyle(fontFamily = HcFontFamily),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                            .clickable(role = Role.Button, onClick = onSettings)
                            .semantics {
                                contentDescription = settingsLabel
                                role = Role.Button
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        HomeIcon(
                            icon = HomeSymbol.SLIDERS,
                            tint = HeroInkDeep,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                Spacer(Modifier.height(18.dp))

                // ---- 真实连接状态 ----
                Text(
                    text = titleText,
                    style = TextStyle(
                        fontFamily = HcFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = titleSize.sp,
                        lineHeight = (titleSize * 1.22f).sp,
                        color = HeroInk,
                    ),
                    softWrap = true,
                    modifier = Modifier
                        .padding(start = 22.dp)
                        .widthIn(max = width * 0.65f),
                )

                Spacer(Modifier.height(4.dp))

                // ---- 状态点 + 当前通道 ----
                Row(
                    modifier = Modifier.padding(start = 23.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 3.dp)
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(Color.White),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                    }
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = channelText,
                        style = TextStyle(
                            fontFamily = HcFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 14f.sp,
                            lineHeight = (14f * 1.3f).sp,
                            color = HeroInk,
                        ),
                        softWrap = true,
                        modifier = Modifier.widthIn(max = width * 0.50f - 42.dp),
                    )
                }

                Spacer(Modifier.height(132.dp * scale))
            }
        }
    }
}

// ---------- 设计参数 ----------

/** 设计稿基准：390dp 宽、含状态栏共 295dp 高。 */
private val HeroDesignWidth = 390.dp
private val HeroDesignHeight = 295.dp

/** 状态栏以下的最小内容高度：295 - 26（约 26dp 状态栏）。 */
private val HeroContentMinHeight = 269.dp

/** 内容舞台最大宽度：更宽的屏幕上内容居中限宽。 */
private val HeroStageMaxWidth = 430.dp

/** 云浪深色描边宽度（设计稿 dp）。 */
private const val HeroWaveStroke = 2.4f

/** 吉祥物在设计稿里的位置与尺寸（原图 1064x657 透明 PNG）。 */
private const val HeroMascotWidth = 261f
private const val HeroMascotRightMargin = 14f
private const val HeroMascotBottomMargin = 3f
private const val HeroMascotAspect = 1064f / 657f

private val HeroSkyTop = Color(0xFF38BDF8)
private val HeroSkyMid = Color(0xFF5CC9F9)
private val HeroSkyBottom = Color(0xFF7DD3FC)

private val HeroInk = Color(0xFF0F253B)
private val HeroInkDeep = Color(0xFF112F46)
private val HeroWaveEdge = Color(0xFF122C46)
private val HeroHighColor = Color(0xFF0C6179)
private val HeroClawsColor = Color(0xFFD74C0B)
private val HeroPhoneColor = Color(0xFF123548)
private val HeroGreen = Color(0xFF008560)

/** 柔光：中心 (252,214)，半径 (250,168)，alpha = (1 - t)^1.7 * 224/255。 */
private const val HeroHaloCx = 252f
private const val HeroHaloCy = 214f
private const val HeroHaloRx = 250f
private const val HeroHaloRy = 168f
private const val HeroHaloPeak = 224f / 255f

private val HeroHaloStops: Array<Pair<Float, Color>> = Array(21) { i ->
    val t = i / 20f
    val alpha = (1f - t).coerceAtLeast(0f).pow(1.7f) * HeroHaloPeak
    t to Color.White.copy(alpha = alpha)
}

/** 云朵：cx, cy, 缩放, alpha（设计稿 dp / 0..255）。 */
private val HeroClouds: Array<FloatArray> = arrayOf(
    floatArrayOf(276f, 94f, 0.72f, 236f),
    floatArrayOf(378f, 143f, 0.73f, 222f),
    floatArrayOf(47f, 218f, 0.83f, 236f),
    floatArrayOf(212f, 91f, 0.47f, 224f),
)

/** 云浪：每朵圆弧的 cx, cy, 半径（设计稿 dp，圆心在设计稿底边以下）。 */
private val HeroWaveBumps: Array<FloatArray> = arrayOf(
    floatArrayOf(-6f, 316f, 69f),
    floatArrayOf(75f, 317f, 45f),
    floatArrayOf(145f, 315f, 52f),
    floatArrayOf(224f, 329f, 55f),
    floatArrayOf(310f, 318f, 53f),
    floatArrayOf(389f, 312f, 51f),
)

// ---------- 绘制 ----------

private fun DrawScope.drawHeroSky(mascot: ImageBitmap) {
    val dpPx = 1.dp.toPx()
    val stageWidth = min(size.width, HeroStageMaxWidth.toPx())
    if (stageWidth <= 0f) return
    val stageLeft = (size.width - stageWidth) / 2f
    // 设计稿 1dp → 实际像素
    val k = stageWidth / HeroDesignWidth.value

    // 1. 柔光
    val haloX = stageLeft + HeroHaloCx * k
    val haloY = HeroHaloCy * dpPx
    drawHeroHalo(Offset(haloX, haloY), HeroHaloRx * k, HeroHaloRy * dpPx)

    // 2. 云朵
    for (cloud in HeroClouds) {
        drawHeroCloud(
            center = Offset(stageLeft + cloud[0] * k, cloud[1] * dpPx),
            scale = cloud[2] * k,
            alpha = cloud[3] / 255f,
        )
    }

    // 3. 云浪：先深色描边，再白色主体（二者都是同一组圆的并集）
    drawPath(wavePath(stageLeft, k, dpPx, HeroWaveStroke * k), HeroWaveEdge)
    drawPath(wavePath(stageLeft, k, dpPx, 0f), Color.White)

    // 4. 双虾（底边右对齐，压在云浪之上）
    if (mascot.width > 0 && mascot.height > 0) {
        val mascotWidth = HeroMascotWidth * k
        val mascotHeight = mascotWidth / HeroMascotAspect
        val right = stageLeft + stageWidth - HeroMascotRightMargin * k
        val bottom = size.height - HeroMascotBottomMargin * k
        val left = right - mascotWidth
        val top = bottom - mascotHeight
        withTransform({
            translate(left = left, top = top)
            scale(
                scaleX = mascotWidth / mascot.width,
                scaleY = mascotHeight / mascot.height,
                pivot = Offset.Zero,
            )
        }) {
            drawImage(mascot)
        }
    }
}

private fun DrawScope.drawHeroHalo(center: Offset, radiusX: Float, radiusY: Float) {
    if (radiusX <= 0f || radiusY <= 0f) return
    withTransform({
        translate(left = center.x, top = center.y)
        scale(scaleX = radiusX / radiusY, scaleY = 1f, pivot = Offset.Zero)
    }) {
        drawCircle(
            brush = Brush.radialGradient(
                *HeroHaloStops,
                center = Offset.Zero,
                radius = radiusY,
            ),
            radius = radiusY,
            center = Offset.Zero,
        )
    }
}

private fun DrawScope.drawHeroCloud(center: Offset, scale: Float, alpha: Float) {
    if (scale <= 0f || alpha <= 0f) return
    val cx = center.x
    val cy = center.y
    val s = scale
    val path = Path()
    // 底部长条 (-23,-1)-(23,11) 圆角 10
    path.addRoundRect(
        RoundRect(Rect(cx - 23f * s, cy - s, cx + 23f * s, cy + 11f * s), CornerRadius(6f * s))
    )
    // 三个鼓包 (-12,2,r10) (2,-4,r13) (16,3,r8)
    addCircle(path, cx - 12f * s, cy + 2f * s, 10f * s)
    addCircle(path, cx + 2f * s, cy - 4f * s, 13f * s)
    addCircle(path, cx + 16f * s, cy + 3f * s, 8f * s)
    drawPath(path, color = Color.White.copy(alpha = alpha))
}

private fun addCircle(path: Path, cx: Float, cy: Float, r: Float) {
    path.addOval(Rect(cx - r, cy - r, cx + r, cy + r))
}

/**
 * 云浪形状：一组圆弧（圆心在底边以下）+ 下方整块填白。
 * [extra] 用于向外扩张出深色描边。
 */
private fun DrawScope.wavePath(stageLeft: Float, k: Float, dpPx: Float, extra: Float): Path {
    val path = Path()
    val bottom = size.height
    for (bump in HeroWaveBumps) {
        val cx = stageLeft + bump[0] * k
        val cy = bottom + (bump[1] - HeroDesignHeight.value) * k
        val r = bump[2] * k + extra
        path.addOval(Rect(cx - r, cy - r, cx + r, cy + r))
    }
    // 延伸到平板两侧，防止云浪在限宽处截断。
    var x = stageLeft - 92f * k
    while (x > -100f * k) {
        addCircle(path, x, bottom + 20f * k, 55f * k + extra)
        addCircle(path, size.width - x, bottom + 20f * k, 55f * k + extra)
        x -= 90f * k
    }
    val floorY = bottom - 3f * k - extra
    path.addRect(Rect(0f, floorY, size.width, floorY + 40f * dpPx))
    return path
}

private fun buildWordmark(name: String, baseSp: Float): AnnotatedString = buildAnnotatedString {
    val split = name.indexOf("Claws")
    if (split < 0) {
        append(name)
        return@buildAnnotatedString
    }
    withStyle(SpanStyle(HeroHighColor, baseSp.sp, FontWeight.Medium)) { append(name.take(split)) }
    withStyle(SpanStyle(HeroClawsColor, baseSp.sp, FontWeight.ExtraBold)) { append("Claws") }
    withStyle(SpanStyle(HeroPhoneColor, (baseSp * 0.87f).sp, FontWeight.SemiBold)) { append(name.drop(split + 5)) }
}
