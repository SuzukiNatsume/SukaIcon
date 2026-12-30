package io.github.suzukinatsume.monoiconglass.config

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Runtime configuration bridge between the settings UI and the hook runtime.
 */
object ConfigManager {

    private const val TAG = "MonoIcon.Config"
    private const val PREFS_NAME = "monoicon_config"
    internal const val KEY_ENABLED = "enabled"
    internal const val KEY_GLASS = "glass_mode"
    internal const val KEY_NEURAL_RENDERER = "experimental_neural_renderer"
    internal const val KEY_REMOVE_BOTTOM_BANNER = "remove_bottom_banner"
    internal const val KEY_SHADE_BLUR = "shade_blur_percent"
    internal const val KEY_NOTIFICATION_TINT = "notification_glass_preset_tint"
    internal const val KEY_CONTROL_CENTER_BLUR = "control_center_blur_percent"
    internal const val KEY_CONTROL_CENTER_TINT = "control_center_glass_preset_tint"
    internal const val KEY_NOTIFICATION_LOCKSCREEN_BACKDROP = "notification_lockscreen_backdrop"
    internal const val KEY_ISLAND_TRANSPARENCY = "dynamic_island_transparency"
    internal const val KEY_ISLAND_CLARITY = "dynamic_island_clarity"
    internal const val KEY_REFRACT_LAB_PREFIX = "refract_lab_"
    internal const val KEY_REFRACT_LAB_ENABLED = "refract_lab_enabled"
    internal const val KEY_REFRACT_LAB_PROFILE = "refract_lab_profile"
    internal const val KEY_SYSTEM_ACCENT = "system_accent"
    internal const val KEY_APP_ACCENT = "synced_app_accent"
    internal const val KEY_ICON_TINT_HUE = "icon_tint_hue"
    internal const val KEY_ICON_TINT_STRENGTH = "icon_tint_strength"
    private const val KEY_LANGUAGE = "ui_language"
    private const val KEY_FORCE_ICON_SYNC = "force_icon_sync"
    private const val KEY_PENDING_REMOTE = "pending_remote_keys"

    private val uiKeys = setOf(
        KEY_ENABLED, KEY_GLASS, KEY_NEURAL_RENDERER, KEY_REMOVE_BOTTOM_BANNER, KEY_SYSTEM_ACCENT, KEY_APP_ACCENT,
        KEY_ICON_TINT_HUE, KEY_ICON_TINT_STRENGTH,
        KEY_NOTIFICATION_TINT, KEY_SHADE_BLUR,
        KEY_CONTROL_CENTER_TINT, KEY_CONTROL_CENTER_BLUR, KEY_NOTIFICATION_LOCKSCREEN_BACKDROP,
        KEY_ISLAND_TRANSPARENCY, KEY_ISLAND_CLARITY,
        KEY_LANGUAGE, KEY_FORCE_ICON_SYNC,
    ) + GlassRefractionLab.allPrefKeys

    private const val LANGUAGE_SYSTEM = "system"
    private const val REFRESH_INTERVAL_MS = 1_000L

    // ── UI process side (module's own process) ────────────────────────

    private val mutableServiceState = MutableStateFlow<XposedService?>(null)
    private val mutableSystemAccent = MutableStateFlow(SystemAccent.BLUE)
    val systemAccent: StateFlow<SystemAccent> = mutableSystemAccent.asStateFlow()

    val serviceState: StateFlow<XposedService?> = mutableServiceState.asStateFlow()

    private val remoteService: XposedService? get() = mutableServiceState.value
    @Volatile
    private var fallbackPrefs: SharedPreferences? = null
    @Volatile
    private var uiRemotePrefs: SharedPreferences? = null
    private val uiPrefsLock = Any()
    private val configListeners = CopyOnWriteArraySet<(String?) -> Unit>()

    /** App-process changes; null means the framework preference source changed. */
    fun addOnConfigChangedListener(listener: (String?) -> Unit) {
        configListeners.add(listener)
    }

    fun removeOnConfigChangedListener(listener: (String?) -> Unit) {
        configListeners.remove(listener)
    }

    private fun notifyConfigChanged(key: String?) {
        if (key == null || key == KEY_SYSTEM_ACCENT) {
            mutableSystemAccent.value = systemAccentFromUi()
        }
        configListeners.forEach { listener ->
            runCatching { listener(key) }
                .onFailure { android.util.Log.w(TAG, "config listener failed: ${it.message}") }
        }
    }

