package org.skepsun.kototoro.desktop.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import org.skepsun.kototoro.core.source.SourcePreferenceValue
import org.skepsun.kototoro.core.ui.settings.SettingsSectionHeader
import org.skepsun.kototoro.core.ui.settings.SettingsSliderRow
import org.skepsun.kototoro.core.ui.settings.SettingsSwitchRow

/**
 * The look options of Android's appearance settings that the desktop draws: the page background made of the last
 * read work's cover (Android's `DYNAMIC_ARTWORK_BLUR`, its opacity and blur), the pure black dark theme, and whether
 * the cards show reading progress.
 */
data class DesktopLook(
    val artworkBackground: Boolean = false,
    /** Percent of the cover that shows through, Android's `background_artwork_opacity`. */
    val artworkOpacity: Int = 35,
    /** Blur radius in dp, Android's `background_artwork_blur`. */
    val artworkBlur: Int = 40,
    val blackDark: Boolean = false,
    /** Android's `show_reading_indicators`: the progress mark on the cards. */
    val readingIndicators: Boolean = true,
) {
    fun toPreferences(): Map<String, SourcePreferenceValue?> = mapOf(
        KEY_ARTWORK to SourcePreferenceValue.Toggle(artworkBackground),
        KEY_OPACITY to SourcePreferenceValue.Integer(artworkOpacity),
        KEY_BLUR to SourcePreferenceValue.Integer(artworkBlur),
        KEY_BLACK_DARK to SourcePreferenceValue.Toggle(blackDark),
        KEY_INDICATORS to SourcePreferenceValue.Toggle(readingIndicators),
    )

    companion object {
        const val KEY_ARTWORK = "look_artwork_background"
        const val KEY_OPACITY = "look_artwork_opacity"
        const val KEY_BLUR = "look_artwork_blur"
        const val KEY_BLACK_DARK = "look_black_dark"
        const val KEY_INDICATORS = "look_reading_indicators"

        fun from(values: Map<String, SourcePreferenceValue>): DesktopLook {
            val defaults = DesktopLook()
            fun toggle(key: String, default: Boolean) = (values[key] as? SourcePreferenceValue.Toggle)?.value ?: default
            fun number(key: String, default: Int) = (values[key] as? SourcePreferenceValue.Integer)?.value ?: default
            return DesktopLook(
                artworkBackground = toggle(KEY_ARTWORK, defaults.artworkBackground),
                artworkOpacity = number(KEY_OPACITY, defaults.artworkOpacity).coerceIn(0, 100),
                artworkBlur = number(KEY_BLUR, defaults.artworkBlur).coerceIn(0, 80),
                blackDark = toggle(KEY_BLACK_DARK, defaults.blackDark),
                readingIndicators = toggle(KEY_INDICATORS, defaults.readingIndicators),
            )
        }
    }
}

/** Android's appearance sub-page for the options above; every row takes effect at once. */
@Composable
internal fun DesktopAppearanceSettingsPage(controller: DesktopController, state: DesktopAppState) {
    val look = state.look
    val enabled = !state.busy
    Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().verticalScroll(rememberScrollState())
        .testTag("appearance-settings")) {
        Spacer(Modifier.height(LocalDesktopTopInset.current))
        SettingsSectionHeader(desktopText("look.backgroundSection"))
        SettingsSwitchRow(desktopText("look.artwork"), desktopText("look.artworkSummary"), look.artworkBackground,
            enabled, { controller.look(look.copy(artworkBackground = it)) }, testTag = "look-artwork")
        SettingsSliderRow(desktopText("look.artworkOpacity"), null, look.artworkOpacity, 0..100, { "$it%" },
            enabled && look.artworkBackground, { controller.look(look.copy(artworkOpacity = it)) },
            testTag = "look-opacity")
        SettingsSliderRow(desktopText("look.artworkBlur"), null, look.artworkBlur, 0..80, { "$it dp" },
            enabled && look.artworkBackground, { controller.look(look.copy(artworkBlur = it)) },
            testTag = "look-blur")
        SettingsSwitchRow(AndroidStrings["black_dark_theme"], desktopText("look.blackDarkSummary"), look.blackDark,
            enabled, { controller.look(look.copy(blackDark = it)) }, testTag = "look-black-dark")
        SettingsSectionHeader(desktopText("look.cardsSection"))
        SettingsSwitchRow(AndroidStrings["show_reading_indicators"], desktopText("look.readingIndicatorsSummary"),
            look.readingIndicators, enabled, { controller.look(look.copy(readingIndicators = it)) },
            testTag = "look-indicators")
    }
}
