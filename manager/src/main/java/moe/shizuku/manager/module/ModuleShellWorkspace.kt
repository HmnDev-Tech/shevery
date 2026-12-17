package moe.shizuku.manager.module

import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import com.hamondev.shevery.api.SheveryPrivilege
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

private const val SHELL_UID = 2000

/** The manager reads the installation and the ADB service writes the shell workspace. */
internal object ModuleShellWorkspace {
    private val root get() = "/data/local/tmp/shevery-modules-${Process.myUid()}"

    fun service(): IShizukuService? {
        val binder = SheveryPrivilege.getBinder() ?: Shizuku.getBinder() ?: return null
        return IShizukuService.Stub.asInterface(binder)
    }

    fun directory(module: AdbModule, serviceUid: Int?): File {
        if (serviceUid != SHELL_UID) return module.directory
        require(AdbModuleManager.isValidModuleId(module.id))
        return File("$root/${module.id}/files")
    }

    // The caller may be deleting a module while Shizuku is offline. Do not start a
    // service to clean a cache, or operate on shell-controlled paths as root.
    fun discard(module: AdbModule) {
        try {
            val service = service() ?: return
            if (service.uid != SHELL_UID || !AdbModuleManager.isValidModuleId(module.id)) return
            val cleanup = $$"""
                [ ! -L "$1" ] && [ "$(stat -c '%u:%a' "$1")" = $$SHELL_UID:700 ] && rm -rf "$1/$2"
            """.trimIndent()
            service.newProcess(arrayOf("sh", "-c", cleanup, "sh", root, module.id), null, null).succeeded(5)
        } catch (_: Exception) {
            // Best effort. A future run checks the snapshot against the installation.
        }
    }

    suspend fun prepare(module: AdbModule, service: IShizukuService): File {
        val runtime = directory(module, service.uid)
        if (runtime == module.directory) return runtime
        // Serialize publication with installs/restores, never with the lifetime of a service.
        AdbModuleManager.storageMutex.withLock {
            check(!module.directory.resolve("disable").exists()) { "Module is disabled." }
            val snapshot = ModuleSnapshot(module.directory)
            val probe = service.newProcess(
                arrayOf("sh", "-c", checkScript, "sh", root, module.id, snapshot.digest), null, "/data/local/tmp"
            )
            if (!probe.succeeded(10)) {
                val process = service.newProcess(
                    arrayOf("sh", "-c", stageScript, "sh", root, module.id, snapshot.digest), null, "/data/local/tmp"
                )
                transfer(process, snapshot)
            }
        }
        return runtime
    }

    private fun IRemoteProcess.succeeded(timeout: Long): Boolean {
        if (waitForTimeout(timeout, TimeUnit.SECONDS.name)) return exitValue() == 0
        destroy()
        error("Module workspace operation timed out.")
    }

    private suspend fun transfer(process: IRemoteProcess, snapshot: ModuleSnapshot) = coroutineScope {
        // Bound the transfer as well as extraction. Destroying the reader also
        // releases a writer blocked on the descriptor pipe.
        val writer = async(Dispatchers.IO) {
            ParcelFileDescriptor.AutoCloseOutputStream(process.outputStream).buffered().use(snapshot::writeTo)
        }
        try {
            check(process.succeeded(30)) { "Cannot stage module for ADB shell." }
            writer.await()
        } finally {
            try { process.destroy() } catch (_: RemoteException) {}
        }
    }

    // Verify the installed file list and the files themselves. WebUI polling must not
    // stream the entire module or discard state created by an earlier invocation.
    internal val checkScript = $$"""
        set -eu
        exec >/dev/null 2>&1
        for dir in "$1" "$1/$2" "$1/$2/files"; do
            [ ! -L "$dir" ] && [ "$(stat -c '%u:%a' "$dir")" = $$SHELL_UID:700 ] || exit 1
        done
        cd "$1/$2"
        [ -f manifest ] && [ ! -L manifest ] || exit 1
        # Do not follow links or read special files left in a previous workspace.
        if find files ! -type d ! -type f -print | grep -q .; then exit 1; fi
        echo "$3  manifest" | sha256sum -c -
        sha256sum -c manifest
    """.trimIndent()

