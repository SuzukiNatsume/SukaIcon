package io.github.suzukinatsume.monoiconglass.theme.archive

import android.content.ContentValues
import android.content.om.OverlayIdentifier
import android.content.om.OverlayManagerTransaction
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.os.IBinder
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

internal data class LauncherShortcut(
    val pkg: String,
    val componentClass: String?,
    val iconResource: String,
)

/**
 * Syncs themed bitmap icons for all resource-backed `itemType = 1` HyperOS desktop shortcuts
 * (including shell apps such as `com.xiaomi.finddevice` and `com.miui.passwords`, as well as
 * system/app feature shortcuts pinned to the desktop with `iconPackage` + `iconResource`).
 *
 * HyperOS 4's Flutter/Rust launcher (`com.miui.home`) loads `itemType = 1, iconType = 0` entries
 * directly from `iconResource` in the target APK instead of via `ThemeIconLoader`, and its native
 * `libhyper_os_resources_private` rejects binary `.frro` drawable overlays (`invalid frro path`).
 * Switching these rows to `iconType = 1` with the flattened PNG BLOB while keeping `iconPackage`
 * and `iconResource` intact lets the launcher display the themed artwork with zero launcher hooks
 * and full reversibility.
 */
internal object RootShellAppIcons {
    private const val LAUNCHER_DB_DIR = "/data/user_de/0/com.miui.home/databases"
    private val launcherDbPattern = Regex("^launcher\\d+x\\d+\\.db$")
    private val packagePattern = Regex("^[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*$")
    private val resourcePattern = Regex("^[A-Za-z_][A-Za-z0-9_.]*:(drawable|mipmap)/[A-Za-z0-9_]+$")
    private val componentPattern = Regex("(?:^|;)component=([^/;]+)/([^;]+)")
    private const val SHORTCUTS_DIGEST = "shell-app-shortcuts.sha256"

    // Legacy FRRO overlay names from an earlier experiment; always cleaned up.
    private const val LEGACY_OVERLAY_OWNER = "android"
    private const val LEGACY_OVERLAY_PREFIX = "suka_shell_icon_"
    private const val LEGACY_OVERLAYS_RECORD = "shell-icon-overlays.txt"
    private const val LEGACY_OVERLAYS_DIGEST = "shell-icon-overlays.sha256"

    fun listShortcuts(): List<LauncherShortcut> {
        val dbFiles = discoverLauncherDatabases()
        if (dbFiles.isEmpty()) return emptyList()
        val found = linkedSetOf<LauncherShortcut>()
        for (dbFile in dbFiles) {
            found.addAll(readShortcutsFromDb(dbFile))
        }
        return found.sortedWith(compareBy({ it.pkg }, { it.componentClass.orEmpty() }, { it.iconResource }))
    }

    fun sync(stateDir: File, iconsZip: File) {
        runCatching { cleanupLegacyOverlays(stateDir) }
        if (!iconsZip.isFile) return
        val dbFiles = discoverLauncherDatabases()
        if (dbFiles.isEmpty()) return
        val shortcutsByDb = dbFiles.associateWith { readShortcutsFromDb(it) }
        val allShortcuts = shortcutsByDb.values.flatten().distinct()
            .sortedWith(compareBy({ it.pkg }, { it.componentClass.orEmpty() }, { it.iconResource }))
        val digestFile = File(stateDir, SHORTCUTS_DIGEST)
        if (allShortcuts.isEmpty()) {
            digestFile.delete()
            return
        }

        val pngByShortcut = linkedMapOf<LauncherShortcut, ByteArray>()
        val sha = MessageDigest.getInstance("SHA-256")
        sha.update("shortcuts-opaque-v2".toByteArray())
        ZipFile(iconsZip).use { zip ->
            for (shortcut in allShortcuts) {
                val entry = iconEntryCandidates(shortcut.pkg, shortcut.componentClass)
                    .firstNotNullOfOrNull { zip.getEntry(it) } ?: continue
                val rawBytes = zip.getInputStream(entry).use { it.readBytes() }
                val bytes = flattenForShortcutIcon(rawBytes)
                pngByShortcut[shortcut] = bytes
                sha.update(shortcut.pkg.toByteArray())
                sha.update(0)
                sha.update(shortcut.iconResource.toByteArray())
                sha.update(0)
                sha.update(bytes)
            }
        }
        if (pngByShortcut.isEmpty()) return
        dbFiles.forEach {
            sha.update(it.name.toByteArray())
            sha.update(0)
        }
        val currentDigest = ThemeIconZip.hex(sha.digest())
        val digestMatches = digestFile.isFile && digestFile.readText().trim() == currentDigest

        var anyUpdated = false
        for (dbFile in dbFiles) {
            val dbTargets = shortcutsByDb[dbFile].orEmpty().filter { it in pngByShortcut }
            if (dbTargets.isEmpty()) continue
            if (digestMatches && !needsDbUpdate(dbFile, dbTargets)) continue
            if (applyToDatabase(dbFile, dbTargets, pngByShortcut)) anyUpdated = true
        }
        if (anyUpdated || !digestMatches) {
            digestFile.writeText(currentDigest)
        }
    }

