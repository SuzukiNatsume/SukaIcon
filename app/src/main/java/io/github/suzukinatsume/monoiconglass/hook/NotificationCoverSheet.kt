package io.github.suzukinatsume.monoiconglass.hook

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import android.os.Process
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class CoverSheetFrame(
    val visible: Boolean,
    val alpha: Float,
    val revealHeight: Int,
    val cornerRadius: Float,
    val parallaxY: Float,
    val rimAlpha: Float,
)

/**
 * Pure animation & transition math for the iOS 27-style Lockscreen Cover Sheet
 * behind the Notification Shade, plus independent Notification vs Control Center
 * shade backdrop blur interpolation.
 */
internal object CoverSheetMath {
    const val DEFAULT_CORNER_DP = 30f

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Resolves the bottom corner radius in pixels from device-reported corner radii.
     * Prefers bottom corners (matching the sliding bottom edge of the Cover Sheet), falls back
     * to top corners if bottom corners are absent, and uses [fallbackPx] only when no display or
     * insets source could be queried.
     */
    fun resolveCornerRadiusPx(
        bottomLeftPx: Int?,
        bottomRightPx: Int?,
        topLeftPx: Int?,
        topRightPx: Int?,
        hasReportedSource: Boolean,
        fallbackPx: Float,
    ): Float {
        averagePositive(bottomLeftPx, bottomRightPx)?.let { return it }
        averagePositive(topLeftPx, topRightPx)?.let { return it }
        return if (hasReportedSource) 0f else fallbackPx.coerceAtLeast(0f)
    }

    private fun averagePositive(first: Int?, second: Int?): Float? {
        val a = first?.takeIf { it > 0 }
        val b = second?.takeIf { it > 0 }
        return when {
            a != null && b != null -> (a + b) * 0.5f
            a != null -> a.toFloat()
            b != null -> b.toFloat()
            else -> null
        }
    }

    /**
     * Computes the Cover Sheet frame for any combination of Notification expansion [notifRatio],
     * Control Center expansion [ctrlRatio], and Lockscreen [isKeyguard] state:
     * - Pull-down / pull-up (`ctrlRatio ≈ 0`): slides smoothly like an iOS 27 Cover Sheet with
     *   rounded bottom corners while dragging, flattening seamlessly at full expansion.
     * - Horizontal switch Notification <-> Control Center (`ctrlRatio > 0.01`): stays full-height
     *   and crossfades smoothly so the Lockscreen Cover Sheet dissolves into Control Center
     *   with zero vertical curtain jump.
     * - Keyguard active or feature disabled: stays completely hidden.
     */
    fun computeFrame(
        notifRatio: Float,
        ctrlRatio: Float,
        isSwitching: Boolean,
        switchProgress: Float,
        isKeyguard: Boolean,
        enabled: Boolean,
        screenHeight: Int,
        maxCornerPx: Float,
    ): CoverSheetFrame {
        val n = notifRatio.coerceIn(0f, 1f)
        val c = ctrlRatio.coerceIn(0f, 1f)
        if (!enabled || isKeyguard || screenHeight <= 0) {
            return CoverSheetFrame(false, 0f, 0, 0f, 0f, 0f)
        }
        if (isSwitching) {
            // Smooth opacity crossfade at full screen height while swiping Notification <-> Control Center.
            // In HyperOS ShadeBlurController, switchProgress == 1f on Notification side, 0f on Control Center side.
            val sp = switchProgress.coerceIn(0f, 1f)
            val baseStrength = maxOf(n, c).coerceIn(0f, 1f)
            val alpha = (sp * baseStrength).coerceIn(0f, 1f)
            if (alpha <= 0.002f) {
                return CoverSheetFrame(false, 0f, 0, 0f, 0f, 0f)
            }
            return CoverSheetFrame(
                visible = true,
                alpha = alpha,
                revealHeight = screenHeight,
                cornerRadius = 0f,
                parallaxY = 0f,
                rimAlpha = 0f,
            )
        }
        if (n <= 0.001f) {
            return CoverSheetFrame(false, 0f, 0, 0f, 0f, 0f)
        }
        val revealHeight = (screenHeight * n).roundToInt().coerceIn(0, screenHeight)
        val fadeIn = (n / 0.06f).coerceIn(0f, 1f)
        val alpha = (fadeIn * (1f - c)).coerceIn(0f, 1f)
        if (alpha <= 0.002f || revealHeight <= 0) {
            return CoverSheetFrame(false, 0f, 0, 0f, 0f, 0f)
        }
        val flatten = smoothstep(0.86f, 1f, n)
        val cornerRadius = maxCornerPx * (1f - flatten)
        val parallaxY = -(1f - n) * screenHeight * 0.10f
        val rimAlpha = (sin(n * PI).toFloat() * (1f - flatten)).coerceIn(0f, 1f)
        return CoverSheetFrame(
            visible = true,
            alpha = alpha,
            revealHeight = revealHeight,
            cornerRadius = cornerRadius,
            parallaxY = parallaxY,
            rimAlpha = rimAlpha,
        )
    }

