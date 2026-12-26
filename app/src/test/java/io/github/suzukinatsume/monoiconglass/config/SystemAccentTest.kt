package io.github.suzukinatsume.monoiconglass.config

import org.junit.Assert.*
import org.junit.Test

class SystemAccentTest {
    @Test fun allManualStylesSurviveRootTransferWithoutChangingSeed() {
        assertEquals(7, MonetStyle.entries.size)
        for (accent in SystemAccent.entries) {
            assertEquals(AccentChoice(accent), AccentChoice.decode(accent.name))
            for (style in MonetStyle.entries) {
                val choice = AccentChoice(accent, style)
                assertEquals(choice, AccentChoice.decode(choice.encode()))
                val json = SystemAccentPalette.monetOverlayJson(accent, 42L, style)
                assertTrue(json.contains(style.name))
                assertTrue(json.contains(accent.monetSeedHex))
            }
        }
    }

    @Test fun eightAccentsIncludeHyperOsDefaultBlueAndGraphiteMonochrome() {
        assertEquals(8, SystemAccent.entries.size)
        assertEquals(0x3482FF, SystemAccent.BLUE.lightPrimaryRgb)
        assertEquals(0x277AF7, SystemAccent.BLUE.darkPrimaryRgb)
        assertEquals(0x4788FF, SystemAccent.BLUE.darkLevel1Rgb)
        assertEquals("MONOCHROMATIC", SystemAccent.GRAPHITE.defaultStyle.name)
        assertEquals(SystemAccent.BLUE, SystemAccent.fromStored(null))
        assertEquals(SystemAccent.BLUE, SystemAccent.fromStored("UNKNOWN"))
        assertEquals(SystemAccent.PURPLE, SystemAccent.fromStored("PURPLE"))
    }

