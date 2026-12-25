package moe.shizuku.manager.module

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService

/**
 * AxManager plugins share a persistent working tree across invocations. The tree is
 * separate from the installed ZIP, scoped to the verified execution UID and to an
 * app-generated installation token. Legacy ADB modules retain disposable snapshots.
 *
 * All mutations of installation tokens and runtime preparation happen under storageMutex.
 */
internal object AxPluginRuntime {
    const val TOKEN_FILE = ".shevery-ax-generation"
    const val ARCHIVE_FILE = ".shevery-ax-archive.zip"
    const val ACTIVE_FILE = ".shevery-ax-active"
    const val API_VERSION = 30000
    private val tokenPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val active = mutableMapOf<String, Int>()

    fun token(directory: File): String? = directory.resolve(TOKEN_FILE).takeIf { it.isFile && it.length() == 36L }
        ?.readText()?.takeIf(tokenPattern::matches)

    fun newToken(directory: File): String = UUID.randomUUID().toString().also {
        directory.resolve(TOKEN_FILE).writeText(it)
        directory.resolve(ACTIVE_FILE).delete()
    }

    fun ensureToken(directory: File): String = token(directory) ?: newToken(directory)

    fun checkIdle(module: AdbModule) {
        val generation = token(module.directory) ?: return
        synchronized(active) {
            check((active[generation] ?: 0) == 0) { "Wait for the plugin's running commands to finish." }
        }
    }

    fun acquire(generation: String): () -> Unit {
        synchronized(active) { active[generation] = (active[generation] ?: 0) + 1 }
        return {
            synchronized(active) {
                val remaining = (active[generation] ?: 1) - 1
                if (remaining <= 0) active.remove(generation) else active[generation] = remaining
            }
        }
    }

    private fun root(module: AdbModule, uid: Int): File = when (uid) {
        0 -> File("/data/adb/shevery-ax-${Process.myUid()}")
        2000 -> File("/data/local/tmp/shevery-ax-${Process.myUid()}")
        else -> {
            check(uid == Process.myUid())
            module.directory.parentFile!!.parentFile!!.resolve("ax_plugin_runtime")
        }
    }

    fun directory(module: AdbModule, uid: Int, generation: String): File {
        require(tokenPattern.matches(generation) && AdbModuleManager.isValidModuleId(module.id))
        return root(module, uid).resolve("plugin-$generation/plugins/${module.id}")
    }

    private fun runtimeRoot(directory: File): File = directory.parentFile!!.parentFile!!

    private fun command(service: IShizukuService, script: String, args: List<String>, env: Array<String>? = null,
                        cwd: File? = null, argv0: String = "sh"): IRemoteProcess =
        service.newProcess((listOf("sh", "-c", script, argv0) + args).toTypedArray(), env,
            if (service.uid == Process.myUid()) checkNotNull(cwd).absolutePath else "/data/local/tmp")

