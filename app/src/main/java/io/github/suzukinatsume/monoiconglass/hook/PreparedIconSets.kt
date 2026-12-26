package io.github.suzukinatsume.monoiconglass.hook

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import android.util.AtomicFile
import io.github.suzukinatsume.monoiconglass.config.ThemeIconSet
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveInstaller
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeIconZip
import io.github.suzukinatsume.monoiconglass.theme.render.IconTintFilter
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Immutable generations. The pointer changes only after every package has been staged. */
internal object PreparedIconSets {
    data class Update(
        val previous: String?,
        val id: String,
        val all: Map<String, Map<String, File>>,
        val delta: Map<String, Map<String, File>>,
        val stamps: Map<String, String>,
    )

    private data class Package(val stamp: String, val files: Map<String, File>)
    private data class Snapshot(val id: String, val packages: Map<String, Package>, val renderKey: String?)

    internal fun changedPackages(old: Map<String, String>, current: Map<String, String>) =
        (old.keys + current.keys).filterTo(linkedSetOf()) { old[it] != current[it] }

    fun catalog(context: Context): Map<String, String> {
        // Root lists all installed packages, including those without launcher entries.
        // A partial visibility list cannot safely decide which packages were removed.
        val installed = ThemeArchiveInstaller.packageCatalog()
        check(installed.isNotEmpty()) { "Installed APK catalog is unavailable" }
        val pm = context.packageManager
        val flags = PackageManager.PackageInfoFlags.of(
            (PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.GET_META_DATA).toLong(),
        )
        val launchers = launcherActivities(pm).groupBy { it.packageName }
        val shortcuts = ThemeArchiveInstaller.shortcutCatalog().groupBy { it.pkg }
        return installed.filter(ThemeIconEntries::validPackage).sorted().associateWith { name ->
            val apk = runCatching { pm.getPackageInfo(name, flags) }.getOrNull()
            val app = apk?.applicationInfo
            val shellTarget = app?.metaData?.getString(HyperOs4ThemeRenderer.SHELL_APP_TARGET_CLASS)
                ?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val shortcutStamp = shortcuts[name].orEmpty()
                .sortedWith(compareBy({ it.componentClass.orEmpty() }, { it.iconResource }))
                .joinToString("|") { "shortcut:${it.componentClass.orEmpty()}:${it.iconResource}" }
            val launchStamp = launchers[name].orEmpty().sortedBy { it.name }.joinToString("|") {
                "${it.name}:${it.iconResource}:${it.themeResource}"
            } + (if (shellTarget.isNotEmpty()) "|shell:$shellTarget" else "") +
                (if (shortcutStamp.isNotEmpty()) "|$shortcutStamp" else "")
            if (apk == null || app == null) "unavailable:$launchStamp"
            else HyperOs4ThemeRenderer.apkStamp(launchStamp, apk.longVersionCode, apk.lastUpdateTime,
                app.publicSourceDir, app.splitPublicSourceDirs)
        }
    }

    private fun read(root: File): Snapshot? = runCatching {
        val id = AtomicFile(File(root, "current")).readFully().decodeToString()
        check(id.matches(Regex("[0-9a-f-]{36}")))
        val directory = File(root, id)
        val data = JSONObject(File(directory, "index.json").readText())
        val packages = data.keys().asSequence().associateWith { pkg ->
            check(ThemeIconEntries.validPackage(pkg))
            val item = data.getJSONObject(pkg)
            val paths = item.getJSONObject("paths")
            val files = paths.keys().asSequence().associateWith { path ->
                val token = paths.getString(path)
                check(token.matches(Regex("[0-9]+")))
                File(directory, "$pkg/$token")
            }
            Package(item.getString("stamp"), files)
        }
        check(packages.isNotEmpty())
        Snapshot(id, packages, File(directory, "render-key").takeIf(File::isFile)?.readText())
    }.getOrNull()