    // Extract into an empty tree, publish only after the last record arrived.
    // Never sync shell-writable files back into the trusted installation.
    internal val stageScript = $$"""
        set -eu
        umask 077
        root=$1
        target=$root/$2
        [ -d "$root" ] || mkdir "$root"
        [ ! -L "$root" ] && [ "$(stat -c '%u:%a' "$root")" = $$SHELL_UID:700 ] || exit 1
        stage=$(mktemp -d "$root/.stage.XXXXXXXX")
        trap 'rm -rf "$stage"' EXIT
        (cd "$stage" && cpio -i 2>/dev/null) || exit 1
        [ -f "$stage/files/module.prop" ] && [ -s "$stage/manifest" ] || exit 1
        if command -v sha256sum >/dev/null; then
            (cd "$stage" && echo "$3  manifest" | sha256sum -c - && sha256sum -c manifest) >/dev/null 2>&1 || exit 1
        fi
        if [ -e "$target" ] || [ -L "$target" ]; then
            mv "$target" "$stage.old"
        fi
        if ! mv "$stage" "$target"; then
            mv "$stage.old" "$target"
            exit 1
        fi
        rm -rf "$stage.old"
    """.trimIndent()
}

// Android ships toybox cpio. A separate newc stream keeps arbitrary file names,
// binary assets and large modules out of shell syntax and Binder arguments.
internal class ModuleSnapshot(directory: File) {
    private val root = directory.canonicalFile.also {
        require(it == directory.parentFile?.canonicalFile?.resolve(directory.name) && it.isDirectory)
    }
    private val excluded = setOf("logs/action-last.log", "logs/service-last.log", ".source.prop", "disable")
    private val entries = root.walkTopDown()
        .onEnter {
            require(it.canonicalFile == it) { "Unexpected link in module." }
            true
        }
        .onFail { _, error -> throw error }
        .associateBy { it.relativeTo(root).invariantSeparatorsPath }
        .filterKeys { it !in excluded }
        .toSortedMap()
    private val manifest = buildString {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        for ((path, file) in entries) {
            require('\n' !in path && '\r' !in path) { "Invalid module file name." }
            if (file.isDirectory) continue
            require(file.isFile && file.canonicalFile == file) { "Invalid module file: $path" }
            file.inputStream().use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            appendLine("${hash.digest().toHexString()}  files/$path")
        }
    }.toByteArray()
    val digest: String = MessageDigest.getInstance("SHA-256").digest(manifest).toHexString()

    fun writeTo(output: OutputStream) {
        var inode = 0
        fun pad(length: Long) {
            repeat(((4 - length % 4) % 4).toInt()) { output.write(0) }
        }
        fun record(path: String, mode: Int, size: Long, write: () -> Unit = {}) {
            val name = path.toByteArray()
            require(size in 0..Int.MAX_VALUE.toLong())
            val fields = listOf(++inode, mode, SHELL_UID, SHELL_UID, 1, 0, size, 0, 0, 0, 0, name.size + 1, 0)
            val header = fields.joinToString("", prefix = "070701") { it.toLong().toString(16).padStart(8, '0') }
            output.write(header.toByteArray())
            output.write(name)
            output.write(0)
            pad(110L + name.size + 1)
            write()
            pad(size)
        }
        for ((path, file) in entries) {
            val name = if (path.isEmpty()) "files" else "files/$path"
            if (file.isDirectory) {
                record(name, 0x41c0, 0) // directory, 0700
            } else {
                val size = file.length()
                val executable = file.extension.equals("sh", ignoreCase = true) || file.canExecute()
                record(name, if (executable) 0x81c0 else 0x8180, size) { // regular file, 0700 or 0600
                    file.inputStream().use { check(it.copyTo(output) == size) }
                }
            }
        }
        record("manifest", 0x8180, manifest.size.toLong()) { output.write(manifest) }
        record("TRAILER!!!", 0, 0)
    }
}
