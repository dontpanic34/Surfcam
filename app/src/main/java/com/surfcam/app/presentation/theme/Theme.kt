package com.surfcam.app.presentation.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Palette sombre : lisible en plein soleil, et économe en batterie sur écran OLED. */
object SurfColors {
    val Night = Color(0xFF0A151C)
    val Deep = Color(0xFF111F28)
    val Card = Color(0xFF172630)
    val Line = Color(0xFF243746)
    // Version d'essai « vrai ×5 » : couleur d'accent violette (au lieu de l'aqua) pour la reconnaître d'un coup d'œil.
    val Aqua = Color(0xFFC792FF)
    val OnAqua = Color(0xFF240A3A)
    val Foam = Color(0xFFF1F4F5)
    val Muted = Color(0xFF8FA3AF)
    val Ok = Color(0xFF46D39A)
    val Warn = Color(0xFFDDB36C)
    val Alert = Color(0xFFFF5A52)
    val Info = Color(0xFF6FB7FF)
}

private val scheme = darkColorScheme(
    primary = SurfColors.Aqua,
    onPrimary = SurfColors.OnAqua,
    secondary = SurfColors.Info,
    background = SurfColors.Night,
    onBackground = SurfColors.Foam,
    surface = SurfColors.Deep,
    onSurface = SurfColors.Foam,
    surfaceVariant = SurfColors.Card,
    onSurfaceVariant = SurfColors.Muted,
    error = SurfColors.Alert,
    onError = Color(0xFF2B0000),
    outline = SurfColors.Line,
)

private val shapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
)

@Composable
fun SurfCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, shapes = shapes, content = content)
}
