package io.github.suzukinatsume.monoiconglass.hook

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobWorkItem
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import io.github.suzukinatsume.monoiconglass.config.ConfigManager
import io.github.suzukinatsume.monoiconglass.config.GlassAppearance
import io.github.suzukinatsume.monoiconglass.config.IconTint
import io.github.suzukinatsume.monoiconglass.config.ThemeIconSet
import io.github.suzukinatsume.monoiconglass.logging.logw
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveConflictException
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveFailureKind
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveOperationException
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveInstaller
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveResult
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveStatus
import io.github.suzukinatsume.monoiconglass.theme.wallpaper.WallpaperSourceRepository
import io.github.suzukinatsume.monoiconglass.ui.restartSystemUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID

/** App-process owner. Job work items survive process death and are acknowledged after commit. */
internal object HyperOs4ThemeSync {
    const val SCAN = "scan"
    const val STYLE = "style"
    const val REFRESH_ICONS = "refresh-icons"
    const val WALLPAPER = "wallpaper"
    const val PACKAGE = "package"
    const val VALIDATION = "validation"
    const val CHECK = "integrity"
    const val LARGE = "large-icons"
    const val VALIDATION_RESULT = "validation-result"
    private const val MODULE_SWITCH = "module-switch"
    private const val RECOVER = "recover"
    private const val ADOPT = "adopt"
    private const val PREFS = "hyperos4-theme-sync"
    enum class IconUpdate { SWITCH, FULL_ALL, INCREMENTAL_ALL, INCREMENTAL_SET }
    private const val PENDING_STYLE = "pendingStyle"
    private const val PENDING_UPDATE = "pendingIconSetUpdate"
    private const val COMPLETED_ICON_SETS = "completedIconSets"
    private const val INSTALLED_SET = "installedPreparedSet"
    private val styleLock = Any()
    @Volatile private var lastStyleRequest = 0L
    private const val STYLE_QUIET_MS = 800L
    private const val PENDING_ICON_REFRESH = "pendingIconRefresh"
    private const val APPLY_PHASE = "applyPhase"
    private val gate = IconApplyGate()
    val applyState = gate.state
    private val mutableRestartingSystemUi = MutableStateFlow(false)
    val restartingSystemUi = mutableRestartingSystemUi.asStateFlow()
    private val applyScope = CoroutineScope(Dispatchers.IO)

    fun applyPrepared(ticket: ApplyState, onResult: (Boolean) -> Unit) {
        if (!UserThemeOperation.acquire(UserThemeOperation.Kind.ICONS)) return
        if (!gate.claim(ticket)) {
            UserThemeOperation.release(UserThemeOperation.Kind.ICONS)
            return
        }
        applyScope.launch {
            val success = try {
                synchronized(transactionLock) {
                    if (applyState.value != ticket.copy(phase = ApplyPhase.APPLYING)) return@launch
                    restartSystemUi().also {
                        if (it) lastSwitchAt = android.os.SystemClock.elapsedRealtime()
                        gate.finish(ticket, it)
                    }
                }
            } finally {
                UserThemeOperation.release(UserThemeOperation.Kind.ICONS)
            }
            Handler(Looper.getMainLooper()).post { onResult(success) }
        }
    }

    /** Manually restarts SystemUI at any time, independently of icon preparation or accent switches. */
    fun restartSystemUiNow(onResult: (Boolean) -> Unit) {
        if (!UserThemeOperation.acquire(UserThemeOperation.Kind.ICONS)) return
        if (!mutableRestartingSystemUi.compareAndSet(false, true)) {
            UserThemeOperation.release(UserThemeOperation.Kind.ICONS)
            return
        }
        applyScope.launch {
            val success = try {
                synchronized(transactionLock) {
                    val ticket = applyState.value
                    val claimed = ticket.phase == ApplyPhase.READY && gate.claim(ticket)
                    restartSystemUi().also { ok ->
                        if (ok) lastSwitchAt = android.os.SystemClock.elapsedRealtime()
                        if (claimed) gate.finish(ticket, ok)
                    }
                }
            } finally {
                mutableRestartingSystemUi.value = false
                UserThemeOperation.release(UserThemeOperation.Kind.ICONS)
            }
            Handler(Looper.getMainLooper()).post { onResult(success) }
        }
    }

    private const val JOB = 0x4d495448
    private val mutableStatus = MutableStateFlow("waiting")
    private val mutableConflict = MutableStateFlow(false)
    private val mutableRecoverable = MutableStateFlow(false)
    val canRecoverOriginal = mutableRecoverable.asStateFlow()
    val status = mutableStatus.asStateFlow()
    val conflict = mutableConflict.asStateFlow()