    @Test fun allAccentsWriteTheExpectedMonetStyle() {
        for (accent in SystemAccent.entries) {
            val style = if (accent == SystemAccent.GRAPHITE) "MONOCHROMATIC" else "TONAL_SPOT"
            val json = SystemAccentPalette.monetOverlayJson(accent, 0L)
            assertTrue(accent.name, json.contains(""""android.theme.customization.theme_style":"$style""""))
        }
    }

    @Test fun monetJsonContainsPresetSeedAndStyle() {
        val purpleJson = SystemAccentPalette.monetOverlayJson(SystemAccent.PURPLE, 123456L)
        assertTrue(purpleJson.contains("\"android.theme.customization.color_source\":\"preset\""))
        assertTrue(purpleJson.contains("\"android.theme.customization.system_palette\":\"9A55A3\""))
        assertTrue(purpleJson.contains("\"android.theme.customization.accent_color\":\"9A55A3\""))
        assertTrue(purpleJson.contains("\"android.theme.customization.theme_style\":\"TONAL_SPOT\""))
        assertTrue(purpleJson.contains("\"_applied_timestamp\":123456"))

        val graphiteJson = SystemAccentPalette.monetOverlayJson(SystemAccent.GRAPHITE, 999L)
        assertTrue(graphiteJson.contains("\"android.theme.customization.theme_style\":\"MONOCHROMATIC\""))
    }

    @Test fun accentBlueClassifierMatchesHyperOsBluesAndExcludesSemanticColors() {
        assertTrue(SystemAccentPalette.isHyperOsAccentBlue(0xFF3482FF.toInt(), "qs_icon_enabled_color"))
        assertTrue(SystemAccentPalette.isHyperOsAccentBlue(0xFF277AF7.toInt(), "fgProgressColor"))
        assertTrue(SystemAccentPalette.isHyperOsAccentBlue(0x4D4788FF, "app_mode_search_highlight"))
        assertTrue(SystemAccentPalette.isHyperOsAccentBlue(0xFF0D84FF.toInt(), "bg_btn_suggest_color"))
        assertTrue(SystemAccentPalette.isHyperOsAccentBlue(0xFF4F7ADF.toInt(), "sound_tab_selected"))
        // Non-blue or semantic exclusions must never be recolored
        assertFalse(SystemAccentPalette.isHyperOsAccentBlue(0xFFFF3B30.toInt(), "error_red"))
        assertFalse(SystemAccentPalette.isHyperOsAccentBlue(0xFF34C759.toInt(), "battery_green"))
        assertFalse(SystemAccentPalette.isHyperOsAccentBlue(0x003482FF, "transparent_blue"))
        assertFalse(SystemAccentPalette.isHyperOsAccentBlue(0xFF3482FF.toInt(), "weather_sky_blue"))
        assertFalse(SystemAccentPalette.isHyperOsAccentBlue(0xFF3482FF.toInt(), "miuix_color_cyan_dark_level1"))
    }

    @Test fun recolorPreservesAlphaAndMiuixTokensGenerateFullRamp() {
        val recolored = SystemAccentPalette.recolorAccentBlue(0x4D3482FF, SystemAccent.PINK, darkVariant = false)
        assertEquals(0x4DE45C9C, recolored)

        val darkRecolored = SystemAccentPalette.recolorAccentBlue(0xFF4788FF.toInt(), SystemAccent.PURPLE, darkVariant = true)
        assertEquals(0xFFB878C2.toInt(), darkRecolored)

        // MIUIX Liquid Glass ColorBlendToken hardcoded values (FilterSortView2 selected tab)
        assertTrue(SystemAccentPalette.isHyperOsAccentBlue(0xE63482FF.toInt(), ""))
        assertTrue(SystemAccentPalette.isHyperOsAccentBlue(0xE64788FF.toInt(), ""))
        assertEquals(0xE6B878C2.toInt(), SystemAccentPalette.recolorAccentBlue(0xE64788FF.toInt(), SystemAccent.PURPLE, darkVariant = true))
        assertEquals(0xE69A55A3.toInt(), SystemAccentPalette.recolorAccentBlue(0xE63482FF.toInt(), SystemAccent.PURPLE, darkVariant = false))

        assertEquals(0xFFE45C9C.toInt(), SystemAccentPalette.miuixBlueToken(SystemAccent.PINK, "miuix_color_blue_light_primary_default"))
        assertEquals(0x4DEE72AC, SystemAccentPalette.miuixBlueToken(SystemAccent.PINK, "miuix_color_blue_dark_level2"))
        assertEquals(0x1AE45C9C, SystemAccentPalette.miuixBlueToken(SystemAccent.PINK, "miuix_color_blue_light_secondary_default"))
        assertNotNull(SystemAccentPalette.miuixBlueToken(SystemAccent.ORANGE, "miuix_color_blue_solid_10"))
        assertNotNull(SystemAccentPalette.miuixBlueToken(SystemAccent.ORANGE, "miuix_color_blue_solid_100"))
    }

    @Test fun performanceBatteryDrawableFollowsSystemAccentAndMatchesTintPath() {
        assertNull(io.github.suzukinatsume.monoiconglass.hook.SystemAccentHooks.performanceBatteryAccentColor(SystemAccent.BLUE))
        for (accent in SystemAccent.entries.filter { it != SystemAccent.BLUE }) {
            assertEquals(
                SystemAccentPalette.recolorAccentBlue(0xFF3482FF.toInt(), accent, darkVariant = false),
                io.github.suzukinatsume.monoiconglass.hook.SystemAccentHooks.performanceBatteryAccentColor(accent),
            )
        }
        assertTrue(
            io.github.suzukinatsume.monoiconglass.hook.SystemAccentHooks.isPerformanceBatteryViewClass(
                "com.android.systemui.statusbar.views.MiuiHollowBatteryMeterIconView",
            ),
        )
        assertTrue(
            io.github.suzukinatsume.monoiconglass.hook.SystemAccentHooks.isPerformanceBatteryViewClass(
                "com.android.systemui.statusbar.views.MiuiBatteryMeterIconView",
            ),
        )
        assertTrue(
            io.github.suzukinatsume.monoiconglass.hook.SystemAccentHooks.isPerformanceBatteryViewClass(
                "com.android.systemui.statusbar.views.BatteryIndicator",
            ),
        )
        assertFalse(
            io.github.suzukinatsume.monoiconglass.hook.SystemAccentHooks.isPerformanceBatteryViewClass(
                "android.widget.ImageView",
            ),
        )
    }
}
