package com.highclaws.phone.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.highclaws.phone.R

/** HighClaws 官网风格调色板（与 res/values/colors.xml 保持一致）。 */
object HcColors {
    val Sky400 = Color(0xFF38BDF8)
    val Sky300 = Color(0xFF7DD3FC)
    val Sky500 = Color(0xFF0EA5E9)
    val Sky100 = Color(0xFFE0F2FE)
    val Orange500 = Color(0xFFF97316)
    val Orange600 = Color(0xFFEA580C)
    val Orange100 = Color(0xFFFFEDD5)
    val Ink900 = Color(0xFF082F49)
    val Ink800 = Color(0xFF0C4A6E)
    val Ink600 = Color(0xFF075985)
    val Slate500 = Color(0xFF64748B)
    val Green600 = Color(0xFF16A34A)
    val Green100 = Color(0xFFDCFCE7)
    val Red600 = Color(0xFFDC2626)
    val Amber500 = Color(0xFFF59E0B)
    val LogBg = Color(0xFF082F49)
    val LogText = Color(0xFFE0F2FE)
}

/** Inter（res/font/inter.ttf，可变字体）；中文缺字时由系统字体回退。 */
val HcFontFamily: FontFamily = FontFamily(
    Font(R.font.inter, weight = FontWeight.Normal),
    Font(R.font.inter, weight = FontWeight.Medium),
    Font(R.font.inter, weight = FontWeight.SemiBold),
    Font(R.font.inter, weight = FontWeight.Bold),
    Font(R.font.inter, weight = FontWeight.ExtraBold),
)

private val HcTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = HcFontFamily,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = HcFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = HcFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 19.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = HcFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = HcFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = HcFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = HcFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = HcFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
    ),
)

private val HcColorScheme = lightColorScheme(
    primary = HcColors.Orange500,
    onPrimary = Color.White,
    primaryContainer = HcColors.Orange100,
    onPrimaryContainer = HcColors.Orange600,
    secondary = HcColors.Sky500,
    onSecondary = Color.White,
    background = HcColors.Sky400,
    onBackground = HcColors.Ink900,
    surface = Color.White,
    onSurface = HcColors.Ink900,
    onSurfaceVariant = HcColors.Ink800,
    outline = HcColors.Sky400,
    error = HcColors.Red600,
    onError = Color.White,
)

@Composable
fun HcTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = HcColorScheme,
        typography = HcTypography,
        content = content,
    )
}
