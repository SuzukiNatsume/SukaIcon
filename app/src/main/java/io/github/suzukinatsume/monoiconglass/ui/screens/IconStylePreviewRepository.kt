package io.github.suzukinatsume.monoiconglass.ui.screens

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import io.github.suzukinatsume.monoiconglass.hook.HyperOs4ApkIcons
import io.github.suzukinatsume.monoiconglass.hook.HyperOs4DefaultThemeIcons
import io.github.suzukinatsume.monoiconglass.theme.render.GlassDrawable
import io.github.suzukinatsume.monoiconglass.theme.render.GlassMode
import io.github.suzukinatsume.monoiconglass.theme.render.IconTintFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class IconStyleExample(
    val identity: String,
    val label: String?,
    val bitmap: Bitmap,
)

/** Worker-only package loading for the Liquid Glass icon preview card. */
object IconStylePreviewRepository {
    private const val SIZE = 192
    private const val COUNT = 6

    private val preferredPackages = listOf(
        "com.android.settings", "com.android.camera", "com.android.deskclock",
        "com.android.calendar", "com.android.contacts", "com.android.fileexplorer",
        "com.google.android.apps.photos", "com.android.chrome",
    )
    private val frameworkIcons = listOf(
        android.R.drawable.ic_menu_camera,
        android.R.drawable.ic_menu_recent_history,
        android.R.drawable.ic_menu_manage,
        android.R.drawable.ic_menu_agenda,
        android.R.drawable.ic_menu_compass,
        android.R.drawable.ic_menu_gallery,
    )

    private fun queryLauncherEntries(pm: PackageManager): List<ResolveInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        }.getOrDefault(emptyList())
            .distinctBy { it.activityInfo.packageName to it.activityInfo.name }
    }

    private fun preferredPackageRank(pkg: String): Int =
        preferredPackages.indexOf(pkg).let { if (it >= 0) it else preferredPackages.size }

    internal suspend fun loadGlassExamples(context: Context, mode: GlassMode?, tint: IconTintFilter?): List<IconStyleExample> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val configuration = Configuration(context.resources.configuration)
            val entries = queryLauncherEntries(pm).sortedWith(compareBy(
                { preferredPackageRank(it.activityInfo.packageName) }, { it.activityInfo.packageName },
            ))
            val activitiesPerPackage = entries.groupingBy { it.activityInfo.packageName }.eachCount()
            val result = mutableListOf<IconStyleExample>()
            for (entry in entries) {
                if (result.size == COUNT) break
                currentCoroutineContext().ensureActive()
                val activity = entry.activityInfo
                val pkg = activity.packageName
                val label = runCatching { entry.loadLabel(pm).toString() }.getOrDefault(pkg)
                val identity = ComponentName(pkg, activity.name).flattenToString()
                val sample = runCatching {
                    val primary = pm.getLaunchIntentForPackage(pkg)?.component?.className
                    val stock = HyperOs4DefaultThemeIcons.locateForActivity(
                        activity, primary, activitiesPerPackage.getValue(pkg),
                    )?.let { HyperOs4DefaultThemeIcons.load(it, context.resources) }
                    val useNeural = io.github.suzukinatsume.monoiconglass.config.ConfigManager.experimentalNeuralRenderer()
                    fun drawExample(raw: Drawable): IconStyleExample {
                        val icon = if (mode == null) raw
                        else GlassDrawable.from(raw, GlassDrawable.ICON_SIZE, mode, tint, useNeuralRenderer = useNeural)
                            ?: GlassDrawable.fallback(GlassDrawable.ICON_SIZE, mode, tint)
                        return glassExample(identity, label, icon)
                    }
                    if (stock != null) drawExample(stock)
                    else HyperOs4ApkIcons(context, activity.applicationInfo, configuration).use {
                        drawExample(it.drawable(activity))
                    }
                }.getOrNull()
                if (sample != null) result += sample
            }
            for (id in frameworkIcons) {
                if (result.size == COUNT) break
                currentCoroutineContext().ensureActive()
                val raw = context.getDrawable(id) ?: continue
                val icon = if (mode == null) raw else GlassDrawable.from(raw, GlassDrawable.ICON_SIZE, mode, tint) ?: continue
                result += glassExample("framework:$id", null, icon)
            }
            result
        }

    private fun glassExample(identity: String, label: String?, icon: Drawable): IconStyleExample {
        val side = if (icon is GlassDrawable) GlassDrawable.ICON_SIZE else SIZE
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, side, side)
        icon.draw(Canvas(bitmap))
        return IconStyleExample(identity, label, bitmap)
    }
}
