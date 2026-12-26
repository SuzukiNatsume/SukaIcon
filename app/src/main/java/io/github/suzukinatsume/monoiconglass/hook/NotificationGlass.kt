package io.github.suzukinatsume.monoiconglass.hook

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import io.github.libxposed.api.XposedInterface
import io.github.suzukinatsume.monoiconglass.config.ConfigManager
import io.github.suzukinatsume.monoiconglass.config.GlassRefractionLab
import io.github.suzukinatsume.monoiconglass.hook.glass.GlassBlurPipeline
import io.github.suzukinatsume.monoiconglass.hook.glass.GlassShadeBackdrop
import io.github.suzukinatsume.monoiconglass.hook.glass.GlassSurface
import io.github.suzukinatsume.monoiconglass.hook.glass.GlassSurfacePolicy
import io.github.suzukinatsume.monoiconglass.hook.glass.ShadeProviderKind
import kotlin.math.roundToInt

/**
 * Pure optical math for HyperOS 4 BionicsToken 42-float profiles and blur radii.
 * Operates on each surface's resolved profile, never mutating shared ROM presets.
 */
internal object NotificationGlass {
    private const val RED = 11
    private const val GREEN = 12
    private const val BLUE = 13
    private const val ALPHA = 14
    private const val INNER_MIX = 16
    private const val SHAPE_EDGE_PX = 19
    private const val SHAPE_EDGE_POW = 20
    private const val SHAPE_THICKNESS_PX = 21
    private const val REFLECTION_LIGHTEN = 23
    // Verified in libhwui.so (0xa4a9c8..0xa4a9e0): uRefractBlurScale = slot[31] * 0.85f.
    private const val REFRACT_BLUR_SCALE = 31
    private const val REFRACT_IOR = 32
    private const val UNSHADE = 36

    // iOS 27 Clear limit retains ~10% soft blur (~1.5dp) rather than a 0px raw cutout.
    private const val MIN_CARD_CLARITY_SCALE = 0.10f
    private const val DARK_FROST_WHITE = 0.92f

    fun clarityScale(percent: Int): Float {
        val t = (100 + percent.coerceIn(-100, 0)) / 100f
        return MIN_CARD_CLARITY_SCALE + (1f - MIN_CARD_CLARITY_SCALE) * t
    }

    fun shadeClarityScale(percent: Int): Float = (100 + percent.coerceIn(-100, 0)) / 100f

    /**
     * Scales PassBlur's behind-window capture texture smoothly from ROM default (0.25x)
     * up to full native 1.0x resolution as card clarity approaches -100%.
     */
    fun passTextureScale(percent: Int): Float {
        if (percent >= 0) return 0.25f
        val t = (-percent.coerceIn(-100, 0)) / 100f
        return (0.25f + 0.75f * t).coerceIn(0.25f, 1.0f)
    }

    fun visibleTextureScale(notif: Float, control: Float, notifWeight: Float, controlWeight: Float): Float {
        val total = notifWeight + controlWeight
        if (total <= 0.0001f) return 0.25f
        return (notif * notifWeight + control * controlWeight) / total
    }

    fun blurAdjustment(shade: Boolean, background: Int, glass: Int): Int =
        if (shade) background.coerceIn(0, 100) - 100 else glass.coerceIn(-100, 0)

    fun radius(base: Int, percent: Int, shade: Boolean = false): Int {
        if (base <= 0 || percent >= 0) return base
        val scale = if (shade) shadeClarityScale(percent) else clarityScale(percent)
        return (base * scale).roundToInt()
    }

    fun opacity(base: Float, percent: Int, dark: Boolean): Float {
        val t = percent.coerceIn(0, 100) / 100f
        val tint = if (dark) 0.28f * t else 0.30f * t + 0.08f * t * t
        return base + (1f - base) * tint
    }

    /** Transfer optics while retaining the receiving view's bevel dimensions and offsets. */
    fun alignMaterial(profile: FloatArray, panel: FloatArray): FloatArray {
        if (profile.size != 42 || panel.size != 42 || panel.any { !it.isFinite() } ||
            panel[ALPHA] !in 0f..1f) return profile
        return profile.copyOf().also {
            panel.copyInto(it, endIndex = SHAPE_EDGE_PX)
            it[SHAPE_EDGE_POW] = panel[SHAPE_EDGE_POW]
            panel.copyInto(it, destinationOffset = REFLECTION_LIGHTEN, startIndex = REFLECTION_LIGHTEN, endIndex = 37)
        }
    }

    /**
     * Aligns outer rim highlight, bevel geometry, and edge refraction with the resolved normal
     * notification preset while strictly preserving a dark glass surface's interior tint, tone
     * curve, alpha, and live fade animation (`overallAlpha` slot 18).
     */
    fun alignDarkGlassRim(profile: FloatArray, normalTarget: FloatArray): FloatArray {
        if (profile.size != 42 || normalTarget.size != 42 ||
            profile.any { !it.isFinite() } || normalTarget.any { !it.isFinite() }) return profile
        return profile.copyOf().also { out ->
            out[10] = normalTarget[10]
            normalTarget.copyInto(out, destinationOffset = SHAPE_EDGE_PX, startIndex = SHAPE_EDGE_PX, endIndex = 35)
        }
    }

    /**
     * Adjusts transparency (`0..100`, default `40` = ROM stock `0.60` alpha) for a dark glass
     * surface such as Expanded Dynamic Island while keeping its dark RGB interior intact.
     */
    fun adjustDarkOpacity(profile: FloatArray, transparencyPercent: Int): FloatArray {
        if (profile.size != 42 || profile.any { !it.isFinite() }) return profile
        val clamped = transparencyPercent.coerceIn(0, 100)
        val alpha = ((100 - clamped) / 100f).coerceIn(0.04f, 0.96f)
        val baseAlpha = profile[ALPHA].takeIf { it > 0.05f } ?: 0.60f
        val mixScale = (alpha / baseAlpha).coerceIn(0.15f, 1.0f)
        return profile.copyOf().also { out ->
            out[ALPHA] = alpha
            val inner = profile[INNER_MIX]
            if (inner in 0f..1f) out[INNER_MIX] = (inner * mixScale).coerceIn(0f, 1f)
        }
    }

