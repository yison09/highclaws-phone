package com.highclaws.phone.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * A5 设计稿的线性图标。
 *
 * 每个图形都画在 24×24 的设计单位栅格上（描边 [STROKE_UNITS] 单位，圆头端点 + 圆角连接），
 * 由 [HomeIcon] 按实际尺寸等比缩放并居中，因此支持任意 `Modifier.size(...)`（默认 22.dp）。
 * 图标只画线条本身：蓝色/绿色的圆角底板由调用方绘制，图标也不带 `contentDescription`。
 */
internal enum class HomeSymbol { SLIDERS, POWER, WIFI, GLOBE, SUN, SHIELD, LOG, CHEVRON, BACK, LANGUAGE }

/** 设计栅格边长（设计单位）。 */
private const val GRID_UNITS = 24f

/** 线宽（设计单位）。 */
private const val STROKE_UNITS = 1.8f

/** 默认图标尺寸。 */
private val DEFAULT_SIZE = 22.dp

@Composable
internal fun HomeIcon(icon: HomeSymbol, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(DEFAULT_SIZE)) {
        val unit = min(size.width, size.height) / GRID_UNITS
        val left = (size.width - GRID_UNITS * unit) / 2f
        val top = (size.height - GRID_UNITS * unit) / 2f
        translate(left, top) { drawHomeSymbol(icon, tint, unit) }
    }
}

private fun DrawScope.drawHomeSymbol(icon: HomeSymbol, tint: Color, u: Float) {
    val sw = STROKE_UNITS * u
    val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

    fun pt(x: Float, y: Float) = Offset(x * u, y * u)

    fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
        drawLine(tint, pt(x1, y1), pt(x2, y2), strokeWidth = sw, cap = StrokeCap.Round)

    fun polyline(vararg xy: Float) {
        val p = Path()
        p.moveTo(xy[0] * u, xy[1] * u)
        var i = 2
        while (i + 1 < xy.size) {
            p.lineTo(xy[i] * u, xy[i + 1] * u)
            i += 2
        }
        drawPath(p, tint, style = stroke)
    }

    fun ring(cx: Float, cy: Float, r: Float) =
        drawCircle(tint, radius = r * u, center = pt(cx, cy), style = stroke)

    fun dot(cx: Float, cy: Float, r: Float) =
        drawCircle(tint, radius = r * u, center = pt(cx, cy))

    fun arc(cx: Float, cy: Float, r: Float, startAngle: Float, sweepAngle: Float) =
        drawArc(
            color = tint,
            startAngle = startAngle,
            sweepAngle = sweepAngle,
            useCenter = false,
            topLeft = pt(cx - r, cy - r),
            size = Size(2f * r * u, 2f * r * u),
            style = stroke,
        )

    when (icon) {
        // 三条横向滑轨，每根带一个空心旋钮：上偏左、中偏右、下更偏左（见设计稿右上按钮 / 控制档位）。
        HomeSymbol.SLIDERS -> {
            val ys = floatArrayOf(6.5f, 12f, 17.5f)
            val knobs = floatArrayOf(8.8f, 16f, 8.2f)
            val knobR = 2f
            for (i in ys.indices) {
                line(3.5f, ys[i], knobs[i] - knobR, ys[i])
                line(knobs[i] + knobR, ys[i], 20.5f, ys[i])
                ring(knobs[i], ys[i], knobR)
            }
        }

        // 电源：顶部留缺口的圆环 + 从缺口穿入的竖杆（缺口朝上）。
        HomeSymbol.POWER -> {
            val cy = 13.2f
            val r = 7.6f
            arc(12f, cy, r, startAngle = -54f, sweepAngle = 288f)
            line(12f, 3.2f, 12f, 12f)
        }

        // Wi-Fi：底部圆点 + 三条同心弧。
        HomeSymbol.WIFI -> {
            val cx = 12f
            val cy = 16.25f
            dot(cx, cy, 1f)
            arc(cx, cy, 3.2f, startAngle = 226f, sweepAngle = 88f)
            arc(cx, cy, 5.9f, startAngle = 226f, sweepAngle = 88f)
            arc(cx, cy, 8.6f, startAngle = 226f, sweepAngle = 88f)
        }

        // 地球：外圈 + 经线椭圆 + 赤道。LANGUAGE（界面语言）沿用同一图形。
        HomeSymbol.GLOBE, HomeSymbol.LANGUAGE -> {
            ring(12f, 12f, 9f)
            drawOval(
                color = tint,
                topLeft = pt(8f, 3f),
                size = Size(8f * u, 18f * u),
                style = stroke,
            )
            line(3f, 12f, 21f, 12f)
        }

        // 太阳：圆心 + 八道等距光芒（保持亮屏）。
        HomeSymbol.SUN -> {
            ring(12f, 12f, 4.3f)
            for (i in 0 until 8) {
                val a = i * PI / 4.0
                val dx = cos(a).toFloat()
                val dy = sin(a).toFloat()
                line(12f + dx * 6.8f, 12f + dy * 6.8f, 12f + dx * 9f, 12f + dy * 9f)
            }
        }

        // 盾牌 + 对勾（权限管理）。
        HomeSymbol.SHIELD -> {
            val shield = Path().apply {
                moveTo(12f * u, 3.4f * u)
                cubicTo(14.6f * u, 4.1f * u, 17.6f * u, 5.2f * u, 18.9f * u, 6.5f * u)
                lineTo(18.9f * u, 12.2f * u)
                cubicTo(18.9f * u, 16.5f * u, 15.9f * u, 19.5f * u, 12f * u, 20.4f * u)
                cubicTo(8.1f * u, 19.5f * u, 5.1f * u, 16.5f * u, 5.1f * u, 12.2f * u)
                lineTo(5.1f * u, 6.5f * u)
                cubicTo(6.4f * u, 5.2f * u, 9.4f * u, 4.1f * u, 12f * u, 3.4f * u)
                close()
            }
            drawPath(shield, tint, style = stroke)
            polyline(8.6f, 12f, 11f, 14.4f, 15.4f, 10f)
        }

        // 运行日志：一页圆角文本单页，内含三条横线（末行略短）。
        HomeSymbol.LOG -> {
            drawRoundRect(
                color = tint,
                topLeft = pt(5.9f, 3.4f),
                size = Size(12.2f * u, 17.2f * u),
                cornerRadius = CornerRadius(2.8f * u),
                style = stroke,
            )
            line(9f, 9.6f, 15f, 9.6f)
            line(9f, 13f, 15f, 13f)
            line(9f, 16.4f, 13.8f, 16.4f)
        }

        // 列表行尾的右箭头。
        HomeSymbol.CHEVRON -> polyline(9.4f, 6.8f, 14.6f, 12f, 9.4f, 17.2f)

        // 返回：左箭头。
        HomeSymbol.BACK -> polyline(14.6f, 6.8f, 9.4f, 12f, 14.6f, 17.2f)
    }
}
