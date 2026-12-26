package io.github.suzukinatsume.monoiconglass.hook

import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.TypedArray
import android.util.TypedValue
import android.widget.ImageView
import android.graphics.Point
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.VectorDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import io.github.libxposed.api.XposedInterface
import io.github.suzukinatsume.monoiconglass.config.ConfigManager
import io.github.suzukinatsume.monoiconglass.config.SystemAccent
import io.github.suzukinatsume.monoiconglass.config.SystemAccentPalette
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live runtime accent hooks:
 * - In Settings & SystemUI: recolors HyperOS 4 MIUIX Liquid Glass / Material Blur hardcoded
 *   accent-blue blend tokens (`setMiBackgroundBlendColors` / `addMiBackgroundBlendColor`).
 * - In SystemUI (`isSystemUi = true`): recolors Control Center QS icons, tiles, sliders, and
 *   SystemUI accent resources/drawables live in-process so switching between all 8 accents
 *   takes effect immediately without touching `miui.systemui.plugin` FRROs (which otherwise
 *   triggers `PluginManagerImpl` teardown and freezes Control Center) and without restarting
 *   `com.android.systemui`.
 */
internal object SystemAccentHooks {
    private data class TrackedColor(val originalBlue: Int, val dark: Boolean)
    private data class TrackedColorStateList(val stateSpecs: Array<IntArray>, val originalColors: IntArray, val dark: Boolean)
    private data class TrackedBlend(val originalPoints: List<Point>, val dark: Boolean)

    // Maps any remapped ARGB emitted by our hooks back to its original HyperOS accent blue so
    // views that cache a color from Resources#getColor (e.g. QSCardItemIconView.defaultIconColor)
    // still recolor cleanly on subsequent accent switches (including switching back to BLUE).
    private val emittedToOriginalBlue = ConcurrentHashMap<Int, Int>()

    // Only replay lists issued by the system accent resource path. RecyclerView may reuse
    // the same ImageView for a cellular (green) or unselected item on the next bind.
    private val issuedLists = Collections.synchronizedMap(WeakHashMap<ColorStateList, TrackedColorStateList>())
    private val imageLists = Collections.synchronizedMap(WeakHashMap<ImageView, TrackedColorStateList>())
    private val trackedTints = Collections.synchronizedMap(WeakHashMap<Drawable, TrackedColor>())
    private val trackedTintLists = Collections.synchronizedMap(WeakHashMap<Drawable, TrackedColorStateList>())
    private val trackedGradientColors = Collections.synchronizedMap(WeakHashMap<GradientDrawable, TrackedColor>())
    private val trackedGradientLists = Collections.synchronizedMap(WeakHashMap<GradientDrawable, TrackedColorStateList>())
    private val trackedColorDrawables = Collections.synchronizedMap(WeakHashMap<ColorDrawable, TrackedColor>())
    private val trackedBlends = Collections.synchronizedMap(WeakHashMap<View, TrackedBlend>())
    private val performanceBatteryDrawableIds = Collections.synchronizedMap(WeakHashMap<Resources, IntArray>())
    private val performanceBatteryDrawables = Collections.synchronizedMap(WeakHashMap<Drawable, Boolean>())
    private val trackedBatteryViews = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    private const val PERFORMANCE_BATTERY_BLUE = 0xFF3482FF.toInt()
    internal val performanceBatteryDrawableNames = listOf(
        "battery_meter_progress_performance",
        "hollow_battery_meter_progress_performance",
    )
    private val batteryViewClasses = setOf(
        "com.android.systemui.statusbar.views.MiuiHollowBatteryMeterIconView",
        "com.android.systemui.statusbar.views.MiuiBatteryMeterIconView",
        "com.android.systemui.statusbar.views.BatteryIndicator",
    )

    internal fun isPerformanceBatteryViewClass(name: String): Boolean = name in batteryViewClasses

    internal fun performanceBatteryAccentColor(accent: SystemAccent): Int? =
        if (accent == SystemAccent.BLUE) null
        else SystemAccentPalette.recolorAccentBlue(PERFORMANCE_BATTERY_BLUE, accent, darkVariant = false)

    private val inSyntheticUpdate = ThreadLocal<Boolean>()
    private val syncScheduled = AtomicBoolean(false)
    @Volatile private var liveAccent: SystemAccent? = null
    private var accentListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var lastSyncedAccent: SystemAccent = SystemAccent.BLUE

