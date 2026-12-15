package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext

enum class AppThemeMode(val code: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromCode(code: String?): AppThemeMode {
            return entries.find { it.code.equals(code, ignoreCase = true) } ?: SYSTEM
        }
    }
}

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF60A5FA),
    onPrimary = Color(0xFF0F172A),
    primaryContainer = Color(0xFF1E3A5F),
    onPrimaryContainer = Color(0xFFE0F2FE),
    secondary = SilverSecondary,
    onSecondary = Color.White,
    tertiary = Color(0xFF38BDF8),
    onTertiary = Color(0xFF0F172A),
    background = SilverDarkBackground,
    onBackground = Color(0xFFF8FAFC),
    surface = SilverDarkSurface,
    onSurface = Color(0xFFF8FAFC),
    surfaceVariant = SilverDarkSurfaceVariant,
    onSurfaceVariant = Color(0xFFCBD5E1),
    outline = Color(0xFF475569),
    outlineVariant = Color(0xFF334155),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A)
)

private val LightColorScheme = lightColorScheme(
    primary = SilverPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE2E8F0),
    onPrimaryContainer = Color(0xFF0F172A),
    secondary = SilverSecondary,
    onSecondary = Color.White,
    tertiary = SilverTertiary,
    onTertiary = Color.White,
    background = SilverBackground,
    onBackground = Color(0xFF0F172A),
    surface = SilverSurface,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFF1F5F9),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFF94A3B8),
    outlineVariant = Color(0xFFE2E8F0)
)

@Composable
@ReadOnlyComposable
fun isAppDarkTheme(): Boolean = MaterialTheme.colorScheme.background.luminance() < 0.5f

@Composable
@ReadOnlyComposable
fun adaptiveDeliveryColor(): Color = if (isAppDarkTheme()) DeliveryBlueDark else DeliveryBlue

@Composable
@ReadOnlyComposable
fun adaptiveReturnColor(): Color = if (isAppDarkTheme()) ReturnGreenDark else ReturnGreen

@Composable
@ReadOnlyComposable
fun adaptiveHoldColor(): Color = if (isAppDarkTheme()) HoldAmberDark else HoldAmber

@Composable
@ReadOnlyComposable
fun adaptivePurpleColor(): Color = if (isAppDarkTheme()) SettlementPurpleDark else SettlementPurple

@Composable
fun SilverErpTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false, // Set to false for consistent ERP branding
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
