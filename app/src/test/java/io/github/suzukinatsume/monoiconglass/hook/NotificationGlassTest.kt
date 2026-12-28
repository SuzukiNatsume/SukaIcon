package io.github.suzukinatsume.monoiconglass.hook

import io.github.suzukinatsume.monoiconglass.hook.glass.GlassSurface
import io.github.suzukinatsume.monoiconglass.hook.glass.GlassSurfacePolicy
import org.junit.Assert.*
import org.junit.Test

class NotificationGlassTest {
    @Test fun sliderSamplingPreservesMirrorAndDisabledModes() {
        assertTrue(GlassSurfacePolicy.canRepairSliderSource(1, implicit = true, sharedSource = false))
        assertTrue(GlassSurfacePolicy.canRepairSliderSource(1, implicit = false, sharedSource = true))
        assertFalse(GlassSurfacePolicy.canRepairSliderSource(1, implicit = false, sharedSource = false))
        assertFalse(GlassSurfacePolicy.canRepairSliderSource(0, implicit = true, sharedSource = false))
    }

    @Test fun sliderProgressIsNeverManagedAsGlassBeforeTokenBinding() {
        fun classify(id: String) = GlassSurfacePolicy.classifyNames(
            "miui.systemui.widget.View", id, listOf("miui.systemui.controlcenter.widget.ToggleSliderView"),
            false, false, false, false, FloatArray(42),
        )
        assertEquals(GlassSurface.IGNORED, classify("progress"))
        assertEquals(GlassSurface.CONTROL_CENTER_L1, classify("progress_bg"))
    }

    @Test fun blendBypassRequiresAnActiveControlCenterAncestor() {
        val cc = "miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl"
        val stack = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
        fun inside(vararg parents: String) = GlassSurfacePolicy.insideControlCenter(
            parents.indices.firstOrNull(), { (it + 1).takeIf { next -> next < parents.size } },
            { parents[it] }, { parents[it] == cc || parents[it] == stack },
        )
        assertTrue(inside("android.widget.FrameLayout", cc))
        assertFalse(inside("com.miui.clock.allInOne.AllInOneHourClock",
            "com.android.keyguard.widget.KeyguardPanelView", "com.android.systemui.shade.NotificationShadeWindowView"))
        assertFalse(inside(stack, cc))
        assertFalse(inside())
    }

    @Test fun dismissButtonUsesNotificationGlassEvenOutsideTheStack() {
        val policy = io.github.suzukinatsume.monoiconglass.hook.glass.GlassSurfacePolicy
        val name = "com.miui.systemui.widget.CircleAndTickAnimView"
        assertTrue(policy.isDismissButton(name))
        assertFalse(policy.isDismissButton("com.miui.systemui.widget.OtherView"))
        assertEquals(PanelKind.NOTIFICATION, policy.classifyNames(
            name, null, listOf("com.android.systemui.shade.NotificationPanelView"),
            false, false, false, false, FloatArray(42).apply { this[14] = 1f },
        ).panelKind)
    }

