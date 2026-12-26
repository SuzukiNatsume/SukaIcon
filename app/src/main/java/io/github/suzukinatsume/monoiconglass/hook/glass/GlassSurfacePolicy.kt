package io.github.suzukinatsume.monoiconglass.hook.glass

import android.view.View
import io.github.suzukinatsume.monoiconglass.hook.PanelKind

/**
 * Exact surface classification for every MiGlass / blur-bearing view in SystemUI.
 *
 * Design invariant:
 * - Only top-level glass cards / tiles / outer secondary-panel frames ("大框") are managed.
 * - ALL native active/highlighted states (connected WLAN/BT/SIM/Media pills, active white
 *   circles, L1/L2 brightness & volume white progress fills) are [IGNORED] (100% native).
 * - ALL secondary-panel inner sub-boxes (both circular and rounded-rect, dark or light)
 *   are [IGNORED] (100% native).
 */
internal enum class GlassSurface {
    NOTIFICATION_CARD,
    NOTIFICATION_FOCUS,
    NOTIFICATION_HEADSUP,
    DYNAMIC_ISLAND_EXPANDED,
    CONTROL_CENTER_L1,
    CONTROL_CENTER_L2_OUTER,
    VOLUME_COMPACT,
    VOLUME_EXPANDED_OUTER,
    IGNORED;

    val panelKind: PanelKind?
        get() = when (this) {
            NOTIFICATION_CARD, NOTIFICATION_FOCUS, NOTIFICATION_HEADSUP -> PanelKind.NOTIFICATION
            DYNAMIC_ISLAND_EXPANDED -> PanelKind.DYNAMIC_ISLAND
            CONTROL_CENTER_L1, CONTROL_CENTER_L2_OUTER -> PanelKind.CONTROL_CENTER
            VOLUME_COMPACT, VOLUME_EXPANDED_OUTER -> PanelKind.VOLUME
            IGNORED -> null
        }

    val isNotificationShadeCard: Boolean
        get() = this == NOTIFICATION_CARD || this == NOTIFICATION_FOCUS

    val preservesDarkBase: Boolean
        get() = this == NOTIFICATION_FOCUS || this == DYNAMIC_ISLAND_EXPANDED

    val isOuterSecondaryPanel: Boolean
        get() = this == CONTROL_CENTER_L2_OUTER || this == VOLUME_EXPANDED_OUTER

    val isFloatingWindow: Boolean
        get() = this == NOTIFICATION_HEADSUP || this == DYNAMIC_ISLAND_EXPANDED ||
            this == VOLUME_COMPACT || this == VOLUME_EXPANDED_OUTER
}

internal object GlassSurfacePolicy {

    /** MiuiColorBlendToken names representing native active-white highlights and slider fills. */
    val activeWhiteTokenNames = setOf(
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
    )

    /** Level-1 main Control Center slider progress fills that must bypass our shared clear container. */
    val mainProgressBlendTokenNames = setOf(
        "CC_SLIDER_GLASS_BLEND_COLORS",
        "VC_PROGRESS_CC_GLASS",
        "VC_PROGRESS_CC_MAIN_GLASS",
    )

    private val compactVolumeGlassIds = setOf(
        "volume_column_slider",
        "volume_column_slider_bg_glass",
        "miui_standard_btn",
        "bg_blur",
    )

    private val compactVolumeRingerIds = setOf("miui_standard_btn", "bg_blur")

    private val ignoredInnerIds = setOf(
        "volume_column_slider_bg_blend",
        "volume_progress_view",
        "miui_ringer_state_layout",
        "miui_super_volume_expanded",
        "miui_volume_ringer_divider",
        "v_progress",
        "v_progress_bg",
    )

    fun canRepairSliderSource(mode: Int, implicit: Boolean, sharedSource: Boolean): Boolean =
        mode > 0 && (implicit || sharedSource)

    fun isDismissButton(name: String) = name == "com.miui.systemui.widget.CircleAndTickAnimView"

    fun isDynamicIslandExpandedClass(name: String) =
        name == "miui.systemui.dynamicisland.view.DynamicIslandExpandedView"