    fun restore(stateDir: File) {
        runCatching { cleanupLegacyOverlays(stateDir) }
        for (dbFile in discoverLauncherDatabases()) {
            runCatching { restoreDatabase(dbFile) }
        }
        File(stateDir, SHORTCUTS_DIGEST).delete()
    }

    internal fun parseComponentClass(intentUri: String?): String? {
        if (intentUri.isNullOrEmpty()) return null
        val match = componentPattern.find(intentUri) ?: return null
        val pkg = match.groupValues[1].trim()
        val rawCls = match.groupValues[2].trim()
        if (pkg.isEmpty() || rawCls.isEmpty()) return null
        return if (rawCls.startsWith('.')) pkg + rawCls else rawCls
    }

    internal fun iconEntryCandidates(pkg: String, componentClass: String?): List<String> = buildList {
        if (!componentClass.isNullOrEmpty()) {
            val cls = if (componentClass.startsWith('.')) pkg + componentClass else componentClass
            val stem = if (cls.startsWith("$pkg.")) cls else "$pkg#$cls"
            add("${ThemeIconZip.DRAWABLES}$stem.png")
        }
        add("${ThemeIconZip.DRAWABLES}$pkg.png")
    }

    private fun discoverLauncherDatabases(): List<File> {
        val dir = File(LAUNCHER_DB_DIR)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && launcherDbPattern.matches(f.name) }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    private fun readShortcutsFromDb(dbFile: File): List<LauncherShortcut> {
        val attrs = runCatching { Os.lstat(dbFile.path) }.getOrNull()
        val selinux = runCatching { Os.getxattr(dbFile.path, "security.selinux") }.getOrNull()
        val results = linkedSetOf<LauncherShortcut>()
        try {
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val sql = "SELECT iconPackage, iconResource, intent FROM favorites " +
                    "WHERE itemType = 1 AND iconPackage IS NOT NULL AND iconPackage != '' " +
                    "AND iconResource IS NOT NULL AND iconResource != ''"
                db.rawQuery(sql, null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val pkg = cursor.getString(0)?.trim().orEmpty()
                        val iconRes = cursor.getString(1)?.trim().orEmpty()
                        val intentUri = cursor.getString(2)
                        if (!packagePattern.matches(pkg) || !resourcePattern.matches(iconRes)) continue
                        results += LauncherShortcut(pkg, parseComponentClass(intentUri), iconRes)
                    }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        } finally {
            if (attrs != null) {
                restoreDbSidecarAttributes(dbFile, attrs.st_uid, attrs.st_gid, attrs.st_mode and 511, selinux)
            }
        }
        return results.toList()
    }

