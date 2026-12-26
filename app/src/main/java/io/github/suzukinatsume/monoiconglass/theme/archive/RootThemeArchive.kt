package io.github.suzukinatsume.monoiconglass.theme.archive

import io.github.suzukinatsume.monoiconglass.config.AccentChoice
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveProtocol.ASSET
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveProtocol.ERROR
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveProtocol.MARKER
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveProtocol.ROOT_DENIED
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveProtocol.WARNING
import java.io.DataInputStream
import java.io.InputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit

/** Fixed root entry point, launched by name through app_process. */
@Keep
object RootThemeArchive {
    @JvmStatic
    fun main(args: Array<String>) {
        val uid = Process.myUid()
        if (uid != 0) {
            println(MARKER + ROOT_DENIED + "Root theme helper ran without root privileges (UID $uid)")
            return
        }
        if (args.singleOrNull() != "session") return
        val input = DataInputStream(System.`in`.buffered())
        println(MARKER + "READY")
        System.out.flush()
        // One helper per sync. Never hold the filesystem lock while awaiting the
        // next command (the UI process may still be rendering a large patch).
        repeat(20) {
            if (input.read() != 1) return
            val verb = input.readUTF()
            val frame = ThemeSessionFrame(input, input.readLong())
            val answer = execute(verb, frame)
            println(MARKER + answer)
            System.out.flush()
            if (frame.remaining != 0L) return
        }
    }