    fun isDynamicIslandWindowClass(name: String) =
        name == "miui.systemui.dynamicisland.window.DynamicIslandWindowView"

    fun isDynamicIslandClass(name: String) =
        name.startsWith("miui.systemui.dynamicisland.")

    fun isPanelClass(name: String): Boolean = panelKindForClass(name) != null

    fun isVolumeClass(name: String): Boolean =
        name.startsWith("com.android.systemui.miui.volume.") ||
            name.startsWith("com.android.systemui.volume.") ||
            name.startsWith("miui.systemui.volume.")

    fun panelKindForClass(name: String): PanelKind? = when {
        name.startsWith("com.android.systemui.statusbar.notification.") ||
            isDismissButton(name) -> PanelKind.NOTIFICATION
        isDynamicIslandClass(name) -> PanelKind.DYNAMIC_ISLAND
        name.startsWith("miui.systemui.controlcenter.") ||
            name.startsWith("com.miui.systemui.controlcenter.") -> PanelKind.CONTROL_CENTER
        isVolumeClass(name) -> PanelKind.VOLUME
        else -> null
    }

    private const val NOTIFICATION_STACK = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"

    fun isControlCenterContainer(name: String) =
        name == "miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl" ||
            name == "com.miui.systemui.controlcenter.container.ControlCenterContainer"

    // A shared panel elsewhere in SystemUI must never affect this view's backdrop.
    inline fun <T : Any> insideControlCenter(
        firstParent: T?, parent: (T) -> T?, className: (T) -> String, active: (T) -> Boolean,
    ): Boolean {
        var node = firstParent
        while (node != null) {
            if (active(node)) return isControlCenterContainer(className(node))
            node = parent(node)
        }
        return false
    }

    fun isSharedContainerClass(name: String): Boolean =
        name == "miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl" ||
            name == NOTIFICATION_STACK

    fun isFallbackContainerClass(name: String): Boolean =
        name == "com.miui.systemui.controlcenter.container.ControlCenterContainer" ||
            name == "com.android.systemui.shade.NotificationPanelView"

    /** True when a 42-float BionicsToken profile uses a dark interior tint (e.g. Focus card or Expanded Island). */
    fun isDarkGlassProfile(profile: FloatArray): Boolean {
        if (profile.size != 42) return false
        return profile[11] in 0f..0.25f && profile[12] in 0f..0.25f && profile[13] in 0f..0.25f &&
            profile[14] in 0.25f..0.95f
    }

    /**
     * True when a 42-float BionicsToken profile represents a native active/highlighted white tile
     * or button (e.g. ACTIVATED_GLASS_TOKEN alpha=1.40, VOLUMPANEL_COLLAPSED_OPEN_GLASS_TOKEN,
     * or unShade=1.0 flat white fill). Dark glass surfaces (Focus / Expanded Island) are excluded.
     */
    fun isActivatedGlassProfile(profile: FloatArray): Boolean {
        if (profile.size != 42) return false
        if (isDarkGlassProfile(profile)) return false
        if (profile[14] >= 0.55f) return true
        val nearWhite = profile[11] >= 0.9f && profile[12] >= 0.9f && profile[13] >= 0.9f
        return nearWhite && profile[36] >= 0.99f
    }

    /** True if [entryName] explicitly identifies an outer big glass background box ("大框"). */
    fun isOuterPanelBgId(entryName: String?): Boolean =
        entryName != null && (
            entryName.contains("content_bg") ||
                entryName.contains("blur_bg") ||
                entryName.contains("expand_bg")
            )

    /** True if [name] is an outer big glass container ("大框") of a Control Center L2 secondary panel. */
    fun isControlCenterSecondaryOuterClass(name: String): Boolean =
        name == "miui.systemui.controlcenter.panel.secondary.SecondaryToView" ||
            name == "miui.systemui.controlcenter.panel.secondary.BlurBgToView" ||
            name == "miui.systemui.controlcenter.panel.secondary.ContentBgToView" ||
            name == "miui.systemui.controlcenter.panel.secondary.DetailToView" ||
            name == "miui.systemui.controlcenter.panel.secondary.MediaToView" ||
            name == "miui.systemui.controlcenter.panel.secondary.BrightnessToView" ||
            name == "miui.systemui.controlcenter.panel.secondary.VolumeToView"