    private fun needsDbUpdate(dbFile: File, targets: List<LauncherShortcut>): Boolean {
        if (targets.isEmpty()) return false
        return runCatching {
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val sql = "SELECT COUNT(*) FROM favorites WHERE itemType = 1 AND iconPackage = ? " +
                    "AND iconResource = ? AND (iconType != 1 OR icon IS NULL)"
                targets.any { target ->
                    db.rawQuery(sql, arrayOf(target.pkg, target.iconResource)).use { cursor ->
                        cursor.moveToFirst() && cursor.getInt(0) > 0
                    }
                }
            }
        }.getOrDefault(false)
    }

    private fun applyToDatabase(
        dbFile: File,
        targets: List<LauncherShortcut>,
        pngByShortcut: Map<LauncherShortcut, ByteArray>,
    ): Boolean {
        val attrs = Os.lstat(dbFile.path)
        val selinux = runCatching { Os.getxattr(dbFile.path, "security.selinux") }.getOrNull()
        var updatedRows = 0
        try {
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.beginTransaction()
                try {
                    for (target in targets) {
                        val pngBytes = pngByShortcut[target] ?: continue
                        val values = ContentValues().apply {
                            put("iconType", 1)
                            put("icon", pngBytes)
                        }
                        updatedRows += db.update(
                            "favorites",
                            values,
                            "itemType = 1 AND iconPackage = ? AND iconResource = ?",
                            arrayOf(target.pkg, target.iconResource),
                        )
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                runCatching { db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
            }
        } finally {
            restoreDbSidecarAttributes(dbFile, attrs.st_uid, attrs.st_gid, attrs.st_mode and 511, selinux)
        }
        return updatedRows > 0
    }

    private fun restoreDatabase(dbFile: File) {
        val attrs = Os.lstat(dbFile.path)
        val selinux = runCatching { Os.getxattr(dbFile.path, "security.selinux") }.getOrNull()
        try {
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.beginTransaction()
                try {
                    val values = ContentValues().apply {
                        put("iconType", 0)
                        putNull("icon")
                    }
                    db.update(
                        "favorites",
                        values,
                        "itemType = 1 AND iconType = 1 AND iconResource IS NOT NULL AND iconResource != ''",
                        null,
                    )
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                runCatching { db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
            }
        } finally {
            restoreDbSidecarAttributes(dbFile, attrs.st_uid, attrs.st_gid, attrs.st_mode and 511, selinux)
        }
    }

    private fun restoreDbSidecarAttributes(
        dbFile: File,
        uid: Int,
        gid: Int,
        mode: Int,
        selinux: ByteArray?,
    ) {
        val files = listOf(dbFile, File("${dbFile.path}-wal"), File("${dbFile.path}-shm"))
        for (file in files) {
            if (!file.exists()) continue
            runCatching {
                Os.chown(file.path, uid, gid)
                Os.chmod(file.path, mode)
                if (selinux != null && selinux.isNotEmpty()) {
                    Os.setxattr(file.path, "security.selinux", selinux, 0)
                }
            }
        }
    }

    private fun cleanupLegacyOverlays(stateDir: File) {
        val ids = linkedSetOf<Pair<String, String>>()
        val record = File(stateDir, LEGACY_OVERLAYS_RECORD)
        if (record.isFile) {
            record.readLines().map(String::trim).filter { it.isNotEmpty() }.forEach { line ->
                if (':' in line) {
                    val owner = line.substringBefore(':')
                    val name = line.substringAfter(':')
                    if (name.startsWith(LEGACY_OVERLAY_PREFIX)) ids.add(owner to name)
                }
            }
        }
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "overlay") as IBinder
        val om = Class.forName("android.content.om.IOverlayManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
        val all = om.javaClass.getMethod("getAllOverlays", Int::class.javaPrimitiveType).invoke(om, 0) as? Map<*, *>
        all?.values?.forEach { list ->
            (list as? List<*>)?.forEach { info ->
                if (info == null) return@forEach
                val pkg = info.javaClass.getField("packageName").get(info) as? String
                val name = info.javaClass.getField("overlayName").get(info) as? String
                if (pkg == LEGACY_OVERLAY_OWNER && name != null && name.startsWith(LEGACY_OVERLAY_PREFIX)) {
                    ids.add(pkg to name)
                }
            }
        }
        if (ids.isNotEmpty()) {
            val txBuilderCls = Class.forName("android.content.om.OverlayManagerTransaction\$Builder")
            val txBuilder = txBuilderCls.getDeclaredConstructor().newInstance()
            val txUnreg = txBuilderCls.getMethod("unregisterFabricatedOverlay", OverlayIdentifier::class.java)
            val txBuild = txBuilderCls.getMethod("build")
            val idCtor = OverlayIdentifier::class.java.getDeclaredConstructor(String::class.java, String::class.java)
            for ((owner, name) in ids) {
                txUnreg.invoke(txBuilder, idCtor.newInstance(owner, name))
            }
            val tx = txBuild.invoke(txBuilder) as OverlayManagerTransaction
            om.javaClass.getMethod("commit", OverlayManagerTransaction::class.java).invoke(om, tx)
        }
        record.delete()
        File(stateDir, LEGACY_OVERLAYS_DIGEST).delete()
    }

    /**
     * Ensures shortcut PNGs stored in `launcher*.db` are opaque so `com.miui.home`'s white
     * shortcut backing plate cannot bleed through or trigger legacy border shrinking.
     */
    private fun flattenForShortcutIcon(pngBytes: ByteArray): ByteArray {
        val src = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size) ?: return pngBytes
        try {
            val w = src.width
            val h = src.height
            if (w <= 0 || h <= 0) return pngBytes
            val sample = src.getPixel((w / 8).coerceIn(0, w - 1), (h / 8).coerceIn(0, h - 1))
            if (Color.alpha(sample) >= 250 && Color.alpha(src.getPixel(0, 0)) >= 250) return pngBytes
            val luma = 0.2126 * Color.red(sample) + 0.7152 * Color.green(sample) + 0.0722 * Color.blue(sample)
            val backdrop = if (luma < 128.0) Color.rgb(36, 40, 46) else Color.rgb(232, 236, 240)
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(out)
                canvas.drawColor(backdrop)
                canvas.drawBitmap(src, 0f, 0f, null)
                val bytes = ByteArrayOutputStream()
                check(out.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                return bytes.toByteArray()
            } finally {
                out.recycle()
            }
        } finally {
            src.recycle()
        }
    }
}
