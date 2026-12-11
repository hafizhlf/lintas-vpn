@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.lintas.ui.expressive

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/**
 * "Tenang": the Material 3 Expressive direction chosen for Lintas.
 *
 * The palette is built around the green the app already used as a stamp
 * colour; the warm tertiary is reserved for WARP-specific accents such as the
 * MASQUE chip. Only the preview screen uses this theme today, which is why it
 * lives in the debug source set until the real screens move over.
 */
private val LightColors = lightColorScheme(
    primary = Color(0xFF335E4A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFB7E4CC),
    onPrimaryContainer = Color(0xFF002114),
    inversePrimary = Color(0xFF9BD4B6),
    secondary = Color(0xFF506353),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD3E8D5),
    onSecondaryContainer = Color(0xFF0E1F12),
    tertiary = Color(0xFF8A4A28),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFDBC8),
    onTertiaryContainer = Color(0xFF321200),
    background = Color(0xFFF6F6F1),
    onBackground = Color(0xFF1B1C18),
    surface = Color(0xFFFBFBF6),
    onSurface = Color(0xFF1B1C18),
    surfaceVariant = Color(0xFFDDE1D8),
    onSurfaceVariant = Color(0xFF424840),
    surfaceTint = Color(0xFF335E4A),
    inverseSurface = Color(0xFF2F312C),
    inverseOnSurface = Color(0xFFF0F1EA),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    outline = Color(0xFF73796F),
    outlineVariant = Color(0xFFC3C8BF),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFBFBF6),
    surfaceDim = Color(0xFFD9DBD4),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF3F3EE),
    surfaceContainer = Color(0xFFEDEEE8),
    surfaceContainerHigh = Color(0xFFE7E8E2),
    surfaceContainerHighest = Color(0xFFE1E3DC),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9BD3B4),
    onPrimary = Color(0xFF003824),
    primaryContainer = Color(0xFF1C4E39),
    onPrimaryContainer = Color(0xFFB7E4CC),
    inversePrimary = Color(0xFF335E4A),
    secondary = Color(0xFFB7CCB9),
    onSecondary = Color(0xFF233527),
    secondaryContainer = Color(0xFF394B3C),
    onSecondaryContainer = Color(0xFFD3E8D5),
    tertiary = Color(0xFFFFB68E),
    onTertiary = Color(0xFF4C260F),
    tertiaryContainer = Color(0xFF6B3A1E),
    onTertiaryContainer = Color(0xFFFFDBC8),
    background = Color(0xFF12140F),
    onBackground = Color(0xFFE3E4DD),
    surface = Color(0xFF12140F),
    onSurface = Color(0xFFE3E4DD),
    surfaceVariant = Color(0xFF424840),
    onSurfaceVariant = Color(0xFFC3C8BF),
    surfaceTint = Color(0xFF9BD3B4),
    inverseSurface = Color(0xFFE3E4DD),
    inverseOnSurface = Color(0xFF2F312C),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFF8D9388),
    outlineVariant = Color(0xFF424840),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF383A34),
    surfaceDim = Color(0xFF12140F),
    surfaceContainerLowest = Color(0xFF0D0F0B),
    surfaceContainerLow = Color(0xFF1A1C17),
    surfaceContainer = Color(0xFF1E211B),
    surfaceContainerHigh = Color(0xFF282B25),
    surfaceContainerHighest = Color(0xFF333630),
)

private val ExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

private val BaseTypography = Typography()

private val ExpressiveTypography = BaseTypography.copy(
    displaySmall = BaseTypography.displaySmall.copy(
        fontWeight = FontWeight.Medium,
        letterSpacing = (-0.6).sp,
    ),
    headlineLarge = BaseTypography.headlineLarge.copy(fontWeight = FontWeight.Medium),
    headlineMedium = BaseTypography.headlineMedium.copy(fontWeight = FontWeight.Medium),
    titleLarge = BaseTypography.titleLarge.copy(fontWeight = FontWeight.Medium),
)

@Composable
fun LintasTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
    MaterialExpressiveTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        motionScheme = MotionScheme.expressive(),
        shapes = ExpressiveShapes,
        typography = ExpressiveTypography,
        content = content,
    )
}