    /** True if [name] is an outer big glass container ("大框") of an expanded volume panel. */
    fun isVolumeExpandedOuterClass(name: String): Boolean =
        name == "com.android.systemui.miui.volume.widget.ExpandBlurFrameLayout"

    /** True if [name] is an inner sub-widget inside a secondary panel or volume progress bar. */
    fun isSecondaryInnerClass(name: String): Boolean =
        name.startsWith("miui.systemui.controlcenter.panel.secondary.detail.") ||
            name.startsWith("miui.systemui.controlcenter.panel.secondary.brightness.") ||
            name.startsWith("miui.systemui.controlcenter.panel.secondary.media.") ||
            name.startsWith("miui.systemui.controlcenter.panel.secondary.volume.") ||
            name == "com.android.systemui.miui.volume.MiuiVolumeSeekBarProgressView" ||
            name == "miui.systemui.plugin.brightness.slider.BrightnessWindowSliderView"

    /**
     * Pure classification function (unit-testable without Android Views).
     */
    fun classifyNames(
        selfClass: String,
        entryName: String?,
        ancestorClasses: List<String>,
        isHeadsUp: Boolean,
        isTrackedActiveWhite: Boolean,
        hasManagedOuterAncestor: Boolean,
        isVolumeExpanded: Boolean,
        profile: FloatArray?,
        isFocus: Boolean = false,
    ): GlassSurface {
        // 1. Expanded Dynamic Island card, Focus notification card, Heads-Up card, and Clear-All button.
        if (isDynamicIslandExpandedClass(selfClass)) return GlassSurface.DYNAMIC_ISLAND_EXPANDED
        if (isDynamicIslandClass(selfClass)) return GlassSurface.IGNORED
        if (isHeadsUp) return GlassSurface.NOTIFICATION_HEADSUP
        if (isFocus) return GlassSurface.NOTIFICATION_FOCUS
        if (isDismissButton(selfClass)) return GlassSurface.NOTIFICATION_CARD

        // 2. Never touch native active/highlighted states (white tiles, selected list items,
        //    active Mute/DND buttons, active slider progress fills).
        if (entryName == "progress" && ancestorClasses.contains(
                "miui.systemui.controlcenter.widget.ToggleSliderView"
            )) return GlassSurface.IGNORED
        if (isTrackedActiveWhite) return GlassSurface.IGNORED
        if (profile != null && isActivatedGlassProfile(profile)) return GlassSurface.IGNORED

        // 3. Never touch explicitly ignored inner sub-view IDs (progress fills, inner blend tracks).
        if (entryName != null && entryName in ignoredInnerIds) return GlassSurface.IGNORED

        // 4. Never touch any view nested inside an already-managed outer secondary panel ("大框").
        if (hasManagedOuterAncestor) return GlassSurface.IGNORED

        // 5. Outer big glass boxes ("大框") of Expanded Volume or Control Center L2 secondary panels.
        if (isVolumeExpandedOuterClass(selfClass)) return GlassSurface.VOLUME_EXPANDED_OUTER
        if (isControlCenterSecondaryOuterClass(selfClass)) return GlassSurface.CONTROL_CENTER_L2_OUTER
        if (isOuterPanelBgId(entryName)) {
            val domain = panelKindForClass(selfClass) ?: ancestorClasses.firstNotNullOfOrNull(::panelKindForClass)
            if (domain == PanelKind.VOLUME) return GlassSurface.VOLUME_EXPANDED_OUTER
            if (domain == PanelKind.CONTROL_CENTER) return GlassSurface.CONTROL_CENTER_L2_OUTER
        }

        // 6. Any descendant of a Control Center L2 secondary panel container is an inner sub-box
        //    (e.g. WLAN/BT/SIM/Media list cards, More settings, Brightness L2 slider & circles,
        //    Volume L2 sliders/circles/timer pills) -> MUST stay 100% native untouched!
        if (isSecondaryInnerClass(selfClass)) return GlassSurface.IGNORED
        if (ancestorClasses.any { isControlCenterSecondaryOuterClass(it) || isSecondaryInnerClass(it) }) {
            return GlassSurface.IGNORED
        }

        // 7. Determine panel domain from self or ancestors.
        val domain = panelKindForClass(selfClass)
            ?: ancestorClasses.firstNotNullOfOrNull(::panelKindForClass)
            ?: return GlassSurface.IGNORED

        return when (domain) {
            PanelKind.NOTIFICATION -> if (profile != null && isDarkGlassProfile(profile)) {
                GlassSurface.NOTIFICATION_FOCUS
            } else {
                GlassSurface.NOTIFICATION_CARD
            }
            PanelKind.DYNAMIC_ISLAND -> GlassSurface.IGNORED
            PanelKind.CONTROL_CENTER -> GlassSurface.CONTROL_CENTER_L1
            PanelKind.VOLUME -> {
                // Inside an expanded volume panel (Image 6 / Image 10), ONLY the outer big box
                // (ExpandBlurFrameLayout) is modified; inner columns, Mute/DND circles, and
                // "Slide to set timer" pills remain 100% native untouched!
                if (isVolumeExpanded) return GlassSurface.IGNORED
                if (entryName != null && entryName in compactVolumeGlassIds) {
                    GlassSurface.VOLUME_COMPACT
                } else {
                    GlassSurface.IGNORED
                }
            }
        }
    }