    /**
     * Scales Expanded Dynamic Island's `(small, big)` glass blur radii independently from ROM
     * defaults (`clarityPercent = 0`) down to iOS 27 Clear clarity (`clarityPercent = 100`).
     */
    fun islandBlurRadii(baseSmall: Int, baseBig: Int, clarityPercent: Int, density: Float): Pair<Int, Int> {
        val clamped = clarityPercent.coerceIn(0, 100)
        if (clamped <= 0) return baseSmall to baseBig
        val safeDensity = density.takeIf { it.isFinite() && it > 0.5f } ?: 2.75f
        val oneMinusT = 1f - clamped / 100f
        val minRadius = (GlassBlurPipeline.UNIFIED_GLASS_BLUR_DP * safeDensity * MIN_CARD_CLARITY_SCALE)
            .roundToInt().coerceAtLeast(1)
        val small = if (baseSmall <= 0) baseSmall else {
            val floor = minOf(minRadius, baseSmall)
            (floor + (baseSmall - floor) * oneMinusT).roundToInt().coerceAtLeast(floor)
        }
        val big = if (baseBig <= 0) baseBig else {
            val floor = minOf(minRadius, baseBig)
            (floor + (baseBig - floor) * oneMinusT * oneMinusT).roundToInt().coerceAtLeast(floor)
        }
        return small to big
    }

    fun adjust(
        profile: FloatArray,
        percent: Int,
        dark: Boolean = false,
        softenEdge: Boolean = false,
    ): FloatArray {
        if (profile.size != 42 || profile[ALPHA] !in 0f..1f || profile.any { !it.isFinite() }) return profile
        val applyTint = percent > 0
        if (!applyTint && !softenEdge) return profile
        return profile.copyOf().also { out ->
            if (softenEdge) {
                out[REFRACT_BLUR_SCALE] = 1.0f / 0.85f
                val baseEdge = profile[SHAPE_EDGE_PX]
                if (baseEdge > 0f) {
                    val widenedEdge = (baseEdge * 1.45f).coerceAtMost(140f)
                    out[SHAPE_EDGE_PX] = widenedEdge
                    val baseThickness = profile[SHAPE_THICKNESS_PX]
                    if (baseThickness > 0f) {
                        out[SHAPE_THICKNESS_PX] = maxOf(baseThickness * 1.20f, widenedEdge * 1.12f)
                    }
                }
                val basePow = profile[SHAPE_EDGE_POW]
                if (basePow > 2.2f) {
                    out[SHAPE_EDGE_POW] = (basePow * 0.56f).coerceIn(1.8f, 2.3f)
                }
                val baseLighten = profile[REFLECTION_LIGHTEN]
                if (baseLighten > 0f) {
                    out[REFLECTION_LIGHTEN] = baseLighten * 0.85f
                }
                val baseIor = profile[REFRACT_IOR]
                if (baseIor > 2.6f && baseIor <= 6f) {
                    out[REFRACT_IOR] = 2.6f + (baseIor - 2.6f) * 0.45f
                }
            }
            if (applyTint) {
                val t = percent.coerceIn(0, 100) / 100f
                out[ALPHA] = opacity(profile[ALPHA], percent, dark)
                if (dark) {
                    val r = profile[RED]
                    val g = profile[GREEN]
                    val b = profile[BLUE]
                    if (r in 0f..1f && g in 0f..1f && b in 0f..1f &&
                        maxOf(r, g, b) - minOf(r, g, b) <= 0.15f) {
                        val lift = 0.85f * t
                        if (r < DARK_FROST_WHITE) out[RED] = r + (DARK_FROST_WHITE - r) * lift
                        if (g < DARK_FROST_WHITE) out[GREEN] = g + (DARK_FROST_WHITE - g) * lift
                        if (b < DARK_FROST_WHITE) out[BLUE] = b + (DARK_FROST_WHITE - b) * lift
                    }
                    val mix = profile[INNER_MIX]
                    if (mix in 0f..1f) {
                        out[INNER_MIX] = mix + (1f - mix) * (0.22f * t)
                    }
                }
            }
        }
    }
}

internal enum class PanelKind { NOTIFICATION, CONTROL_CENTER, VOLUME, DYNAMIC_ISLAND }

/**
 * Cleanly refactored orchestrator for Notification Center, Heads-Up Notifications,
 * Control Center (Level-1 tiles + Level-2 outer big frames only), and Volume Panels
 * (narrow volume slider/buttons + expanded wide outer big frame only).
 *
 * Preserves BOTH solidified presets (iOS 27 Preset & HyperOS 4 Preset) and Manual lab mode
 * from [GlassRefractionLab].
 */
internal object NotificationGlassHook {
    // NotificationDismissViewGlassEffect applies the blur-only color stack before MiGlass.
    // Preserve the latest stock stack through preference replays without touching the animated glyph.
    private val dismissColors = java.util.WeakHashMap<View, ArrayList<*>>()