    /**
     * Fast path for Tinted Light / Tinted Dark: recolor already-rendered LIGHT / DARK PNGs
     * via the 256-entry [IconTintFilter] LUT across worker threads without re-opening APKs or
     * re-running [io.github.suzukinatsume.monoiconglass.theme.render.GlassMask] / GlassTile.
     */
    private fun tintFromCachedBase(
        reusable: List<Pair<String, Package>>,
        work: File,
        settings: HyperOs4RenderSettings,
        active: () -> Boolean,
        completed: AtomicInteger,
        total: Int,
        progress: (Int, Int) -> Unit,
    ): Map<String, Map<String, File>>? {
        if (reusable.isEmpty()) return emptyMap()
        val filter = settings.tintFilter
        val mode = checkNotNull(settings.glassMode)
        check(work.mkdirs() || work.isDirectory)
        val batchDir = Files.createTempDirectory(work.toPath(), "tint-lut-").toFile()
        val dynamicDir = File(batchDir, "dynamic")
        val results = arrayOfNulls<Map<String, File>>(reusable.size)
        val next = AtomicInteger(0)
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 6).coerceAtMost(reusable.size)

        fun isDynamicPath(path: String): Boolean =
            path.startsWith(ThemeIconZip.FANCY_ICONS) || path.startsWith(ThemeIconZip.LAYER_ANIMATING)

        fun tintStaticPng(source: File, dest: File): File {
            if (filter == null) return source
            val opts = BitmapFactory.Options().apply {
                inMutable = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = BitmapFactory.decodeFile(source.path, opts)
                ?: error("Failed to decode cached base icon ${source.path}")
            try {
                val w = bitmap.width
                val h = bitmap.height
                val pixels = IntArray(w * h)
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                filter.apply(pixels)
                bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
                dest.outputStream().buffered().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                }
            } finally {
                bitmap.recycle()
            }
            return dest
        }

        fun processIndex(index: Int): Boolean {
            if (!active()) return false
            val (pkg, basePkg) = reusable[index]
            val outFiles = linkedMapOf<String, File>()
            val tintedBySource = HashMap<File, File>()
            for ((path, source) in basePkg.files) {
                if (isDynamicPath(path)) continue
                val dest = tintedBySource.getOrPut(source) {
                    tintStaticPng(source, File(batchDir, "$pkg-${tintedBySource.size}.png"))
                }
                outFiles[path] = dest
            }
            results[index] = outFiles
            progress(completed.incrementAndGet(), total)
            return true
        }

