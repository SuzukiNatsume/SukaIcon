package io.github.suzukinatsume.monoiconglass

import android.app.Application
import io.github.suzukinatsume.monoiconglass.config.ConfigManager
import io.github.suzukinatsume.monoiconglass.logging.LogStore
import io.github.suzukinatsume.monoiconglass.logging.LogcatLogger
import io.github.suzukinatsume.monoiconglass.logging.loge
import io.github.suzukinatsume.monoiconglass.logging.logi
import io.github.suzukinatsume.monoiconglass.ui.settings.LauncherIconPreference
import io.github.suzukinatsume.monoiconglass.ui.settings.PredictiveBackPreference
import io.github.suzukinatsume.monoiconglass.ui.settings.UiPreferences

/**
 * Process entry point for the MonoIcon settings UI (Phase 14).
 *
 * Exists so logging is running before any Activity, Service or Compose code
 * touches it. The SystemUI process never sees this class: LSPosed loads the
 * module APK into it directly, without going through [Application]. That
 * process gets the in-memory half of [LogStore] and nothing else, which is
 * all it can meaningfully use.
 */
class MonoIconApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        UiPreferences.init(this)
        PredictiveBackPreference.apply(this, UiPreferences.state.value.predictiveBack)

        // The hook process turns this on for itself in IconThemeHook, but that
        // code never runs here — without this line the settings process would
        // drop every debug entry, and the log page would show lifecycle lines
        // only. Debug stays off in release builds, where the per-icon
        // diagnostics are not worth the locking cost.
        LogcatLogger.setDebugEnabled(BuildConfig.DEBUG)

        val fileLogReady = LogStore.install(this)
        logi(TAG, "application created (pid ${android.os.Process.myPid()})")
        logi(TAG, "file log ${if (fileLogReady) "ready" else "unavailable — memory only"}")

        // ConfigManager.init binds the SharedPreferences the launcher hook
        // process reads. Doing it here (idempotent — the settings activity still calls
        // it) means configuration problems are logged from the very start.
        runCatching { ConfigManager.init(this) }
            .onSuccess { logi(TAG, "config initialised") }
            .onFailure { loge(TAG, "config initialisation failed", it) }

        installCrashLogger()
        io.github.suzukinatsume.monoiconglass.theme.render.NeuralGlassRenderer.init(this)
        LauncherIconPreference.initialize(this)
        io.github.suzukinatsume.monoiconglass.hook.HyperOs4ThemeSync.init(this)
    }

    /**
     * Records an uncaught exception before the process dies.
     *
     * The default handler runs afterwards, so the crash still behaves exactly
     * as it would without us — this only makes sure the reason is on disk and
     * waiting on the log page when the user comes back.
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                loge(TAG, "uncaught exception on '${thread.name}'", throwable)
                LogStore.flushNow()
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private companion object {
        const val TAG = "MonoIcon.App"
    }
}