    private fun execute(verb: String, input: InputStream): String {
        return try {
            // A user switch can happen between two requests of the same sync.
            val user = ProcessBuilder("/system/bin/cmd", "activity", "get-current-user").start()
            try {
                check(user.waitFor(5, TimeUnit.SECONDS) && user.exitValue() == 0 &&
                    user.inputStream.bufferedReader().use { it.readLine() } == "0") {
                    "Cannot verify active Android user 0"
                }
            } finally {
                if (user.isAlive) user.destroyForcibly()
            }
            if (verb == "package-list") {
                // Same user as the theme archive. Return names only, never APK paths.
                val process = ProcessBuilder("/system/bin/cmd", "package", "list", "packages", "--user", "0").start()
                try {
                    val names = process.inputStream.bufferedReader().useLines { lines ->
                        lines.filter { it.startsWith("package:") }.map { it.removePrefix("package:") }
                            .filter { it.length in 1..255 }.take(32768).toList()
                    }
                    check(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0)
                    check(names.size in 1 until 32768)
                    names.forEach { println(ASSET + it) }
                    return names.size.toString()
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            }
            if (verb == "shortcut-list") {
                val shortcuts = runCatching { RootShellAppIcons.listShortcuts() }.getOrDefault(emptyList())
                shortcuts.forEach { println(ASSET + "${it.pkg}\t${it.componentClass.orEmpty()}\t${it.iconResource}") }
                return shortcuts.size.toString()
            }
            require(verb in setOf("full", "force-full", "update", "restore", "status", "accept", "recoverable", "recover",
                "reconcile-icon-mode", "refresh-icons", "large-list", "large-apply", "large-restore",
                "accent-apply", "accent-restore")) { "Unknown root theme operation" }
            val themeDir = File("/data/system/theme")
            require(themeDir.canonicalFile == themeDir && themeDir.isDirectory) { "HyperOS theme directory unavailable" }
            val stateDir = File("/data/system/monoicon-theme")
            Os.umask(63) // 0077
            try {
                Os.mkdir(stateDir.path, 448) // 0700
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EEXIST) throw e
            }
            val stat = Os.lstat(stateDir.path)
            require(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == 0 && (stat.st_mode and 511) == 448) {
                "Private theme workspace must be a root-owned directory with permissions 0700"
            }
            val lock = File(stateDir, "lock")
            require(!Files.exists(lock.toPath(), NOFOLLOW_LINKS) || Files.isRegularFile(lock.toPath(), NOFOLLOW_LINKS)) {
                "Private theme workspace lock is not a regular file"
            }
            RandomAccessFile(lock, "rw").use { file ->
                file.channel.lock().use {
                    try {
                        retireLegacyLauncherIcons()
                    } catch (e: Exception) {
                        println(WARNING + "Could not retire previous launcher icons: " + ThemeArchiveProtocol.exceptionDetail(e))
                    }
                    // Persist the directory entry before the first journal can protect a rename.
                    if (!File(stateDir, "state-v1").exists()) syncDirectory(checkNotNull(stateDir.parentFile))
                    val store = ThemeArchiveStore(File(themeDir, "icons"), stateDir, ::preserveAttributes,
                        ::syncDirectory, { refreshIcons(stateDir) }, ::readDefaultIcon, ::writeDefaultIcon)
                    store.cleanInterruptedWork()
                    when (verb) {
                        "large-list", "large-apply", "large-restore" -> largeIcons(verb, stateDir, store, input)
                        "accent-apply" -> {
                            val raw = input.readBytes().toString(Charsets.UTF_8).trim()
                            val choice = AccentChoice.decode(raw)
                            // Scope the priority increase to the explicitly requested root transaction.
                            val previousPriority = android.os.Process.getThreadPriority(android.os.Process.myTid())
                            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
                            try {
                                RootSystemAccent.apply(stateDir, choice).toString()
                            } finally {
                                runCatching { android.os.Process.setThreadPriority(previousPriority) }
                            }
                        }
                        "accent-restore" -> {
                            RootSystemAccent.restore(stateDir)
                            "OK"
                        }
                        "status" -> store.status().name
                        "accept" -> {
                            store.acceptCurrentTheme()
                            "OK"
                        }
                        "restore" -> {
                            runCatching { RootSystemAccent.restore(stateDir) }
                            runCatching { RootShellAppIcons.restore(stateDir) }
                            ThemeArchiveProtocol.encode(store.restore())
                        }
                        "reconcile-icon-mode" -> ThemeArchiveProtocol.encode(store.reconcileIconMode())
                        "refresh-icons" -> ThemeArchiveProtocol.encode(store.reconcileIconMode(forceRefresh = true))
                        "recoverable" -> if (store.canRecoverMissingOriginal()) "1" else "0"
                        "recover" -> {
                            runCatching { RootShellAppIcons.restore(stateDir) }
                            ThemeArchiveProtocol.encode(store.recoverMissingOriginal())
                        }
                        else -> {
                            val patch = File.createTempFile("patch-", ".zip", stateDir)
                            try {
                                patch.outputStream().use { out ->
                                    val buffer = ByteArray(64 * 1024)
                                    var total = 0L
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count == -1) break
                                        total += count
                                        require(total <= ThemeIconZip.MAX_ARCHIVE) { "Theme patch exceeds the size limit" }
                                        out.write(buffer, 0, count)
                                    }
                                }
                                val result = store.apply(patch, full = verb != "update", force = verb == "force-full")
                                if (result.refreshSucceeded) {
                                    runCatching { RootShellAppIcons.sync(stateDir, File(themeDir, "icons")) }.onFailure {
                                        println(WARNING + "Shell app icon overlay sync failed: " + ThemeArchiveProtocol.exceptionDetail(it))
                                    }
                                }
                                ThemeArchiveProtocol.encode(result)
                            } finally {
                                patch.delete()
                            }
                        }
                    }
                }
            }
        } catch (_: ThemeArchiveConflictException) {
            "EXTERNAL"
        } catch (e: Exception) {
            ERROR + ThemeArchiveProtocol.exceptionDetail(e)
        }
    }

    internal fun largeIcons(
        verb: String, stateDir: File, archive: ThemeArchiveStore, input: InputStream,
        desktop: File = File(LargeIconResources.DESKTOP),
    ): String {
        // Set preparation (including Original mode) precedes installation of the first archive.
        // Listing only reads the desktop resources. Re-scan and validate again on apply.
        if (verb == "large-list") {
            val catalog = LargeIconResources.scan(desktop)
            catalog.forEach { println(ASSET + LargeIconPatch.describe(it)) }
            return catalog.size.toString()
        }
        require(verb == "large-apply" || verb == "large-restore")
        val store = LargeIconFileStore(desktop, File(stateDir, "large-files"), ::preserveAttributes, ::syncDirectory)
        if (verb == "large-restore") {
            store.restoreExcept(emptySet())
        } else {
            if (archive.status() != ThemeArchiveStatus.ACTIVE) throw ThemeArchiveConflictException()
            val catalog = LargeIconResources.scan(desktop)
            // Private fixed scratch directory, shared only by serialized root operations.
            val work = File(stateDir, "large-patch")
            if (work.exists()) check(work.deleteRecursively()) { "Could not clear the previous large-icon staging directory" }
            check(work.mkdir()) { "Could not create the large-icon staging directory" }
            try {
                LargeIconPatch.apply(input, catalog, store, work) {
                    if (archive.status() != ThemeArchiveStatus.ACTIVE) throw ThemeArchiveConflictException()
                    check(catalog == LargeIconResources.scan(desktop)) { "Large-icon selection changed" }
                }
            } finally {
                work.deleteRecursively()
            }
        }
        val pending = store.needsRefresh()
        val result = if (verb == "large-apply") {
            archive.reconcileIconMode(forceRefresh = pending)
        } else {
            val failure = if (pending) refreshIcons(stateDir) else null
            ThemeArchiveResult(pending, failure == null, failure, refreshSent = pending && failure == null)
        }
        if (pending && result.refreshSucceeded) store.markRefreshed()
        return ThemeArchiveProtocol.encode(result.copy(changed = pending || result.changed))
    }

    // HyperOS Theme Manager uses 1 for a third-party icon module. The launcher can then
    // retain each PNG's own alpha outline when handing the returning app back to its icon.
    private const val DEFAULT_ICON = "is_default_icon"

    private fun readDefaultIcon(): String? = when (val value = iconSetting("get", "global", DEFAULT_ICON)) {
        "null" -> null
        "0", "1" -> value
        else -> throw IOException("Unexpected $DEFAULT_ICON value: ${value.take(200)}")
    }

    private fun writeDefaultIcon(value: String?) {
        if (value == null) iconSetting("delete", "global", DEFAULT_ICON)
        else iconSetting("put", "global", DEFAULT_ICON, value)
    }

    private fun iconSetting(vararg arguments: String): String {
        val process = ProcessBuilder("/system/bin/settings", *arguments).redirectErrorStream(true).start()
        try {
            process.outputStream.close()
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw IOException("Timed out accessing $DEFAULT_ICON")
            val output = process.inputStream.use { it.readNBytes(512).decodeToString().trim() }
            if (process.exitValue() != 0) {
                throw IOException("Cannot access $DEFAULT_ICON (settings exit ${process.exitValue()}). ${output.take(200)}".trimEnd())
            }
            return output
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun preserveAttributes(reference: File, staged: File): Unit = try {
        val attrs = Os.lstat(reference.path)
        val stagedAttrs = Os.lstat(staged.path)
        val mode = when {
            OsConstants.S_ISDIR(stagedAttrs.st_mode) -> 493 /* 0755 */
            OsConstants.S_ISDIR(attrs.st_mode) -> 420 /* 0644 */
            else -> attrs.st_mode and 511
        }
        val labelKey = "security.selinux"
        val label = Os.getxattr(reference.path, labelKey)
        require(label.isNotEmpty()) { "Cannot identify the system theme's SELinux label" }
        Os.chown(staged.path, attrs.st_uid, attrs.st_gid)
        Os.chmod(staged.path, mode)
        if (!Os.getxattr(staged.path, labelKey).contentEquals(label)) {
            Os.setxattr(staged.path, labelKey, label, 0)
        }
        val applied = Os.lstat(staged.path)
        check(applied.st_uid == attrs.st_uid && applied.st_gid == attrs.st_gid &&
            (applied.st_mode and 511) == mode && Os.getxattr(staged.path, labelKey).contentEquals(label)) {
            "Unable to match active theme permissions or SELinux label"
        }
    } catch (e: ErrnoException) {
        throw IOException("Could not copy system theme permissions or SELinux label", e)
    }

    private fun syncDirectory(dir: File): Unit = try {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) { "Cannot sync a non-directory theme path: ${dir.path}" }
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    } catch (e: ErrnoException) {
        throw IOException("Could not sync theme directory ${dir.path}", e)
    }

    /** Publish the icon module flag through the same framework configuration that theme consumers
     * observe. Failure leaves a durable pending refresh that the next apply/restore retries. */
    private fun refreshIcons(stateDir: File): String? = ThemeIconRefresh.request(
        broadcast = { broadcastThemeChange(stateDir) },
        warn = { operation, error ->
            println(WARNING + "$operation: ${ThemeArchiveProtocol.exceptionDetail(error)}")
        },
    )

    private fun broadcastThemeChange(stateDir: File) {
        val output = File.createTempFile("broadcast-", ".txt", stateDir)
        try {
            val broadcast = ProcessBuilder("/system/bin/am", "broadcast", "--user", "0", "-a",
                "miui.intent.action.ACTION_THEME_CHANGED").redirectErrorStream(true)
                .redirectOutput(output).start()
            try {
                if (!broadcast.waitFor(15, TimeUnit.SECONDS)) throw IOException("Timed out after 15 s")
                if (broadcast.exitValue() != 0) {
                    val detail = output.inputStream().use { it.readNBytes(512).decodeToString().trim().replace('\n', ' ') }
                    throw IOException("am exit ${broadcast.exitValue()}: $detail")
                }
            } finally {
                if (broadcast.isAlive) broadcast.destroyForcibly()
            }
        } finally {
            output.delete()
        }
    }
}