    private val cslStateSpecsField: Field? by lazy {
        runCatching { ColorStateList::class.java.getDeclaredField("mStateSpecs").apply { isAccessible = true } }.getOrNull()
    }
    private val cslColorsField: Field? by lazy {
        runCatching { ColorStateList::class.java.getDeclaredField("mColors").apply { isAccessible = true } }.getOrNull()
    }

    fun install(api: XposedInterface, isSystemUi: Boolean = false) {
        lastSyncedAccent = currentAccent()
        HookRegistry.install("SystemAccentGlassBlend", required = false) {
            runCatching {
                val setBlend = View::class.java.getMethod("setMiBackgroundBlendColors", ArrayList::class.java)
                HookRegistry.intercept(api, setBlend) { chain ->
                    if (inSyntheticUpdate.get() == true) return@intercept chain.proceed()
                    val view = chain.thisObject as? View
                    if (isSystemUi && view?.javaClass?.name?.startsWith("com.miui.clock.") == true) {
                        return@intercept chain.proceed()
                    }
                    val raw = chain.getArg(0) as? ArrayList<*>
                    val accent = currentAccent()
                    if (isSystemUi) maybeScheduleSync(accent)
                    if (raw != null && raw.isNotEmpty()) {
                        val dark = isNight(view)
                        var hasAccent = false
                        val origPoints = ArrayList<Point>(raw.size)
                        val remapped = ArrayList<Any?>(raw.size)
                        for (item in raw) {
                            if (item is Point) {
                                val origBlue = resolveOriginalBlue(item.x)
                                if (origBlue != null) {
                                    hasAccent = true
                                    origPoints.add(Point(origBlue, item.y))
                                    val target = targetColor(origBlue, accent, dark)
                                    remapped.add(Point(target, item.y))
                                } else {
                                    origPoints.add(Point(item.x, item.y))
                                    remapped.add(item)
                                }
                            } else {
                                remapped.add(item)
                            }
                        }
                        if (hasAccent) {
                            if (isSystemUi && view != null) {
                                trackedBlends[view] = TrackedBlend(origPoints, dark)
                            }
                            return@intercept chain.proceed(arrayOf<Any?>(remapped))
                        } else if (isSystemUi && view != null) {
                            trackedBlends.remove(view)
                        }
                    }
                    chain.proceed()
                }
            }
            runCatching {
                val addBlend = View::class.java.getMethod(
                    "addMiBackgroundBlendColor",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                HookRegistry.intercept(api, addBlend) { chain ->
                    if (inSyntheticUpdate.get() == true) return@intercept chain.proceed()
                    val accent = currentAccent()
                    if (isSystemUi) maybeScheduleSync(accent)
                    val color = chain.getArg(0) as? Int
                    val mode = chain.getArg(1) as? Int
                    if (color != null && mode != null) {
                        val origBlue = resolveOriginalBlue(color)
                        if (origBlue != null) {
                            val dark = isNight(chain.thisObject as? View)
                            val remapped = targetColor(origBlue, accent, dark)
                            return@intercept chain.proceed(arrayOf<Any?>(remapped, mode))
                        }
                    }
                    chain.proceed()
                }
            }
        }

        if (!isSystemUi) return
        ConfigManager.hookPreferences()?.let { prefs ->
            fun update() {
                liveAccent = if (prefs.getBoolean(ConfigManager.KEY_ENABLED, true)) {
                    SystemAccent.fromStored(prefs.getString(ConfigManager.KEY_SYSTEM_ACCENT, null))
                } else SystemAccent.BLUE
                maybeScheduleSync(currentAccent())
            }
            accentListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == ConfigManager.KEY_SYSTEM_ACCENT || key == ConfigManager.KEY_ENABLED) {
                    update()
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(accentListener)
            update()
        }

        HookRegistry.install("SystemAccentLiveUi", required = false) {
            installMonetNeutralTextHook(api)
            installResourceColorHooks(api)
            installPerformanceBatteryDrawableHook(api)
            installDrawableTintHooks(api)
            installDrawableFillHooks(api)
            installVisibilitySyncHook(api)
        }
    }

    /**
     * Neutralizes Monet's heavily tinted `on_surface` / light-neutral text tokens inside
     * `com.android.systemui`'s own `FabricatedOverlay` builder (`com.android.systemui:dynamic`
     * and `com.android.systemui:neutral`) so Notification Shade text stays pure neutral
     * white/gray while Google / Material You apps retain vibrant accent tokens.
     */
    private fun installMonetNeutralTextHook(api: XposedInterface) {
        val neutralMonetTokens = mapOf(
            "system_on_surface_dark" to 0xFFE8E8E8.toInt(),
            "system_on_surface_variant_dark" to 0xFFB8B8B8.toInt(),
            "system_on_background_dark" to 0xFFE8E8E8.toInt(),
            "system_on_surface_light" to 0xFF1C1C1C.toInt(),
            "system_on_surface_variant_light" to 0xFF5F5F5F.toInt(),
            "system_on_background_light" to 0xFF1C1C1C.toInt(),
            "system_neutral1_10_dark" to 0xFFFCFCFC.toInt(),
            "system_neutral1_10_light" to 0xFFFCFCFC.toInt(),
            "system_neutral1_50_dark" to 0xFFF2F2F2.toInt(),
            "system_neutral1_50_light" to 0xFFF2F2F2.toInt(),
            "system_neutral1_100_dark" to 0xFFE6E6E6.toInt(),
            "system_neutral1_100_light" to 0xFFE6E6E6.toInt(),
            "system_neutral1_200_dark" to 0xFFCCCCCC.toInt(),
            "system_neutral1_200_light" to 0xFFCCCCCC.toInt(),
            "system_neutral2_100_dark" to 0xFFE2E2E2.toInt(),
            "system_neutral2_100_light" to 0xFFE2E2E2.toInt(),
            "system_neutral2_200_dark" to 0xFFC6C6C6.toInt(),
            "system_neutral2_200_light" to 0xFFC6C6C6.toInt(),
        )
        val targetClasses = listOfNotNull(
            runCatching { Class.forName("android.content.om.FabricatedOverlay\$Builder") }.getOrNull(),
            runCatching { Class.forName("android.content.om.FabricatedOverlay") }.getOrNull(),
        )
        for (cls in targetClasses) {
            for (method in cls.declaredMethods) {
                if (method.name != "setResourceValue") continue
                val params = method.parameterTypes
                if (params.size !in 3..4) continue
                if (params[0] != String::class.java ||
                    params[1] != Int::class.javaPrimitiveType ||
                    params[2] != Int::class.javaPrimitiveType) continue
                runCatching {
                    HookRegistry.intercept(api, method) { chain ->
                        if (currentAccent() != SystemAccent.BLUE) {
                            val resName = chain.getArg(0) as? String
                            val key = resName?.substringAfterLast('/')
                            val neutral = if (key != null) neutralMonetTokens[key] else null
                            if (neutral != null) {
                                val args = Array<Any?>(params.size) { i ->
                                    if (i == 2) neutral else chain.getArg(i)
                                }
                                return@intercept chain.proceed(args)
                            }
                        }
                        chain.proceed()
                    }
                }
            }
        }
    }

    private fun installResourceColorHooks(api: XposedInterface) {
        // Resolve Android framework neutral-surface / notification text IDs once so SystemUI's
        // notification shade never picks up Monet's heavily tinted on_surface colors.
        val sysRes = Resources.getSystem()
        val neutralOverrides = HashMap<Int, Int>(12).apply {
            fun add(name: String, argb: Int) {
                val id = sysRes.getIdentifier(name, "color", "android")
                if (id != 0) put(id, argb)
            }
            add("system_on_surface_dark", 0xFFE8E8E8.toInt())
            add("system_on_surface_variant_dark", 0xFFB8B8B8.toInt())
            add("system_on_background_dark", 0xFFE8E8E8.toInt())
            add("system_on_surface_light", 0xFF1C1C1C.toInt())
            add("system_on_surface_variant_light", 0xFF5F5F5F.toInt())
            add("system_on_background_light", 0xFF1C1C1C.toInt())
            add("notification_primary_text_color_dark", 0xFFE8E8E8.toInt())
            add("notification_secondary_text_color_dark", 0xFFE8E8E8.toInt())
            add("notification_primary_text_color_light", 0xFF1C1C1C.toInt())
            add("notification_secondary_text_color_light", 0xCC1C1C1C.toInt())
        }
        val notifPrimaryCurrentId = sysRes.getIdentifier("notification_primary_text_color_current", "color", "android")
        val notifSecondaryCurrentId = sysRes.getIdentifier("notification_secondary_text_color_current", "color", "android")

        fun remapSystemUiColor(res: Resources?, id: Int, origColor: Int): Int {
            val accent = currentAccent()
            maybeScheduleSync(accent)
            if (accent == SystemAccent.BLUE) return origColor
            neutralOverrides[id]?.let { return it }
            if (id != 0 && (id == notifPrimaryCurrentId || id == notifSecondaryCurrentId)) {
                val dark = ((res?.configuration?.uiMode ?: 0) and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
                return when {
                    dark -> 0xFFE8E8E8.toInt()
                    id == notifSecondaryCurrentId -> 0xCC1C1C1C.toInt()
                    else -> 0xFF1C1C1C.toInt()
                }
            }
            if (!SystemAccentPalette.isHyperOsAccentBlue(origColor, "")) return origColor
            if (res == null) return origColor
            val name = runCatching { res.getResourceEntryName(id) }.getOrDefault("")
            if (!SystemAccentPalette.isHyperOsAccentBlue(origColor, name)) return origColor
            val dark = ((res.configuration?.uiMode ?: 0) and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            return targetColor(origColor, accent, dark)
        }

        val getColor2 = Resources::class.java.getDeclaredMethod(
            "getColor",
            Int::class.javaPrimitiveType,
            Resources.Theme::class.java,
        )
        HookRegistry.intercept(api, getColor2) { chain ->
            val result = chain.proceed()
            val color = result as? Int ?: return@intercept result
            val id = chain.getArg(0) as? Int ?: return@intercept result
            remapSystemUiColor(chain.thisObject as? Resources, id, color)
        }

        runCatching {
            val getColor1 = Resources::class.java.getDeclaredMethod("getColor", Int::class.javaPrimitiveType)
            HookRegistry.intercept(api, getColor1) { chain ->
                val result = chain.proceed()
                val color = result as? Int ?: return@intercept result
                val id = chain.getArg(0) as? Int ?: return@intercept result
                remapSystemUiColor(chain.thisObject as? Resources, id, color)
            }
        }

        installStateColors(api)
    }

    private fun installStateColors(api: XposedInterface) {
        fun isAccentToken(name: String) = !name.startsWith("system_accent") && (name.startsWith("control_center_detail_item_") ||
            name.contains("colorAccent", ignoreCase = true) ||
            name.contains("color_primary") || name.contains("colorPrimary") || name.contains("_accent"))

        fun mapList(res: Resources, id: Int, list: ColorStateList): ColorStateList {
            if (id == 0 || (!list.isStateful && !SystemAccentPalette.isHyperOsAccentBlue(list.defaultColor, ""))) return list
            if (issuedLists.containsKey(list)) return list
            val name = runCatching { res.getResourceEntryName(id) }.getOrNull() ?: return list
            if (!isAccentToken(name)) return list
            val dark = res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            val tracked = extractAccentColorStateList(list, dark)
                ?: if (name == "control_center_detail_item_icon1_tint") {
                    // HyperOS selector fallback when private ColorStateList fields are hidden.
                    val selected = intArrayOf(android.R.attr.state_selected)
                    val color = list.getColorForState(selected, list.defaultColor)
                    if (!SystemAccentPalette.isHyperOsAccentBlue(color, name)) return list
                    TrackedColorStateList(arrayOf(selected, intArrayOf()), intArrayOf(color, list.defaultColor), dark)
                } else return list
            if (tracked.originalColors.none { SystemAccentPalette.isHyperOsAccentBlue(it, name) }) return list
            return buildRemappedColorStateList(tracked, currentAccent()).also { issuedLists[it] = tracked }
        }

        // Context delegates to the themed Resources overload. TypedArray may instead
        // return an inline value, bypassing Resources.getColor entirely.
        val intType = Int::class.javaPrimitiveType!!
        val themed = Resources::class.java.getDeclaredMethod("getColorStateList", intType, Resources.Theme::class.java)
        HookRegistry.intercept(api, themed) { chain ->
            val list = chain.proceed() as? ColorStateList ?: return@intercept null
            mapList(chain.thisObject as Resources, chain.getArg(0) as Int, list)
        }
        HookRegistry.intercept(api, TypedArray::class.java.getDeclaredMethod("getColorStateList", intType)) { chain ->
            val list = chain.proceed() as? ColorStateList ?: return@intercept null
            val array = chain.thisObject as TypedArray
            mapList(array.resources, array.getResourceId(chain.getArg(0) as Int, 0), list)
        }
        HookRegistry.intercept(api, TypedArray::class.java.getDeclaredMethod("getColor", intType, intType)) { chain ->
            val color = chain.proceed() as Int
            if (!SystemAccentPalette.isHyperOsAccentBlue(color, "")) return@intercept color
            val array = chain.thisObject as TypedArray
            val id = array.getResourceId(chain.getArg(0) as Int, 0)
            val res = array.resources
            if (id == 0) return@intercept color
            val name = runCatching { res.getResourceEntryName(id) }.getOrNull() ?: return@intercept color
            if (!isAccentToken(name) || !SystemAccentPalette.isHyperOsAccentBlue(color, name)) return@intercept color
            targetColor(color, currentAccent(), res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        }
        val resolve = Resources.Theme::class.java.getDeclaredMethod(
            "resolveAttribute", intType, TypedValue::class.java, Boolean::class.javaPrimitiveType)
        HookRegistry.intercept(api, resolve) { chain ->
            val result = chain.proceed()
            val out = chain.getArg(1) as TypedValue
            if (result == true && chain.getArg(0) == android.R.attr.colorAccent &&
                out.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT &&
                SystemAccentPalette.isHyperOsAccentBlue(out.data, "")) {
                val res = (chain.thisObject as Resources.Theme).resources
                out.data = targetColor(out.data, currentAccent(), res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
            }
            result
        }
        HookRegistry.intercept(api, ImageView::class.java.getDeclaredMethod("setImageTintList", ColorStateList::class.java)) { chain ->
            if (inSyntheticUpdate.get() == true) return@intercept chain.proceed()
            val view = chain.thisObject as ImageView
            val tracked = (chain.getArg(0) as? ColorStateList)?.let { issuedLists[it] }
            if (tracked == null) imageLists.remove(view) else imageLists[view] = tracked
            chain.proceed()
        }
    }

    private fun installPerformanceBatteryDrawableHook(api: XposedInterface) {
        runCatching {
            val getDrawable = Resources::class.java.getDeclaredMethod(
                "getDrawable",
                Int::class.javaPrimitiveType,
                Resources.Theme::class.java,
            )
            HookRegistry.intercept(api, getDrawable) { chain ->
                val drawable = chain.proceed() as? Drawable ?: return@intercept null
                val id = chain.getArg(0) as? Int ?: return@intercept drawable
                val res = chain.thisObject as? Resources ?: return@intercept drawable
                if (id != 0 && isPerformanceBatteryDrawableId(res, id)) {
                    val accent = currentAccent()
                    maybeScheduleSync(accent)
                    val target = drawable.mutate()
                    performanceBatteryDrawables[target] = true
                    applyPerformanceBatteryTint(target, accent)
                    return@intercept target
                }
                drawable
            }
        }
    }

    private fun isPerformanceBatteryDrawableId(res: Resources, id: Int): Boolean {
        val ids = performanceBatteryDrawableIds[res] ?: IntArray(performanceBatteryDrawableNames.size) { i ->
            runCatching {
                res.getIdentifier(performanceBatteryDrawableNames[i], "drawable", "com.android.systemui")
            }.getOrDefault(0)
        }.also { performanceBatteryDrawableIds[res] = it }
        for (candidate in ids) {
            if (candidate != 0 && candidate == id) return true
        }
        return false
    }

    private fun applyPerformanceBatteryTint(drawable: Drawable, accent: SystemAccent) {
        val color = performanceBatteryAccentColor(accent)
        val prev = inSyntheticUpdate.get()
        inSyntheticUpdate.set(true)
        try {
            drawable.setTintList(color?.let(ColorStateList::valueOf))
        } finally {
            inSyntheticUpdate.set(prev)
        }
    }

    private fun installDrawableTintHooks(api: XposedInterface) {
        val setTint = Drawable::class.java.getDeclaredMethod("setTint", Int::class.javaPrimitiveType)
        HookRegistry.intercept(api, setTint) { chain ->
            if (inSyntheticUpdate.get() == true) return@intercept chain.proceed()
            val drawable = chain.thisObject as? Drawable ?: return@intercept chain.proceed()
            val color = chain.getArg(0) as? Int ?: return@intercept chain.proceed()
            val accent = currentAccent()
            maybeScheduleSync(accent)
            val origBlue = resolveOriginalBlue(color)
            if (origBlue != null) {
                trackedTints[drawable] = TrackedColor(origBlue, dark = false)
                trackedTintLists.remove(drawable)
                val target = targetColor(origBlue, accent, dark = false)
                if (target != color) return@intercept chain.proceed(arrayOf<Any?>(target))
            } else {
                trackedTints.remove(drawable)
            }
            chain.proceed()
        }

        val setTintList = Drawable::class.java.getDeclaredMethod("setTintList", ColorStateList::class.java)
        val tintListMethods = listOfNotNull(
            setTintList,
            runCatching {
                VectorDrawable::class.java.getDeclaredMethod("setTintList", ColorStateList::class.java)
            }.getOrNull(),
        )
        for (method in tintListMethods) {
            HookRegistry.intercept(api, method) { chain ->
                if (inSyntheticUpdate.get() == true) return@intercept chain.proceed()
                val drawable = chain.thisObject as? Drawable ?: return@intercept chain.proceed()
                val csl = chain.getArg(0) as? ColorStateList
                val accent = currentAccent()
                maybeScheduleSync(accent)
                if (csl == null) {
                    trackedTintLists.remove(drawable)
                    if (drawable in performanceBatteryDrawables) {
                        val accentColor = performanceBatteryAccentColor(accent)
                        if (accentColor != null) {
                            return@intercept chain.proceed(arrayOf<Any?>(ColorStateList.valueOf(accentColor)))
                        }
                    }
                    return@intercept chain.proceed()
                }
                val parsed = extractAccentColorStateList(csl, dark = false)
                if (parsed != null) {
                    trackedTintLists[drawable] = parsed
                    trackedTints.remove(drawable)
                    val remapped = buildRemappedColorStateList(parsed, accent)
                    return@intercept chain.proceed(arrayOf<Any?>(remapped))
                } else {
                    trackedTintLists.remove(drawable)
                }
                chain.proceed()
            }
        }
    }

    private fun installDrawableFillHooks(api: XposedInterface) {
        runCatching {
            val gdSetColor = GradientDrawable::class.java.getDeclaredMethod("setColor", Int::class.javaPrimitiveType)
            HookRegistry.intercept(api, gdSetColor) { chain ->
                if (inSyntheticUpdate.get() == true) return@intercept chain.proceed()
                val drawable = chain.thisObject as? GradientDrawable ?: return@intercept chain.proceed()
                val color = chain.getArg(0) as? Int ?: return@intercept chain.proceed()
                val accent = currentAccent()
                maybeScheduleSync(accent)
                val origBlue = resolveOriginalBlue(color)
                if (origBlue != null) {
                    trackedGradientColors[drawable] = TrackedColor(origBlue, dark = false)
                    trackedGradientLists.remove(drawable)
                    val target = targetColor(origBlue, accent, dark = false)
                    if (target != color) return@intercept chain.proceed(arrayOf<Any?>(target))
                } else {
                    trackedGradientColors.remove(drawable)
                }
                chain.proceed()
            }
        }
        runCatching {
            val gdSetColorList = GradientDrawable::class.java.getDeclaredMethod("setColor", ColorStateList::class.java)
            HookRegistry.intercept(api, gdSetColorList) { chain ->
                if (inSyntheticUpdate.get() == true) return@intercept chain.proceed()
                val drawable = chain.thisObject as? GradientDrawable ?: return@intercept chain.proceed()
                val csl = chain.getArg(0) as? ColorStateList
                val accent = currentAccent()
                maybeScheduleSync(accent)
                if (csl == null) {
                    trackedGradientLists.remove(drawable)
                    return@intercept chain.proceed()
                }
                val parsed = extractAccentColorStateList(csl, dark = false)
                if (parsed != null) {
                    trackedGradientLists[drawable] = parsed
                    trackedGradientColors.remove(drawable)
                    val remapped = buildRemappedColorStateList(parsed, accent)
                    return@intercept chain.proceed(arrayOf<Any?>(remapped))
                } else {
                    trackedGradientLists.remove(drawable)
                }
                chain.proceed()
            }
        }
        runCatching {
            val cdSetColor = ColorDrawable::class.java.getDeclaredMethod("setColor", Int::class.javaPrimitiveType)
            HookRegistry.intercept(api, cdSetColor) { chain ->
                if (inSyntheticUpdate.get() == true) return@intercept chain.proceed()
                val drawable = chain.thisObject as? ColorDrawable ?: return@intercept chain.proceed()
                val color = chain.getArg(0) as? Int ?: return@intercept chain.proceed()
                val accent = currentAccent()
                maybeScheduleSync(accent)
                val origBlue = resolveOriginalBlue(color)
                if (origBlue != null) {
                    trackedColorDrawables[drawable] = TrackedColor(origBlue, dark = false)
                    val target = targetColor(origBlue, accent, dark = false)
                    if (target != color) return@intercept chain.proceed(arrayOf<Any?>(target))
                } else {
                    trackedColorDrawables.remove(drawable)
                }
                chain.proceed()
            }
        }
    }

    private fun installVisibilitySyncHook(api: XposedInterface) {
        runCatching {
            val onVis = View::class.java.getDeclaredMethod("onVisibilityAggregated", Boolean::class.javaPrimitiveType)
            HookRegistry.intercept(api, onVis) { chain ->
                val view = chain.thisObject as? View
                if (view != null && isPerformanceBatteryViewClass(view.javaClass.name)) {
                    trackedBatteryViews[view] = true
                }
                val visible = chain.getArg(0) as? Boolean ?: false
                if (visible) maybeScheduleSync(currentAccent())
                chain.proceed()
            }
        }
    }

    /** Re-applies all tracked live SystemUI / Control Center accents on the main thread when the user switches colors. */
    private fun maybeScheduleSync(accent: SystemAccent) {
        if (accent === lastSyncedAccent) return
        if (!syncScheduled.compareAndSet(false, true)) return
        Handler(Looper.getMainLooper()).post {
            syncScheduled.set(false)
            val latest = currentAccent()
            if (latest === lastSyncedAccent) return@post
            lastSyncedAccent = latest
            val start = android.os.SystemClock.uptimeMillis()
            applyTrackedAccent(latest)
            android.util.Log.i("SukaAccent", "live accent=${latest.name} elapsedMs=${android.os.SystemClock.uptimeMillis() - start}")
        }
    }

    private fun applyTrackedAccent(accent: SystemAccent) {
        inSyntheticUpdate.set(true)
        try {
            val images = synchronized(imageLists) { imageLists.entries.map { it.key to it.value } }
            for ((view, tracked) in images) {
                if (imageLists[view] !== tracked) continue
                runCatching {
                    view.imageTintList = buildRemappedColorStateList(tracked, accent).also { issuedLists[it] = tracked }
                }
            }
            val tints = synchronized(trackedTints) { trackedTints.entries.map { it.key to it.value } }
            for ((drawable, tracked) in tints) {
                runCatching {
                    drawable.setTint(targetColor(tracked.originalBlue, accent, tracked.dark))
                    drawable.invalidateSelf()
                }
            }
            val tintLists = synchronized(trackedTintLists) { trackedTintLists.entries.map { it.key to it.value } }
            for ((drawable, tracked) in tintLists) {
                runCatching {
                    drawable.setTintList(buildRemappedColorStateList(tracked, accent))
                    drawable.invalidateSelf()
                }
            }
            val gradients = synchronized(trackedGradientColors) { trackedGradientColors.entries.map { it.key to it.value } }
            for ((drawable, tracked) in gradients) {
                runCatching {
                    drawable.setColor(targetColor(tracked.originalBlue, accent, tracked.dark))
                    drawable.invalidateSelf()
                }
            }
            val gradientLists = synchronized(trackedGradientLists) { trackedGradientLists.entries.map { it.key to it.value } }
            for ((drawable, tracked) in gradientLists) {
                runCatching {
                    drawable.setColor(buildRemappedColorStateList(tracked, accent))
                    drawable.invalidateSelf()
                }
            }
            val colorDrawables = synchronized(trackedColorDrawables) { trackedColorDrawables.entries.map { it.key to it.value } }
            for ((drawable, tracked) in colorDrawables) {
                runCatching {
                    drawable.color = targetColor(tracked.originalBlue, accent, tracked.dark)
                    drawable.invalidateSelf()
                }
            }
            val blends = synchronized(trackedBlends) { trackedBlends.entries.map { it.key to it.value } }
            if (blends.isNotEmpty()) {
                val setBlend = runCatching {
                    View::class.java.getMethod("setMiBackgroundBlendColors", ArrayList::class.java)
                }.getOrNull()
                if (setBlend != null) {
                    for ((view, tracked) in blends) {
                        runCatching {
                            val remapped = ArrayList<Point>(tracked.originalPoints.size)
                            for (pt in tracked.originalPoints) {
                                val mapped = if (SystemAccentPalette.isHyperOsAccentBlue(pt.x, "")) {
                                    targetColor(pt.x, accent, tracked.dark)
                                } else pt.x
                                remapped.add(Point(mapped, pt.y))
                            }
                            setBlend.invoke(view, remapped)
                            view.invalidate()
                        }
                    }
                }
            }
            val perfDrawables = synchronized(performanceBatteryDrawables) { performanceBatteryDrawables.keys.toList() }
            for (drawable in perfDrawables) {
                runCatching {
                    val color = performanceBatteryAccentColor(accent)
                    drawable.setTintList(color?.let(ColorStateList::valueOf))
                    drawable.invalidateSelf()
                }
            }
        } finally {
            inSyntheticUpdate.set(false)
        }
        refreshTrackedBatteryViews()
    }

    private fun refreshTrackedBatteryViews() {
        val views = synchronized(trackedBatteryViews) { trackedBatteryViews.keys.toList() }
        for (view in views) {
            runCatching {
                val updater = view.javaClass.declaredMethods.firstOrNull {
                    (it.name == "updateResources" || it.name.startsWith("updateResources\$")) && it.parameterCount == 0
                }
                updater?.apply { isAccessible = true }?.invoke(view)
                view.invalidate()
            }
        }
    }

    private fun resolveOriginalBlue(color: Int): Int? {
        if (SystemAccentPalette.isHyperOsAccentBlue(color, "")) return color
        return emittedToOriginalBlue[color]
    }

    private fun targetColor(originalBlue: Int, accent: SystemAccent, dark: Boolean): Int {
        if (accent == SystemAccent.BLUE) return originalBlue
        val mapped = SystemAccentPalette.recolorAccentBlue(originalBlue, accent, dark)
        if (mapped != originalBlue && !SystemAccentPalette.isHyperOsAccentBlue(mapped, "")) {
            emittedToOriginalBlue[mapped] = originalBlue
        }
        return mapped
    }

    private fun extractAccentColorStateList(csl: ColorStateList, dark: Boolean): TrackedColorStateList? {
        val specs = runCatching { cslStateSpecsField?.get(csl) as? Array<IntArray> }.getOrNull()
        val colors = runCatching { cslColorsField?.get(csl) as? IntArray }.getOrNull()
        if (specs != null && colors != null && specs.size == colors.size && colors.isNotEmpty()) {
            var hasAccent = false
            val orig = IntArray(colors.size)
            for (i in colors.indices) {
                val resolved = resolveOriginalBlue(colors[i])
                if (resolved != null) {
                    orig[i] = resolved
                    hasAccent = true
                } else {
                    orig[i] = colors[i]
                }
            }
            return if (hasAccent) TrackedColorStateList(specs, orig, dark) else null
        }
        if (csl.isStateful) return null // Never collapse a selector to its default color.
        val def = csl.defaultColor
        val resolved = resolveOriginalBlue(def) ?: return null
        return TrackedColorStateList(arrayOf(IntArray(0)), intArrayOf(resolved), dark)
    }

    private fun buildRemappedColorStateList(tracked: TrackedColorStateList, accent: SystemAccent): ColorStateList {
        val out = IntArray(tracked.originalColors.size) { i ->
            val orig = tracked.originalColors[i]
            if (SystemAccentPalette.isHyperOsAccentBlue(orig, "")) targetColor(orig, accent, tracked.dark) else orig
        }
        return ColorStateList(tracked.stateSpecs, out)
    }

    private fun currentAccent(): SystemAccent = liveAccent ?: runCatching {
        if (!ConfigManager.isEnabled()) SystemAccent.BLUE else ConfigManager.systemAccentForHooks()
    }.getOrDefault(SystemAccent.BLUE)

    private fun isNight(view: View?): Boolean {
        val uiMode = view?.resources?.configuration?.uiMode ?: return false
        return (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }
}
