package io.github.suzukinatsume.monoiconglass.hook.glass

import android.view.View
import android.view.ViewGroup
import io.github.suzukinatsume.monoiconglass.hook.NotificationGlass
import io.github.suzukinatsume.monoiconglass.hook.PanelKind
import kotlin.math.roundToInt

/**
 * Owns all reflective blur / shared-container / passTextureScale mutations for managed glass views.
 *
 * Strict isolation guarantee:
 * - Only operates on views explicitly passed in by [NotificationGlassHook] as managed surfaces.
 * - Provides [restore] so any view transitioning to an active-white highlight or ignored state
 *   immediately returns to its exact native ROM blur configuration.
 */
internal class GlassBlurPipeline(
    private val tintFor: (PanelKind) -> Int,
    private val backgroundBlurFor: (PanelKind) -> Int,
    private val glassBlurScaleFor: (PanelKind) -> Float,
    private val isCoverSheetActiveFor: (View) -> Boolean,
    private val isCoverSheetActive: () -> Boolean,
    private val isLockscreenBackdropEnabled: () -> Boolean,
    private val isKeyguardShowing: () -> Boolean,
    private val controlBlendSource: () -> View?,
    private val isShadeView: (View) -> Boolean,
    private val isManagedView: (View) -> Boolean,
    private val shadeScaleFor: (View) -> Float,
    private val nativeGlassRadiiFor: (View) -> GlassRadii?,
) {
    companion object {
        // Matches HyperOS 4 Control Center DEFAULT_GLASS_BLUR_RADIUS (110px @ 480dpi = 36.7dp)
        // so Notifications, Heads-Up, Control Center L1/L2, and Volume panels share one unified blur baseline.
        internal const val UNIFIED_GLASS_BLUR_DP = 36.7f
    }

    internal data class GlassRadii(val small: Int, val big: Int = small) {
        fun scaled(scale: Float): GlassRadii = GlassRadii(
            small = if (small <= 0) small else (small * scale).roundToInt(),
            big = if (big <= 0) big else (big * scale).roundToInt(),
        )
    }

    private data class LocalState(
        val radius: Int,
        val mode: Int,
        val pass: Boolean,
        val passScale: Float,
        val blurType: Int,
        val container: View?,
    )

    private data class SharedStyle(
        val baseRadii: GlassRadii,
        val radii: GlassRadii,
        val textureScale: Float,
        val clear: Boolean,
        val cover: Boolean,
    )

    private val type = View::class.java
    private val getRadius = type.getDeclaredMethod("getMiBackgroundBlurRadius")
    private val getMode = type.getDeclaredMethod("getMiBackgroundBlurMode")
    private val getPass = type.getDeclaredMethod("getPassWindowBlurEnabled")
    private val getPassScale = runCatching { type.getDeclaredMethod("getPassTextureScale") }.getOrNull()
    private val getBlurType = runCatching { type.getDeclaredMethod("getMiBackgroundBlurType") }.getOrNull()
    private val getViewBlurMode = runCatching { type.getDeclaredMethod("getMiViewBlurMode") }.getOrNull()
    private val getContainer = runCatching { type.getDeclaredMethod("getBackGroundBlurContainer") }.getOrNull()
    private val chooseContainer = runCatching {
        type.getDeclaredMethod("chooseBackgroundBlurContainer", View::class.java)
    }.getOrNull()
    private val setMode = type.getDeclaredMethod("setMiBackgroundBlurMode", Integer.TYPE)
    private val setPass = type.getDeclaredMethod("setPassWindowBlurEnabled", Boolean::class.javaPrimitiveType)
    private val setRadius = type.getDeclaredMethod("setMiBackgroundBlurRadius", Integer.TYPE)
    private val setGlass = type.getDeclaredMethod("setMiGlassBlurRadius", Integer.TYPE, Integer.TYPE)
    private val setBlurType = runCatching {
        type.getDeclaredMethod("setMiBackgroundBlurType", Integer.TYPE)
    }.getOrNull()
    private val disableContainBelow = runCatching {
        type.getDeclaredMethod("disableMiBackgroundContainBelow", Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val setPassScale = runCatching {
        type.getDeclaredMethod("setPassTextureScale", Float::class.javaPrimitiveType)
    }.getOrNull()

    private val local = java.util.WeakHashMap<View, LocalState>()
    private val sharedContainers = java.util.WeakHashMap<View, LocalState>()
    private val appliedSharedStyles = java.util.WeakHashMap<View, SharedStyle>()
    private val attachWatched = java.util.WeakHashMap<View, Boolean>()
    private val lockedBlends = java.util.WeakHashMap<View, java.lang.ref.WeakReference<View>>()
    private val unlockedBlends = java.util.WeakHashMap<View, java.lang.ref.WeakReference<View>>()

    fun trackControlBlend(view: View, source: View) {
        val bindings = if (isKeyguardShowing()) lockedBlends else unlockedBlends
        bindings[view] = java.lang.ref.WeakReference(source)
    }

    // RecyclerView can park selected rows off-window through multiple lock transitions.
    // Only undo our own binding, never an explicit mirror or another native source.
    fun releaseControlBlend(view: View) {
        val locked = lockedBlends.remove(view)?.get()
        val unlocked = unlockedBlends.remove(view)?.get()
        if (locked == null && unlocked == null) return
        val previous = applying
        applying = true
        try {
            runCatching {
                val current = getContainer?.invoke(view) ?: return@runCatching
                if (current === locked || current === unlocked) chooseContainer?.invoke(view, null)
            }
        } finally {
            applying = previous
        }
    }

    // RecyclerView binds blend modes before a new row has a parent. Resolve ownership
    // only after attachment, when the actual shared ancestor and native source are known.
    private val pendingBlends = java.util.WeakHashMap<View, Boolean>()
    private val resolveBlendOnAttach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (!insideSharedControlCenter(v)) {
                v.removeOnAttachStateChangeListener(this)
                pendingBlends.remove(v)
                return
            }
            runCatching { ensureBlendViewBypassesSharedContainer(v) }
        }
        override fun onViewDetachedFromWindow(v: View) = releaseControlBlend(v)
    }

    fun watchBlendAttachment(view: View) {
        if (pendingBlends.put(view, true) == null) view.addOnAttachStateChangeListener(resolveBlendOnAttach)
    }

    fun isSharedContainer(view: View): Boolean = view in sharedContainers

    fun insideSharedControlCenter(view: View): Boolean =
        sharedContainers.isNotEmpty() && GlassSurfacePolicy.insideControlCenter(
            view.parent as? View, { it.parent as? View }, { it.javaClass.name }, { it in sharedContainers },
        )

    @Volatile
    internal var applying = false
        private set

    private fun captureState(view: View) = LocalState(
        radius = getRadius.invoke(view) as Int,
        mode = getMode.invoke(view) as Int,
        pass = getPass.invoke(view) as Boolean,
        passScale = (runCatching { getPassScale?.invoke(view) as? Float }.getOrNull() ?: 0.25f),
        blurType = (runCatching { getBlurType?.invoke(view) as? Int }.getOrNull() ?: 0),
        container = runCatching { getContainer?.invoke(view) as? View }.getOrNull(),
    )

    private fun setBlurTypeIfChanged(view: View, target: Int) {
        val setter = setBlurType ?: return
        val current = runCatching { getBlurType?.invoke(view) as? Int }.getOrNull()
        if (current != target) runCatching { setter.invoke(view, target) }
    }

    private fun setPassScaleIfChanged(view: View, target: Float) {
        val setter = setPassScale ?: return
        val current = runCatching { getPassScale?.invoke(view) as? Float }.getOrNull()
        if (current == null || kotlin.math.abs(current - target) > 0.01f) {
            runCatching { setter.invoke(view, target) }
        }
    }

    private fun setGlassRadii(view: View, radii: GlassRadii) {
        setGlass.invoke(view, radii.small, radii.big)
    }


    /**
     * In stock HyperOS 4, ControlCenterWindowViewImpl has mode=0 (not a blur container), so ALL
     * non-MiGlass setMiViewBlurMode(>0) views inside Control Center (L1/L2 slider fills, connected
     * WLAN/BT/SIM/Media white pills, active circular switches, secondary dark boxes) sample
     * NotificationShadeWindowView (stockShade). When we enable mode=1, radius=0 on
     * ControlCenterWindowViewImpl for our shared MiGlass pass, redirect every non-managed blend
     * view back to stockShade so none of them turn transparent.
     */
    fun ensureBlendViewBypassesSharedContainer(view: View) {
        val choose = chooseContainer ?: return
        if (applying || isShadeView(view) || view in sharedContainers || isManagedView(view)) return
        if (!view.isAttachedToWindow) {
            watchBlendAttachment(view)
            return
        }
        if (!insideSharedControlCenter(view)) return
        val stockShade = controlBlendSource() ?: return
        val vbm = runCatching { getViewBlurMode?.invoke(view) as? Int }.getOrNull() ?: 0
        if (vbm <= 0) return
        watchBlendAttachment(view)
        // Only redirect implicit sampling. Respect explicit native blur sources.
        val getter = getContainer ?: return
        if (runCatching { getter.invoke(view) }.getOrElse { return } != null) return
        applying = true
        try {
            runCatching { choose.invoke(view, stockShade) }
                .onSuccess { trackControlBlend(view, stockShade) }
        } finally {
            applying = false
        }
    }

    private val sliderChecks = java.util.WeakHashMap<View, Boolean>()

    fun recheckSlider(view: View) {
        watchBlendAttachment(view)
        if (!view.isAttachedToWindow || sliderChecks.put(view, true) != null) return
        // Coalesce multiple style writes; a subsequent drag may already own the source.
        view.postOnAnimation {
            sliderChecks.remove(view)
            if (!view.isAttachedToWindow || applying || !insideSharedControlCenter(view) ||
                isManagedView(view) || isShadeView(view) || view in sharedContainers) return@postOnAnimation
            val choose = chooseContainer ?: return@postOnAnimation
            val getter = getContainer ?: return@postOnAnimation
            val shade = controlBlendSource() ?: return@postOnAnimation
            runCatching {
                val source = getter.invoke(view) as? View
                val mode = getViewBlurMode?.invoke(view) as? Int ?: return@runCatching
                if (source === shade || !GlassSurfacePolicy.canRepairSliderSource(
                        mode, source == null, source != null && source in sharedContainers &&
                            GlassSurfacePolicy.isControlCenterContainer(source.javaClass.name)
                    )) return@runCatching
                applying = true
                try {
                    choose.invoke(view, shade)
                    trackControlBlend(view, shade)
                } finally {
                    applying = false
                }
            }
        }
    }

    private fun bypassExistingBlendDescendants(root: View) {
        val choose = chooseContainer ?: return
        val stockShade = controlBlendSource() ?: return
        val getter = getContainer ?: return
        fun walk(v: View) {
            if (v !== root && v in sharedContainers) return
            if (v !== root && !isShadeView(v) && !isManagedView(v)) {
                val vbm = runCatching { getViewBlurMode?.invoke(v) as? Int }.getOrNull() ?: 0
                if (vbm > 0) runCatching {
                    watchBlendAttachment(v)
                    if (getter.invoke(v) == null) {
                        choose.invoke(v, stockShade)
                        trackControlBlend(v, stockShade)
                    }
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
    }

    fun resetControlBlends() {
        if (applying) return
        applying = true
        try {
            (lockedBlends.keys + unlockedBlends.keys).forEach(::releaseControlBlend)
            // Also cover rows whose blend token changed while the panel was hidden.
            sharedContainers.keys.toList().filter {
                it.isAttachedToWindow && GlassSurfacePolicy.isControlCenterContainer(it.javaClass.name)
            }.forEach(::bypassExistingBlendDescendants)
        } finally {
            applying = false
        }
    }

    private fun restoreBypassedProgressViews() {
        (lockedBlends.keys + unlockedBlends.keys).forEach {
            if (!insideSharedControlCenter(it)) releaseControlBlend(it)
        }
    }

    private fun configureSharedContainer(
        container: View,
        enable: Boolean,
        clearMode: Boolean,
        baseRadii: GlassRadii,
        scale: Float,
        tintPercent: Int,
        inWindowBackdrop: Boolean = false,
    ) {
        if (!enable && container !in sharedContainers) return
        val state = sharedContainers.getOrPut(container) { captureState(container) }
        if (enable) {
            val radii = baseRadii.scaled(scale)
            val style = SharedStyle(
                baseRadii = baseRadii,
                radii = radii,
                textureScale = if (clearMode) NotificationGlass.passTextureScale(tintPercent) else 0f,
                clear = clearMode,
                cover = inWindowBackdrop,
            )
            if (appliedSharedStyles[container] == style) return
            appliedSharedStyles[container] = style
            if (inWindowBackdrop) {
                setRadius.invoke(container, radii.small.coerceAtLeast(1))
                setGlassRadii(container, radii)
                setMode.invoke(container, 1)
                setPass.invoke(container, false)
                setBlurTypeIfChanged(container, state.blurType)
                runCatching { disableContainBelow?.invoke(container, false) }
            } else {
                val forceUnthrottled = clearMode && !GlassSurfacePolicy.isControlCenterContainer(container.javaClass.name)
                setRadius.invoke(container, 0)
                setGlassRadii(container, radii)
                setMode.invoke(container, 1)
                setPass.invoke(container, true)
                setBlurTypeIfChanged(container, if (forceUnthrottled) 2 else state.blurType)
                runCatching { disableContainBelow?.invoke(container, clearMode) }
                setPassScaleIfChanged(
                    container,
                    if (clearMode) NotificationGlass.passTextureScale(tintPercent) else state.passScale,
                )
                if (GlassSurfacePolicy.isControlCenterContainer(container.javaClass.name)) {
                    bypassExistingBlendDescendants(container)
                }
            }
        } else {
            appliedSharedStyles.remove(container)
            setRadius.invoke(container, state.radius)
            setGlassRadii(container, GlassRadii(state.radius))
            setMode.invoke(container, state.mode)
            setPass.invoke(container, state.pass)
            setBlurTypeIfChanged(container, state.blurType)
            runCatching { disableContainBelow?.invoke(container, false) }
            setPassScaleIfChanged(container, state.passScale)
            sharedContainers.remove(container)
            if (GlassSurfacePolicy.isControlCenterContainer(container.javaClass.name)) {
                restoreBypassedProgressViews()
            }
        }
    }

    fun restoreSharedContainers(predicate: (View) -> Boolean) {
        if (applying) return
        applying = true
        try {
            sharedContainers.keys.toList().filter(predicate).forEach { container ->
                configureSharedContainer(
                    container = container,
                    enable = false,
                    clearMode = false,
                    baseRadii = GlassRadii(0),
                    scale = 1f,
                    tintPercent = 0,
                )
            }
        } finally {
            applying = false
        }
    }

    fun reconfigureNotificationSharedContainers(clearMode: Boolean, tintPercent: Int, inWindowBackdrop: Boolean) {
        if (applying) return
        val targets = sharedContainers.keys.toList().filter { it.javaClass.name.contains("Notification") }
        if (targets.isEmpty()) return
        applying = true
        try {
            val scale = glassBlurScaleFor(PanelKind.NOTIFICATION)
            targets.forEach { container ->
                val baseRadii = GlassRadii((UNIFIED_GLASS_BLUR_DP * container.resources.displayMetrics.density).roundToInt())
                configureSharedContainer(
                    container = container,
                    enable = true,
                    clearMode = clearMode,
                    baseRadii = baseRadii,
                    scale = scale,
                    tintPercent = tintPercent,
                    inWindowBackdrop = inWindowBackdrop,
                )
            }
        } finally {
            applying = false
        }
    }

    /** Immediately restores a view back to its exact native ROM blur state (e.g. when becoming active-white). */
    fun restore(view: View) {
        if (applying || view !in local) return
        applying = true
        try {
            val state = local.remove(view) ?: return
            val restoredRadii = nativeGlassRadiiFor(view) ?: GlassRadii(state.radius)
            setRadius.invoke(view, state.radius)
            setGlassRadii(view, restoredRadii)
            setMode.invoke(view, state.mode)
            runCatching { chooseContainer?.invoke(view, state.container) }
            setPass.invoke(view, state.pass)
            setBlurTypeIfChanged(view, state.blurType)
            runCatching { disableContainBelow?.invoke(view, false) }
            setPassScaleIfChanged(view, state.passScale)
        } finally {
            applying = false
        }
    }

    fun apply(view: View, surface: GlassSurface, active: Boolean) {
        if (applying || isShadeView(view) || view in sharedContainers) return
        if (surface == GlassSurface.DYNAMIC_ISLAND_EXPANDED) return
        val kind = surface.panelKind ?: run {
            restore(view)
            return
        }
        val tint = tintFor(kind)
        val bgBlur = backgroundBlurFor(kind)
        val useCoverSheet = active && surface.isNotificationShadeCard && isCoverSheetActiveFor(view)
        val clearMode = active && tint < 0
        val enable = clearMode || useCoverSheet || (active && !surface.isFloatingWindow && bgBlur < 100)

        if (active && !view.isAttachedToWindow &&
            (enable || (surface.isNotificationShadeCard && isLockscreenBackdropEnabled() && !isKeyguardShowing())) &&
            attachWatched.put(view, true) == null) {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    attachWatched.remove(v)
                    runCatching { apply(v, surface, true) }
                }
                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }

        if (!enable && view !in local) return
        applying = true
        try {
            val state = local.getOrPut(view) { captureState(view) }
            val nativeRadii = nativeGlassRadiiFor(view)
            val baseRadii = GlassRadii((UNIFIED_GLASS_BLUR_DP * view.resources.displayMetrics.density).roundToInt())
            val scale = glassBlurScaleFor(kind)
            val radii = baseRadii.scaled(scale)
            val restoredRadii = nativeRadii ?: GlassRadii(state.radius)

            // Floating windows (Heads-Up notifications, narrow volume cards, expanded wide volume
            // outer frame) sample their own behind-window backdrop directly. Never couple them to
            // shade background blur and never borrow a shade container.
            if (surface.isFloatingWindow) {
                setGlassRadii(view, if (enable) radii else restoredRadii)
                if (state.mode > 0 || state.pass) {
                    setRadius.invoke(view, if (enable) 0 else state.radius)
                    setBlurTypeIfChanged(view, if (clearMode) 2 else state.blurType)
                    setPassScaleIfChanged(
                        view,
                        if (clearMode) NotificationGlass.passTextureScale(tint) else state.passScale,
                    )
                }
                if (!enable) local.remove(view)
                return
            }

            // Shade-hosted cards (Notification Center cards, Control Center L1 inactive tiles,
            // Control Center L2 outer big glass box).
            val shared = if (chooseContainer != null) GlassSurfacePolicy.findSharedContainer(view) else null
            if (enable && shared != null) {
                configureSharedContainer(
                    container = shared,
                    enable = true,
                    clearMode = clearMode,
                    baseRadii = baseRadii,
                    scale = scale,
                    tintPercent = tint,
                    inWindowBackdrop = useCoverSheet,
                )
                setRadius.invoke(view, 0)
                setGlassRadii(view, radii)
                setMode.invoke(view, 0)
                runCatching { chooseContainer?.invoke(view, shared) }
                if (GlassSurfacePolicy.isDismissButton(view.javaClass.name)) {
                    val matched = getContainer?.invoke(view) === shared
                    android.util.Log.d("SukaGlass", "Dismiss stack matched=$matched cover=$useCoverSheet radius=${radii.small}")
                }
                setPass.invoke(view, state.pass)
                setBlurTypeIfChanged(view, state.blurType)
                runCatching { disableContainBelow?.invoke(view, false) }
                return
            }

            if (enable) {
                setRadius.invoke(view, if (useCoverSheet) radii.small.coerceAtLeast(1) else 0)
                setGlassRadii(view, radii)
                setMode.invoke(view, 1)
                setPass.invoke(view, !useCoverSheet)
                val forceUnthrottled = clearMode && kind != PanelKind.CONTROL_CENTER
                setBlurTypeIfChanged(view, if (forceUnthrottled) 2 else state.blurType)
                runCatching { disableContainBelow?.invoke(view, !useCoverSheet && clearMode) }
                if (!useCoverSheet) {
                    setPassScaleIfChanged(
                        view,
                        if (clearMode) NotificationGlass.passTextureScale(tint) else state.passScale,
                    )
                }
            } else {
                setRadius.invoke(view, state.radius)
                setGlassRadii(view, restoredRadii)
                setMode.invoke(view, state.mode)
                runCatching { chooseContainer?.invoke(view, state.container) }
                setPass.invoke(view, state.pass)
                setBlurTypeIfChanged(view, state.blurType)
                runCatching { disableContainBelow?.invoke(view, false) }
                setPassScaleIfChanged(view, state.passScale)
                local.remove(view)
            }
        } finally {
            applying = false
        }
    }

    fun applyIslandContainerClarity(container: View, clearMode: Boolean, clarityPercent: Int) {
        if (applying) return
        if (!clearMode && container !in local) return
        applying = true
        try {
            val state = local.getOrPut(container) { captureState(container) }
            if (clearMode) {
                setBlurTypeIfChanged(container, 2)
                setPassScaleIfChanged(container, NotificationGlass.passTextureScale(-clarityPercent))
            } else {
                setBlurTypeIfChanged(container, state.blurType)
                setPassScaleIfChanged(container, state.passScale)
                local.remove(container)
            }
        } finally {
            applying = false
        }
    }

    fun applyShadeScale(view: View) {
        if (applying) return
        val targetScale = shadeScaleFor(view)
        val currentScale = runCatching { getPassScale?.invoke(view) as? Float }.getOrNull() ?: -1f
        if (kotlin.math.abs(currentScale - targetScale) <= 0.01f) return
        applying = true
        try {
            setPassScaleIfChanged(view, targetScale)
        } finally {
            applying = false
        }
    }
}