    @Test
    fun nativeActiveHighlightsAndSecondaryInnerBoxesAreStrictlyIgnored() {
        val activeProfile = FloatArray(42).apply {
            this[11] = 1f; this[12] = 1f; this[13] = 1f; this[14] = 1.4f; this[18] = 1f
        }
        val inactiveProfile = FloatArray(42).apply {
            this[11] = 1f; this[12] = 1f; this[13] = 1f; this[14] = 0.1f; this[18] = 1f
        }

        // 1. Active white tiles in Control Center L1 are IGNORED (100% native)
        assertEquals(
            GlassSurface.IGNORED,
            GlassSurfacePolicy.classifyNames(
                selfClass = "miui.systemui.controlcenter.qs.tileview.QSTileItemIconView",
                entryName = null,
                ancestorClasses = listOf("miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = activeProfile,
            ),
        )
        // Inactive L1 tiles ARE managed
        assertEquals(
            GlassSurface.CONTROL_CENTER_L1,
            GlassSurfacePolicy.classifyNames(
                selfClass = "miui.systemui.controlcenter.qs.tileview.QSTileItemIconView",
                entryName = null,
                ancestorClasses = listOf("miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = inactiveProfile,
            ),
        )

        // 2. Control Center L2 outer big glass box ("大框") IS managed, inner sub-boxes are IGNORED
        assertEquals(
            GlassSurface.CONTROL_CENTER_L2_OUTER,
            GlassSurfacePolicy.classifyNames(
                selfClass = "miui.systemui.controlcenter.panel.secondary.DetailToView",
                entryName = "content_bg",
                ancestorClasses = listOf("miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = inactiveProfile,
            ),
        )
        assertEquals(
            GlassSurface.IGNORED,
            GlassSurfacePolicy.classifyNames(
                selfClass = "android.widget.FrameLayout",
                entryName = "more_settings_btn",
                ancestorClasses = listOf(
                    "miui.systemui.controlcenter.panel.secondary.DetailToView",
                    "miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl",
                ),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = true,
                isVolumeExpanded = false,
                profile = inactiveProfile,
            ),
        )

        // 3. Narrow Volume Panel: inactive slider & DND circle ARE managed; active Mute circle is IGNORED
        assertEquals(
            GlassSurface.VOLUME_COMPACT,
            GlassSurfacePolicy.classifyNames(
                selfClass = "android.view.View",
                entryName = "volume_column_slider_bg_glass",
                ancestorClasses = listOf("com.android.systemui.miui.volume.VolumePanelView"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = inactiveProfile,
            ),
        )
        assertEquals(
            GlassSurface.IGNORED,
            GlassSurfacePolicy.classifyNames(
                selfClass = "android.view.View",
                entryName = "miui_standard_btn",
                ancestorClasses = listOf("com.android.systemui.miui.volume.MiuiRingerModeLayout"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = activeProfile,
            ),
        )

        // 4. Expanded Wide Volume Panel: ONLY outer ExpandBlurFrameLayout is managed; inner sliders/circles IGNORED
        assertEquals(
            GlassSurface.VOLUME_EXPANDED_OUTER,
            GlassSurfacePolicy.classifyNames(
                selfClass = "com.android.systemui.miui.volume.widget.ExpandBlurFrameLayout",
                entryName = "miui_volume_dialog_expand_bg",
                ancestorClasses = listOf("com.android.systemui.miui.volume.VolumePanelView"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = inactiveProfile,
            ),
        )
        assertEquals(
            GlassSurface.IGNORED,
            GlassSurfacePolicy.classifyNames(
                selfClass = "android.view.View",
                entryName = "volume_column_slider_bg_glass",
                ancestorClasses = listOf("com.android.systemui.miui.volume.widget.ExpandBlurFrameLayout"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = true,
                isVolumeExpanded = true,
                profile = inactiveProfile,
            ),
        )

        // 5. Heads-Up notification and Clear-All button always align to Notification Center
        assertEquals(
            GlassSurface.NOTIFICATION_HEADSUP,
            GlassSurfacePolicy.classifyNames(
                selfClass = "com.android.systemui.statusbar.notification.row.NotificationBackgroundView",
                entryName = null,
                ancestorClasses = emptyList(),
                isHeadsUp = true,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = inactiveProfile,
            ),
        )
        assertEquals(
            GlassSurface.NOTIFICATION_CARD,
            GlassSurfacePolicy.classifyNames(
                selfClass = "com.miui.systemui.widget.CircleAndTickAnimView",
                entryName = "dismiss_view",
                ancestorClasses = listOf("com.android.systemui.shade.NotificationPanelView"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = inactiveProfile,
            ),
        )
    }
    @Test fun activeWhiteTokensCoverDetailPanelsAndNativeSliderFills() {
        val tokens = NotificationGlassHook.activeWhiteTokenNames
        for (name in listOf(
            "CC_SLIDER_GLASS_BLEND_COLORS",
            "VC_PROGRESS_GLASS",
            "VC_PROGRESS_CC_GLASS",
            "VC_PROGRESS_CC_MAIN_GLASS",
            "VC_PROGRESS_EXPANDED_GLASS",
            "CC_TILE_ON_BLEND_COLORS",
            "CC_MIPLAY_PANEL_ACTIVE_BIONICS_COLORS",
            "CC_BRIGHTNESS_PANEL_ACTIVE_BIONICS_COLORS",
            "CC_DETAIL_PANEL_LIST_ISSELECTED_BLEND_COLORS",
            "CC_DETAIL_PANEL_TILE_ON_BLEND_COLORS",
        )) assertTrue(name, name in tokens)
        for (name in listOf(
            "CC_DETAIL_PANEL_BACKGROUND_BLEND_COLORS",
            "CC_DETAIL_PANEL_MORE_BUTTON_BLEND_COLORS_CLASSIC",
            "CC_DETAIL_PANEL_MORE_BUTTON_PRESSED_BLEND_COLORS",
            "CC_DETAIL_PANEL_SLIDER_BACKGROUND_BLEND_COLORS",
            "_CC_DETAIL_PANEL_SLIDER_BACKGROUND_BLEND_COLORS_BIONICS",
            "_CC_DETAIL_PANEL_SLIDER_BACKGROUND_BLEND_COLORS_CLASSIC",
            "CC_DETAIL_PANEL_SLIDER_BLEND_COLORS",
            "CC_DETAIL_PANEL_SLIDER_BLEND_COLORS_CLASSIC",
            "_CC_DETAIL_PANEL_SLIDER_BLEND_COLORS_BIONICS",
        )) assertFalse(name, name in tokens)
    }

    @Test fun stockShadeRedirectsOnlyMainPanelProgressTokens() {
        val tokens = NotificationGlassHook.mainProgressBlendTokenNames
        assertEquals(setOf(
            "CC_SLIDER_GLASS_BLEND_COLORS",
            "VC_PROGRESS_CC_GLASS",
            "VC_PROGRESS_CC_MAIN_GLASS",
        ), tokens)
        for (name in listOf(
            "VC_PROGRESS_GLASS",
            "VC_PROGRESS_EXPANDED_GLASS",
            "CC_BRIGHTNESS_PANEL_ACTIVE_BIONICS_COLORS",
            "CC_DETAIL_PANEL_LIST_ISSELECTED_BLEND_COLORS",
            "CC_DETAIL_PANEL_TILE_ON_BLEND_COLORS",
        )) assertFalse(name, name in tokens)
        assertTrue(tokens.all { it in NotificationGlassHook.activeWhiteTokenNames })
    }

    @Test fun captureResolutionTracksOnlyTheVisiblePanel() {
        assertEquals(.25f, NotificationGlass.visibleTextureScale(1f, .25f, 0f, 1f), 0f)
        assertEquals(1f, NotificationGlass.visibleTextureScale(1f, .25f, 1f, 0f), 0f)
        assertEquals(.625f, NotificationGlass.visibleTextureScale(1f, .25f, .5f, .5f), 0f)
        assertEquals(.25f, NotificationGlass.visibleTextureScale(1f, .25f, 0f, 0f), 0f)
    }

    @Test fun importsPanelOpticsWithoutReplacingFloatingGeometry() {
        val floating = FloatArray(42) { it.toFloat() }
        val panel = FloatArray(42) { it / 100f }
        val aligned = NotificationGlass.alignMaterial(floating, panel)
        for (slot in aligned.indices) {
            val optics = slot in 0..18 || slot == 20 || slot in 23..36
            assertEquals(if (optics) panel[slot] else floating[slot], aligned[slot], 0f)
        }
        assertSame(floating, NotificationGlass.alignMaterial(floating, FloatArray(41)))
    }

    @Test fun passTextureScaleStaysDefaultAtNonNegativeAndRisesWithClarity() {
        assertEquals(0.25f, NotificationGlass.passTextureScale(0), 1e-4f)
        assertEquals(0.25f, NotificationGlass.passTextureScale(50), 1e-4f)
        assertEquals(0.625f, NotificationGlass.passTextureScale(-50), 1e-4f)
        assertEquals(1.0f, NotificationGlass.passTextureScale(-100), 1e-4f)
    }
    @Test fun backdropAndCardBlurAreIndependent() {
        for (background in 0..100) for (glass in -100..100) {
            assertEquals(background - 100, NotificationGlass.blurAdjustment(true, background, glass))
            assertEquals(minOf(0, glass), NotificationGlass.blurAdjustment(false, background, glass))
        }
    }
    @Test fun refractionPreservesOriginalProfileAcrossAllPercentages() {
        val profile = FloatArray(42).also { it[32] = 4f }
        assertSame(profile, NotificationGlass.adjust(profile, -100))
        assertSame(profile, NotificationGlass.adjust(profile, -50))
        assertSame(profile, NotificationGlass.adjust(profile, 0))
        assertEquals(4f, NotificationGlass.adjust(profile, 100)[32], 0f)
    }
    @Test fun softenEdgeWidensAndSoftensBevelWithoutBreakingThickness() {
        val profile = FloatArray(42).also {
            it[14] = .1f
            it[19] = 72f   // shapeEdgePx
            it[20] = 3.8f  // shapeEdgePow
            it[21] = 80f   // shapeThicknessPx
            it[23] = 1.2f  // reflectionLighten
            it[32] = 4.0f  // refractIOR
        }
        val softened = NotificationGlass.adjust(profile, -100, dark = true, softenEdge = true)
        assertTrue(softened[19] > profile[19] && softened[19] <= 140f)
        assertTrue(softened[20] in 1.8f..2.3f)
        assertTrue(softened[21] >= softened[19] * 1.10f)
        assertTrue(softened[23] < profile[23])
        assertTrue(softened[32] in 2.6f..3.6f)
        // Original profile untouched
        assertEquals(72f, profile[19], 0f)
        assertEquals(3.8f, profile[20], 0f)
    }
    @Test fun clarityScalesPositiveBlurRadii() {
        val profile = FloatArray(42) { .1f }
        for (step in -100..0) {
            assertSame(profile, NotificationGlass.adjust(profile, step))
            assertEquals(100 + step, NotificationGlass.radius(100, step, shade = true))
            assertEquals(-1, NotificationGlass.radius(-1, step))
            assertEquals(0, NotificationGlass.radius(0, step))
        }
        // Cards retain ~10% soft blur (~1.5dp) at -100% to match iOS 27 Clear limit.
        assertEquals(10, NotificationGlass.radius(100, -100))
        assertEquals(55, NotificationGlass.radius(100, -50))
        assertEquals(100, NotificationGlass.radius(100, 0))
        assertEquals(41, NotificationGlass.radius(41, 100))
        assertEquals(23, NotificationGlass.radius(41, -50))
    }
    @Test fun panelScopeIncludesControlCenterNotificationsAndVolume() {
        assertTrue(NotificationGlassHook.isPanelClass("miui.systemui.controlcenter.windowview.ControlCenterWindowViewController"))
        assertTrue(NotificationGlassHook.isPanelClass("com.android.systemui.miui.volume.VolumePanelView"))
        assertTrue(NotificationGlassHook.isVolumeClass("com.android.systemui.miui.volume.MiuiVolumeSeekBar"))
        assertFalse(NotificationGlassHook.isPanelClass("miui.systemui.util.MiBackgroundStyle"))
        assertTrue(NotificationGlassHook.isPanelClass("com.android.systemui.statusbar.notification.NotificationBackgroundView"))
        assertTrue(NotificationGlassHook.isSharedContainerClass("miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl"))
        assertTrue(NotificationGlassHook.isSharedContainerClass("com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"))
        assertFalse(NotificationGlassHook.isSharedContainerClass("com.android.systemui.miui.volume.VolumePanelView"))
        assertEquals(PanelKind.NOTIFICATION, NotificationGlassHook.panelKindForClass("com.android.systemui.statusbar.notification.NotificationBackgroundView"))
        assertEquals(PanelKind.CONTROL_CENTER, NotificationGlassHook.panelKindForClass("miui.systemui.controlcenter.qs.tileview.QSTileItemIconView"))
        assertEquals(PanelKind.VOLUME, NotificationGlassHook.panelKindForClass("com.android.systemui.miui.volume.MiuiVolumeSeekBar"))
    }
    @Test fun coverSheetPullDownAndHorizontalSwitchTransitionsAreSmooth() {
        val h = 2712
        val corner = 90f
        // Hidden when disabled, idle, or on Keyguard
        assertFalse(CoverSheetMath.computeFrame(1f, 0f, false, 1f, isKeyguard = false, enabled = false, screenHeight = h, maxCornerPx = corner).visible)
        assertFalse(CoverSheetMath.computeFrame(1f, 0f, false, 1f, isKeyguard = true, enabled = true, screenHeight = h, maxCornerPx = corner).visible)
        assertFalse(CoverSheetMath.computeFrame(0f, 0f, false, 1f, isKeyguard = false, enabled = true, screenHeight = h, maxCornerPx = corner).visible)

        // Mid pull-down: reveals proportionally with rounded bottom corners & visible glass rim
        val mid = CoverSheetMath.computeFrame(0.5f, 0f, false, 1f, isKeyguard = false, enabled = true, screenHeight = h, maxCornerPx = corner)
        assertTrue(mid.visible)
        assertEquals(1f, mid.alpha, 1e-4f)
        assertEquals(h / 2, mid.revealHeight)
        assertEquals(corner, mid.cornerRadius, 1e-4f)
        assertTrue(mid.rimAlpha > 0.9f)
        assertTrue(mid.parallaxY < 0f)

        // Fully docked: full height, zero corner radius, zero parallax, rim faded cleanly
        val full = CoverSheetMath.computeFrame(1f, 0f, false, 1f, isKeyguard = false, enabled = true, screenHeight = h, maxCornerPx = corner)
        assertTrue(full.visible)
        assertEquals(1f, full.alpha, 1e-4f)
        assertEquals(h, full.revealHeight)
        assertEquals(0f, full.cornerRadius, 1e-4f)
        assertEquals(0f, full.parallaxY, 1e-4f)
        assertEquals(0f, full.rimAlpha, 1e-4f)

        // Horizontal switch Notification <-> Control Center: stays full height and crossfades alpha smoothly
        // In HyperOS ShadeBlurController, switchProgress == 1f on Notification side, 0f on Control Center side.
        val sw = CoverSheetMath.computeFrame(1f, 1f, isSwitching = true, switchProgress = 0.6f, isKeyguard = false, enabled = true, screenHeight = h, maxCornerPx = corner)
        assertTrue(sw.visible)
        assertEquals(h, sw.revealHeight)
        assertEquals(0f, sw.cornerRadius, 1e-4f)
        assertEquals(0.6f, sw.alpha, 1e-4f)

        // Fully on Control Center: Cover Sheet completely hidden
        assertFalse(CoverSheetMath.computeFrame(0f, 1f, false, 0f, isKeyguard = false, enabled = true, screenHeight = h, maxCornerPx = corner).visible)
        assertFalse(CoverSheetMath.computeFrame(1f, 1f, isSwitching = true, switchProgress = 0f, isKeyguard = false, enabled = true, screenHeight = h, maxCornerPx = corner).visible)

        // In-window notification blur must stay OFF when shade is closed (Heads-Up) or curtain too shallow/faint
        val idle = CoverSheetMath.computeFrame(0f, 0f, false, 1f, isKeyguard = false, enabled = true, screenHeight = h, maxCornerPx = corner)
        val shallow = CoverSheetMath.computeFrame(0.05f, 0f, false, 1f, isKeyguard = false, enabled = true, screenHeight = h, maxCornerPx = corner)
        val faintSwitch = CoverSheetMath.computeFrame(1f, 1f, isSwitching = true, switchProgress = 0.25f, isKeyguard = false, enabled = true, screenHeight = h, maxCornerPx = corner)
        assertFalse(CoverSheetMath.useInWindowNotificationBlur(idle, h))
        assertFalse(CoverSheetMath.useInWindowNotificationBlur(shallow, h))
        assertFalse(CoverSheetMath.useInWindowNotificationBlur(faintSwitch, h))
        assertTrue(CoverSheetMath.useInWindowNotificationBlur(mid, h))
        assertTrue(CoverSheetMath.useInWindowNotificationBlur(full, h))
        assertTrue(CoverSheetMath.useInWindowNotificationBlur(sw, h))
    }
    @Test fun coverSheetCornerRadiusAdaptsToDeviceReportedValues() {
        // Prefers bottom corners reported by device (e.g. 174px on Xiaomi displays)
        assertEquals(174f, CoverSheetMath.resolveCornerRadiusPx(174, 174, 150, 150, hasReportedSource = true, fallbackPx = 90f), 1e-4f)
        // Averages asymmetric bottom corners or uses whichever side is positive
        assertEquals(122f, CoverSheetMath.resolveCornerRadiusPx(120, 124, 100, 100, hasReportedSource = true, fallbackPx = 90f), 1e-4f)
        assertEquals(140f, CoverSheetMath.resolveCornerRadiusPx(140, null, 100, 100, hasReportedSource = true, fallbackPx = 90f), 1e-4f)
        // Falls back to top corners if bottom corners are absent or 0
        assertEquals(136f, CoverSheetMath.resolveCornerRadiusPx(null, 0, 136, 136, hasReportedSource = true, fallbackPx = 90f), 1e-4f)
        // Square-cornered device reporting 0/null stays 0 instead of forcing fallback
        assertEquals(0f, CoverSheetMath.resolveCornerRadiusPx(null, null, null, null, hasReportedSource = true, fallbackPx = 90f), 1e-4f)
        // Only uses fallback when no insets/display source was available
        assertEquals(90f, CoverSheetMath.resolveCornerRadiusPx(null, null, null, null, hasReportedSource = false, fallbackPx = 90f), 1e-4f)
    }
    @Test fun combinedBackdropScaleDecouplesNotificationAndControlCenterBlur() {
        // Pure Notification vs pure Control Center with independent blur percentages
        assertEquals(0.2f, CoverSheetMath.combinedBackdropScale(1f, 0f, false, 1f, 20, 90, lockscreenBackdrop = false, isKeyguard = false), 1e-4f)
        assertEquals(0.9f, CoverSheetMath.combinedBackdropScale(0f, 1f, false, 0f, 20, 90, lockscreenBackdrop = false, isKeyguard = false), 1e-4f)
        // Midpoint horizontal switch blends smoothly between 20% and 90%
        assertEquals(0.55f, CoverSheetMath.combinedBackdropScale(1f, 1f, isSwitching = true, switchProgress = 0.5f, 20, 90, lockscreenBackdrop = false, isKeyguard = false), 1e-4f)
        // With Lockscreen Cover Sheet enabled: Notification leaves live screen below curtain unblurred (0.0),
        // while Control Center keeps its own 90% blur and transitions smoothly between them!
        assertEquals(0f, CoverSheetMath.combinedBackdropScale(1f, 0f, false, 1f, 100, 90, lockscreenBackdrop = true, isKeyguard = false), 1e-4f)
        assertEquals(0.9f, CoverSheetMath.combinedBackdropScale(0f, 1f, false, 0f, 100, 90, lockscreenBackdrop = true, isKeyguard = false), 1e-4f)
        assertEquals(0.45f, CoverSheetMath.combinedBackdropScale(1f, 1f, isSwitching = true, switchProgress = 0.5f, 100, 90, lockscreenBackdrop = true, isKeyguard = false), 1e-4f)
        // Idle (0, 0) never suppresses backdrop prematurely
        assertEquals(1f, CoverSheetMath.combinedBackdropScale(0f, 0f, false, 1f, 100, 90, lockscreenBackdrop = true, isKeyguard = false), 1e-4f)
        // On real Keyguard: Cover Sheet does not suppress Notification blur
        assertEquals(1f, CoverSheetMath.combinedBackdropScale(1f, 0f, false, 1f, 100, 90, lockscreenBackdrop = true, isKeyguard = true), 1e-4f)
    }
    @Test fun preservesSceneAndFocusProfiles() {
        for (dark in listOf(false, true)) for (base in listOf(.1f, .5f, .7f)) {
            val source = FloatArray(42) { it.toFloat() }.also {
                it[11] = if (dark) .12f else 1f
                it[12] = if (dark) .12f else 1f
                it[13] = if (dark) .12f else 1f
                it[14] = base
                it[16] = .3f
            }
            assertSame(source, NotificationGlass.adjust(source, 0, dark))
            var previous = base
            for (step in 1..100) {
                val next = NotificationGlass.adjust(source, step, dark)
                assertTrue(next[14] > previous && next[14] <= 1f)
                previous = next[14]
                if (dark) {
                    assertTrue(next[11] > source[11] && next[12] > source[12] && next[13] > source[13])
                    assertTrue(next[16] > source[16])
                } else {
                    assertEquals(source[11], next[11], 0f)
                    assertEquals(source[16], next[16], 0f)
                }
                next[11] = source[11]
                next[12] = source[12]
                next[13] = source[13]
                next[14] = base
                next[16] = source[16]
                assertArrayEquals(source, next, 0f)
                assertEquals(base, source[14], 0f)
            }
        }
    }
    @Test fun unexpectedProfilesPassThrough() {
        for (a in listOf(FloatArray(41), FloatArray(43), FloatArray(42) { Float.NaN }, FloatArray(42) { 3f })) {
            assertSame(a, NotificationGlass.adjust(a, 80))
        }
    }

    @Test fun focusNotificationAndExpandedDynamicIslandClassification() {
        val focusDarkProfile = FloatArray(42).apply {
            this[11] = 0.06f; this[12] = 0.06f; this[13] = 0.06f; this[14] = 0.70f; this[16] = 0.30f; this[18] = 1f
        }
        val islandDarkProfile = FloatArray(42).apply {
            this[11] = 0.06f; this[12] = 0.06f; this[13] = 0.06f; this[14] = 0.60f; this[16] = 0.40f; this[18] = 1f
        }
        val activeLightProfile = FloatArray(42).apply {
            this[11] = 0.95f; this[12] = 0.95f; this[13] = 0.95f; this[14] = 0.70f; this[18] = 1f
        }

        // Focus notification card with high-alpha dark backing is NOT treated as active-white tile
        assertEquals(
            GlassSurface.NOTIFICATION_FOCUS,
            GlassSurfacePolicy.classifyNames(
                selfClass = "com.android.systemui.statusbar.notification.row.NotificationBackgroundView",
                entryName = null,
                ancestorClasses = listOf("com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = focusDarkProfile,
                isFocus = true,
            ),
        )
        assertEquals(
            GlassSurface.NOTIFICATION_FOCUS,
            GlassSurfacePolicy.classifyNames(
                selfClass = "com.android.systemui.statusbar.notification.row.NotificationBackgroundView",
                entryName = null,
                ancestorClasses = listOf("com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = focusDarkProfile,
                isFocus = false,
            ),
        )
        assertTrue(GlassSurface.NOTIFICATION_FOCUS.isNotificationShadeCard)
        assertTrue(GlassSurface.NOTIFICATION_FOCUS.preservesDarkBase)

        // Bright high-alpha tiles stay IGNORED
        assertEquals(
            GlassSurface.IGNORED,
            GlassSurfacePolicy.classifyNames(
                selfClass = "miui.systemui.controlcenter.qs.tileview.QSTileItemIconView",
                entryName = null,
                ancestorClasses = listOf("miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = activeLightProfile,
            ),
        )

        // Expanded Dynamic Island glass view is managed; sibling island chrome stays IGNORED
        assertEquals(PanelKind.DYNAMIC_ISLAND, NotificationGlassHook.panelKindForClass("miui.systemui.dynamicisland.view.DynamicIslandExpandedView"))
        assertEquals(
            GlassSurface.DYNAMIC_ISLAND_EXPANDED,
            GlassSurfacePolicy.classifyNames(
                selfClass = "miui.systemui.dynamicisland.view.DynamicIslandExpandedView",
                entryName = null,
                ancestorClasses = listOf("miui.systemui.dynamicisland.window.DynamicIslandWindowView"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = islandDarkProfile,
            ),
        )
        assertEquals(
            GlassSurface.IGNORED,
            GlassSurfacePolicy.classifyNames(
                selfClass = "miui.systemui.dynamicisland.view.DynamicIslandNormalView",
                entryName = null,
                ancestorClasses = listOf("miui.systemui.dynamicisland.window.DynamicIslandWindowView"),
                isHeadsUp = false,
                isTrackedActiveWhite = false,
                hasManagedOuterAncestor = false,
                isVolumeExpanded = false,
                profile = islandDarkProfile,
            ),
        )
    }

    @Test fun alignDarkGlassRimMatchesNotificationPresetWhileKeepingDarkBacking() {
        val darkCard = FloatArray(42) { it * 0.01f }.apply {
            this[11] = 0.06f; this[12] = 0.06f; this[13] = 0.06f; this[14] = 0.70f; this[16] = 0.30f; this[18] = 0.85f
        }
        val normalPreset = FloatArray(42) { 10f + it }.apply {
            this[10] = 0.90f
            this[11] = 0.98f; this[12] = 0.98f; this[13] = 0.98f; this[14] = 0.12f; this[16] = 0.05f; this[18] = 1f
        }
        val aligned = NotificationGlass.alignDarkGlassRim(darkCard, normalPreset)
        assertEquals(normalPreset[10], aligned[10], 0f)
        for (slot in 19..34) assertEquals("slot $slot", normalPreset[slot], aligned[slot], 0f)
        for (slot in (0..9) + (11..18) + (35..41)) assertEquals("slot $slot", darkCard[slot], aligned[slot], 0f)
    }

    @Test fun adjustDarkOpacityAndIslandBlurRadiiScaleIndependently() {
        val island = FloatArray(42).apply {
            this[11] = 0.06f; this[12] = 0.06f; this[13] = 0.06f; this[14] = 0.60f; this[16] = 0.40f; this[18] = 1f
        }
        val stock = NotificationGlass.adjustDarkOpacity(island, 40)
        assertEquals(0.60f, stock[14], 1e-4f)
        assertEquals(0.40f, stock[16], 1e-4f)
        assertEquals(0.06f, stock[11], 0f)

        val opaque = NotificationGlass.adjustDarkOpacity(island, 0)
        assertEquals(0.96f, opaque[14], 1e-4f)
        assertEquals(0.06f, opaque[11], 0f)

        val transparent = NotificationGlass.adjustDarkOpacity(island, 100)
        assertEquals(0.04f, transparent[14], 1e-4f)
        assertTrue(transparent[16] < island[16])
        assertEquals(0.06f, transparent[11], 0f)

        assertEquals(50 to 500, NotificationGlass.islandBlurRadii(50, 500, 0, 2.75f))
        val mid = NotificationGlass.islandBlurRadii(50, 500, 50, 2.75f)
        val clear = NotificationGlass.islandBlurRadii(50, 500, 100, 2.75f)
        assertTrue(mid.first in clear.first until 50)
        assertTrue(mid.second in clear.second until 500)
        assertTrue(clear.first >= 1 && clear.second >= 1)
    }
}