    fun isCompactVolumeRingerId(entryName: String?): Boolean =
        entryName != null && entryName in compactVolumeRingerIds

    fun resourceEntryName(view: View): String? =
        if (view.id == View.NO_ID) null else runCatching {
            view.resources.getResourceEntryName(view.id)
        }.getOrNull()

    fun collectAncestorClasses(view: View): List<String> {
        val result = ArrayList<String>(8)
        var node = view.parent as? View
        while (node != null) {
            result.add(node.javaClass.name)
            node = node.parent as? View
        }
        return result
    }

    fun hasManagedOuterAncestor(view: View, managed: Map<View, GlassSurface>): Boolean {
        var node = view.parent as? View
        while (node != null) {
            val surface = managed[node]
            if (surface == GlassSurface.CONTROL_CENTER_L2_OUTER) return true
            if (surface == GlassSurface.VOLUME_EXPANDED_OUTER && isExpandedVolumeFrame(node)) return true
            node = node.parent as? View
        }
        return false
    }

    private fun isExpandedVolumeFrame(node: View): Boolean {
        if (node.visibility != View.VISIBLE || node.alpha <= 0.05f) return false
        val minExpandedWidthPx = 160f * node.resources.displayMetrics.density
        return node.width > minExpandedWidthPx
    }

    fun isVolumePanelExpanded(view: View, managed: Map<View, GlassSurface>): Boolean {
        var node = view.parent as? View
        while (node != null) {
            if (isVolumeExpandedOuterClass(node.javaClass.name) && isExpandedVolumeFrame(node)) {
                return true
            }
            node = node.parent as? View
        }
        return false
    }

    fun findDynamicIslandWindow(view: View): View? {
        var node = view.parent as? View
        while (node != null) {
            if (isDynamicIslandWindowClass(node.javaClass.name)) return node
            node = node.parent as? View
        }
        return null
    }

    fun findSharedContainer(view: View): View? {
        // The dismiss button lives in a separate footer above footer_clip. Sample the
        // same backdrop as the cards, never the footer or the entire shade.
        if (isDismissButton(view.javaClass.name)) {
            if (!view.isAttachedToWindow) return null
            val id = view.resources.getIdentifier("notification_stack_scroller", "id", "com.android.systemui")
            if (id == 0) return null
            return view.rootView.findViewById<View>(id)?.takeIf {
                it.isAttachedToWindow && it.javaClass.name == NOTIFICATION_STACK
            }
        }
        var fallback: View? = null
        var node = view.parent as? View
        while (node != null) {
            val name = node.javaClass.name
            if (isSharedContainerClass(name)) return node
            if (fallback == null && isFallbackContainerClass(name)) fallback = node
            node = node.parent as? View
        }
        return fallback
    }
}
