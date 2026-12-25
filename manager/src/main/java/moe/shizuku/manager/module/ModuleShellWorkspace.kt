package moe.shizuku.manager.module

import android.os.ParcelFileDescriptor
import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** An ADB invocation owns its own generation until its remote process exits. */
internal class ModuleShellWorkspace private constructor(
    val directory: File,
    private val service: IShizukuService?,
    private val generation: String? = null,
    private val ownerUid: Int = Process.myUid(),
    private val release: (() -> Unit)? = null
) : AutoCloseable {
    override fun close() {
        if (release != null) { release.invoke(); return }
        val token = generation ?: return
        val shell = service ?: return
        runCatching {
            // Never remove a different invocation's working directory.
            check(shell.uid == ownerUid)
            shell.newProcess(arrayOf("sh", "-c", cleanupScript, "sh", root(ownerUid), token, ownerUid.toString()), null, "/data/local/tmp")
                .requireSuccess(5)
        }
    }

    companion object {
        private const val SHELL_UID = 2000
        private fun root(uid: Int) = if (uid == 0) "/data/adb/shevery-modules-${Process.myUid()}"
            else "/data/local/tmp/shevery-modules-${Process.myUid()}"

        suspend fun <T> prepare(
            module: AdbModule,
            service: IShizukuService,
            boot: Boolean = false,
            readLaunchData: (AdbModule) -> T
        ): Pair<ModuleShellWorkspace, T> = AdbModuleManager.storageMutex.withLock {
            val current = requireNotNull(AdbModuleManager.readModule(module.directory)) { "Module is no longer installed." }
            require(current.id == module.id && current.enabled) { "Module is disabled or has changed." }
            if (current.axeronPluginVersion != null || module.axeronPluginVersion != null) {
                require(module.installationToken == current.installationToken) { "Plugin installation changed. Reopen or refresh it." }
            }
            val launchData = readLaunchData(current)
            if (current.axeronPluginVersion != null) {
                val (directory, release) = AxPluginRuntime.prepare(current, service, boot)
                return@withLock ModuleShellWorkspace(directory, null, release = release) to launchData
            }
            val uid = service.uid
            if (uid != SHELL_UID && uid != 0) {
                check(uid == Process.myUid()) { "Unsupported module execution UID." }
                return@withLock ModuleShellWorkspace(current.directory, null) to launchData
            }
            val generation = "run-${UUID.randomUUID()}"
            val workspace = ModuleShellWorkspace(File(root(uid), "$generation/files"), service, generation, uid)
            try {
                val snapshot = ModuleSnapshot(current.directory, uid)
                val process = service.newProcess(
                    arrayOf("sh", "-c", stageScript, "sh", root(uid), generation, uid.toString()), null, "/data/local/tmp"
                )
                transfer(process, snapshot)
                workspace to launchData
            } catch (e: Exception) {
                workspace.close()
                throw e
            }
        }

        private fun IRemoteProcess.requireSuccess(timeout: Long) {
            if (!waitForTimeout(timeout, TimeUnit.SECONDS.name)) {
                destroy()
                error("Module workspace operation timed out.")
            }
            check(exitValue() == 0) { "Cannot prepare module files for ADB shell." }
        }

        private suspend fun transfer(process: IRemoteProcess, snapshot: ModuleSnapshot) = coroutineScope {
            val writer = async(Dispatchers.IO) {
                ParcelFileDescriptor.AutoCloseOutputStream(process.outputStream).buffered().use(snapshot::writeTo)
            }
            try {
                process.requireSuccess(30)
                writer.await()
            } finally {
                runCatching { process.destroy() }
            }
        }

        internal val stageScript = $$"""
            set -eu
            exec >/dev/null 2>&1
            umask 077
            root=$1
            target=$root/$2
            mkdir -p "$root"
            [ ! -L "$root" ] && [ "$(stat -c '%u:%a' "$root")" = "$3:700" ] || exit 1
            mkdir "$target"
            cd "$target"
            cpio -i
            [ -f files/module.prop ]
        """.trimIndent()

        private val cleanupScript = $$"""
            set -eu
            [ ! -L "$1" ] && [ "$(stat -c '%u:%a' "$1")" = "$3:700" ] || exit 1
            rm -rf "$1/$2"
        """.trimIndent()
    }
}