        val pool = Executors.newFixedThreadPool(workers) { task ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                task.run()
            }, "SukaIcon-tint")
        }
        try {
            pool.asCoroutineDispatcher().use { dispatcher ->
                runBlocking {
                    repeat(workers) {
                        launch(dispatcher) {
                            while (isActive) {
                                val index = next.getAndIncrement()
                                if (index >= reusable.size || !processIndex(index)) break
                            }
                        }
                    }
                }
            }
        } finally {
            pool.shutdown()
        }
        if (!active()) return null

        val output = linkedMapOf<String, Map<String, File>>()
        val dynamicPackages = reusable.withIndex().filter { (_, pair) ->
            pair.second.files.keys.any(::isDynamicPath)
        }
        if (dynamicPackages.isNotEmpty()) {
            HyperOs4DynamicIcons.Catalog.open().use { dynamic ->
                for ((index, pair) in reusable.withIndex()) {
                    if (!active()) return null
                    val hasDynamic = pair.second.files.keys.any(::isDynamicPath)
                    val extra = if (hasDynamic) {
                        dynamic.generate(pair.first, mode, dynamicDir, filter)
                    } else emptyMap()
                    output[pair.first] = checkNotNull(results[index]) + extra
                }
            }
        } else {
            for ((index, pair) in reusable.withIndex()) {
                output[pair.first] = checkNotNull(results[index])
            }
        }
        return output.takeIf { active() }
    }

    fun update(
        context: Context,
        work: File,
        settings: HyperOs4RenderSettings,
        installed: Map<String, String>,
        force: Boolean,
        active: () -> Boolean,
        progress: (Int, Int) -> Unit,
    ): Update? {
        val set = checkNotNull(settings.iconSet)
        val root = File(context.filesDir, "prepared-icons-v1/${set.name}")
        check(root.mkdirs() || root.isDirectory)
        val previous = read(root)
        val old = previous?.packages.orEmpty()
        val stamps = installed.mapValues { (pkg, stamp) ->
            if (stamp.startsWith("unavailable:")) old[pkg]?.stamp ?: stamp else stamp
        }
        val renderKey = settings.tintRenderKey
        val rebuild = force || previous == null || previous.renderKey != renderKey
        val changed = if (rebuild) (old.keys + stamps.keys).toMutableSet()
            else changedPackages(old.mapValues { it.value.stamp }, stamps)
        old.forEach { (pkg, stored) ->
            if (pkg in stamps && stored.files.values.any { !it.isFile || it.length() == 0L }) changed.add(pkg)
        }
        val rendering = changed.filterTo(linkedSetOf()) { it in stamps }
        val baseSet = if (set.tinted) {
            if (set == ThemeIconSet.TINTED_LIGHT) ThemeIconSet.LIGHT else ThemeIconSet.DARK
        } else null
        val baseSnapshot = baseSet?.let { read(File(context.filesDir, "prepared-icons-v1/${it.name}")) }
        val reusable = mutableListOf<Pair<String, Package>>()
        val fallback = linkedSetOf<String>()
        for (pkg in rendering) {
            val basePkg = baseSnapshot?.packages?.get(pkg)
            val usable = basePkg != null && basePkg.stamp == stamps[pkg] &&
                basePkg.files.isNotEmpty() &&
                basePkg.files.values.all { it.isFile && it.length() > 0L }
            if (usable) reusable += pkg to basePkg else fallback += pkg
        }
        android.util.Log.i("SukaSync", "icon set ${set.name} ${if (rebuild) "full" else "delta"} " +
            "render=${rendering.size} cachedLut=${reusable.size} fullApk=${fallback.size} remove=${changed.count { it !in stamps }}")
        if (changed.isEmpty() && previous != null) {
            progress(0, 0)
            return Update(previous.id, previous.id, old.mapValues { it.value.files }, emptyMap(), stamps)
        }
        val total = rendering.size
        val completed = AtomicInteger(0)
        val generated = linkedMapOf<String, Map<String, File>>()
        if (rendering.isEmpty()) {
            progress(0, 0)
        } else {
            if (reusable.isNotEmpty()) {
                val tinted = tintFromCachedBase(reusable, work, settings, active, completed, total, progress)
                    ?: return null
                generated.putAll(tinted)
            }
            if (fallback.isNotEmpty()) {
                val baseDone = completed.get()
                val rendered = HyperOs4ThemeRenderer.render(
                    context, work, fallback, settings, active,
                    forceRender = rebuild,
                    progress = { done, _ -> progress(baseDone + done, total) },
                ) ?: return null
                generated.putAll(rendered)
            }
        }
        if (!active()) return null

        val id = UUID.randomUUID().toString()
        val directory = File(root, id)
        check(directory.mkdir())
        var published = false
        try {
            val data = JSONObject()
            val all = linkedMapOf<String, Map<String, File>>()
            for ((pkg, stamp) in stamps) {
                if (!active()) return null
                val source = if (pkg in changed) generated[pkg].orEmpty() else old.getValue(pkg).files
                val paths = JSONObject()
                val files = linkedMapOf<String, File>()
                if (source.isNotEmpty()) {
                    val subdir = File(directory, pkg)
                    check(subdir.mkdir())
                    val copies = HashMap<File, File>()
                    for ((path, file) in source) {
                        val target = copies.getOrPut(file) {
                            File(subdir, copies.size.toString()).also { dest ->
                                runCatching { Files.createLink(dest.toPath(), file.toPath()) }
                                    .getOrElse { file.copyTo(dest); dest.toPath() }
                            }
                        }
                        paths.put(path, target.name)
                        files[path] = target
                    }
                }
                data.put(pkg, JSONObject().put("stamp", stamp).put("paths", paths))
                all[pkg] = files
            }
            File(directory, "index.json").writeText(data.toString())
            if (renderKey != null) File(directory, "render-key").writeText(renderKey)
            if (!active()) return null
            val pointer = AtomicFile(File(root, "current"))
            val stream = pointer.startWrite()
            try {
                stream.write(id.encodeToByteArray())
                pointer.finishWrite(stream)
            } catch (failure: Throwable) {
                pointer.failWrite(stream)
                throw failure
            }
            published = true
            root.listFiles()?.filter { it.isDirectory && it != directory }?.forEach(File::deleteRecursively)
            return Update(previous?.id, id, all, changed.associateWith { all[it].orEmpty() }, stamps)
        } finally {
            if (!published) directory.deleteRecursively()
        }
    }
}
