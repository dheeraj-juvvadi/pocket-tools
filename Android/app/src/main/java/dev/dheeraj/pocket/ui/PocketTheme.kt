package dev.dheeraj.pocket.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dheeraj.pocket.R

val Glacier = Color(0xFFFF8442)
val OnGlacier = Color(0xFF21150C)

private val Night = darkColorScheme(
    primary = Glacier, onPrimary = OnGlacier,
    primaryContainer = Color(0xFF512C1B), onPrimaryContainer = Color(0xFFFFE4D1),
    secondary = Color(0xFFD0D7E1), onSecondary = Color(0xFF141720),
    secondaryContainer = Color(0xFF2F2E30), onSecondaryContainer = Color(0xFFF6F6F9),
    tertiary = Glacier, onTertiary = OnGlacier,
    background = Color(0xFF101011), onBackground = Color(0xFFF6F6F9),
    surface = Color(0xFF171718), onSurface = Color(0xFFF6F6F9),
    surfaceVariant = Color(0xFF2B2B2D), onSurfaceVariant = Color(0xFFB0AFAF),
    surfaceContainerLowest = Color(0xFF070708), surfaceContainerLow = Color(0xFF171718),
    surfaceContainer = Color(0xFF222224), surfaceContainerHigh = Color(0xFF28282B),
    surfaceContainerHighest = Color(0xFF323235), surfaceTint = Color.Transparent,
    inverseSurface = Color(0xFFF6F6F9), inverseOnSurface = Color(0xFF171718),
    outline = Color(0xFF6C7C88), outlineVariant = Color(0xFF343437),
    error = Color(0xFFFF8076), onError = Color(0xFF330B07),
    errorContainer = Color(0xFF522322), onErrorContainer = Color(0xFFFFDFDB)
)
private val Day = lightColorScheme(
    primary = Color(0xFF145EDC), onPrimary = Color.White,
    primaryContainer = Color(0xFFE0EDFF), onPrimaryContainer = Color(0xFF0C346A),
    secondary = Color(0xFF28354A), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE9ECF0), onSecondaryContainer = Color(0xFF121A26),
    tertiary = Color(0xFF145EDC), onTertiary = Color.White,
    background = Color(0xFFFEFDFC), onBackground = Color(0xFF16243B),
    surface = Color.White, onSurface = Color(0xFF16243B),
    surfaceVariant = Color(0xFFEFF1F5), onSurfaceVariant = Color(0xFF5A677A),
    surfaceContainerLowest = Color(0xFFE1E4E9), surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFF2F3F6), surfaceContainerHigh = Color(0xFFEDEFF4),
    surfaceContainerHighest = Color(0xFFE6EBF0), surfaceTint = Color.Transparent,
    outline = Color(0xFF738095), outlineVariant = Color(0xFFE2E6ED),
    error = Color(0xFFAD3028)
)

@OptIn(ExperimentalTextApi::class)
private val body = FontFamily(
    listOf(400, 500, 600, 700).map { weight ->
        Font(R.font.inter, FontWeight(weight),
            variationSettings = FontVariation.Settings(FontVariation.weight(weight)))
    }
)
internal val PocketSerif = FontFamily(Font(R.font.newsreader, FontWeight.Medium))
private val display = body
private val heading = body
private fun style(size: Int, line: Int, weight: Int, tracking: Float, family: FontFamily = body) =
    TextStyle(fontFamily = family, fontWeight = FontWeight(weight), fontSize = size.sp,
        lineHeight = line.sp, letterSpacing = tracking.sp, fontFeatureSettings = "tnum")

private val type = Typography(
    displayLarge = style(68, 72, 600, -2.9f, display),
    displayMedium = style(48, 51, 600, -1.9f, display),
    displaySmall = style(38, 42, 600, -1.3f, display),
    headlineLarge = style(36, 41, 500, -1.35f, PocketSerif),
    headlineMedium = style(31, 36, 500, -1.12f, PocketSerif),
    headlineSmall = style(27, 32, 500, -0.85f, PocketSerif),
    titleLarge = style(24, 29, 500, -0.72f, PocketSerif),
    titleMedium = style(17, 22, 600, -0.36f, heading),
    titleSmall = style(15, 20, 600, -0.22f),
    bodyLarge = style(16, 23, 400, -0.1f),
    bodyMedium = style(14, 20, 400, -0.03f),
    bodySmall = style(12, 17, 400, 0.07f),
    labelLarge = style(15, 20, 600, -0.23f),
    labelMedium = style(13, 18, 500, 0f),
    labelSmall = style(11, 16, 500, 0.06f)
)

@Composable
fun PocketTheme(dark: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) Night else Day, typography = type, content = content)
}

/** High-contrast index used on the export quality scale. */
@Composable
fun PocketButton(modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    val background = MaterialTheme.colorScheme.background
    Canvas(modifier.size(36.dp)) {
        val height = size.minDimension * 0.75f
        val radius = height * 0.24f
        val edge = Offset(0f, height * .5f)
        drawLine(background, center - edge, center + edge, radius * 1.7f, cap = StrokeCap.Round)
        drawLine(accent, center - edge, center + edge, radius, cap = StrokeCap.Round)
    }
}