    /**
     * Computes the effective BlurProvider scale multiplier in `[0f..1f]` so Notification Shade
     * and Control Center have fully independent background blur levels (`0..100%`) with smooth
     * 120Hz crossfading when switching between them.
     *
     * When [lockscreenBackdrop] is enabled (and not on Keyguard), the Cover Sheet handles
     * Notification Shade's background blur directly so the exposed live app/homescreen below the
     * sliding curtain remains unblurred (faithful to iOS 27).
     */
    fun combinedBackdropScale(
        notifRatio: Float,
        ctrlRatio: Float,
        isSwitching: Boolean,
        switchProgress: Float,
        notifBlurPercent: Int,
        ctrlBlurPercent: Int,
        lockscreenBackdrop: Boolean,
        isKeyguard: Boolean,
    ): Float {
        val n = notifRatio.coerceIn(0f, 1f)
        val c = ctrlRatio.coerceIn(0f, 1f)
        val notifTarget = if (lockscreenBackdrop && !isKeyguard) 0f else notifBlurPercent.coerceIn(0, 100) / 100f
        val ctrlTarget = ctrlBlurPercent.coerceIn(0, 100) / 100f
        if (isSwitching) {
            val sp = switchProgress.coerceIn(0f, 1f)
            return (sp * notifTarget + (1f - sp) * ctrlTarget).coerceIn(0f, 1f)
        }
        val total = n + c
        if (total <= 0.0001f) {
            // Idle (radius is already 0): never force-suppress when ratios haven't arrived yet.
            return 1f
        }
        val weighted = (n * notifTarget + c * ctrlTarget) / total
        return weighted.coerceIn(0f, 1f)
    }

    /**
     * Returns whether notification cards should sample in-window ([CoverSheetHost], `pass = false`)
     * instead of behind-window (`pass = true`).
     *
     * Must be `false` when the shade is closed (Heads-Up notifications over Home/Apps) or when
     * the Cover Sheet curtain is still too shallow / faint to back the top notification slot —
     * otherwise HWUI samples transparent `(0,0,0,0)` in-window pixels and renders cards solid black.
     */
    fun useInWindowNotificationBlur(frame: CoverSheetFrame, screenHeight: Int): Boolean {
        if (!frame.visible || frame.alpha < 0.5f) return false
        if (screenHeight <= 0) return false
        return frame.revealHeight >= (screenHeight * 0.14f).roundToInt()
    }
}