    fun init(app: Context) {
        if (!HyperOs4Environment.isSupported(app)) return
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit { remove("pendingSystemUiRestart") }
        gate.restore(prefs.getString(APPLY_PHASE, null)) { phase ->
            prefs.edit { putString(APPLY_PHASE, phase.name) }
        }
        mutableStatus.value = prefs.getString("status", "waiting") ?: "waiting"
        mutableConflict.value = prefs.getBoolean("conflict", false)
        mutableRecoverable.value = prefs.getBoolean("recoverable", false)
        if (prefs.contains(PENDING_STYLE) && UserThemeOperation.acquire(UserThemeOperation.Kind.ICONS)) {
            UserThemeOperation.show("queued")
        }
        ConfigManager.addOnConfigChangedListener { key ->
            val moduleSwitch = key == "enabled"
            if (key != "ui_language" && key != "notification_icons" && key != ConfigManager.KEY_SYSTEM_ACCENT && key != ConfigManager.KEY_APP_ACCENT &&
                key != ConfigManager.KEY_ICON_TINT_HUE && key != ConfigManager.KEY_ICON_TINT_STRENGTH &&
                key != ConfigManager.KEY_SHADE_BLUR &&
                key != ConfigManager.KEY_NOTIFICATION_TINT &&
                key != ConfigManager.KEY_CONTROL_CENTER_BLUR &&
                key != ConfigManager.KEY_CONTROL_CENTER_TINT &&
                key != ConfigManager.KEY_NOTIFICATION_LOCKSCREEN_BACKDROP &&
                (key == null || !key.startsWith(ConfigManager.KEY_REFRACT_LAB_PREFIX)) &&
                (ConfigManager.xposedService() != null || moduleSwitch && !ConfigManager.isEnabledFromUi())) {
                when {
                    key == ConfigManager.KEY_GLASS ||
                        key == ConfigManager.KEY_NEURAL_RENDERER ||
                        key == ConfigManager.KEY_REMOVE_BOTTOM_BANNER -> prepareStyle(app)
                    else -> enqueue(app, if (moduleSwitch) MODULE_SWITCH else STYLE, foreground = key != null)
                }
            }
        }
        WallpaperSourceRepository.addListener {
            if (ConfigManager.xposedService() != null &&
                ConfigManager.glassAppearance() == GlassAppearance.AUTO_WALLPAPER) {
                enqueue(app, STYLE)
            }
        }
        AccentSyncService.init(app)
        if (ConfigManager.xposedService() != null) enqueue(app, STYLE)
    }

    fun requestAppearance(context: Context, appearance: GlassAppearance): Boolean {
        if (ConfigManager.xposedService() == null || !ConfigManager.isEnabledFromUi() ||
            appearance == ConfigManager.glassAppearance() ||
            !UserThemeOperation.acquire(UserThemeOperation.Kind.ICONS)) return false
        ConfigManager.setGlassAppearance(appearance) // The registered listener enqueues SWITCH.
        if (hasPendingStyle(context)) return true
        UserThemeOperation.release(UserThemeOperation.Kind.ICONS)
        return false
    }

    fun requestExperimentalNeuralRenderer(context: Context, enabled: Boolean): Boolean {
        if (ConfigManager.xposedService() == null || !ConfigManager.isEnabledFromUi() ||
            enabled == ConfigManager.experimentalNeuralRenderer() ||
            !UserThemeOperation.acquire(UserThemeOperation.Kind.ICONS)) return false
        ConfigManager.setExperimentalNeuralRenderer(enabled)
        if (hasPendingStyle(context)) return true
        UserThemeOperation.release(UserThemeOperation.Kind.ICONS)
        return false
    }

    fun requestRemoveBottomBanner(context: Context, enabled: Boolean): Boolean {
        if (ConfigManager.xposedService() == null || !ConfigManager.isEnabledFromUi() ||
            enabled == ConfigManager.removeBottomBanner() ||
            !UserThemeOperation.acquire(UserThemeOperation.Kind.ICONS)) return false
        ConfigManager.setRemoveBottomBanner(enabled)
        if (hasPendingStyle(context)) return true
        UserThemeOperation.release(UserThemeOperation.Kind.ICONS)
        return false
    }

    fun requestIconSetUpdate(context: Context, update: IconUpdate): Boolean {
        if (ConfigManager.xposedService() == null || !ConfigManager.isEnabledFromUi() ||
            (update == IconUpdate.INCREMENTAL_SET && ConfigManager.glassAppearance() == GlassAppearance.ORIGINAL) ||
            !UserThemeOperation.acquire(UserThemeOperation.Kind.ICONS)) return false
        return prepareStyle(context, update)
    }

