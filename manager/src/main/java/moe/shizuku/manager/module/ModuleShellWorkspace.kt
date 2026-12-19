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
    private val generation: String? = null
) : AutoCloseable {
    override fun close() {
        val token = generation ?: return
        val shell = service ?: return
        runCatching {
            // Never remove a different invocation's working directory.
            check(shell.uid == SHELL_UID)
            shell.newProcess(arrayOf("sh", "-c", cleanupScript, "sh", root, token), null, "/data/local/tmp")
                .requireSuccess(5)
        }
    }

    companion object {
        private const val SHELL_UID = 2000
        private val root get() = "/data/local/tmp/shevery-modules-${Process.myUid()}"

        suspend fun <T> prepare(
            module: AdbModule,
            service: IShizukuService,
            readLaunchData: (AdbModule) -> T
        ): Pair<ModuleShellWorkspace, T> = AdbModuleManager.storageMutex.withLock {
            val current = requireNotNull(AdbModuleManager.readModule(module.directory)) { "Module is no longer installed." }
            require(current.id == module.id && current.enabled) { "Module is disabled or has changed." }
            val launchData = readLaunchData(current)
            if (service.uid != SHELL_UID) {
                return@withLock ModuleShellWorkspace(current.directory, null) to launchData
            }
            val generation = "run-${UUID.randomUUID()}"
            val workspace = ModuleShellWorkspace(File(root, "$generation/files"), service, generation)
            try {
                val snapshot = ModuleSnapshot(current.directory)
                val process = service.newProcess(
                    arrayOf("sh", "-c", stageScript, "sh", root, generation), null, "/data/local/tmp"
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
            [ ! -L "$root" ] && [ "$(stat -c '%u:%a' "$root")" = 2000:700 ] || exit 1
            mkdir "$target"
            cd "$target"
            cpio -i
            [ -f files/module.prop ]
        """.trimIndent()

        private val cleanupScript = $$"""
            set -eu
            [ ! -L "$1" ] && [ "$(stat -c '%u:%a' "$1")" = 2000:700 ] || exit 1
            rm -rf "$1/$2"
        """.trimIndent()
    }
}