/**
 * Renders the iOS 27 Lockscreen Cover Sheet inside NotificationShadeWindowView
 * directly before NotificationPanelView:
 *   [0] rawWallpaperView      — crisp 1:1 Lockscreen Wallpaper
 *   [1] blurredWallpaperView  — Lockscreen Wallpaper with GPU RenderEffect blur at notifBlur%
 *   [2] rimOverlayView        — subtle curved glass bottom rim sheen during pull-down
 *
 * NotificationStackScrollLayout sits above CoverSheetHost and uses in-window blur (pass=false)
 * so every NotificationBackgroundView refracts CoverSheetHost directly with its own MiGlass block.
 */
internal class NotificationCoverSheetController(private val onWallpaperReady: () -> Unit) {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val io by lazy {
        Executors.newSingleThreadExecutor { task ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                task.run()
            }, "SukaCoverWallpaper")
        }
    }

    private var hostRef: WeakReference<FrameLayout>? = null
    private var rawViewRef: WeakReference<ImageView>? = null
    private var blurViewRef: WeakReference<ImageView>? = null
    private var rimViewRef: WeakReference<RimOverlayView>? = null
    private var attachedParentRef: WeakReference<ViewGroup>? = null

    private var currentRevealHeight = 0
    private var currentCornerRadius = 0f
    private var lastAppliedBlurPercent = -1
    private var lastBlurDensity = 0f
    private var wallpaperRequestRunning = false
    private var wallpaperChangedWhileLoading = false
    private var lastWallpaperCheck = -10_000L
    private var backingNotifications = false

    private var cachedWallpaper: Bitmap? = null
    private var cachedWallpaperId = Int.MIN_VALUE
    private var receiverRegistered = false
    private var systemCornerDimenIds: IntArray? = null

    val isWallpaperReady: Boolean
        get() = cachedWallpaper?.isRecycled == false

    val isVisible: Boolean
        get() = hostRef?.get()?.visibility == View.VISIBLE

    val isBackingNotifications: Boolean
        get() = isVisible && backingNotifications

    fun isBackingView(view: View): Boolean {
        if (!isBackingNotifications) return false
        val host = hostRef?.get() ?: return false
        if (!view.isAttachedToWindow) return false
        return host.rootView === view.rootView
    }

    private fun ensureAttached(panelView: ViewGroup, appContext: Context) {
        if (attachedParentRef?.get() === panelView && hostRef?.get()?.parent === panelView) {
            return
        }
        val context = panelView.context ?: appContext
        val host = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val w = view.width
                    val h = currentRevealHeight.coerceIn(0, view.height)
                    if (w <= 0 || h <= 0) {
                        outline.setEmpty()
                        return
                    }
                    val r = currentCornerRadius.coerceIn(0f, w * 0.5f)
                    if (r <= 0.5f) {
                        outline.setRect(0, 0, w, h)
                    } else {
                        // Shift top up by r so only the bottom corners are rounded.
                        outline.setRoundRect(0, -r.roundToInt(), w, h, r)
                    }
                }
            }
        }

        val rawView = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.BLACK)
        }

        val blurView = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }

        val rimView = RimOverlayView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        host.addView(rawView)
        host.addView(blurView)
        host.addView(rimView)

        // Insert into NotificationShadeWindowView directly before NotificationPanelView
        // (above shade_background & scrims, below Notification cards, Control Center & status bar header).
        val insertIndex = findInsertIndex(panelView)
        panelView.addView(host, insertIndex)
        android.util.Log.i("MonoIcon.Glass", "CoverSheet attached to ${panelView.javaClass.simpleName} at index=$insertIndex/${panelView.childCount}")

        hostRef = WeakReference(host)
        rawViewRef = WeakReference(rawView)
        blurViewRef = WeakReference(blurView)
        rimViewRef = WeakReference(rimView)
        attachedParentRef = WeakReference(panelView)
        lastAppliedBlurPercent = -1

        cachedWallpaper?.let { bmp ->
            if (!bmp.isRecycled) {
                rawView.setImageBitmap(bmp)
                blurView.setImageBitmap(bmp)
            }
        }

        registerWallpaperReceiver(appContext)
        refreshWallpaperIfNeeded(appContext, force = cachedWallpaper == null)
    }

    private fun findInsertIndex(parent: ViewGroup): Int {
        for (i in 0 until parent.childCount) {
            val name = parent.getChildAt(i).javaClass.name
            if (name.contains("NotificationPanelView")) {
                return i
            }
        }
        for (i in 0 until parent.childCount) {
            val name = parent.getChildAt(i).javaClass.name
            if (name.contains("ShadeBackgroundView")) {
                return (i + 1).coerceAtMost(parent.childCount)
            }
        }
        return 0
    }

    fun update(
        panelView: ViewGroup?,
        appContext: Context?,
        notifRatio: Float,
        ctrlRatio: Float,
        isSwitching: Boolean,
        switchProgress: Float,
        isKeyguard: Boolean,
        enabled: Boolean,
        notifBlurPercent: Int,
    ) {
        if (!enabled) {
            backingNotifications = false
            hostRef?.get()?.let { host ->
                if (host.visibility != View.GONE) {
                    host.visibility = View.GONE
                    host.alpha = 0f
                }
            }
            return
        }
        val parent = panelView ?: attachedParentRef?.get() ?: return
        val ctx = appContext ?: parent.context
        ensureAttached(parent, ctx)

        val host = hostRef?.get() ?: return
        val rawView = rawViewRef?.get() ?: return
        val blurView = blurViewRef?.get() ?: return
        val rimView = rimViewRef?.get() ?: return

        val screenHeight = if (host.height > 0) host.height else parent.resources.displayMetrics.heightPixels
        val density = parent.resources.displayMetrics.density
        val maxCornerPx = resolveDeviceCornerRadiusPx(host, parent, ctx, density)
        // Configure the RenderEffect while the view is still hidden so the first
        // pull-down frame only has to reveal it.
        updateBackgroundBlur(blurView, notifBlurPercent, density)
        val frame = CoverSheetMath.computeFrame(
            notifRatio = notifRatio,
            ctrlRatio = ctrlRatio,
            isSwitching = isSwitching,
            switchProgress = switchProgress,
            isKeyguard = isKeyguard,
            enabled = isWallpaperReady,
            screenHeight = screenHeight,
            maxCornerPx = maxCornerPx,
        )

        if (!frame.visible) {
            if (!isWallpaperReady && notifRatio > 0f && !isKeyguard) refreshWallpaperIfNeeded(ctx)
            backingNotifications = false
            if (host.visibility != View.GONE) {
                host.visibility = View.GONE
                host.alpha = 0f
            }
            return
        }

        backingNotifications = CoverSheetMath.useInWindowNotificationBlur(frame, screenHeight)

        if (host.visibility != View.VISIBLE) {
            refreshWallpaperIfNeeded(ctx)
            host.visibility = View.VISIBLE
        }
        host.alpha = frame.alpha

        if (currentRevealHeight != frame.revealHeight ||
            kotlin.math.abs(currentCornerRadius - frame.cornerRadius) > 0.25f) {
            currentRevealHeight = frame.revealHeight
            currentCornerRadius = frame.cornerRadius
            host.invalidateOutline()
        }

        rawView.translationY = frame.parallaxY
        blurView.translationY = frame.parallaxY
        rimView.updateRim(frame.revealHeight, frame.cornerRadius, frame.rimAlpha)
    }

    private fun resolveDeviceCornerRadiusPx(
        host: View,
        parent: ViewGroup,
        context: Context,
        density: Float,
    ): Float {
        var hasSource = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val insets = host.rootWindowInsets ?: parent.rootWindowInsets
            if (insets != null) {
                hasSource = true
                val r = CoverSheetMath.resolveCornerRadiusPx(
                    bottomLeftPx = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius,
                    bottomRightPx = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius,
                    topLeftPx = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius,
                    topRightPx = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius,
                    hasReportedSource = true,
                    fallbackPx = 0f,
                )
                if (r > 0f) return r
            }
            val display = host.display
                ?: parent.display
                ?: runCatching { context.display }.getOrNull()
            if (display != null) {
                hasSource = true
                val r = CoverSheetMath.resolveCornerRadiusPx(
                    bottomLeftPx = display.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius,
                    bottomRightPx = display.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius,
                    topLeftPx = display.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius,
                    topRightPx = display.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius,
                    hasReportedSource = true,
                    fallbackPx = 0f,
                )
                if (r > 0f) return r
            }
        }
        val dimenRadius = resolveSystemCornerDimenPx(parent.resources)
        if (dimenRadius > 0f) return dimenRadius
        return if (hasSource) 0f else CoverSheetMath.DEFAULT_CORNER_DP * density
    }

    private fun resolveSystemCornerDimenPx(resources: Resources): Float {
        val ids = systemCornerDimenIds ?: intArrayOf(
            resources.getIdentifier("rounded_corner_radius_bottom", "dimen", "android"),
            resources.getIdentifier("rounded_corner_radius", "dimen", "android"),
            resources.getIdentifier("rounded_corner_radius_top", "dimen", "android"),
        ).also { systemCornerDimenIds = it }
        for (id in ids) {
            if (id != 0) {
                val px = runCatching { resources.getDimensionPixelSize(id) }.getOrDefault(0)
                if (px > 0) return px.toFloat()
            }
        }
        return 0f
    }

    private fun updateBackgroundBlur(blurView: ImageView, blurPercent: Int, density: Float) {
        val clamped = blurPercent.coerceIn(0, 100)
        if (clamped == 0) {
            if (blurView.visibility != View.GONE) blurView.visibility = View.GONE
            if (lastAppliedBlurPercent != 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                blurView.setRenderEffect(null)
            }
            lastAppliedBlurPercent = 0
            return
        }
        if (blurView.visibility != View.VISIBLE) blurView.visibility = View.VISIBLE
        if (lastAppliedBlurPercent == clamped && density == lastBlurDensity) return
        lastAppliedBlurPercent = clamped
        lastBlurDensity = density
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val radiusPx = (clamped / 100f) * 32f * density
            blurView.setRenderEffect(
                if (radiusPx > 0.5f) RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
                else null,
            )
        }
    }

    private fun registerWallpaperReceiver(appContext: Context) {
        if (receiverRegistered) return
        receiverRegistered = true
        runCatching {
            val filter = IntentFilter(Intent.ACTION_WALLPAPER_CHANGED)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    refreshWallpaperIfNeeded(appContext, force = true)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(receiver, filter)
            }
        }
    }

    // Calls arrive on the UI thread from the shade and wallpaper receiver.
    // Query the service and decode on one worker, even when checking a cached image.
    private fun refreshWallpaperIfNeeded(appContext: Context, force: Boolean = false) {
        if (wallpaperRequestRunning) {
            wallpaperChangedWhileLoading = wallpaperChangedWhileLoading || force
            return
        }
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastWallpaperCheck < 5_000) return
        lastWallpaperCheck = now
        wallpaperRequestRunning = true
        val previousId = cachedWallpaperId
        val hasWallpaper = isWallpaperReady
        io.execute {
            val loaded = runCatching {
                val wm = WallpaperManager.getInstance(appContext)
                val lockId = wm.getWallpaperId(WallpaperManager.FLAG_LOCK)
                val effectiveId = if (lockId > 0) lockId else wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
                if (!force && hasWallpaper && effectiveId == previousId) return@runCatching null
                loadLockscreenBitmap(appContext, wm)?.let { bitmap ->
                    bitmap.prepareToDraw()
                    effectiveId to bitmap
                }
            }.onFailure { android.util.Log.w("MonoIcon.Glass", "CoverSheet wallpaper load failed", it) }.getOrNull()
            main.post {
                wallpaperRequestRunning = false
                loaded?.let { (id, bitmap) ->
                    cachedWallpaperId = id
                    cachedWallpaper = bitmap
                    rawViewRef?.get()?.setImageBitmap(bitmap)
                    blurViewRef?.get()?.setImageBitmap(bitmap)
                    android.util.Log.i("MonoIcon.Glass", "CoverSheet ready id=$id size=${bitmap.width}x${bitmap.height}")
                    runCatching { onWallpaperReady() }
                }
                if (wallpaperChangedWhileLoading) {
                    wallpaperChangedWhileLoading = false
                    refreshWallpaperIfNeeded(appContext, force = true)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun loadLockscreenBitmap(context: Context, wm: WallpaperManager): Bitmap? {
        val dm = context.resources.displayMetrics
        val targetW = dm.widthPixels.coerceAtLeast(720)
        val targetH = dm.heightPixels.coerceAtLeast(1280)

        fun decodeFlag(flag: Int): Bitmap? = runCatching {
            wm.getWallpaperFile(flag)?.use { pfd ->
                val fd = pfd.fileDescriptor
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFileDescriptor(fd, null, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@use null
                android.system.Os.lseek(fd, 0L, android.system.OsConstants.SEEK_SET)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetW && bounds.outHeight / (sample * 2) >= targetH) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeFileDescriptor(fd, null, opts)
            }
        }.getOrNull()

        decodeFlag(WallpaperManager.FLAG_LOCK)?.let { return it }
        decodeFlag(WallpaperManager.FLAG_SYSTEM)?.let { return it }

        return runCatching {
            val drawable = wm.drawable ?: return@runCatching null
            if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
                return@runCatching drawable.bitmap
            }
            val w = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(targetW) ?: targetW
            val h = drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(targetH) ?: targetH
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { out ->
                val c = Canvas(out)
                drawable.setBounds(0, 0, w, h)
                drawable.draw(c)
            }
        }.getOrNull()
    }

    private class RimOverlayView(context: Context) : View(context) {
        private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = context.resources.displayMetrics.density * 1.25f
        }
        private var revealH = 0
        private var cornerR = 0f
        private var rimAlpha = 0f
        private var lastGradH = -1

        fun updateRim(revealHeight: Int, cornerRadius: Float, alpha: Float) {
            if (revealH == revealHeight &&
                kotlin.math.abs(cornerR - cornerRadius) < 0.25f &&
                kotlin.math.abs(rimAlpha - alpha) < 0.01f) return
            revealH = revealHeight
            cornerR = cornerRadius
            rimAlpha = alpha
            visibility = if (alpha > 0.01f && revealHeight > 0) VISIBLE else GONE
            if (visibility == VISIBLE) invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (rimAlpha <= 0.01f || revealH <= 0 || width <= 0) return
            val bandH = (resources.displayMetrics.density * 24f).roundToInt().coerceAtMost(revealH)
            val y0 = (revealH - bandH).toFloat()
            if (lastGradH != revealH) {
                lastGradH = revealH
                edgePaint.shader = LinearGradient(
                    0f, y0, 0f, revealH.toFloat(),
                    intArrayOf(Color.TRANSPARENT, Color.argb(46, 255, 255, 255)),
                    null,
                    Shader.TileMode.CLAMP,
                )
            }
            edgePaint.alpha = (255 * rimAlpha).roundToInt()
            canvas.drawRect(0f, y0, width.toFloat(), revealH.toFloat(), edgePaint)

            strokePaint.alpha = (115 * rimAlpha).roundToInt()
            val inset = strokePaint.strokeWidth * 0.5f
            val r = cornerR.coerceIn(0f, width * 0.5f)
            canvas.drawRoundRect(
                inset,
                -r,
                width - inset,
                revealH - inset,
                r,
                r,
                strokePaint,
            )
        }
    }
}