    private val uiInitDone = AtomicBoolean(false)
    private val uiInitRegistrations = AtomicInteger(0)

    fun init(context: Context) {
        if (!uiInitDone.compareAndSet(false, true)) return
        try {
            fallbackPrefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            mutableSystemAccent.value = systemAccentFromUi()
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    synchronized(uiPrefsLock) {
                        uiRemotePrefs = try {
                            service.getRemotePreferences(PREFS_NAME).also(::reconcileUiPreferences)
                        } catch (t: Throwable) {
                            android.util.Log.w(TAG, "preference sync failed: ${t.message}")
                            null
                        }
                        mutableServiceState.value = service
                    }
                    runCatching {
                        val obsolete = service.scope.toSet() -
                            io.github.suzukinatsume.monoiconglass.hook.SettingsTargets.recommended - "android"
                        if (obsolete.isNotEmpty()) service.removeScope(obsolete.toList())
                    }.onFailure { android.util.Log.w(TAG, "Unable to prune outdated scopes", it) }
                    notifyConfigChanged(null)
                    android.util.Log.i(TAG, "XposedService bound")
                }

                override fun onServiceDied(service: XposedService) {
                    val changed = synchronized(uiPrefsLock) {
                        mutableServiceState.compareAndSet(service, null).also {
                            if (it) uiRemotePrefs = null
                        }
                    }
                    if (changed) {
                        notifyConfigChanged(null)
                        android.util.Log.i(TAG, "XposedService died")
                    }
                }
            })
            uiInitRegistrations.incrementAndGet()
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "init failed: ${t.message}")
        }
    }

    internal fun uiInitRegistrationCount(): Int = uiInitRegistrations.get()

    fun xposedService(): XposedService? = remoteService

    private fun uiRemotePreferences(): SharedPreferences? =
        uiRemotePrefs ?: remoteService?.getRemotePreferences(PREFS_NAME)

    private fun pendingRemoteKeys(): Set<String> =
        fallbackPrefs?.getStringSet(KEY_PENDING_REMOTE, emptySet()).orEmpty()

    private fun readUiBoolean(key: String, default: Boolean): Boolean = synchronized(uiPrefsLock) {
        val local = fallbackPrefs?.getBoolean(key, default) ?: default
        if (key in pendingRemoteKeys()) return@synchronized local
        try {
            uiRemotePreferences()?.getBoolean(key, local) ?: local
        } catch (_: Throwable) {
            local
        }
    }

    private fun readUiString(key: String, default: String): String = synchronized(uiPrefsLock) {
        val local = fallbackPrefs?.getString(key, default) ?: default
        if (key in pendingRemoteKeys()) return@synchronized local
        try {
            uiRemotePreferences()?.getString(key, local) ?: local
        } catch (_: Throwable) {
            local
        }
    }

    private fun readUiInt(key: String, default: Int): Int = synchronized(uiPrefsLock) {
        val local = runCatching { fallbackPrefs?.getInt(key, default) }.getOrNull() ?: default
        if (key in pendingRemoteKeys()) return@synchronized local
        runCatching { uiRemotePreferences()?.getInt(key, local) }.getOrNull() ?: local
    }

    private fun writeUiPreference(key: String, value: Any) {
        synchronized(uiPrefsLock) {
            val local = fallbackPrefs
            try {
                if (local != null) {
                    val pending = pendingRemoteKeys()
                    local.edit().putValue(key, value).putStringSet(KEY_PENDING_REMOTE, pending + key).apply()
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "local setting write failed for $key: ${t.message}")
            }
            try {
                uiRemotePreferences()?.let { remote ->
                    remote.edit().putValue(key, value).apply()
                    local?.edit()?.putStringSet(KEY_PENDING_REMOTE, pendingRemoteKeys() - key)?.apply()
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "remote setting write failed for $key: ${t.message}")
            }
        }
        notifyConfigChanged(key)
    }

    /** Preserve offline edits; otherwise the established framework store wins on bind. */
    private fun reconcileUiPreferences(remote: SharedPreferences) {
        val local = fallbackPrefs ?: return
        val localValues = local.all
        val remoteValues = remote.all
        val pending = pendingRemoteKeys()
        val remoteEditor = remote.edit()
        val localEditor = local.edit()
        for (key in uiKeys) {
            val localValue = localValues[key]
            val remoteValue = remoteValues[key]
            if ((key in pending || remoteValue == null) && localValue != null) {
                remoteEditor.putValue(key, localValue)
            } else if (remoteValue != null) {
                localEditor.putValue(key, remoteValue)
            }
        }
        remoteEditor.apply()
        localEditor.remove(KEY_PENDING_REMOTE).apply()
    }

    private fun SharedPreferences.Editor.putValue(key: String, value: Any): SharedPreferences.Editor =
        when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is String -> putString(key, value)
            is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> this
        }

    // ── UI language ───────────────────────────────────────────────────

    fun languageFromPrefs(context: Context): String = try {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, LANGUAGE_SYSTEM) ?: LANGUAGE_SYSTEM
    } catch (_: Throwable) {
        LANGUAGE_SYSTEM
    }

    fun getLanguageFromUi(): String = readUiString(KEY_LANGUAGE, LANGUAGE_SYSTEM)

    fun setLanguage(languageId: String) = writeUiPreference(KEY_LANGUAGE, languageId)

    fun forceIconSync() = readUiBoolean(KEY_FORCE_ICON_SYNC, true)

    fun setForceIconSync(enabled: Boolean) = writeUiPreference(KEY_FORCE_ICON_SYNC, enabled)

    fun isEnabledFromUi(): Boolean = readUiBoolean(KEY_ENABLED, true)

    fun setEnabled(enabled: Boolean) = writeUiPreference(KEY_ENABLED, enabled)

    // ── SystemUI / Settings (hook) process side ───────────────────────

    @Volatile
    private var remotePrefsProvider: (() -> SharedPreferences?)? = null
    private val cachedEnabled = AtomicBoolean(true)
    private val lastRefreshMs = AtomicLong(0L)
    @Volatile
    private var cachedSystemAccent = SystemAccent.BLUE
    private val lastSystemAccentRefreshMs = AtomicLong(0L)

    fun initForHooks(api: XposedInterface) {
        try {
            remotePrefsProvider = { getRemotePrefs(api) }
            cachedEnabled.set(readRemote())
            val now = SystemClock.elapsedRealtime()
            lastRefreshMs.set(now)
            cachedSystemAccent = readRemoteSystemAccent()
            lastSystemAccentRefreshMs.set(now)
            android.util.Log.i(TAG, "hook-side init, enabled=${cachedEnabled.get()} accent=$cachedSystemAccent")
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "initForHooks failed: ${t.message}")
        }
    }

    fun isEnabled(): Boolean {
        if (remotePrefsProvider == null) return isEnabledFromUi()
        if (claimRefresh(lastRefreshMs)) {
            cachedEnabled.set(readRemote())
        }
        return cachedEnabled.get()
    }

    private fun claimRefresh(lastRefresh: AtomicLong): Boolean {
        val now = SystemClock.elapsedRealtime()
        val previous = lastRefresh.get()
        return now - previous >= REFRESH_INTERVAL_MS && lastRefresh.compareAndSet(previous, now)
    }

    private fun getRemotePrefs(api: XposedInterface): SharedPreferences? = try {
        api.getRemotePreferences(PREFS_NAME)
    } catch (_: Throwable) {
        null
    }

    private fun readRemote(): Boolean = try {
        remotePrefsProvider?.invoke()?.getBoolean(KEY_ENABLED, true) ?: cachedEnabled.get()
    } catch (_: Throwable) {
        cachedEnabled.get()
    }

    // ── System Accent Color (8 macOS-aligned presets) ─────────────────

    fun systemAccentFromUi(): SystemAccent =
        SystemAccent.fromStored(readUiString(KEY_SYSTEM_ACCENT, SystemAccent.BLUE.name))

    fun systemAccentForHooks(): SystemAccent {
        if (remotePrefsProvider == null) return systemAccentFromUi()
        if (claimRefresh(lastSystemAccentRefreshMs)) {
            cachedSystemAccent = readRemoteSystemAccent()
        }
        return cachedSystemAccent
    }

    private fun readRemoteSystemAccent(): SystemAccent = try {
        SystemAccent.fromStored(remotePrefsProvider?.invoke()?.getString(KEY_SYSTEM_ACCENT, SystemAccent.BLUE.name))
    } catch (_: Throwable) {
        cachedSystemAccent
    }

    fun appAccentFromUi(): SystemAccent =
        readUiString(KEY_APP_ACCENT, "").takeIf { it.isNotEmpty() }?.let(SystemAccent::fromStored)
            ?: systemAccentFromUi()

    // Drafts stay in app-local preferences. Hooks only observe committed colors.
    private val draft = MutableStateFlow(AccentChoice(SystemAccent.BLUE))
    internal val accentDraft = draft.asStateFlow()

    internal fun appliedChoice(): AccentChoice {
        val accent = appAccentFromUi()
        return AccentChoice(accent, MonetStyle.parse(fallbackPrefs?.getString("applied_monet", null), accent))
    }

    internal fun loadDraft() {
        val raw = fallbackPrefs?.getString("draft_accent", null)
        selectDraft(raw?.let(SystemAccent::fromStored) ?: systemAccentFromUi())
    }

    internal fun selectDraft(accent: SystemAccent, style: MonetStyle? = null) {
        val key = "draft_monet_${accent.name}"
        val choice = AccentChoice(accent, style ?: MonetStyle.parse(fallbackPrefs?.getString(key, null), accent))
        fallbackPrefs?.edit()?.putString("draft_accent", accent.name)?.putString(key, choice.style.name)?.apply()
        draft.value = choice
    }

    internal fun commitChoice(choice: AccentChoice) {
        fallbackPrefs?.edit()?.putString("applied_monet", choice.style.name)?.apply()
        writeUiPreference(KEY_APP_ACCENT, choice.accent.name)
        if (systemAccentFromUi() != choice.accent) writeUiPreference(KEY_SYSTEM_ACCENT, choice.accent.name)
        mutableSystemAccent.value = choice.accent
    }

    // ── Liquid Glass icon & shade appearance ──────────────────────────

    internal fun glassAppearance(): GlassAppearance =
        GlassAppearance.parse(readUiString(KEY_GLASS, "")) ?: GlassAppearance.ORIGINAL

    internal fun glassAppearanceForHooks(): GlassAppearance {
        val provider = remotePrefsProvider ?: return glassAppearance()
        return runCatching {
            GlassAppearance.parse(provider()?.getString(KEY_GLASS, null))
        }.getOrNull() ?: GlassAppearance.ORIGINAL
    }

    internal fun setGlassAppearance(mode: GlassAppearance) = writeUiPreference(KEY_GLASS, mode.preferenceId)

    internal fun experimentalNeuralRenderer(): Boolean = readUiBoolean(KEY_NEURAL_RENDERER, false)

    internal fun setExperimentalNeuralRenderer(enabled: Boolean) = writeUiPreference(KEY_NEURAL_RENDERER, enabled)

    internal fun removeBottomBanner(): Boolean = readUiBoolean(KEY_REMOVE_BOTTOM_BANNER, false)

    internal fun setRemoveBottomBanner(enabled: Boolean) = writeUiPreference(KEY_REMOVE_BOTTOM_BANNER, enabled)

    internal fun syncIconTintToRemote(tint: IconTint) {
        writeUiPreference(KEY_ICON_TINT_HUE, tint.hue.coerceIn(0, 360))
        writeUiPreference(KEY_ICON_TINT_STRENGTH, tint.strength.coerceIn(0, 100))
    }

    internal fun iconTintForHooks(): IconTint {
        val prefs = remotePrefsProvider?.invoke()
        val hue = prefs?.getInt(KEY_ICON_TINT_HUE, 208) ?: readUiInt(KEY_ICON_TINT_HUE, 208)
        val strength = prefs?.getInt(KEY_ICON_TINT_STRENGTH, 60) ?: readUiInt(KEY_ICON_TINT_STRENGTH, 60)
        return IconTint(hue.coerceIn(0, 360), strength.coerceIn(0, 100))
    }

    internal fun hookPreferences() = remotePrefsProvider?.invoke()

    internal fun shadeBlur() = readUiInt(KEY_SHADE_BLUR, 100).coerceIn(0, 100)

    internal fun setShadeBlur(value: Int) = writeUiPreference(KEY_SHADE_BLUR, value.coerceIn(0, 100))

    internal fun shadeBlurForHooks(): Int {
        if (!isEnabled()) return 100
        return hookPreferences()?.getInt(KEY_SHADE_BLUR, 100)?.coerceIn(0, 100) ?: 100
    }

    internal fun notificationTint() = readUiInt(KEY_NOTIFICATION_TINT, 0).coerceIn(-100, 100)

    internal fun setNotificationTint(value: Int) = writeUiPreference(KEY_NOTIFICATION_TINT, value.coerceIn(-100, 100))

    internal fun notificationTintForHooks(): Int {
        val prefs = remotePrefsProvider?.invoke() ?: return 0
        val value = prefs.getInt(KEY_NOTIFICATION_TINT, 0)
        if (value == 0 || !isEnabled()) return 0
        return value.coerceIn(-100, 100)
    }

    internal fun controlCenterBlur() = readUiInt(KEY_CONTROL_CENTER_BLUR, 100).coerceIn(0, 100)

    internal fun setControlCenterBlur(value: Int) = writeUiPreference(KEY_CONTROL_CENTER_BLUR, value.coerceIn(0, 100))

    internal fun controlCenterBlurForHooks(): Int {
        if (!isEnabled()) return 100
        return hookPreferences()?.getInt(KEY_CONTROL_CENTER_BLUR, 100)?.coerceIn(0, 100) ?: 100
    }

    internal fun controlCenterTint() = readUiInt(KEY_CONTROL_CENTER_TINT, 0).coerceIn(-100, 100)

    internal fun setControlCenterTint(value: Int) = writeUiPreference(KEY_CONTROL_CENTER_TINT, value.coerceIn(-100, 100))

    internal fun controlCenterTintForHooks(): Int {
        val prefs = remotePrefsProvider?.invoke() ?: return 0
        val value = prefs.getInt(KEY_CONTROL_CENTER_TINT, 0)
        if (value == 0 || !isEnabled()) return 0
        return value.coerceIn(-100, 100)
    }

    internal fun notificationLockscreenBackdrop() = readUiBoolean(KEY_NOTIFICATION_LOCKSCREEN_BACKDROP, false)

    internal fun setNotificationLockscreenBackdrop(value: Boolean) =
        writeUiPreference(KEY_NOTIFICATION_LOCKSCREEN_BACKDROP, value)

    internal fun islandTransparency() = readUiInt(KEY_ISLAND_TRANSPARENCY, 40).coerceIn(0, 100)

    internal fun setIslandTransparency(value: Int) =
        writeUiPreference(KEY_ISLAND_TRANSPARENCY, value.coerceIn(0, 100))

    internal fun islandClarity() = readUiInt(KEY_ISLAND_CLARITY, 0).coerceIn(0, 100)

    internal fun setIslandClarity(value: Int) =
        writeUiPreference(KEY_ISLAND_CLARITY, value.coerceIn(0, 100))

    // ── Soft-glass refraction parameter tuning lab ────────────────────

    internal fun setGlassProfile(profile: GlassRefractionLab.Profile) =
        writeUiPreference(KEY_REFRACT_LAB_PROFILE, profile.name)

    internal fun refractLabInt(param: GlassRefractionLab.Param): Int =
        readUiInt(param.prefKey, param.defaultInt).coerceIn(param.minInt, param.maxInt)

    internal fun setRefractLabInt(param: GlassRefractionLab.Param, value: Int) =
        writeUiPreference(param.prefKey, value.coerceIn(param.minInt, param.maxInt))

    internal fun refractLabSnapshotFromUi(): GlassRefractionLab.Snapshot {
        val profile = GlassRefractionLab.Profile.fromStored(readUiString(KEY_REFRACT_LAB_PROFILE, ""),
            readUiBoolean(KEY_REFRACT_LAB_ENABLED, true))
        val values = if (profile == GlassRefractionLab.Profile.MANUAL) {
            GlassRefractionLab.params.associate { it.id to refractLabInt(it) }
        } else emptyMap()
        return GlassRefractionLab.Snapshot(profile, values)
    }

    internal fun notificationLockscreenBackdropForHooks(): Boolean {
        if (!isEnabled()) return false
        return hookPreferences()?.getBoolean(KEY_NOTIFICATION_LOCKSCREEN_BACKDROP, false) ?: false
    }
}
