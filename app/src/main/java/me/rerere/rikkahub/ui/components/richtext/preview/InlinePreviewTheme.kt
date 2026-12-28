package me.rerere.rikkahub.ui.components.richtext.preview

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.utils.toCssHex

/**
 * Material color scheme → the `--md-*` contract consumed by interactive HTML/SVG cards.
 *
 * The shell background matches the surface that hosts the preview (HTML cards and code-block
 * previews both sit on `surfaceContainer`), so the document never falls back to transparent or
 * to a mismatched rectangle behind the card.
 */
@Composable
internal fun rememberInlinePreviewTheme(): InlinePreviewTheme {
    val darkMode = LocalDarkMode.current
    val colorScheme = MaterialTheme.colorScheme
    return remember(darkMode, colorScheme) {
        InlinePreviewTheme(
            dark = darkMode,
            surface = colorScheme.surface.toCssHex(),
            onSurface = colorScheme.onSurface.toCssHex(),
            primary = colorScheme.primary.toCssHex(),
            shellBackground = colorScheme.surfaceContainer.toCssHex(),
            colors = linkedMapOf(
                "--md-background" to colorScheme.background.toCssHex(),
                "--md-on-background" to colorScheme.onBackground.toCssHex(),
                "--md-surface" to colorScheme.surface.toCssHex(),
                "--md-surface-container-lowest" to colorScheme.surfaceContainerLowest.toCssHex(),
                "--md-surface-container-low" to colorScheme.surfaceContainerLow.toCssHex(),
                "--md-surface-container" to colorScheme.surfaceContainer.toCssHex(),
                "--md-surface-container-high" to colorScheme.surfaceContainerHigh.toCssHex(),
                "--md-surface-container-highest" to colorScheme.surfaceContainerHighest.toCssHex(),
                "--md-on-surface" to colorScheme.onSurface.toCssHex(),
                "--md-on-surface-variant" to colorScheme.onSurfaceVariant.toCssHex(),
                "--md-primary" to colorScheme.primary.toCssHex(),
                "--md-on-primary" to colorScheme.onPrimary.toCssHex(),
                "--md-primary-container" to colorScheme.primaryContainer.toCssHex(),
                "--md-on-primary-container" to colorScheme.onPrimaryContainer.toCssHex(),
                "--md-secondary" to colorScheme.secondary.toCssHex(),
                "--md-on-secondary" to colorScheme.onSecondary.toCssHex(),
                "--md-secondary-container" to colorScheme.secondaryContainer.toCssHex(),
                "--md-on-secondary-container" to colorScheme.onSecondaryContainer.toCssHex(),
                "--md-tertiary" to colorScheme.tertiary.toCssHex(),
                "--md-on-tertiary" to colorScheme.onTertiary.toCssHex(),
                "--md-tertiary-container" to colorScheme.tertiaryContainer.toCssHex(),
                "--md-on-tertiary-container" to colorScheme.onTertiaryContainer.toCssHex(),
                "--md-outline" to colorScheme.outline.toCssHex(),
                "--md-outline-variant" to colorScheme.outlineVariant.toCssHex(),
                "--md-error" to colorScheme.error.toCssHex(),
                "--md-on-error" to colorScheme.onError.toCssHex(),
                "--md-error-container" to colorScheme.errorContainer.toCssHex(),
                "--md-on-error-container" to colorScheme.onErrorContainer.toCssHex(),
            ),
        )
    }
}