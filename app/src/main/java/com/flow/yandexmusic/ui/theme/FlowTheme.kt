package com.flow.yandexmusic.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class YMAppTheme(val rawValue: String) {
    SYSTEM("system"),
    DARK("dark"),
    MIDNIGHT("midnight"),
    LIGHT("light"),
    LATTE("latte");

    val title: String
        get() = when (this) {
            SYSTEM -> "Системная"
            DARK -> "Графитовая"
            MIDNIGHT -> "Полночь"
            LIGHT -> "Светлая"
            LATTE -> "Тёплый песок"
        }

    val subtitle: String
        get() = when (this) {
            SYSTEM -> "Повторяет оформление системы"
            DARK -> "Мягкий графит и тёплое золото"
            MIDNIGHT -> "Глубокий вечерний синий"
            LIGHT -> "Воздушный алебастр и янтарь"
            LATTE -> "Кремовый песок и терракота"
        }

    companion object {
        fun fromRawValue(raw: String?): YMAppTheme =
            entries.firstOrNull { it.rawValue == raw } ?: DARK
    }
}

@Immutable
data class FlowPalette(
    val id: String,
    val isLight: Boolean,
    val bg: Color,
    val sidebarBg: Color,
    val playerBg: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val surfaceComponent: Color,
    val surfaceComponentHover: Color,
    val border: Color,
    val borderHover: Color,
    val fg: Color,
    val fg80: Color,
    val fg60: Color,
    val fg40: Color,
    val accent: Color,
    val onAccent: Color,
    val shadowColor: Color,
    val playerBarShadow: Color
) {
    companion object {
        /** Soft graphite dark theme (#111216) with warm gold accent (#F5C430) */
        val Graphite = FlowPalette(
            id = "graphite",
            isLight = false,
            bg = Color(0xFF101115),
            sidebarBg = Color(0xFF15161B),
            playerBg = Color(0xFF1A1C22),
            surface = Color(0xFF181A20),
            surfaceHigh = Color(0xFF23262F),
            surfaceComponent = Color.White.copy(alpha = 0.075f),
            surfaceComponentHover = Color.White.copy(alpha = 0.14f),
            border = Color.White.copy(alpha = 0.07f),
            borderHover = Color.White.copy(alpha = 0.18f),
            fg = Color(0xFFF4F5F8),
            fg80 = Color(0xFFF4F5F8).copy(alpha = 0.82f),
            fg60 = Color(0xFFF4F5F8).copy(alpha = 0.58f),
            fg40 = Color(0xFFF4F5F8).copy(alpha = 0.38f),
            accent = Color(0xFFF5C430),
            onAccent = Color(0xFF121316),
            shadowColor = Color.Black.copy(alpha = 0.36f),
            playerBarShadow = Color.Black.copy(alpha = 0.48f)
        )

        /** Deep muted slate-blue night theme (#0E131F) with warm gold accent (#F5C642) */
        val Midnight = FlowPalette(
            id = "midnight",
            isLight = false,
            bg = Color(0xFF0E131F),
            sidebarBg = Color(0xFF131928),
            playerBg = Color(0xFF182033),
            surface = Color(0xFF161D2E),
            surfaceHigh = Color(0xFF202A40),
            surfaceComponent = Color(0xFFC3D6FF).copy(alpha = 0.085f),
            surfaceComponentHover = Color(0xFFC3D6FF).copy(alpha = 0.15f),
            border = Color(0xFFCDDCFF).copy(alpha = 0.075f),
            borderHover = Color(0xFFCDDCFF).copy(alpha = 0.20f),
            fg = Color(0xFFEEF2FA),
            fg80 = Color(0xFFEEF2FA).copy(alpha = 0.82f),
            fg60 = Color(0xFFD2DCF2).copy(alpha = 0.60f),
            fg40 = Color(0xFFC3D0EB).copy(alpha = 0.40f),
            accent = Color(0xFFF5C642),
            onAccent = Color(0xFF0E131F),
            shadowColor = Color(0xFF040812).copy(alpha = 0.42f),
            playerBarShadow = Color(0xFF040812).copy(alpha = 0.52f)
        )

        /** Airy warm alabaster light theme (#F5F4F0) with warm amber accent (#D47B00) */
        val Light = FlowPalette(
            id = "light",
            isLight = true,
            bg = Color(0xFFF5F4F0),
            sidebarBg = Color(0xFFECEAE3),
            playerBg = Color(0xFFFFFFFF),
            surface = Color(0xFFFFFFFF),
            surfaceHigh = Color(0xFFE6E3DB),
            surfaceComponent = Color(0xFF1C1B19).copy(alpha = 0.055f),
            surfaceComponentHover = Color(0xFF1C1B19).copy(alpha = 0.11f),
            border = Color(0xFF1C1B19).copy(alpha = 0.075f),
            borderHover = Color(0xFF1C1B19).copy(alpha = 0.18f),
            fg = Color(0xFF181715),
            fg80 = Color(0xFF3E3C39),
            fg60 = Color(0xFF6E6B66),
            fg40 = Color(0xFF98958F),
            accent = Color(0xFFD47B00),
            onAccent = Color.White,
            shadowColor = Color(0xFF1E1914).copy(alpha = 0.08f),
            playerBarShadow = Color(0xFF1E1914).copy(alpha = 0.10f)
        )

        /** Soft cream-sand light theme (#EFE9DE) with warm terracotta-amber accent (#BE6416) */
        val Latte = FlowPalette(
            id = "latte",
            isLight = true,
            bg = Color(0xFFEFE9DE),
            sidebarBg = Color(0xFFE5DDD0),
            playerBg = Color(0xFFF9F5EE),
            surface = Color(0xFFF8F4EC),
            surfaceHigh = Color(0xFFDFD6C6),
            surfaceComponent = Color(0xFF2E2418).copy(alpha = 0.065f),
            surfaceComponentHover = Color(0xFF2E2418).copy(alpha = 0.12f),
            border = Color(0xFF2E2418).copy(alpha = 0.08f),
            borderHover = Color(0xFF2E2418).copy(alpha = 0.20f),
            fg = Color(0xFF241E18),
            fg80 = Color(0xFF4C4238),
            fg60 = Color(0xFF786B5D),
            fg40 = Color(0xFF9E9182),
            accent = Color(0xFFBE6416),
            onAccent = Color.White,
            shadowColor = Color(0xFF2E2214).copy(alpha = 0.09f),
            playerBarShadow = Color(0xFF2E2214).copy(alpha = 0.11f)
        )

        fun resolve(theme: YMAppTheme, systemDark: Boolean): FlowPalette = when (theme) {
            YMAppTheme.SYSTEM -> if (systemDark) Graphite else Light
            YMAppTheme.DARK -> Graphite
            YMAppTheme.MIDNIGHT -> Midnight
            YMAppTheme.LIGHT -> Light
            YMAppTheme.LATTE -> Latte
        }
    }
}

