package io.github.suzukinatsume.monoiconglass.hook

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.ParcelFileDescriptor
import android.util.TypedValue
import androidx.core.graphics.drawable.toDrawable
import io.github.suzukinatsume.monoiconglass.config.ConfigManager
import io.github.suzukinatsume.monoiconglass.config.IconTint
import io.github.suzukinatsume.monoiconglass.config.ThemeIconSet
import io.github.suzukinatsume.monoiconglass.theme.render.AndroidFallback
import io.github.suzukinatsume.monoiconglass.theme.render.GlassDrawable
import io.github.suzukinatsume.monoiconglass.theme.render.IconTintFilter
import java.io.Closeable
import java.io.File

/** Mount the declared base/split APKs at highest priority in a private Resources instance. */
internal class HyperOs4ApkIcons(context: Context, private val app: ApplicationInfo, config: Configuration) : Closeable {
    private val resources = (context.applicationContext ?: context).createPackageContext("android", 0)
        .createConfigurationContext(config).resources
    private val loader = ResourcesLoader()
    private val providers = mutableListOf<ResourcesProvider>()
    private var attached = false

    init {
        try {
            for (path in listOf(app.publicSourceDir) + app.splitPublicSourceDirs.orEmpty()) {
                val provider = ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY).use {
                    ResourcesProvider.loadFromApk(it)
                }
                providers += provider
                loader.addProvider(provider)
            }
            resources.addLoaders(loader)
            attached = true
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun drawable(activity: ActivityInfo): Drawable = drawable(activity.iconResource, activity.themeResource)

    fun applicationDrawable(): Drawable = drawable(app.icon, app.theme)

    private fun drawable(icon: Int, themeResource: Int): Drawable {
        val theme = resources.newTheme()
        if (themeResource != 0) theme.applyStyle(themeResource, true)
        if (icon == 0) return AndroidFallback.drawable()
        val id = icon
        val value = TypedValue()
        resources.getValue(id, value, true)
        if (value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
            return value.data.toDrawable()
        }
        val path = value.string?.toString() ?: throw Resources.NotFoundException("No icon asset for $id")
        // Inflate the selected APK entry directly, bypassing the OEM's icon drawable lookup.
        return if (path.endsWith(".xml")) {
            resources.assets.openXmlResourceParser(value.assetCookie, path).use {
                Drawable.createFromXml(resources, it, theme)
            }
        } else {
            resources.openRawResource(id, value).use {
                Drawable.createFromResourceStream(resources, value, it, path)
                    ?: throw Resources.NotFoundException("Cannot decode $path")
            }
        }.mutate()
    }

    override fun close() {
        try {
            if (attached) resources.removeLoaders(loader)
        } finally {
            loader.clearProviders()
            providers.forEach { it.close() }
        }
    }
}

internal fun launcherActivities(pm: PackageManager, packageName: String? = null): List<ActivityInfo> =
    pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        .setPackage(packageName), PackageManager.ResolveInfoFlags.of(0))
        .mapNotNull { it.activityInfo }
        .distinctBy { it.packageName to it.name }
        .sortedWith(compareBy({ it.packageName }, { it.name }))

/** An export uses one snapshot even if preferences or the wallpaper change midway. */
internal data class HyperOs4RenderSettings(
    val configuration: Configuration,
    val iconSet: ThemeIconSet?,
    val sharedTint: IconTint,
    val useNeuralRenderer: Boolean = false,
    val removeBottomBanner: Boolean = false,
) {
    val glassMode get() = iconSet?.mode
    val original get() = iconSet == null
    val tintRenderKey get() = sharedTint.renderKey.takeIf { iconSet?.tinted == true }
    val tintFilter by lazy {
        val set = iconSet ?: return@lazy null
        IconTintFilter.create(sharedTint.takeIf { set.tinted }, set.mode)
    }

    fun fallback(size: Int): Drawable =
        GlassDrawable.fallback(size, checkNotNull(glassMode), tintFilter)

    fun buildGlass(raw: Drawable?, size: Int): GlassDrawable {
        val mode = checkNotNull(glassMode)
        val icon = try {
            raw?.let { GlassDrawable.from(it, size, mode, tintFilter, useNeuralRenderer, removeBottomBanner) }
        } catch (failure: RuntimeException) {
            android.util.Log.w("GlassIcon", "Cannot rasterize icon", failure)
            null
        }
        return icon ?: GlassDrawable.fallback(size, mode, tintFilter)
    }

    companion object {
        fun current(context: Context): HyperOs4RenderSettings {
            val configuration = Configuration(context.resources.configuration)
            val appearance = ConfigManager.glassAppearance()
            val set = appearance.iconSet(appearance.resolve(context))
            // Keep removeBottomBanner disabled while the UI entry is temporarily hidden.
            return HyperOs4RenderSettings(
                configuration,
                set,
                IconTint.read(context),
                useNeuralRenderer = ConfigManager.experimentalNeuralRenderer(),
                removeBottomBanner = false,
            )
        }
    }
}

internal fun Drawable.writeHyperOsPng(destination: File, width: Int, height: Int) {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        setBounds(0, 0, width, height)
        draw(Canvas(bitmap))
        destination.outputStream().buffered().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally {
        bitmap.recycle()
    }
}
