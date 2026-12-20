package com.canonusbprint.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val NeoBg = Color(0xFF0D0F12)
val NeoSurface = Color(0xFF161A20)
val NeoSurfaceAlt = Color(0xFF1E242D)
val NeoYellow = Color(0xFFFFD60A)
val NeoGreen = Color(0xFF00E676)
val NeoRed = Color(0xFFFF3B30)
val NeoCyan = Color(0xFF38BDF8)
val NeoWhite = Color(0xFFFFFFFF)
val NeoMuted = Color(0xFFB4BDCB)
val NeoBlack = Color(0xFF000000)

private val NeoColors = darkColorScheme(
    primary = NeoYellow,
    onPrimary = NeoBlack,
    secondary = NeoGreen,
    onSecondary = NeoBlack,
    error = NeoRed,
    onError = NeoWhite,
    background = NeoBg,
    onBackground = NeoWhite,
    surface = NeoSurface,
    onSurface = NeoWhite,
)

private val NeoTypography = Typography(
    titleLarge = TextStyle(fontWeight = FontWeight.Black, fontSize = 20.sp, color = NeoWhite),
    titleMedium = TextStyle(fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, color = NeoWhite),
    bodyMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 13.sp, color = NeoWhite),
    labelMedium = TextStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.sp, color = NeoMuted),
)

@Composable
fun CanonUsbPrintTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NeoColors,
        typography = NeoTypography,
        content = content,
    )
}

/**
 * Crisp Neo-Brutalist container with thick solid border and hard black/accent offset shadow.
 */
@Composable
fun NeoCard(
    modifier: Modifier = Modifier,
    borderColor: Color = Color(0xFF3A4252),
    shadowColor: Color = NeoBlack,
    backgroundColor: Color = NeoSurface,
    shadowOffset: Dp = 4.dp,
    borderWidth: Dp = 2.dp,
    contentPadding: Dp = 14.dp,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier = modifier.padding(end = shadowOffset, bottom = shadowOffset)) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .offset(x = shadowOffset, y = shadowOffset)
                .background(shadowColor)
        )
        Box(
            modifier = Modifier
                .background(backgroundColor)
                .border(borderWidth, borderColor)
                .padding(contentPadding),
            content = content,
        )
    }
}
