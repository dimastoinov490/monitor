package com.example.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.core.view.WindowCompat

@Immutable
data class DiagnosticSemanticColors(
  val success: Color = StatusSuccess,
  val successContainer: Color = StatusSuccessContainer,
  val error: Color = StatusError,
  val errorContainer: Color = StatusErrorContainer,
  val warning: Color = StatusWarning,
  val warningContainer: Color = StatusWarningContainer,
  val pending: Color = StatusPending,
  val pendingContainer: Color = StatusPendingContainer,
  val cardBorder: Color = LightBorder,
  val mutedSurface: Color = LightSurfaceMuted,
)

val LocalDiagnosticColors = staticCompositionLocalOf { DiagnosticSemanticColors() }

private val LightColorScheme = lightColorScheme(
  primary = PrimaryBlue,
  onPrimary = Color.White,
  primaryContainer = PrimaryBlueContainer,
  onPrimaryContainer = OnPrimaryBlueContainer,
  secondary = SecondarySlate,
  onSecondary = Color.White,
  secondaryContainer = SecondarySlateContainer,
  onSecondaryContainer = OnSecondarySlateContainer,
  tertiary = StatusSuccess,
  onTertiary = Color.White,
  background = LightBackground,
  onBackground = GraphiteInk,
  surface = LightSurface,
  onSurface = GraphiteInk,
  surfaceVariant = LightSurfaceMuted,
  onSurfaceVariant = SlateMutedText,
  surfaceContainerLowest = LightSurface,
  surfaceContainerLow = LightSurface,
  surfaceContainer = LightSurfaceMuted,
  surfaceContainerHigh = LightSurfaceMuted,
  outline = LightOutline,
  outlineVariant = LightBorder,
  error = StatusError,
  onError = Color.White,
  errorContainer = StatusErrorContainer,
  onErrorContainer = StatusError,
)

private val AppShapes = Shapes(
  extraSmall = RoundedCornerShape(6.dp),
  small = RoundedCornerShape(10.dp),
  medium = RoundedCornerShape(14.dp),
  large = RoundedCornerShape(18.dp),
  extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun WiFiMonitorTheme(
  dynamicColor: Boolean = true,
  content: @Composable () -> Unit,
) {
  val context = LocalContext.current
  val baseScheme = if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    val dynamic = dynamicLightColorScheme(context)
    dynamic.copy(
      background = LightBackground,
      onBackground = GraphiteInk,
      surface = LightSurface,
      onSurface = GraphiteInk,
      surfaceContainerLowest = LightSurface,
      surfaceContainerLow = LightSurface,
      surfaceVariant = LightSurfaceMuted,
      onSurfaceVariant = SlateMutedText,
      outlineVariant = LightBorder,
    )
  } else {
    LightColorScheme
  }

  val view = LocalView.current
  if (!view.isInEditMode) {
    SideEffect {
      val window = (view.context as? Activity)?.window ?: return@SideEffect
      val controller = WindowCompat.getInsetsController(window, view)
      controller.isAppearanceLightStatusBars = true
      controller.isAppearanceLightNavigationBars = true
    }
  }

  CompositionLocalProvider(
    LocalDiagnosticColors provides DiagnosticSemanticColors(),
  ) {
    MaterialTheme(
      colorScheme = baseScheme,
      typography = AppTypography,
      shapes = AppShapes,
      content = content,
    )
  }
}