    private fun syncDismissColors(view: View, enabled: Boolean) {
        if (!GlassSurfacePolicy.isDismissButton(view.javaClass.name)) return
        runCatching {
            val colors = View::class.java.getMethod("getMiBackgroundBlendColors").invoke(view) as ArrayList<*>
            if (enabled && colors.isNotEmpty()) {
                View::class.java.getMethod("clearMiBackgroundBlendColor").invoke(view)
                dismissColors[view] = colors
                android.util.Log.d("SukaIcon", "Dismiss glass applied, removed ${colors.size} stock blends")
            } else if (!enabled) {
                val saved = dismissColors.remove(view)
                if (saved != null && colors.isEmpty()) {
                    View::class.java.getMethod("setMiBackgroundBlendColors", ArrayList::class.java).invoke(view, saved)
                }
            }
        }.onFailure { android.util.Log.w("SukaIcon", "Dismiss blend unavailable", it) }
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private val managedViews = java.util.WeakHashMap<View, GlassSurface>()
    private val originalProfiles = java.util.WeakHashMap<View, FloatArray>()
    private val glassBaseRadii = java.util.WeakHashMap<View, IntArray>()
    private val islandBlurContainers = java.util.WeakHashMap<View, IntArray>()
    private val headsUpCards = java.util.WeakHashMap<View, Boolean>()
    private val focusCards = java.util.WeakHashMap<View, Boolean>()

    private val activeWhitePluginLoaders = java.util.WeakHashMap<ClassLoader, Boolean>()
    private val activeWhiteViews = java.util.WeakHashMap<View, Boolean>()
    private val activeWhiteBlendViews = java.util.WeakHashMap<View, Boolean>()
    private val blendTrackingDepth = ThreadLocal.withInitial { 0 }

    private val controlCenterMaterials = java.util.WeakHashMap<ClassLoader, FloatArray>()
    private val notificationMaterials = java.util.WeakHashMap<android.content.res.Resources, FloatArray>()

    private var setBgBlurRadiusMethod: java.lang.reflect.Method? = null

    private var glassEnabled = true
    private var notifAdjustment = 0
    private var notifTint = 0
    private var notifBlur = 100
    private var ctrlAdjustment = 0
    private var ctrlTint = 0
    private var ctrlBlur = 100
    private var islandTransparency = 40
    private var islandClarity = 0
    private var lockscreenBackdrop = false
    private var refractLab = GlassRefractionLab.Snapshot(GlassRefractionLab.Profile.HYPEROS_4)

    // Exposed for unit tests & diagnostics
    internal val activeWhiteTokenNames get() = GlassSurfacePolicy.activeWhiteTokenNames
    internal val mainProgressBlendTokenNames get() = GlassSurfacePolicy.mainProgressBlendTokenNames
    internal fun isPanelClass(name: String) = GlassSurfacePolicy.isPanelClass(name)
    internal fun isVolumeClass(name: String) = GlassSurfacePolicy.isVolumeClass(name)
    internal fun panelKindForClass(name: String) = GlassSurfacePolicy.panelKindForClass(name)
    internal fun isSharedContainerClass(name: String) = GlassSurfacePolicy.isSharedContainerClass(name)
    internal fun isFallbackContainerClass(name: String) = GlassSurfacePolicy.isFallbackContainerClass(name)

    private val backdrop: GlassShadeBackdrop by lazy {
        GlassShadeBackdrop(
            main = main,
            isGlassEnabled = { glassEnabled },
            notifBlurPercent = { notifBlur },
            ctrlBlurPercent = { ctrlBlur },
            notifTintPercent = { notifTint },
            isLockscreenBackdropEnabled = { lockscreenBackdrop },
            onBlendSourceChanged = { blurPipeline?.resetControlBlends() },
            onCoverSheetModeChanged = { useCover, active ->
                if (!useCover && active && notifTint >= 0 && notifBlur == 100) {
                    runCatching {
                        blurPipeline?.restoreSharedContainers { it.javaClass.name.contains("Notification") }
                    }
                } else {
                    runCatching {
                        blurPipeline?.reconfigureNotificationSharedContainers(
                            clearMode = active && notifTint < 0,
                            tintPercent = notifTint,
                            inWindowBackdrop = useCover,
                        )
                    }
                }
                managedViews.toList().forEach { (view, surface) ->
                    if (surface.isNotificationShadeCard) {
                        runCatching { blurPipeline?.apply(view, surface, active) }
                    }
                }
            },
            onShadeScaleChanged = { reapplyCombinedShadeBlur() },
        )
    }

    private val blurPipeline: GlassBlurPipeline? by lazy {
        runCatching {
            GlassBlurPipeline(
                tintFor = ::tintFor,
                backgroundBlurFor = ::backgroundBlurFor,
                glassBlurScaleFor = ::glassBlurScale,
                isCoverSheetActiveFor = { view ->
                    view !in headsUpCards && backdrop.isCoverSheetActiveFor(view)
                },
                isCoverSheetActive = { backdrop.isCoverSheetActive() },
                isLockscreenBackdropEnabled = { lockscreenBackdrop },
                isKeyguardShowing = { backdrop.lastIsKeyguard },
                controlBlendSource = { backdrop.controlBlendSource() },
                isShadeView = { it in backdrop.shadeViews },
                isManagedView = { it in managedViews },
                shadeScaleFor = { view ->
                    val notifScale = if (backdrop.isCoverSheetActive()) 0.25f else NotificationGlass.passTextureScale(notifTint)
                    val ctrlScale = NotificationGlass.passTextureScale(ctrlTint)
                    when (backdrop.shadeViews[view]) {
                        ShadeProviderKind.NOTIFICATION -> notifScale
                        ShadeProviderKind.CONTROL_CENTER -> ctrlScale
                        else -> if (backdrop.lastIsSwitching) {
                            NotificationGlass.visibleTextureScale(
                                notifScale, ctrlScale,
                                backdrop.lastSwitchProgress, 1f - backdrop.lastSwitchProgress,
                            )
                        } else {
                            NotificationGlass.visibleTextureScale(
                                notifScale, ctrlScale,
                                backdrop.lastNotifRatio, backdrop.lastCtrlRatio,
                            )
                        }
                    }
                },
                nativeGlassRadiiFor = { view ->
                    glassBaseRadii[view]?.let { base ->
                        GlassBlurPipeline.GlassRadii(base[0], base.getOrElse(1) { base[0] })
                    }
                },
            )
        }.getOrNull()
    }

    private fun tintFor(kind: PanelKind): Int = when (kind) {
        PanelKind.NOTIFICATION -> notifTint
        PanelKind.CONTROL_CENTER, PanelKind.VOLUME -> ctrlTint
        PanelKind.DYNAMIC_ISLAND -> -islandClarity
    }

    private fun adjustmentFor(kind: PanelKind): Int = when (kind) {
        PanelKind.NOTIFICATION -> notifAdjustment
        PanelKind.CONTROL_CENTER, PanelKind.VOLUME -> ctrlAdjustment
        PanelKind.DYNAMIC_ISLAND -> -islandClarity
    }

    private fun glassBlurScale(kind: PanelKind): Float =
        refractLab.glassBlurPercent / 100f * NotificationGlass.clarityScale(adjustmentFor(kind))

    private fun backgroundBlurFor(kind: PanelKind): Int = when (kind) {
        PanelKind.NOTIFICATION -> notifBlur
        PanelKind.CONTROL_CENTER -> ctrlBlur
        PanelKind.VOLUME, PanelKind.DYNAMIC_ISLAND -> 100
    }

    private fun refreshSettings(prefs: SharedPreferences) {
        glassEnabled = prefs.getBoolean(ConfigManager.KEY_ENABLED, true)
        fun read(key: String, default: Int, min: Int): Int =
            if (glassEnabled) prefs.getInt(key, default).coerceIn(min, 100) else default
        refractLab = GlassRefractionLab.readFromPrefs(prefs, glassEnabled)
        notifAdjustment = if (refractLab.supportsPanelAdjustments) read(ConfigManager.KEY_NOTIFICATION_TINT, 0, -100) else 0
        ctrlAdjustment = if (refractLab.supportsPanelAdjustments) read(ConfigManager.KEY_CONTROL_CENTER_TINT, 0, -100) else 0
        val labBlurTint = (refractLab.glassBlurPercent - 100).coerceIn(-100, 0)
        notifTint = if (refractLab.supportsPanelAdjustments) notifAdjustment else labBlurTint
        ctrlTint = if (refractLab.supportsPanelAdjustments) ctrlAdjustment else labBlurTint
        notifBlur = read(ConfigManager.KEY_SHADE_BLUR, 100, 0)
        ctrlBlur = read(ConfigManager.KEY_CONTROL_CENTER_BLUR, 100, 0)
        islandTransparency = read(ConfigManager.KEY_ISLAND_TRANSPARENCY, 40, 0)
        islandClarity = read(ConfigManager.KEY_ISLAND_CLARITY, 0, 0)
        lockscreenBackdrop = glassEnabled && prefs.getBoolean(ConfigManager.KEY_NOTIFICATION_LOCKSCREEN_BACKDROP, false)
    }

    private fun reapplyCombinedShadeBlur() {
        val setter = setBgBlurRadiusMethod ?: return
        backdrop.shadeViews.toList().forEach { (view, kind) ->
            if (kind == ShadeProviderKind.COMBINED) {
                val base = backdrop.shadeBaseRadii[view] ?: return@forEach
                runCatching { setter.invoke(view, base[0]) }
            }
        }
    }

    private fun classify(view: View, profile: FloatArray?): GlassSurface {
        val entryName = GlassSurfacePolicy.resourceEntryName(view)
        val ancestors = GlassSurfacePolicy.collectAncestorClasses(view)
        return GlassSurfacePolicy.classifyNames(
            selfClass = view.javaClass.name,
            entryName = entryName,
            ancestorClasses = ancestors,
            isHeadsUp = view in headsUpCards,
            isTrackedActiveWhite = view in activeWhiteViews,
            hasManagedOuterAncestor = GlassSurfacePolicy.hasManagedOuterAncestor(view, managedViews),
            isVolumeExpanded = GlassSurfacePolicy.isVolumePanelExpanded(view, managedViews),
            profile = profile,
            isFocus = view in focusCards,
        )
    }

    private fun canonicalBaseMaterial(view: View): FloatArray? = runCatching {
        // Unify ALL managed glass blocks (Notifications, Heads-Up, Control Center L1/L2 outer frames,
        // Narrow & Expanded Volume outer frames) onto the exact same canonical HyperOS 4 glass token
        // (notification_glass_params_normal == MiBackgroundStyle.DEFAULT_GLASS_TOKEN: r=1,g=1,b=1,
        // alpha=0.10, innerColorMix=0.30, identical luminance/saturation/highlight optics) so every
        // glass surface differs ONLY by its own panel clarity & opacity sliders.
        notificationMaterials.getOrPut(view.resources) {
            val res = view.resources
            val id = res.getIdentifier("notification_glass_params_normal", "array", "com.android.systemui")
            if (id != 0) {
                val values = res.obtainTypedArray(id)
                try {
                    return@getOrPut FloatArray(values.length()) { values.getFloat(it, Float.NaN) }
                } finally {
                    values.recycle()
                }
            }
            val loader = view.context.classLoader
            controlCenterMaterials.getOrPut(loader) {
                val style = loader.loadClass("miui.systemui.util.MiBackgroundStyle")
                val instance = style.getField("INSTANCE").get(null)
                val token = style.getMethod("getDEFAULT_GLASS_TOKEN").invoke(instance)
                (token.javaClass.getMethod("getToBionicsParams").invoke(token) as FloatArray).copyOf()
            }
        }
    }.getOrNull()

    // HyperOS temporarily binds the slider to mirrorBlurProvider during a drag.
    // Let the holder complete its own material/disabled-state updates before resolving
    // the sampling source. Never overwrite the OEM fill or the drag mirror itself.
    private fun installSliderSampling(api: XposedInterface, loader: ClassLoader) {
        val holder = loader.loadClass("miui.systemui.controlcenter.panel.main.recyclerview.ToggleSliderViewHolder")
        val update = holder.getDeclaredMethod("updateBlendBlur", Boolean::class.javaPrimitiveType)
        val mirror = holder.getMethod("getInMirror")
        val binding = holder.getMethod("getBinding")
        val progress = binding.returnType.getDeclaredField("progress").apply { isAccessible = true }
        HookRegistry.intercept(api, update) { chain ->
            val result = chain.proceed()
            val target = chain.thisObject ?: return@intercept result
            if (glassEnabled && main.looper.isCurrentThread) runCatching {
                val view = progress.get(binding.invoke(target)) as View
                val pipeline = blurPipeline ?: return@runCatching
                if (mirror.invoke(target) == false) pipeline.recheckSlider(view)
            }
            result
        }
    }

    private fun installActiveWhiteTracking(api: XposedInterface, loader: ClassLoader) {
        if (activeWhitePluginLoaders.containsKey(loader)) return
        runCatching {
            val blends = try {
                loader.loadClass("miui.systemui.util.MiuiColorBlendToken")
            } catch (_: ClassNotFoundException) {
                // SystemUI and its plugin use distinct loaders. Avoid throwing on each frame.
                activeWhitePluginLoaders[loader] = false
                return@runCatching
            }
            val instance = blends.getField("INSTANCE").get(null)
            fun token(name: String) = runCatching { blends.getMethod("get$name").invoke(instance) }.getOrNull()
                ?: runCatching {
                    blends.getDeclaredField(name).apply { isAccessible = true }.get(instance)
                }.getOrNull()
            val mediaSelected = token("CC_MIPLAY_PANEL_ACTIVE_BIONICS_COLORS")
            val whiteTokens = activeWhiteTokenNames.mapNotNull(::token)
            if (whiteTokens.isEmpty()) return@runCatching

            val tokenType = loader.loadClass("miuix.theme.token.ColorBlendToken")
            val bionicsType = loader.loadClass("miui.systemui.util.BionicsToken")
            val backgroundStyle = loader.loadClass("miui.systemui.util.MiBackgroundStyle")
            val styleInstance = backgroundStyle.getField("INSTANCE").get(null)
            val activatedGlass = runCatching {
                backgroundStyle.getMethod("getACTIVATED_GLASS_TOKEN").invoke(styleInstance)
            }.getOrNull()
            val volumeOpenGlass = runCatching {
                backgroundStyle.getMethod("getVOLUMPANEL_COLLAPSED_OPEN_GLASS_TOKEN").invoke(styleInstance)
            }.getOrNull()

            backgroundStyle.declaredMethods.filter {
                it.name == "setMiBackgroundStyle" && it.parameterTypes.getOrNull(1) == tokenType
            }.forEach { applyStyle ->
                val colorTokenIndexes = applyStyle.parameterTypes.indices.filter {
                    it > 0 && applyStyle.parameterTypes[it] == tokenType
                }
                val bionicsTokenIndexes = applyStyle.parameterTypes.indices.filter {
                    it > 0 && applyStyle.parameterTypes[it] == bionicsType
                }
                HookRegistry.intercept(api, applyStyle) { chain ->
                    val view = chain.getArg(0) as? View
                    if (view != null && main.looper.isCurrentThread && colorTokenIndexes.isNotEmpty()) {
                        // In interpolation overloads setMiBackgroundStyle(view, fromColor, toColor, colorProgress,
                        // fromBionics, toBionics, bionicsProgress, ...), toColor/toBionics are ALWAYS the ON/active
                        // tokens even when progress == 0f (OFF)! Only mark active-white when the active token is
                        // actually selected (single-token overload or interpolation progress >= 0.5f).
                        val isInterpolated = colorTokenIndexes.size >= 2
                        val colorProgress = if (isInterpolated) {
                            (chain.getArg(colorTokenIndexes.last() + 1) as? Float) ?: 1f
                        } else 1f
                        val bionicsProgress = if (bionicsTokenIndexes.size >= 2) {
                            (chain.getArg(bionicsTokenIndexes.last() + 1) as? Float) ?: 1f
                        } else 1f
                        val effectiveColor = if (isInterpolated && colorProgress < 0.5f) {
                            chain.getArg(colorTokenIndexes.first())
                        } else {
                            chain.getArg(colorTokenIndexes.last())
                        }
                        val effectiveBionics = if (bionicsTokenIndexes.size >= 2 && bionicsProgress < 0.5f) {
                            chain.getArg(bionicsTokenIndexes.first())
                        } else {
                            bionicsTokenIndexes.lastOrNull()?.let { chain.getArg(it) }
                        }
                        val isActiveWhite = (effectiveColor != null && whiteTokens.any { it === effectiveColor }) ||
                            (effectiveBionics != null && (effectiveBionics === activatedGlass || effectiveBionics === volumeOpenGlass))
                        if (isActiveWhite) {
                            activeWhiteViews[view] = true
                            activeWhiteBlendViews[view] = true
                            managedViews.remove(view)
                            originalProfiles.remove(view)
                            runCatching { blurPipeline?.restore(view) }
                            runCatching { blurPipeline?.ensureBlendViewBypassesSharedContainer(view) }
                        } else {
                            activeWhiteViews.remove(view)
                        }
                    }
                    chain.proceed()
                }
            }

            val blurCompat = loader.loadClass("miui.systemui.util.MiBlurCompat")
            blurCompat.declaredMethods.filter {
                it.name == "setMiBackgroundBlendColors" && tokenType in it.parameterTypes
            }.forEach { applyBlend ->
                val tokenIndexes = applyBlend.parameterTypes.indices.filter {
                    applyBlend.parameterTypes[it] == tokenType
                }
                HookRegistry.intercept(api, applyBlend) { chain ->
                    if (!main.looper.isCurrentThread || (blendTrackingDepth.get() ?: 0) > 0) {
                        return@intercept chain.proceed()
                    }
                    blendTrackingDepth.set(1)
                    try {
                        val result = chain.proceed()
                        val view = chain.getArg(0) as? View
                        val token = tokenIndexes.lastOrNull()?.let { chain.getArg(it) }
                        if (view != null) {
                            if (token != null && whiteTokens.any { it === token }) {
                                activeWhiteBlendViews[view] = true
                                if (token === mediaSelected) {
                                    view.post {
                                        if (view in activeWhiteBlendViews && glassEnabled) {
                                            blurPipeline?.recheckSlider(view)
                                        }
                                    }
                                }
                                if (view !in managedViews) {
                                    runCatching { blurPipeline?.ensureBlendViewBypassesSharedContainer(view) }
                                }
                            } else {
                                activeWhiteBlendViews.remove(view)
                            }
                        }
                        result
                    } finally {
                        blendTrackingDepth.set(0)
                    }
                }
            }
            runCatching { installSliderSampling(api, loader) }
                .onFailure { android.util.Log.w("SukaGlass", "Slider sampling hook unavailable", it) }
            activeWhitePluginLoaders[loader] = true
        }
    }

    private fun installHeadsUpTracking(api: XposedInterface, loader: ClassLoader) {
        val row = loader.loadClass("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow")
        val injector = row.getMethod("getInjector")
        val background = injector.returnType.getMethod("getBackgroundNormal")
        for (name in listOf("HeadsUpNotificationGlassEffect", "HeadsUpNotificationGlassDarkEffect")) {
            runCatching {
                val effect = loader.loadClass("com.android.systemui.statusbar.notification.style.vieweffect.$name")
                val apply = effect.getDeclaredMethod("apply", Any::class.java, Context::class.java)
                val clear = effect.getDeclaredMethod("clear", Any::class.java)
                fun card(target: Any?): View? = runCatching {
                    background.invoke(injector.invoke(target)) as? View
                }.getOrNull()

                HookRegistry.intercept(api, apply) { chain ->
                    val view = if (main.looper.isCurrentThread) card(chain.getArg(0)) else null
                    if (view != null && view !in headsUpCards) {
                        runCatching { blurPipeline?.restore(view) }
                        headsUpCards[view] = true
                    }
                    chain.proceed()
                }
                HookRegistry.intercept(api, clear) { chain ->
                    val view = if (main.looper.isCurrentThread) card(chain.getArg(0)) else null
                    if (view != null && view in headsUpCards) {
                        runCatching { blurPipeline?.restore(view) }
                        headsUpCards.remove(view)
                    }
                    chain.proceed()
                }
            }
        }
    }

    private fun installFocusTracking(api: XposedInterface, loader: ClassLoader) {
        val row = loader.loadClass("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow")
        val injector = row.getMethod("getInjector")
        val background = injector.returnType.getMethod("getBackgroundNormal")
        val effects = listOf(
            "FocusNotificationGlassEffect",
            "FocusNotificationGlassOnKeyguardEffect",
            "FocusNotificationGlassOnKeyguardLightWallPaperEffect",
        )
        for (name in effects) {
            runCatching {
                val effect = loader.loadClass("com.android.systemui.statusbar.notification.style.vieweffect.$name")
                val apply = effect.getDeclaredMethod("apply", Any::class.java, Context::class.java)
                val clear = effect.getDeclaredMethod("clear", Any::class.java)
                fun card(target: Any?): View? = runCatching {
                    background.invoke(injector.invoke(target)) as? View
                }.getOrNull()

                HookRegistry.intercept(api, apply) { chain ->
                    val view = if (main.looper.isCurrentThread) card(chain.getArg(0)) else null
                    if (view != null) focusCards[view] = true
                    chain.proceed()
                }
                HookRegistry.intercept(api, clear) { chain ->
                    val view = if (main.looper.isCurrentThread) card(chain.getArg(0)) else null
                    if (view != null) focusCards.remove(view)
                    chain.proceed()
                }
            }
        }
    }

    fun install(api: XposedInterface, loader: ClassLoader) {
        runCatching { installActiveWhiteTracking(api, loader) }
        runCatching { installHeadsUpTracking(api, loader) }
        runCatching { installFocusTracking(api, loader) }
        val prefs = ConfigManager.hookPreferences()
        if (prefs != null) refreshSettings(prefs)
        setBgBlurRadiusMethod = runCatching {
            View::class.java.getDeclaredMethod("setMiBackgroundBlurRadius", Integer.TYPE)
        }.getOrNull()

        val setMiGlassMethod = View::class.java.getDeclaredMethod("setMiGlass", FloatArray::class.java)
        HookRegistry.intercept(api, setMiGlassMethod) { chain ->
            val view = chain.thisObject as? View ?: return@intercept chain.proceed()
            // AOD clock animations continue during fingerprint wake and share the shade window.
            if (view.javaClass.name.startsWith("com.miui.clock.")) return@intercept chain.proceed()
            val profile = chain.getArg(0) as? FloatArray
            if (profile?.size != 42 || !main.looper.isCurrentThread) {
                if (main.looper.isCurrentThread && managedViews.remove(view) != null) {
                    dismissColors.remove(view)
                    originalProfiles.remove(view)
                    runCatching { blurPipeline?.restore(view) }
                }
                return@intercept chain.proceed()
            }

            // Ensure plugin-side active-white token tracking is installed for this ClassLoader.
            val domain = GlassSurfacePolicy.panelKindForClass(view.javaClass.name)
            if (domain != PanelKind.NOTIFICATION && domain != PanelKind.DYNAMIC_ISLAND) {
                installActiveWhiteTracking(api, view.context.classLoader)
            }

            val surface = classify(view, profile)
            val kind = surface.panelKind
            if (kind == null) {
                // Active white highlight or secondary-panel inner box -> 100% NATIVE UNTOUCHED!
                if (managedViews.remove(view) != null) {
                    originalProfiles.remove(view)
                    runCatching { blurPipeline?.restore(view) }
                }
                runCatching { blurPipeline?.ensureBlendViewBypassesSharedContainer(view) }
                return@intercept chain.proceed()
            }

            managedViews[view] = surface
            syncDismissColors(view, glassEnabled)
            if (originalProfiles[view] !== profile) originalProfiles[view] = profile.copyOf()
            blurPipeline?.releaseControlBlend(view)

            val next = runCatching {
                if (!glassEnabled) return@runCatching profile
                val canonical = canonicalBaseMaterial(view)?.let {
                    if (it.size == 42 && it.all(Float::isFinite)) it.copyOf().also { copy ->
                        // Always preserve the receiving view's live fade animation overallAlpha (slot 18).
                        copy[18] = profile[18]
                    } else null
                } ?: profile
                val density = view.resources.displayMetrics.density
                when (surface) {
                    GlassSurface.NOTIFICATION_FOCUS -> {
                        val normalTarget = refractLab.applyTo(canonical, density, native = canonical)
                        NotificationGlass.alignDarkGlassRim(profile, normalTarget)
                    }
                    GlassSurface.DYNAMIC_ISLAND_EXPANDED -> {
                        val normalTarget = refractLab.applyTo(canonical, density, native = canonical)
                        val rimAligned = NotificationGlass.alignDarkGlassRim(profile, normalTarget)
                        NotificationGlass.adjustDarkOpacity(rimAligned, islandTransparency)
                    }
                    else -> NotificationGlass.adjust(
                        profile = refractLab.applyTo(canonical, density, native = canonical),
                        percent = adjustmentFor(kind),
                        dark = android.content.res.Resources.getSystem().configuration.isNightModeActive,
                    )
                }
            }.getOrDefault(profile)

            val result = if (next === profile) chain.proceed() else chain.proceed(arrayOf<Any?>(next))
            runCatching {
                if (surface == GlassSurface.DYNAMIC_ISLAND_EXPANDED) {
                    GlassSurfacePolicy.findDynamicIslandWindow(view)?.let { windowView ->
                        blurPipeline?.applyIslandContainerClarity(windowView, glassEnabled && islandClarity > 0, islandClarity)
                    }
                } else {
                    blurPipeline?.apply(view, surface, glassEnabled)
                }
            }
            result
        }

        val refreshBlur = listOf("setMiGlassBlurRadius" to 2, "setMiBackgroundBlurRadius" to 1)
            .mapNotNull { (name, count) -> installBlur(api, name, count) }

        backdrop.install(api, loader)

        // Bypass our shared ControlCenterWindowViewImpl zero-radius MiGlass container for EVERY
        // non-managed blend view inside Control Center (restoring stock HyperOS 4 behavior where
        // ControlCenterWindowViewImpl has mode=0 and all blend views sample NotificationShadeWindowView).
        runCatching {
            val setVbm = View::class.java.getDeclaredMethod("setMiViewBlurMode", Integer.TYPE)
            HookRegistry.intercept(api, setVbm) { chain ->
                val res = chain.proceed()
                val view = chain.thisObject as? View
                val vbm = chain.getArg(0) as? Int ?: 0
                if (view != null && vbm > 0 && blurPipeline?.applying != true && main.looper.isCurrentThread &&
                    view !in managedViews) {
                    runCatching { blurPipeline?.ensureBlendViewBypassesSharedContainer(view) }
                }
                res
            }
        }

        runCatching {
            val choose = View::class.java.getDeclaredMethod("chooseBackgroundBlurContainer", View::class.java)
            HookRegistry.intercept(api, choose) { chain ->
                val view = chain.thisObject as? View ?: return@intercept chain.proceed()
                val pipeline = blurPipeline ?: return@intercept chain.proceed()
                if (pipeline.applying || !main.looper.isCurrentThread) return@intercept chain.proceed()

                val surface = managedViews[view]
                if (surface == null) {
                    if (chain.getArg(0) == null && !view.isAttachedToWindow) {
                        pipeline.watchBlendAttachment(view)
                    }
                    if (chain.getArg(0) == null && pipeline.insideSharedControlCenter(view)) {
                        val stockShade = backdrop.controlBlendSource()
                        if (stockShade != null && view !in backdrop.shadeViews && !pipeline.isSharedContainer(view)) {
                            pipeline.watchBlendAttachment(view)
                            pipeline.trackControlBlend(view, stockShade)
                            return@intercept chain.proceed(arrayOf<Any?>(stockShade))
                        }
                    }
                    return@intercept chain.proceed()
                }
                if (chain.getArg(0) == null) return@intercept chain.proceed()
                if (surface.isFloatingWindow) return@intercept chain.proceed()
                val kind = surface.panelKind ?: return@intercept chain.proceed()
                val useCover = surface.isNotificationShadeCard && backdrop.isCoverSheetActiveFor(view)
                if (!useCover && tintFor(kind) >= 0 && backgroundBlurFor(kind) >= 100) {
                    return@intercept chain.proceed()
                }
                val shared = GlassSurfacePolicy.findSharedContainer(view) ?: return@intercept chain.proceed()
                if (chain.getArg(0) === shared) chain.proceed() else chain.proceed(arrayOf<Any?>(shared))
            }
        }

        installPreferenceListener(prefs, setMiGlassMethod, refreshBlur)
    }

    private fun installBlur(api: XposedInterface, name: String, count: Int): ((Boolean, Boolean, Boolean) -> Unit)? {
        val method = runCatching {
            View::class.java.getDeclaredMethod(name, *Array(count) { Int::class.javaPrimitiveType!! })
        }.getOrNull() ?: return null
        val radii = if (count == 2) glassBaseRadii else java.util.WeakHashMap<View, IntArray>()

        HookRegistry.intercept(api, method) { chain ->
            val view = chain.thisObject as? View ?: return@intercept chain.proceed()
            val pipeline = blurPipeline
            if (pipeline?.applying == true || !main.looper.isCurrentThread ||
                (pipeline != null && pipeline.isSharedContainer(view))) {
                return@intercept chain.proceed()
            }

            // 0. Expanded Dynamic Island window blur container (DynamicIslandWindowView).
            if (count == 2 && GlassSurfacePolicy.isDynamicIslandWindowClass(view.javaClass.name)) {
                val base = IntArray(2) { chain.getArg(it) as Int }
                islandBlurContainers[view] = base
                radii[view] = base
                val effectiveClarity = if (glassEnabled) islandClarity else 0
                runCatching { pipeline?.applyIslandContainerClarity(view, effectiveClarity > 0, effectiveClarity) }
                if (effectiveClarity <= 0 || (base[0] <= 0 && base[1] <= 0)) {
                    return@intercept chain.proceed()
                }
                val (small, big) = NotificationGlass.islandBlurRadii(
                    base[0], base[1], effectiveClarity, view.resources.displayMetrics.density,
                )
                return@intercept chain.proceed(arrayOf<Any?>(small, big))
            }

            // 1. Full-screen shade backdrop blur providers (Notification / Control Center / Combined).
            val shadeKind = backdrop.shadeViews[view]
            if (shadeKind != null) {
                val base = IntArray(count) { chain.getArg(it) as Int }
                radii[view] = base
                if (count == 1) backdrop.shadeBaseRadii[view] = base
                runCatching { pipeline?.applyShadeScale(view) }
                val scale = backdrop.effectiveShadeScale(shadeKind)
                if (scale >= 0.999f) return@intercept chain.proceed()
                return@intercept chain.proceed(
                    Array<Any?>(count) { if (base[it] <= 0) base[it] else (base[it] * scale).roundToInt() },
                )
            }

            // 2. STRICT ISOLATION: ONLY modify views explicitly tracked in managedViews!
            //    Every secondary-panel inner dark/white box, every active white tile/pill, and
            //    every slider progress fill is NOT in managedViews and passes straight through!
            val surface = managedViews[view] ?: return@intercept chain.proceed()
            val kind = surface.panelKind ?: return@intercept chain.proceed()
            val base = IntArray(count) { chain.getArg(it) as Int }
            radii[view] = base

            if (count == 2) {
                val unifiedBase = (GlassBlurPipeline.UNIFIED_GLASS_BLUR_DP * view.resources.displayMetrics.density).roundToInt()
                val scaled = if (unifiedBase <= 0) 0 else (unifiedBase * glassBlurScale(kind)).roundToInt()
                return@intercept chain.proceed(Array<Any?>(count) { scaled })
            }

            // count == 1 (setMiBackgroundBlurRadius) on a managed MiGlass surface:
            // Zero out redundant background blur when clear/independent glass or Cover Sheet is active.
            val tint = tintFor(kind)
            val useCover = surface.isNotificationShadeCard && backdrop.isCoverSheetActiveFor(view)
            val shouldZero = tint < 0 || useCover || (!surface.isFloatingWindow && backgroundBlurFor(kind) < 100)
            if (shouldZero) {
                return@intercept chain.proceed(arrayOf<Any?>(0))
            }
            chain.proceed()
        }

        return { notificationChanged, controlChanged, islandChanged ->
            radii.toList().forEach { (view, base) ->
                val affected = when {
                    view in islandBlurContainers -> islandChanged
                    backdrop.shadeViews[view] == ShadeProviderKind.COMBINED -> notificationChanged || controlChanged
                    backdrop.shadeViews[view] == ShadeProviderKind.NOTIFICATION -> notificationChanged
                    backdrop.shadeViews[view] == ShadeProviderKind.CONTROL_CENTER -> controlChanged
                    else -> when (managedViews[view]?.panelKind) {
                        PanelKind.NOTIFICATION -> notificationChanged
                        PanelKind.CONTROL_CENTER, PanelKind.VOLUME -> controlChanged
                        PanelKind.DYNAMIC_ISLAND -> islandChanged
                        null -> false
                    }
                }
                if (affected && view.isAttachedToWindow) {
                    runCatching { method.invoke(view, *base.toTypedArray()) }
                }
            }
        }
    }

    private fun installPreferenceListener(
        prefs: SharedPreferences?,
        setMiGlassMethod: java.lang.reflect.Method,
        refreshBlur: List<(Boolean, Boolean, Boolean) -> Unit>,
    ) {
        if (prefs == null) return
        val watched = setOf(
            ConfigManager.KEY_SHADE_BLUR,
            ConfigManager.KEY_NOTIFICATION_TINT,
            ConfigManager.KEY_CONTROL_CENTER_BLUR,
            ConfigManager.KEY_CONTROL_CENTER_TINT,
            ConfigManager.KEY_NOTIFICATION_LOCKSCREEN_BACKDROP,
            ConfigManager.KEY_ISLAND_TRANSPARENCY,
            ConfigManager.KEY_ISLAND_CLARITY,
            ConfigManager.KEY_ENABLED,
        )
        val pending = java.util.concurrent.atomic.AtomicBoolean()
        val rebindOnAttach = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                originalProfiles[v]?.let { profile -> runCatching { setMiGlassMethod.invoke(v, profile) } }
            }
            override fun onViewDetachedFromWindow(v: View) = Unit
        }
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            val relevant = key == null || key in watched || key.startsWith(ConfigManager.KEY_REFRACT_LAB_PREFIX)
            if (relevant && pending.compareAndSet(false, true)) main.post {
                Choreographer.getInstance().postFrameCallback {
                    pending.set(false)
                    val started = SystemClock.uptimeMillis()
                    val previousEnabled = glassEnabled
                    val previousNotifTint = notifTint
                    val previousCtrlTint = ctrlTint
                    val previousNotifAdjustment = notifAdjustment
                    val previousCtrlAdjustment = ctrlAdjustment
                    val previousNotifLocalBlur = glassBlurScale(PanelKind.NOTIFICATION)
                    val previousCtrlLocalBlur = glassBlurScale(PanelKind.CONTROL_CENTER)
                    val previousNotifBlur = notifBlur
                    val previousCtrlBlur = ctrlBlur
                    val previousIslandTransparency = islandTransparency
                    val previousIslandClarity = islandClarity
                    val previousCover = lockscreenBackdrop
                    val previousLab = refractLab
                    refreshSettings(prefs)

                    val enabledChanged = previousEnabled != glassEnabled
                    val labChanged = previousLab != refractLab
                    val notifColor = enabledChanged || labChanged ||
                        previousNotifAdjustment.coerceAtLeast(0) != notifAdjustment.coerceAtLeast(0)
                    val ctrlColor = enabledChanged || labChanged ||
                        previousCtrlAdjustment.coerceAtLeast(0) != ctrlAdjustment.coerceAtLeast(0)
                    val islandColor = enabledChanged || labChanged ||
                        previousIslandTransparency != islandTransparency
                    val notifRadii = enabledChanged || previousNotifTint != notifTint ||
                        previousNotifLocalBlur != glassBlurScale(PanelKind.NOTIFICATION) ||
                        previousNotifBlur != notifBlur || previousCover != lockscreenBackdrop
                    val ctrlRadii = enabledChanged || previousCtrlTint != ctrlTint ||
                        previousCtrlLocalBlur != glassBlurScale(PanelKind.CONTROL_CENTER) ||
                        previousCtrlBlur != ctrlBlur
                    val islandRadii = enabledChanged || previousIslandClarity != islandClarity
                    val notifChanged = notifColor || notifRadii
                    val ctrlChanged = ctrlColor || ctrlRadii
                    val islandChanged = islandColor || islandRadii
                    if (!notifChanged && !ctrlChanged && !islandChanged) return@postFrameCallback

                    if (previousNotifBlur != notifBlur || previousCtrlBlur != ctrlBlur ||
                        previousCover != lockscreenBackdrop) {
                        runCatching { backdrop.pollShadeStateFromController() }
                    }
                    runCatching {
                        blurPipeline?.restoreSharedContainers { container ->
                            val name = container.javaClass.name
                            (notifRadii && name.contains("Notification") && !backdrop.isCoverSheetActive() &&
                                notifTint >= 0 && notifBlur == 100) ||
                                (ctrlRadii && name.contains("ControlCenter") && ctrlTint >= 0 && ctrlBlur == 100)
                        }
                    }
                    if (notifRadii || ctrlRadii || islandRadii) {
                        refreshBlur.forEach { it(notifRadii, ctrlRadii, islandRadii) }
                    }

                    var updated = 0
                    originalProfiles.toList().forEach { (view, profile) ->
                        val surface = managedViews[view] ?: return@forEach
                        val kind = surface.panelKind ?: return@forEach
                        val changed = when (kind) {
                            PanelKind.NOTIFICATION -> notifChanged
                            PanelKind.CONTROL_CENTER, PanelKind.VOLUME -> ctrlChanged
                            PanelKind.DYNAMIC_ISLAND -> islandChanged
                        }
                        if (!changed) return@forEach
                        val colorChanged = when (kind) {
                            PanelKind.NOTIFICATION -> notifColor
                            PanelKind.CONTROL_CENTER, PanelKind.VOLUME -> ctrlColor
                            PanelKind.DYNAMIC_ISLAND -> islandColor
                        }
                        if (view.isAttachedToWindow) {
                            if (colorChanged) {
                                runCatching { setMiGlassMethod.invoke(view, profile) }
                            } else {
                                runCatching { blurPipeline?.apply(view, surface, glassEnabled) }
                            }
                            updated++
                        } else {
                            view.removeOnAttachStateChangeListener(rebindOnAttach)
                            view.addOnAttachStateChangeListener(rebindOnAttach)
                        }
                    }
                    android.util.Log.i(
                        "SukaGlass",
                        "updated=$updated notif=$notifChanged ctrl=$ctrlChanged island=$islandChanged " +
                            "profile=${refractLab.profile} adj=$notifAdjustment/$ctrlAdjustment " +
                            "blur=$notifBlur/$ctrlBlur island=$islandTransparency/$islandClarity " +
                            "elapsedMs=${SystemClock.uptimeMillis() - started}",
                    )
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }
}
