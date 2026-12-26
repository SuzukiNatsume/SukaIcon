package io.github.suzukinatsume.monoiconglass.theme.archive

import io.github.suzukinatsume.monoiconglass.config.AccentChoice
import android.content.Context
import android.os.Process
import io.github.suzukinatsume.monoiconglass.logging.logw
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveProtocol.ASSET
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveProtocol.ENTERED
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveProtocol.WARNING
import java.io.File
import java.io.IOException
import java.io.BufferedReader
import java.io.DataOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import io.github.suzukinatsume.monoiconglass.theme.archive.ThemeArchiveProtocol.MARKER
import java.util.concurrent.TimeUnit

/** Blocking module-process API. Only the installed APK path and fixed verb enter the root
 * command. Rendered images are passed as a ZIP on stdin, never as root-readable filenames. */
object ThemeArchiveInstaller {
    fun apply(context: Context, icons: Map<String, Map<String, File>>, full: Boolean, force: Boolean = false): ThemeArchiveResult {
        val patch = File.createTempFile("monoicon-theme-", ".zip", context.cacheDir)
        return try {
            ThemeIconZip.writePatch(patch, icons)
            val verb = when {
                full && force -> "force-full"
                full -> "full"
                else -> "update"
            }
            ThemeArchiveProtocol.result(call(context, verb, patch))
        } finally {
            patch.delete()
        }
    }

    fun restore(context: Context): ThemeArchiveResult = ThemeArchiveProtocol.result(call(context, "restore"))
    fun status(context: Context) = ThemeArchiveStatus.valueOf(call(context, "status"))
    internal fun reconcileIconMode(context: Context, forceRefresh: Boolean): ThemeArchiveResult =
        ThemeArchiveProtocol.result(call(context, if (forceRefresh) "refresh-icons" else "reconcile-icon-mode"))
    fun acceptCurrentTheme(context: Context) { call(context, "accept") }
    fun canRecoverMissingOriginal(context: Context): Boolean = call(context, "recoverable") == "1"
    fun recoverMissingOriginal(context: Context): ThemeArchiveResult = ThemeArchiveProtocol.result(call(context, "recover"))

    /** Only supplement a restricted catalog during an existing, authorized theme sync. */
    internal fun packageCatalog(): Set<String> {
        val session = current.get() ?: return emptySet()
        val lines = session.request("package-list", null).lines()
        val names = lines.dropLast(1).map { it.removePrefix(ASSET) }.toSet()
        check(names.size == lines.last().toInt()) { "Incomplete APK catalog" }
        return names
    }

    /** Lists resource-backed `itemType = 1` desktop shortcuts during an active sync session. */
    internal fun shortcutCatalog(): List<LauncherShortcut> {
        val session = current.get() ?: return emptyList()
        return runCatching {
            val lines = session.request("shortcut-list", null).lines()
            val items = lines.dropLast(1).mapNotNull { line ->
                val parts = line.removePrefix(ASSET).split('\t')
                if (parts.size != 3) return@mapNotNull null
                val pkg = parts[0].trim()
                val cls = parts[1].trim().takeIf { it.isNotEmpty() }
                val res = parts[2].trim()
                if (pkg.isEmpty() || res.isEmpty()) null else LauncherShortcut(pkg, cls, res)
            }
            check(items.size == lines.last().toInt()) { "Incomplete shortcut catalog" }
            items
        }.getOrDefault(emptyList())
    }

    internal fun largeIconCatalog(context: Context): List<LargeIconResources.Asset> {
        val assets = mutableListOf<LargeIconResources.Asset>()
        val lines = call(context, "large-list").lines()
        lines.dropLast(1).forEach {
            check(assets.size < LargeIconResources.MAX_FILES) { "Large-icon catalog contains too many files" }
            assets += LargeIconPatch.parse(it.removePrefix(ASSET))
        }
        val expected = lines.last().toInt()
        check(expected == assets.size) { "Large-icon catalog is incomplete" }
        return assets
    }

    internal fun applyLargeIcons(context: Context, patch: File) =
        ThemeArchiveProtocol.result(call(context, "large-apply", patch))

    internal fun restoreLargeIcons(context: Context) = ThemeArchiveProtocol.result(call(context, "large-restore"))