object FlowDesignTokens {
    /** Softened warm-gold fill (#F5C428) for primary action discs/pills. */
    val AccentFill = Color(0xFFF5C428)
    val HeartRed = Color(0xFFFF4D5A)
    val CornerRadiusHero = 22.dp
    val CornerRadiusLarge = 16.dp
    val CornerRadiusMedium = 12.dp
    val CornerRadiusSmall = 8.dp
    val PillRadius = 100.dp
}

val LocalFlowPalette = staticCompositionLocalOf { FlowPalette.Graphite }

private val FlowTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.7).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.4).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 19.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.25).sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.5.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.1).sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.15.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 10.5.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.35.sp
    )
)

object FlowTheme {
    val palette: FlowPalette
        @Composable
        @ReadOnlyComposable
        get() = LocalFlowPalette.current
}

@Composable
fun FlowTheme(
    appTheme: YMAppTheme = YMAppTheme.DARK,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val palette = FlowPalette.resolve(appTheme, systemDark)

    val colorScheme = if (palette.isLight) {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = palette.onAccent,
            secondary = FlowDesignTokens.AccentFill,
            onSecondary = Color.Black,
            background = palette.bg,
            onBackground = palette.fg,
            surface = palette.surface,
            onSurface = palette.fg,
            surfaceVariant = palette.surfaceHigh,
            onSurfaceVariant = palette.fg60,
            outline = palette.border,
            error = FlowDesignTokens.HeartRed,
            onError = Color.White
        )
    } else {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = palette.onAccent,
            secondary = FlowDesignTokens.AccentFill,
            onSecondary = Color.Black,
            background = palette.bg,
            onBackground = palette.fg,
            surface = palette.surface,
            onSurface = palette.fg,
            surfaceVariant = palette.surfaceHigh,
            onSurfaceVariant = palette.fg60,
            outline = palette.border,
            error = FlowDesignTokens.HeartRed,
            onError = Color.White
        )
    }

    CompositionLocalProvider(LocalFlowPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = FlowTypography,
            content = content
        )
    }
}
