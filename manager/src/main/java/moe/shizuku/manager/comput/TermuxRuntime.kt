package moe.shizuku.manager.comput

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

private const val GUEST = "/data/data/com.termux"
private const val PREFIX = "$GUEST/files/usr"
private const val HOME = "$GUEST/files/home"
private const val RELEASE = "bootstrap-2026.12.13-r1%2Bapt.android-7"
private val installLock = Mutex()

// Select by the actual installed ELF, including devices running a secondary ABI.
private fun bootstrap(binary: File): Pair<String, String> {
    val machine = binary.inputStream().use { it.channel.position(18); it.read() }
    return when (machine) {
        183 -> "aarch64" to "0a8e54d74183e906585d81e00fb12366b0ded42deb1ff19d43ca3250cb5d1639"
        40 -> "arm" to "eb4a2297e43b8985d474a46e3eaf8300ad563aa8f0c6b9e4b3619510b11677a7"
        3 -> "i686" to "4a8c673edf316b2aa9bb41ae2d6d2f367737077576a63755d1fba1688e56f788"
        62 -> "x86_64" to "bc203962f5e4ce5d2874ad4ec8cbec645b1de46fd2c6d638e6cfa4384edde51b"
        else -> error("Unsupported PRoot ELF: $machine")
    }
}

internal class TermuxRuntime(private val context: Context) {
    private val root = File(context.noBackupFilesDir, "comput-termux")
    private val native = File(context.applicationInfo.nativeLibraryDir)
    private val proot = File(native, "libproot.so")
    private val temp = File(context.cacheDir, "comput-proot")
    private val rishDir = File(context.noBackupFilesDir, "comput-rish")

    suspend fun prepare() = withContext(Dispatchers.IO) {
        installLock.withLock {
            val (arch, hash) = bootstrap(proot)
            val usr = File(root, "files/usr")
            for (dir in listOf(temp, File(root, "files/home"), File(root, "cache/apt/archives/partial"))) {
                check(dir.mkdirs() || dir.isDirectory) { "mkdir: $dir" }
            }
            installRish()
            installLauncher("comput_distro", "proot-distro")
            if (usr.isDirectory) {
                check(File(root, "arch").readText() == arch) { "Termux ABI changed: $arch" }
                return@withLock
            }
            val stage = File(root, "installing")
            val archive = File(root, "bootstrap.zip")
            if (stage.exists()) removeStage(stage)
            check(stage.mkdir())
            try {
                val url = URL("https://github.com/termux/termux-packages/releases/download/$RELEASE/bootstrap-$arch.zip")
                val connection = url.openConnection().apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                val digest = MessageDigest.getInstance("SHA-256")
                connection.getInputStream().use { input ->
                    archive.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        var bytes = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            bytes += count
                            check(bytes <= 40000000) { "Oversized Termux bootstrap" }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                check(digest.digest().joinToString("") { "%02x".format(it) } == hash) { "Termux SHA-256 mismatch" }
                extract(archive, stage)
                File(root, "arch").writeText(arch)
                Os.rename(stage.path, usr.path)
            } finally {
                archive.delete()
            }
        }
    }

    // Keep the client outside the apt-managed prefix. Refresh on every new session.
    private fun installRish() {
        installLauncher("comput_rish", "rish")
        // Obsolete loader from the previous PRoot/app_process implementation.
        File(rishDir, "rish_shizuku.dex").delete()
    }

    private fun installLauncher(asset: String, name: String) {
        check(rishDir.mkdirs() || rishDir.isDirectory)
        val temporary = File.createTempFile("launcher-", ".tmp", rishDir)
        try {
            temporary.outputStream().use { output ->
                Os.chmod(temporary.path, 320) // 0500
                context.assets.open(asset).use { it.copyTo(output) }
            }
            Os.rename(temporary.path, File(rishDir, name).path)
        } finally {
            temporary.delete()
        }
    }

    // An interrupted installation can already contain absolute Termux symlinks.
    private fun removeStage(file: File) {
        if (OsConstants.S_ISDIR(Os.lstat(file.path).st_mode)) file.listFiles()?.forEach(::removeStage)
        check(file.delete()) { "Cannot remove $file" }
    }

    private suspend fun extract(archive: File, stage: File) {
        fun child(name: String): File {
            require(!name.startsWith('/') && ".." !in name.split('/'))
            return File(stage, name)
        }
        ZipFile(archive).use { zip ->
            for (entry in zip.entries()) {
                currentCoroutineContext().ensureActive()
                val name = entry.name
                if (name == "SYMLINKS.txt") continue
                val target = child(name)
                if (entry.isDirectory) {
                    target.mkdirs()
                    continue
                }
                target.parentFile!!.mkdirs()
                zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
                if (name.startsWith("bin/") || name.startsWith("libexec/") ||
                    name.startsWith("lib/apt/") || name.endsWith("/termux-bootstrap-second-stage.sh")
                ) Os.chmod(target.path, 448) // 0700
            }
            // Never write a regular entry through a previously created link.
            val links = requireNotNull(zip.getEntry("SYMLINKS.txt"))
            zip.getInputStream(links).bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val (value, name) = line.split('←', limit = 2)
                    val link = child(name)
                    link.parentFile!!.mkdirs()
                    Os.symlink(value, link.path)
                }
            }
        }
        check(child("bin/bash").isFile && child("bin/pkg").isFile)
    }

    fun session(client: TerminalSessionClient, autoRish: Boolean, rishSocket: String): TerminalSession {
        val shell = "$PREFIX/bin/bash"
        // Map the complete app tree, including apt's cache outside PREFIX.
        val launcher = File(native, "libcomput-distro.so")
        val distroRoot = File(root, "files/home/.shevery-distros/ubuntu")
        val args = arrayOf(
            launcher.path, "supervise", distroRoot.path,
            proot.path, "--kill-on-exit", "-b", "$root:$GUEST",
            "-b", "$root/files/usr/bin:/bin!", "-b", "$root/files/usr/bin:/usr/bin",
            "-w", HOME, shell
        ) + EmbeddedRish.shellArguments(autoRish, shell, File(rishDir, "rish").path)
        val env = arrayOf(
            "PROOT_LOADER=$native/libproot-loader.so", "PROOT_TMP_DIR=$temp",
            "LD_LIBRARY_PATH=$native:$PREFIX/lib", "HOME=$HOME", "PREFIX=$PREFIX",
            "SHELL=$shell", "TMPDIR=$PREFIX/tmp", "PATH=$rishDir:$PREFIX/bin:/system/bin",
            "SHEVERY_DISTRO_SOCKET=shevery-distro-${UUID.randomUUID()}",
            "SHEVERY_DISTRO_STORAGE=$HOME/.shevery-distros",
            "SHEVERY_DISTRO_ARCH=${bootstrap(proot).first}",
            "SHEVERY_DISTRO_BINARY=${launcher.path}",
            "SHEVERY_RISH_SOCKET=$rishSocket",
            "SHEVERY_RISH_BINARY=$native/libcomput-rish.so",
            "TERM=xterm-256color", "LANG=C.UTF-8", "ANDROID_DATA=/data", "ANDROID_ROOT=/system",
            "ANDROID__BUILD_VERSION_SDK=${Build.VERSION.SDK_INT}", "TERMUX__UID=${Process.myUid()}",
            "TERMUX_APP_PACKAGE_MANAGER=apt", "TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE=disable",
            "SSL_CERT_FILE=$PREFIX/etc/tls/cert.pem", "SSL_CERT_DIR=$PREFIX/etc/tls/certs"
        )
        return TerminalSession(launcher.path, root.path, args, env, 5000, client)
    }
}
