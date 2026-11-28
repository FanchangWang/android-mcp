package com.androidmcp.bridge.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val Base = Typography()

// System font: Chinese glyph coverage matters more than a bespoke family here.
private val Sans = FontFamily.Default

internal val AppTypography = Typography(
    displaySmall = Base.displaySmall.copy(fontFamily = Sans),
    headlineLarge = Base.headlineLarge.copy(fontFamily = Sans),
    headlineMedium = Base.headlineMedium.copy(fontFamily = Sans),
    headlineSmall = Base.headlineSmall.copy(fontFamily = Sans, fontWeight = FontWeight.SemiBold),
    titleLarge = Base.titleLarge.copy(fontFamily = Sans, fontWeight = FontWeight.SemiBold),
    titleMedium = Base.titleMedium.copy(fontFamily = Sans, fontWeight = FontWeight.SemiBold),
    titleSmall = Base.titleSmall.copy(fontFamily = Sans, fontWeight = FontWeight.Medium),
    bodyLarge = Base.bodyLarge.copy(fontFamily = Sans),
    bodyMedium = Base.bodyMedium.copy(fontFamily = Sans),
    bodySmall = Base.bodySmall.copy(fontFamily = Sans),
    labelLarge = Base.labelLarge.copy(fontFamily = Sans, fontWeight = FontWeight.Medium),
    labelMedium = Base.labelMedium.copy(fontFamily = Sans),
    labelSmall = Base.labelSmall.copy(fontFamily = Sans),
)

internal val MonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 13.sp,
    lineHeight = 20.sp,
)