    private fun control(service: IShizukuService, script: String, args: List<String>, cwd: File,
                        timeout: Long = 10, env: Array<String>? = null, argv0: String = "sh"): Int {
        val process = command(service, script, args, env, cwd, argv0)
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(process.outputStream).close()
            check(process.waitForTimeout(timeout, TimeUnit.SECONDS.name)) { "Plugin runtime operation timed out." }
            return process.exitValue()
        } finally {
            runCatching { process.destroy() }
        }
    }

    suspend fun prepare(module: AdbModule, service: IShizukuService, boot: Boolean): Pair<File, () -> Unit> {
        val generation = ensureToken(module.directory)
        val uid = service.uid
        val directory = directory(module, uid, generation)
        val root = root(module, uid)
        val name = "plugin-$generation"
        val args = listOf(root.absolutePath, name, uid.toString(), module.id)
        val status = control(service, probeScript, args, module.directory)
        if (status != 0) {
            check(status == 3) { "Unsafe or inaccessible AxManager runtime." }
            val process = command(service, stageScript, args, cwd = module.directory)
            try {
                coroutineScope {
                    val writer = async(Dispatchers.IO) {
                        ParcelFileDescriptor.AutoCloseOutputStream(process.outputStream).buffered().use {
                            ModuleSnapshot(module.directory, uid).writeTo(it)
                        }
                    }
                    try {
                        check(process.waitForTimeout(30, TimeUnit.SECONDS.name) && process.exitValue() == 0) {
                            "Cannot stage AxManager plugin files."
                        }
                        writer.await()
                    } finally {
                        runCatching { process.destroy() }
                    }
                }
                // Keep the original ZIP available to the installer and use the selected UID.
                val env = environment(module, directory, uid)
                check(control(service, customizeScript, emptyList(), directory, 60, env, directory.resolve("customize.sh").absolutePath) == 0) {
                    "AxManager customize.sh failed. The plugin was not activated."
                }
                check(control(service, readyScript, args, module.directory) == 0) { "Cannot activate AxManager plugin." }
            } catch (e: Exception) {
                runCatching { control(service, removeScript, args, module.directory) }
                throw e
            } finally {
                runCatching { process.destroy() }
            }
        }
        // A private marker records that removal will require this exact UID.
        module.directory.resolve(ACTIVE_FILE).writeText(uid.toString())
        if (boot) {
            check(control(service, bootScript, emptyList(), directory, 45, environment(module, directory, uid), directory.resolve("post-fs-data.sh").absolutePath) == 0) {
                "AxManager post-fs-data.sh failed."
            }
        }
        return directory to acquire(generation)
    }

    /** Stop descendants that retain this generation's inherited process marker. */
    fun stop(module: AdbModule) {
        checkIdle(module)
        val generation = token(module.directory) ?: return
        val marker = module.directory.resolve(ACTIVE_FILE)
        if (!marker.isFile) return
        val service = ModuleSettings.getModulePrivilege(module.id).service()
        check(marker.readText().toIntOrNull() == service.uid) { "Start the original execution mode to stop this plugin." }
        check(control(service, stopScript, listOf(generation, service.uid.toString()), module.directory) == 0) {
            "Unable to stop plugin processes."
        }
        val args = listOf(root(module, service.uid).absolutePath, "plugin-$generation", service.uid.toString(), module.id)
        check(control(service, clearBootScript, args, module.directory) == 0) { "Unable to reset plugin boot marker." }
    }

    /** Called before replacing, changing UID or removing an installed plugin. */
    fun retire(module: AdbModule, uninstall: Boolean) {
        checkIdle(module)
        val generation = token(module.directory) ?: return
        val marker = module.directory.resolve(ACTIVE_FILE)
        if (!marker.isFile) return
        val privilege = ModuleSettings.getModulePrivilege(module.id)
        val service = privilege.service()
        check(marker.readText().toIntOrNull() == service.uid) { "Start the plugin's original execution mode to remove its runtime." }
        val directory = directory(module, service.uid, generation)
        val args = listOf(root(module, service.uid).absolutePath, "plugin-$generation", service.uid.toString(), module.id)
        val status = control(service, probeScript, args, module.directory)
        check(status == 0 || status == 3) { "Unsafe or inaccessible AxManager runtime." }
        if (status == 0) stop(module)
        if (status == 0 && uninstall) {
            check(control(service, uninstallScript, emptyList(), directory, 45, environment(module, directory, service.uid), directory.resolve("uninstall.sh").absolutePath) == 0) {
                "AxManager uninstall.sh failed."
            }
        }
        if (status == 0 && uninstall) stop(module)
        check(control(service, removeScript, args, module.directory) == 0) { "Cannot remove AxManager runtime." }
        marker.delete()
    }

    fun environment(module: AdbModule, directory: File, uid: Int): Array<String> {
        val base = runtimeRoot(directory)
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val arch = when (abi) {
            "arm64-v8a" -> "arm64"
            "armeabi-v7a", "armeabi" -> "arm"
            "x86_64" -> "x64"
            else -> "x86"
        }
        return arrayOf(
            "AXERON=true", "AXERONVER=$API_VERSION", "AXERON_PLUGIN=${module.id}",
            "SHEVERY_AX_GENERATION=${checkNotNull(token(module.directory))}",
            "AXERONDIR=${base.absolutePath}", "AXERONBIN=/system/bin",
            "AXERONXBIN=${directory.resolve("system/bin").absolutePath}",
            "AXERONLIB=${directory.resolve("lib").absolutePath}",
            "TMPDIR=${base.resolve("cache").absolutePath}", "ZIPFILE=${base.resolve("package.zip").absolutePath}",
            "MODDIR=${directory.absolutePath}", "MODPATH=${directory.absolutePath}",
            "MODID=${module.id}", "MODNAME=${module.name}", "MODAUTH=${module.author.orEmpty()}",
            "ARCH=$arch", "ABI=$abi", "ABI32=${Build.SUPPORTED_32_BIT_ABIS.firstOrNull().orEmpty()}",
            "IS64BIT=${arch == "arm64" || arch == "x64"}", "API=${Build.VERSION.SDK_INT}",
            "BOOTMODE=true", "HOSTNAME=axeron", "PATH=${AdbModuleManager.moduleExecutionPath(directory, uid == 2000)}"
        )
    }

    private val guard = $$"""
        set -eu
        exec >/dev/null 2>&1
        umask 077
        root=$1
        target=$root/$2
        [ ! -L "$root" ] || exit 1
        if [ ! -d "$root" ]; then mkdir "$root"; fi
        [ "$(stat -c '%u:%a' "$root")" = "$3:700" ] || exit 1
        [ ! -L "$target" ] || exit 1
    """.trimIndent()

    internal val probeScript = guard + "\n" + $$"""
        if [ ! -e "$target" ]; then exit 3; fi
        [ -d "$target" ] && [ "$(stat -c '%u:%a' "$target")" = "$3:700" ] || exit 1
        [ ! -L "$target/plugins" ] && [ ! -L "$target/plugins/$4" ] || exit 1
        [ -d "$target/plugins/$4" ] && [ -f "$target/.ready" ] || exit 3
    """.trimIndent()

    internal val stageScript = guard + "\n" + $$"""
        [ ! -e "$target" ] || { [ -d "$target" ] && [ "$(stat -c '%u:%a' "$target")" = "$3:700" ] && rm -rf "$target"; }
        mkdir "$target"
        cd "$target"
        cpio -i
        [ -f files/module.prop ]
        mkdir plugins cache logs
        if [ -f files/.shevery-ax-archive.zip ]; then mv files/.shevery-ax-archive.zip package.zip; fi
        mv files "plugins/$4"
    """.trimIndent()

    private val readyScript = guard + "\n" + $$"""
        [ -d "$target/plugins/$4" ] && [ ! -L "$target/plugins/$4" ]
        : > "$target/.ready"
    """.trimIndent()

    private val clearBootScript = guard + "\n" + $$"""
        [ ! -e "$target" ] || { [ -d "$target" ] && [ "$(stat -c '%u:%a' "$target")" = "$3:700" ] && rm -f "$target/.boot"; }
    """.trimIndent()

    internal val removeScript = guard + "\n" + $$"""
        [ ! -e "$target" ] || { [ -d "$target" ] && [ "$(stat -c '%u:%a' "$target")" = "$3:700" ] && rm -rf "$target"; }
    """.trimIndent()

    private val stopScript = $$"""
        exec >/dev/null 2>&1
        for signal in TERM KILL; do
            for proc in /proc/[0-9]*; do
                [ "$(stat -c '%u' "$proc" 2>/dev/null)" = "$2" ] || continue
                [ -r "$proc/environ" ] || continue
                tr '\000' '\n' < "$proc/environ" 2>/dev/null | grep -Fxq "SHEVERY_AX_GENERATION=$1" || continue
                kill "-$signal" "${proc##*/}" 2>/dev/null || :
            done
            [ "$signal" != TERM ] || sleep 1
        done
        exit 0
    """.trimIndent()

    internal val helpers = $$"""
        ui_print() { printf '%s\n' "$*"; }
        abort() { ui_print "$*"; exit 1; }
        grep_prop() { sed -n "s/^$1=//p" "${2:-$MODPATH/module.prop}" | head -n 1; }
        set_perm() { chown "$2:$3" "$1" 2>/dev/null || :; chmod "$4" "$1" || return; if [ -n "${5:-}" ]; then chcon "$5" "$1" 2>/dev/null || :; fi; }
        set_perm_recursive() { find "$1" -type d -exec chmod "$4" {} + && find "$1" -type f -exec chmod "$5" {} +; chown -R "$2:$3" "$1" 2>/dev/null || :; if [ -n "${6:-}" ]; then chcon -R "$6" "$1" 2>/dev/null || :; fi; }
    """.trimIndent()

    internal val customizeScript = "exec >/dev/null 2>&1\ncd \"\$MODDIR\" || exit 1\n" + helpers + "\n" + $$"""
        if [ -f customize.sh ]; then
            [ -f "$ZIPFILE" ] || abort "Original ZIP required. Reinstall this plugin."
            if grep -Eq '^[[:space:]]*SKIPUNZIP=1[[:space:]]*$' customize.sh; then
                find . -mindepth 1 -maxdepth 1 ! -name module.prop ! -name customize.sh -exec rm -rf -- {} + || exit 1
            fi
            . ./customize.sh
        fi
    """.trimIndent()

    internal val bootScript = "exec >/dev/null 2>&1\ncd \"\$MODDIR\" || exit 1\n" + helpers + "\n" + $$"""
        [ -f post-fs-data.sh ] || exit 0
        boot=$(cat /proc/sys/kernel/random/boot_id) || exit 1
        marker=$AXERONDIR/.boot
        [ "$(cat "$marker" 2>/dev/null)" != "$boot" ] || exit 0
        ( . ./post-fs-data.sh ) || exit $?
        printf '%s' "$boot" > "$marker"
    """.trimIndent()

    private val uninstallScript = "exec >/dev/null 2>&1\ncd \"\$MODDIR\" || exit 1\n" + helpers + "\n" + $$"""
        if [ -f uninstall.sh ]; then . ./uninstall.sh; fi
    """.trimIndent()
}