    internal fun applySystemAccent(
        context: Context,
        choice: AccentChoice,
    ): Int {
        val payload = File.createTempFile("monoicon-accent-", ".txt", context.cacheDir)
        return try {
            payload.writeText(choice.encode(), Charsets.UTF_8)
            call(context, "accent-apply", payload).trim().toIntOrNull() ?: 0
        } finally {
            payload.delete()
        }
    }

    internal fun restoreSystemAccent(context: Context) {
        call(context, "accent-restore")
    }

    private val current = ThreadLocal<Session>()

    internal fun <T> withSession(context: Context, block: () -> T): T {
        check(current.get() == null)
        val session = Session(context)
        current.set(session)
        try {
            return block()
        } finally {
            current.remove()
            session.close()
        }
    }

    private fun call(context: Context, verb: String, patch: File? = null): String =
        current.get()?.request(verb, patch) ?: withSession(context) { current.get()!!.request(verb, patch) }

    /** Only fixed verbs and bounded patch bytes cross the pipe. No privileged socket
     * or persistent daemon. A failed request is never replayed on a new connection. */
    private class Session(private val context: Context) {
        private val io = Executors.newSingleThreadExecutor()
        @Volatile private var child: java.lang.Process? = null
        private lateinit var output: DataOutputStream
        private lateinit var reader: BufferedReader

        fun request(verb: String, patch: File?): String {
            val result = io.submit<String> {
                if (child == null) open()
                output.writeByte(1)
                output.writeUTF(verb)
                output.writeLong(patch?.length() ?: 0)
                patch?.inputStream()?.use { it.copyTo(output, 64 * 1024) }
                output.flush()
                val assets = StringBuilder()
                var line = reader.readLine()
                while (line != null) {
                    when {
                        line.startsWith(WARNING) -> logw("MonoIcon.Theme", line.removePrefix(WARNING))
                        line.startsWith(ASSET) -> {
                            check((verb == "large-list" || verb == "package-list" || verb == "shortcut-list") && assets.length + line.length < 4194304)
                            assets.appendLine(line)
                        }
                        line.startsWith(MARKER) -> return@submit assets.append(
                            ThemeArchiveProtocol.reply(0, line, true)).toString()
                    }
                    line = reader.readLine()
                }
                throw IOException("Theme helper exited during $verb")
            }
            return try {
                result.get(60, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } catch (e: TimeoutException) {
                child?.destroyForcibly()
                throw ThemeArchiveOperationException(ThemeArchiveFailureKind.ROOT_TIMEOUT,
                    "Root theme operation $verb timed out after 60 s", e)
            }
        }

        private fun open() {
            if (Process.myUid() / 100000 != 0) throw ThemeArchiveOperationException(
                ThemeArchiveFailureKind.ROOT_SESSION, "The global system theme belongs to Android user 0")
            val apk = context.applicationInfo.sourceDir
            require(apk.startsWith("/data/app/") && apk.endsWith("/base.apk") && File(apk).canonicalPath == apk)
            val quoted = "'" + apk.replace("'", "'\\''") + "'"
            val command = "echo $ENTERED\nexec env CLASSPATH=$quoted /system/bin/app_process /system/bin " +
                "io.github.suzukinatsume.monoiconglass.theme.archive.RootThemeArchive session"
            for (args in listOf(listOf("su", "-M", "-c", command),
                listOf("su", "-c", ThemeRootMount.guard + "\n" + command))) {
                val process = try {
                    ProcessBuilder(args).redirectErrorStream(true).start()
                } catch (e: IOException) {
                    throw ThemeArchiveOperationException(ThemeArchiveFailureKind.ROOT_UNAVAILABLE, "Cannot start su", e)
                }
                child = process
                reader = process.inputStream.bufferedReader()
                val lines = StringBuilder()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == MARKER + "READY") {
                        output = DataOutputStream(process.outputStream.buffered())
                        return
                    }
                    if (lines.length < 4096) lines.appendLine(line)
                }
                val code = process.waitFor()
                val message = lines.toString()
                if ("-M" in args && ThemeRootMount.unsupportedOption(code, message, ENTERED)) continue
                ThemeArchiveProtocol.reply(code, message, message.contains(ENTERED))
                error("Invalid theme session handshake")
            }
        }

        fun close() {
            io.shutdownNow()
            child?.let {
                runCatching { it.outputStream.close() }
                if (!it.waitFor(500, TimeUnit.MILLISECONDS)) it.destroyForcibly()
                runCatching { it.inputStream.close() }
            }
        }
    }
}
