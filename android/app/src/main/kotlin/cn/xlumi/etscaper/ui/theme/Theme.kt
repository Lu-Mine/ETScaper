package cn.xlumi.etscaper.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Material Design 3 配色方案（https://m3.material.io/styles/color/roles）。
 *
 * 以钴蓝为主色（primary）、冷灰蓝为中性色（secondary / surfaceContainer 五级台阶）、
 * 翠绿为第三色（tertiary，用于正确答案与对账一致），不靠 1px 边框堆砌层级。
 */
private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF1E56D9),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDBE6FF),
    onPrimaryContainer = Color(0xFF001947),
    secondary = Color(0xFF4E5D78),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD7E2F9),
    onSecondaryContainer = Color(0xFF0D1C32),
    tertiary = Color(0xFF0F7A4D),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFCFF5DF),
    onTertiaryContainer = Color(0xFF002112),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF8FAFD),
    onBackground = Color(0xFF111827),
    surface = Color(0xFFF8FAFD),
    onSurface = Color(0xFF111827),
    surfaceVariant = Color(0xFFE1E6F0),
    onSurfaceVariant = Color(0xFF444D5E),
    surfaceDim = Color(0xFFD8DCE6),
    surfaceBright = Color(0xFFF8FAFD),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF2F5FA),
    surfaceContainer = Color(0xFFECEFF6),
    surfaceContainerHigh = Color(0xFFE5EAF3),
    surfaceContainerHighest = Color(0xFFDFE4EE),
    outline = Color(0xFF747D8F),
    outlineVariant = Color(0xFFC5CBD8),
    inverseSurface = Color(0xFF282F3C),
    inverseOnSurface = Color(0xFFEEF1F7),
    inversePrimary = Color(0xFFB2C5FF),
    scrim = Color(0xFF000000),
)

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFFB2C5FF),
    onPrimary = Color(0xFF002B74),
    primaryContainer = Color(0xFF0B3FA8),
    onPrimaryContainer = Color(0xFFDBE6FF),
    secondary = Color(0xFFB8C7E2),
    onSecondary = Color(0xFF223149),
    secondaryContainer = Color(0xFF384760),
    onSecondaryContainer = Color(0xFFD7E2F9),
    tertiary = Color(0xFF84DAA9),
    onTertiary = Color(0xFF003821),
    tertiaryContainer = Color(0xFF005232),
    onTertiaryContainer = Color(0xFFCFF5DF),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0E131D),
    onBackground = Color(0xFFE4E8F2),
    surface = Color(0xFF0E131D),
    onSurface = Color(0xFFE4E8F2),
    surfaceVariant = Color(0xFF283040),
    onSurfaceVariant = Color(0xFFB9C2D4),
    surfaceDim = Color(0xFF0E131D),
    surfaceBright = Color(0xFF343B4A),
    surfaceContainerLowest = Color(0xFF090D16),
    surfaceContainerLow = Color(0xFF151B27),
    surfaceContainer = Color(0xFF1A212F),
    surfaceContainerHigh = Color(0xFF242C3B),
    surfaceContainerHighest = Color(0xFF2E3748),
    outline = Color(0xFF838C9E),
    outlineVariant = Color(0xFF3A4354),
    inverseSurface = Color(0xFFE4E8F2),
    inverseOnSurface = Color(0xFF1C2330),
    inversePrimary = Color(0xFF1E56D9),
    scrim = Color(0xFF000000),
)

/** Material Design 3 字阶（https://m3.material.io/styles/typography/type-scale-tokens）。 */
private val EtsTypography = Typography(
    displaySmall = TextStyle(
        fontSize = 36.sp,
        lineHeight = 44.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
    ),
    headlineMedium = TextStyle(
        fontSize = 28.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp,
    ),
    headlineSmall = TextStyle(
        fontSize = 24.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.1).sp,
    ),
    titleLarge = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.sp,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.15.sp,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.25.sp,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.25.sp,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.4.sp,
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
    ),
)

/** Material Design 3 形状阶梯（https://m3.material.io/styles/shape/shape-scale-tokens）。 */
private val EtsShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** 补充 M3 未内置的警告色对；成功走 tertiaryContainer，错误走 errorContainer。 */
@Immutable
data class EtsSemantic(
    val warnContainer: Color,
    val onWarnContainer: Color,
    val warnAccent: Color,
)

private val LightSemantic = EtsSemantic(
    warnContainer = Color(0xFFFFF0D4),
    onWarnContainer = Color(0xFF4B2C00),
    warnAccent = Color(0xFFB26200),
)

private val DarkSemantic = EtsSemantic(
    warnContainer = Color(0xFF3E2908),
    onWarnContainer = Color(0xFFFFDDA9),
    warnAccent = Color(0xFFF6BD60),
)

private val LocalSemantic = staticCompositionLocalOf { LightSemantic }

object EtscaperTheme {
    val semantic: EtsSemantic
        @Composable get() = LocalSemantic.current
}

@Composable
fun EtscaperTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalSemantic provides if (darkTheme) DarkSemantic else LightSemantic,
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
            typography = EtsTypography,
            shapes = EtsShapes,
            content = content,
        )
    }
}