    fun requestIconTint(context: Context, tint: IconTint): Boolean {
        if (ConfigManager.xposedService() == null || !ConfigManager.isEnabledFromUi() ||
            !ConfigManager.glassAppearance().isTinted) return false
        val previous = IconTint.read(context)
        if (previous == tint || !UserThemeOperation.acquire(UserThemeOperation.Kind.ICONS)) return false
        IconTint.write(context, tint)
        if (previous.renderKey != tint.renderKey) return prepareStyle(context)
        UserThemeOperation.release(UserThemeOperation.Kind.ICONS)
        return true
    }

    private fun prepareStyle(context: Context, update: IconUpdate = IconUpdate.SWITCH): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        synchronized(styleLock) {
            lastStyleRequest = android.os.SystemClock.elapsedRealtime()
            prefs.edit {
                putString(PENDING_STYLE, UUID.randomUUID().toString())
                putString(PENDING_UPDATE, update.name)
                remove(COMPLETED_ICON_SETS)
            }
            gate.prepare()
            UserThemeOperation.show("queued")
        }
        return enqueue(context, STYLE, foreground = true).also { if (!it) finishManualUpdate(context, false) }
    }

    fun finishManualUpdate(context: Context, success: Boolean) {
        synchronized(styleLock) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
                remove(PENDING_STYLE)
                remove(PENDING_UPDATE)
                remove(COMPLETED_ICON_SETS)
            }
            if (!success) gate.complete(applyState.value, false)
            UserThemeOperation.show(if (success) "complete" else "failed")
            UserThemeOperation.release(UserThemeOperation.Kind.ICONS)
        }
    }

    // After JobScheduler's bounded retry window, the next event (or return from a root
    // permission prompt) must reconcile all packages, including the failed batch.
    fun needsReconcile(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("needsScan", false)

    fun hasPendingStyle(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(PENDING_STYLE)

    fun markForReconcile(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).save { putBoolean("needsScan", true) }
    }

    fun acceptCurrentTheme(context: Context) {
        if (conflict.value) enqueue(context, ADOPT, foreground = true)
    }

    fun recoverOriginal(context: Context) {
        if (canRecoverOriginal.value) enqueue(context, RECOVER, foreground = true)
    }

    fun requestIconRefresh(context: Context): Boolean =
        HyperOs4Environment.isSupported(context) && ConfigManager.isEnabledFromUi() &&
            ConfigManager.xposedService() != null && (!conflict.value || ConfigManager.forceIconSync()) &&
            requestIconSetUpdate(context, IconUpdate.INCREMENTAL_ALL)

    fun enqueue(
        context: Context,
        reason: String,
        packageName: String? = null,
        validationResult: String? = null,
        foreground: Boolean = false,
    ): Boolean {
        return try {
            if (reason == REFRESH_ICONS || foreground) {
                recordRefreshActions(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
                    refresh = reason == REFRESH_ICONS, prepare = foreground)
            }
            val intent = Intent(reason).putExtra("package", packageName).putExtra(VALIDATION_RESULT, validationResult)
            if (foreground) {
                try {
                    context.startForegroundService(Intent(context, ThemeSyncService::class.java).setAction(reason))
                        ?.let { return true }
                } catch (e: IllegalStateException) {
                    logw("MonoIcon.Theme", "Background launch restricted, scheduling sync instead", e)
                } catch (e: SecurityException) {
                    logw("MonoIcon.Theme", "Foreground service unavailable, scheduling sync instead", e)
                }
            }
            val info = JobInfo.Builder(JOB, ComponentName(context, HyperOs4ThemeJob::class.java))
                .setOverrideDeadline(1500).build()
            val scheduler = context.getSystemService(JobScheduler::class.java)
                ?: error("Android JobScheduler service unavailable")
            val result = scheduler.enqueue(info, JobWorkItem(intent))
            check(result == JobScheduler.RESULT_SUCCESS) { "Android JobScheduler rejected the $reason request (result $result)" }
            true
        } catch (failure: Exception) {
            reportException(context, ThemeSyncStage.SCHEDULE, failure)
            false
        }
    }

    @Synchronized
    fun reportDeliveryFailure(context: Context, failure: Exception) {
        if (mutableStatus.value.substringBefore('\n') in setOf("error", "refresh", "conflict", "rejected")) {
            logw("MonoIcon.Theme", "Theme sync job delivery failed", failure)
        } else {
            reportException(context, ThemeSyncStage.DELIVER_JOB, failure)
        }
    }

    private fun reportException(context: Context, stage: ThemeSyncStage, failure: Exception, contextDetail: String = "") {
        val rootFailure = (failure as? ThemeArchiveOperationException)?.kind in
            setOf(ThemeArchiveFailureKind.ROOT_UNAVAILABLE, ThemeArchiveFailureKind.ROOT_DENIED)
        val cause = generateSequence<Throwable>(failure) { it.cause }.take(4).map {
            it.message?.takeIf(String::isNotBlank) ?: it.javaClass.simpleName
        }.distinct().joinToString("\n")
        report(context, "error", stage, listOf(if (rootFailure) "ROOT_REQUIRED" else "", contextDetail, cause).filter(String::isNotBlank).joinToString("\n"), failure)
    }

    private fun report(
        context: Context, state: String, stage: ThemeSyncStage? = null, cause: String = "", failure: Exception? = null,
    ) {
        val message = ThemeSyncReport(state, stage, cause).encode()
        if (stage != null && (failure != null || message != mutableStatus.value)) {
            logw("MonoIcon.Theme", message, failure)
        }
        val recoverable = state == "conflict" && try {
            ThemeArchiveInstaller.canRecoverMissingOriginal(context)
        } catch (error: Exception) {
            logw("MonoIcon.Theme", "Could not check the original theme backup", error)
            false
        }
        publish(context, message, state == "conflict" || state == "rejected", recoverable,
            keepRecoveryActions = stage == ThemeSyncStage.SCHEDULE)
    }

    @Synchronized
    private fun publish(
        context: Context, message: String, conflict: Boolean, recoverable: Boolean, keepRecoveryActions: Boolean,
    ) {
        if (!keepRecoveryActions) {
            mutableConflict.value = conflict
            mutableRecoverable.value = recoverable
        }
        mutableStatus.value = message
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString("status", message)
            putBoolean("conflict", mutableConflict.value)
            putBoolean("recoverable", mutableRecoverable.value)
        }
    }

    private fun reportRefresh(
        context: Context, icons: ThemeArchiveResult?, large: ThemeArchiveResult?, contextDetail: String = "",
        state: String = "refresh",
    ): Boolean {
        val iconsFailed = icons?.takeUnless { it.refreshSucceeded }
        val largeFailed = large?.takeUnless { it.refreshSucceeded }
        if (iconsFailed == null && largeFailed == null) return true
        val stage = if (iconsFailed != null) ThemeSyncStage.REFRESH_ICONS else ThemeSyncStage.REFRESH_LARGE_ICONS
        val cause = listOfNotNull(
            contextDetail.takeIf(String::isNotBlank),
            iconsFailed?.let { "App icons: ${it.refreshFailure ?: "HyperOS did not confirm the icon refresh"}" },
            largeFailed?.let { "Large icons: ${it.refreshFailure ?: "HyperOS did not confirm the icon refresh"}" },
        ).joinToString("\n")
        report(context, state, stage, cause)
        return false
    }

    private inline fun SharedPreferences.save(update: SharedPreferences.Editor.() -> Unit) {
        check(edit().apply(update).commit()) { "Could not commit the theme sync state" }
    }

    @Synchronized
    private fun recordRefreshActions(prefs: SharedPreferences, refresh: Boolean, prepare: Boolean) {
        if (refresh) prefs.save { putString(PENDING_ICON_REFRESH, UUID.randomUUID().toString()) }
        if (prepare) gate.prepare()
    }

    @Synchronized
    private fun finishIconRefresh(prefs: SharedPreferences, request: String?) {
        if (request != null && prefs.getString(PENDING_ICON_REFRESH, null) == request) {
            prefs.save { remove(PENDING_ICON_REFRESH) }
        }
    }

    private fun SharedPreferences.clearSyncState() = save {
        remove("signature")
        remove("needsScan")
        remove("pausedByValidation")
        remove(VALIDATION_RESULT)
    }

    // Never serialize on this object's monitor: the UI needs it to record new
    // apply/refresh requests even while the previous transaction is running.
    private val transactionLock = Any()
    private var lastSwitchAt: Long? = null

    fun run(context: Context, intents: List<Intent>, active: () -> Boolean): Boolean =
        synchronized(transactionLock) {
            if (!active()) return false
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // The queue is persisted before waiting. A burst of choices renders only
            // after the last input, and a newer request can stop an obsolete render.
            while (prefs.contains(PENDING_STYLE) && active()) {
                val wait = STYLE_QUIET_MS - (android.os.SystemClock.elapsedRealtime() - lastStyleRequest)
                if (wait <= 0L) break
                Thread.sleep(wait)
            }
            if (!active()) return false
            val style = prefs.getString(PENDING_STYLE, null)
            val ticket = applyState.value
            fun current() = active() && prefs.getString(PENDING_STYLE, null) == style
            val requests = if (style != null && intents.none { it.action == STYLE }) intents + Intent(STYLE) else intents
            val update = if (style != null) prefs.getString(PENDING_UPDATE, null)?.let {
                runCatching { IconUpdate.valueOf(it) }.getOrNull()
            } ?: IconUpdate.SWITCH else null
            val done = ThemeArchiveInstaller.withSession(context) { sync(context, requests, ::current, ticket, update) }
            if (active() && !current()) return true // The replacement work item owns the newest choice.
            if (done && current() && style != null) {
                synchronized(styleLock) {
                    if (prefs.getString(PENDING_STYLE, null) == style) {
                        finishManualUpdate(context, !conflict.value && ThemeSyncReport.parse(status.value).state != "rejected")
                    }
                }
            } else if (current() && (!done || conflict.value)) {
                gate.complete(ticket, false)
            }
            done
        }

    private fun sync(
        context: Context, intents: List<Intent>, active: () -> Boolean, ticket: ApplyState,
        update: IconUpdate?,
    ): Boolean {
        var stage = ThemeSyncStage.CHECK_ARCHIVE
        fun <T> at(nextStage: ThemeSyncStage, action: () -> T): T {
            stage = nextStage
            val start = android.os.SystemClock.elapsedRealtime()
            return try { action() } finally {
                android.util.Log.i("SukaSync", "$nextStage ${android.os.SystemClock.elapsedRealtime() - start}ms")
            }
        }
        var validationDetail = ""
        return try {
            if (!HyperOs4Environment.isSupported(context)) return true
            val requests = intents.mapNotNull { it.action }.toSet()
            android.util.Log.i("SukaSync", "requests=$requests")
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val pendingApply = ticket.phase == ApplyPhase.PREPARING || ticket.phase == ApplyPhase.FAILED
            val pendingRefresh = prefs.getString(PENDING_ICON_REFRESH, null)
            val forceRefresh = pendingRefresh != null
            val original = ConfigManager.glassAppearance() == GlassAppearance.ORIGINAL
            // A completed restore needs no more work for routine observer events.
            // Always inspect explicit recovery, validation, integrity and retry events.
            val settled = update == null && !pendingApply && !forceRefresh && !needsReconcile(context)
            val recentSwitch = lastSwitchAt?.let { android.os.SystemClock.elapsedRealtime() - it in 0..15000L } == true
            if (original && settled && prefs.getBoolean("restored", false) &&
                prefs.getString("status", null) == "inactive" && !prefs.contains("signature") &&
                requests.all { it in setOf(STYLE, PACKAGE, LARGE, WALLPAPER) ||
                    (it == SCAN && recentSwitch) }) return true
            // Our SystemUI restart sends a startup scan plus config/wallpaper echoes.
            // Never suppress package changes, validation or archive integrity events.
            if (settled && recentSwitch && mutableStatus.value == "active" &&
                requests.all { it == SCAN || it == STYLE || it == WALLPAPER } &&
                ConfigManager.isEnabledFromUi() &&
                !original && ConfigManager.glassAppearance() != GlassAppearance.AUTO_WALLPAPER &&
                prefs.getString("signature", null) == HyperOs4ThemeRenderer.signature(context)) return true
            val state = at(ThemeSyncStage.CHECK_ARCHIVE) { ThemeArchiveInstaller.status(context) }
            if (!active()) return false
            fun publishCompletion(state: String) {
                if (!active()) return
                report(context, state)
                gate.complete(ticket, true)
            }
            val prepared = if (update != null && ConfigManager.isEnabledFromUi()) {
                at(ThemeSyncStage.RENDER_ICONS) {
                    prepareIconSets(context, update, active)
                } ?: return false
            } else emptyMap()
            val checkIconMode = forceRefresh || MODULE_SWITCH in requests || CHECK in requests
            fun shouldReconcileIconMode() =
                checkIconMode && state == ThemeArchiveStatus.ACTIVE && ConfigManager.isEnabledFromUi()
            fun reconcileIconMode(): Boolean {
                if (!active() || !ConfigManager.isEnabledFromUi()) return false
                val result = at(ThemeSyncStage.REFRESH_ICONS) {
                    ThemeArchiveInstaller.reconcileIconMode(context, forceRefresh)
                }
                return reportRefresh(context, result, null)
            }
            val forceSync = ConfigManager.forceIconSync() && ConfigManager.isEnabledFromUi() && !original &&
                RECOVER !in requests && VALIDATION !in requests
            val reapply = forceSync && (state != ThemeArchiveStatus.ACTIVE || prefs.getBoolean("pausedByValidation", false))
            val inspectOnly = update == null && !reapply && !forceRefresh && requests.all { it == CHECK || it == VALIDATION }
            val recover = RECOVER in requests && state == ThemeArchiveStatus.CONFLICT &&
                at(ThemeSyncStage.RECOVER_ORIGINAL) { ThemeArchiveInstaller.canRecoverMissingOriginal(context) }
            if (recover || !inspectOnly && (!ConfigManager.isEnabledFromUi() || original)) {
                if (recover) at(ThemeSyncStage.RECOVER_ORIGINAL) { ConfigManager.setEnabled(false) }
                val large = at(ThemeSyncStage.RESTORE_LARGE_ICONS) { ThemeArchiveInstaller.restoreLargeIcons(context) }
                val result = if (recover) {
                    at(ThemeSyncStage.RECOVER_ORIGINAL) { ThemeArchiveInstaller.recoverMissingOriginal(context) }
                } else at(ThemeSyncStage.RESTORE_ICONS) { ThemeArchiveInstaller.restore(context) }
                at(ThemeSyncStage.SAVE_SYNC_STATE) {
                    prefs.clearSyncState()
                    prefs.save { remove(INSTALLED_SET) }
                }
                if (!reportRefresh(context, result, large)) return false
                at(ThemeSyncStage.SAVE_SYNC_STATE) { finishIconRefresh(prefs, pendingRefresh) }
                prefs.save { putBoolean("restored", true) }
                publishCompletion("inactive")
                return true
            }
            if (ADOPT in requests || reapply) {
                if (!reapply && state == ThemeArchiveStatus.CONFLICT) {
                    at(ThemeSyncStage.ADOPT_THEME) { ThemeArchiveInstaller.acceptCurrentTheme(context) }
                }
                at(ThemeSyncStage.SAVE_SYNC_STATE) {
                    prefs.save {
                        remove("signature")
                        remove("pausedByValidation")
                        remove(VALIDATION_RESULT)
                    }
                }
            } else if (state == ThemeArchiveStatus.CONFLICT && VALIDATION in requests) {
                // ThemeReceiver has already rejected our exact managed ZIP. Restore only a
                // verified, now-missing baseline (or relinquish an already-restored baseline).
                // Persist the pause first so a process death cannot reinstall the rejected ZIP.
                val result = intents.asReversed().firstNotNullOfOrNull {
                    if (it.action == VALIDATION) it.getStringExtra(VALIDATION_RESULT) else null
                } ?: prefs.getString(VALIDATION_RESULT, null)
                validationDetail = describeValidationFailure(result)
                at(ThemeSyncStage.SAVE_SYNC_STATE) {
                    prefs.save {
                        putBoolean("pausedByValidation", true)
                        putString(VALIDATION_RESULT, result)
                        remove("signature")
                    }
                }
                val large = at(ThemeSyncStage.RESTORE_LARGE_ICONS) { ThemeArchiveInstaller.restoreLargeIcons(context) }
                val rollback = if (at(ThemeSyncStage.RECOVER_ORIGINAL) { ThemeArchiveInstaller.canRecoverMissingOriginal(context) }) {
                    at(ThemeSyncStage.RECOVER_ORIGINAL) { ThemeArchiveInstaller.recoverMissingOriginal(context) }
                } else at(ThemeSyncStage.RESTORE_ICONS) { ThemeArchiveInstaller.restore(context) }
                if (!reportRefresh(context, rollback, large, validationDetail, state = "rejected")) return false
                report(context, "rejected", ThemeSyncStage.VERIFY_SYSTEM_THEME, validationDetail)
                return true
            } else if (state == ThemeArchiveStatus.CONFLICT) {
                val large = at(ThemeSyncStage.RESTORE_LARGE_ICONS) { ThemeArchiveInstaller.restoreLargeIcons(context) }
                val reason = "The active archive is missing, changed, or does not match MonoIcon's saved state"
                if (!reportRefresh(context, null, large, reason, state = "conflict")) return false
                val previous = ThemeSyncReport.parse(mutableStatus.value)
                if (previous.state == "conflict" && previous.stage != ThemeSyncStage.REFRESH_LARGE_ICONS) {
                    report(context, "conflict", previous.stage ?: ThemeSyncStage.CHECK_ARCHIVE, previous.cause.ifBlank { reason })
                } else {
                    report(context, "conflict", ThemeSyncStage.CHECK_ARCHIVE, reason)
                }
                return true
            } else if (prefs.getBoolean("pausedByValidation", false)) {
                // Finish any pending refresh from a recovered transaction. An external new
                // theme stays untouched until the user asks to apply MonoIcon to it.
                validationDetail = describeValidationFailure(prefs.getString(VALIDATION_RESULT, null))
                val large = at(ThemeSyncStage.RESTORE_LARGE_ICONS) { ThemeArchiveInstaller.restoreLargeIcons(context) }
                val icons = if (large.refreshSucceeded && state == ThemeArchiveStatus.INACTIVE) {
                    at(ThemeSyncStage.RESTORE_ICONS) { ThemeArchiveInstaller.restore(context) }
                } else null
                if (!reportRefresh(context, icons, large, validationDetail, state = "rejected")) return false
                report(context, "rejected", ThemeSyncStage.VERIFY_SYSTEM_THEME, validationDetail)
                return true
            }
            if (inspectOnly) {
                val checkMode = shouldReconcileIconMode()
                if (checkMode && !reconcileIconMode()) return false
                // Keep failures from other stages when our own rename reaches the observer.
                val previous = ThemeSyncReport.parse(mutableStatus.value)
                val refreshedIcons = checkMode && previous.stage == ThemeSyncStage.REFRESH_ICONS
                if (refreshedIcons || previous.state !in setOf("error", "refresh")) {
                    report(context, if (state == ThemeArchiveStatus.ACTIVE) "active" else "inactive")
                }
                return true
            }
            val settings = at(ThemeSyncStage.PREPARE_RENDER) { HyperOs4RenderSettings.current(context) }
            if (settings.original) return false
            val signature = HyperOs4ThemeRenderer.signature(context, settings)
            val packages = intents.asSequence().filter { it.action == PACKAGE }
                .mapNotNull { it.getStringExtra("package") }.toSet()
            val full = at(ThemeSyncStage.SAVE_SYNC_STATE) {
                needsReconcile(context) || state != ThemeArchiveStatus.ACTIVE || SCAN in requests ||
                    ADOPT in requests || forceRefresh ||
                    prefs.getString("signature", null) != signature
            }
            val selectedSet = prepared[settings.iconSet]
            val updateArchive = selectedSet != null || full || packages.isNotEmpty() || mutableStatus.value != "active"
            if (!updateArchive && LARGE !in requests) {
                if (shouldReconcileIconMode() && !reconcileIconMode()) return false
                at(ThemeSyncStage.SAVE_SYNC_STATE) { finishIconRefresh(prefs, pendingRefresh) }
                if (pendingApply) publishCompletion("active")
                return true
            }
            if (!active()) return false
            val directory = File(context.cacheDir, "theme-archive-render-" + UUID.randomUUID())
            try {
                at(ThemeSyncStage.PREPARE_RENDER) {
                    check(directory.mkdir()) { "Could not create the icon rendering workspace in the app cache" }
                }
                // Do not perform a cross-process preferences read per activity.
                // Check enablement at the commit boundaries and cancellation per icon.
                fun current() = active() && ConfigManager.isEnabledFromUi()
                var archiveRefreshed = false
                val completeArchive = selectedSet == null || full ||
                    prefs.getString(INSTALLED_SET, null) != selectedSet.previous
                if (updateArchive) {
                    val icons = at(ThemeSyncStage.RENDER_ICONS) {
                        when {
                            selectedSet == null -> HyperOs4ThemeRenderer.render(
                                context, directory, if (full) null else packages, settings, active)
                            completeArchive -> selectedSet.all
                            else -> selectedSet.delta
                        }
                    } ?: return false
                    if (!current() || signature != at(ThemeSyncStage.PREPARE_RENDER) { HyperOs4ThemeRenderer.signature(context) }) {
                        return false
                    }
                    if (icons.isNotEmpty()) {
                        if (update != null) UserThemeOperation.show("installing")
                        // Invalidate tracking before the root transaction in case the process is interrupted.
                        val replaceAll = if (selectedSet == null) full else completeArchive
                        prefs.save {
                            remove("restored")
                            // A per-package observer update doesn't invalidate unchanged packages
                            // in the installed set. Retain its baseline for the next manual delta.
                            if (replaceAll || selectedSet != null) remove(INSTALLED_SET)
                        }
                        android.util.Log.i("SukaSync", "icon archive ${if (replaceAll) "full" else "delta"} packages=${icons.size}")
                        val applied = at(ThemeSyncStage.INSTALL_ICONS) {
                            ThemeArchiveInstaller.apply(context, icons, replaceAll,
                                force = forceSync && ConfigManager.forceIconSync())
                        }
                        if (!reportRefresh(context, applied, null)) return false
                        archiveRefreshed = applied.refreshSent
                    }
                }
                val largePackages = if (selectedSet == null || completeArchive || LARGE in requests) null
                    else selectedSet.delta.keys
                val large = if (largePackages == null || largePackages.isNotEmpty()) {
                    val catalog = at(ThemeSyncStage.READ_LARGE_ICON_CATALOG) { ThemeArchiveInstaller.largeIconCatalog(context) }
                    val patch = at(ThemeSyncStage.RENDER_LARGE_ICONS) {
                        HyperOs4ThemeLargeIcons.renderPatch(context, directory, catalog, settings, ::current,
                            largePackages, selectedSet?.stamps)
                    } ?: return false
                    if (!current() || signature != at(ThemeSyncStage.PREPARE_RENDER) { HyperOs4ThemeRenderer.signature(context) }) {
                        return false
                    }
                    at(ThemeSyncStage.INSTALL_LARGE_ICONS) { ThemeArchiveInstaller.applyLargeIcons(context, patch) }
                        .also { if (!reportRefresh(context, null, it)) return false }
                } else null
                if (forceRefresh && !archiveRefreshed && large?.refreshSent != true && !reconcileIconMode()) return false
                at(ThemeSyncStage.SAVE_SYNC_STATE) {
                    prefs.save {
                        putString("signature", signature)
                        if (selectedSet != null) putString(INSTALLED_SET, selectedSet.id)
                        if (full) remove("needsScan")
                    }
                    finishIconRefresh(prefs, pendingRefresh)
                }
                publishCompletion("active")
                true
            } finally {
                directory.deleteRecursively()
            }
        } catch (failure: ThemeArchiveConflictException) {
            val cause = listOf(validationDetail, failure.message.orEmpty()).filter(String::isNotBlank).joinToString("\n")
            report(context, "conflict", stage, cause, failure)
            !ConfigManager.forceIconSync()
        } catch (failure: Exception) {
            reportException(context, stage, failure, validationDetail)
            false
        }
    }

    private fun prepareIconSets(
        context: Context, update: IconUpdate, active: () -> Boolean,
    ): Map<ThemeIconSet, PreparedIconSets.Update>? {
        val settings = HyperOs4RenderSettings.current(context)
        val baseSets = ThemeIconSet.entries.filter { !it.tinted }
        val activeTinted = settings.iconSet?.takeIf { it.tinted }
        val modes = when (update) {
            IconUpdate.FULL_ALL, IconUpdate.INCREMENTAL_ALL ->
                if (activeTinted != null) baseSets + activeTinted else baseSets
            else -> listOfNotNull(settings.iconSet)
        }
        if (modes.isEmpty()) return emptyMap()
        if (update == IconUpdate.FULL_ALL) {
            // Invalidate inactive Tinted caches so switching to them later derives on-demand
            // from the freshly rebuilt LIGHT / DARK base sets via the cached LUT fast-path.
            ThemeIconSet.entries.filter { it.tinted && it !in modes }.forEach { stale ->
                File(context.filesDir, "prepared-icons-v1/${stale.name}").deleteRecursively()
                File(context.filesDir, "prepared-large-v1/${stale.name}").deleteRecursively()
            }
        }
        UserThemeOperation.show("catalog")
        val installed = PreparedIconSets.catalog(context)
        val largeCatalog = ThemeArchiveInstaller.largeIconCatalog(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val completed = prefs.getStringSet(COMPLETED_ICON_SETS, emptySet()).orEmpty().toMutableSet()
        val work = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "icon-sets-").toFile()
        try {
            return buildMap {
                for ((index, set) in modes.withIndex()) {
                    if (!active()) return null
                    UserThemeOperation.show("rendering", index + 1, modes.size)
                    val rebuild = update == IconUpdate.FULL_ALL && set.name !in completed
                    val setSettings = settings.copy(iconSet = set)
                    val result = PreparedIconSets.update(context, File(work, set.name),
                        setSettings, installed, rebuild,
                        active) { done, total ->
                        UserThemeOperation.show("rendering", index + 1, modes.size, done, total)
                    } ?: return null
                    if (largeCatalog.isNotEmpty()) {
                        val largeWork = File(work, "large-${set.name}")
                        check(largeWork.mkdir())
                        HyperOs4ThemeLargeIcons.renderPatch(context, largeWork, largeCatalog,
                            setSettings, active,
                            stamps = result.stamps, rebuild = rebuild) ?: return null
                        File(context.filesDir, "prepared-large-v1/${set.name}").listFiles()
                            ?.filter { it.name !in installed }?.forEach(File::deleteRecursively)
                    }
                    synchronized(styleLock) {
                        if (active() && completed.add(set.name)) {
                            prefs.save { putStringSet(COMPLETED_ICON_SETS, completed.toSet()) }
                        }
                    }
                    put(set, result)
                }
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun describeValidationFailure(result: String?): String = if (result.isNullOrBlank()) {
        "HyperOS did not authorize the installed icon archive"
    } else "HyperOS DRM rejected the installed icon archive ($result)"
}
