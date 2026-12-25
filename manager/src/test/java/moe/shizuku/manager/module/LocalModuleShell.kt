package moe.shizuku.manager.module

import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuService
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.rules.TemporaryFolder
import org.robolectric.RuntimeEnvironment
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.Shizuku

internal fun withModuleShell(temp: TemporaryFolder, test: suspend CoroutineScope.(File) -> Unit) {
    assumeTrue("Requires a Unix shell", File("/bin/sh").canExecute())
    assumeTrue("Requires cpio", ProcessBuilder("sh", "-c", "command -v cpio").start().waitFor() == 0)
    val shell = temp.newFolder("shell").canonicalFile
    val binder = object : Binder() {
        init { attachInterface(LocalModuleShell(temp, shell), IShizukuService.DESCRIPTOR) }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            // attachApplication: AIDL id 17 + FIRST_CALL_TRANSACTION
            if (code != 18)
                return super.onTransact(code, data, reply, flags)
            data.enforceInterface(IShizukuService.DESCRIPTOR)
            val callback = IShizukuApplication.Stub.asInterface(data.readStrongBinder())
            check(data.readInt() == 1)
            Bundle.CREATOR.createFromParcel(data)
            callback.bindApplication(Bundle().apply {
                putInt(ShizukuApiConstants.BIND_APPLICATION_SERVER_UID, 2000)
                putInt(ShizukuApiConstants.BIND_APPLICATION_SERVER_VERSION, 14)
                putBoolean(ShizukuApiConstants.BIND_APPLICATION_PERMISSION_GRANTED, true)
            })
            reply!!.writeNoException()
            return true
        }
    }
    val before = Shizuku.getBinder()
    try {
        Shizuku.onBinderReceived(binder, RuntimeEnvironment.getApplication().packageName)
        val context = RuntimeEnvironment.getApplication()
        ShizukuSettings.setPreferencesForTesting(context.getSharedPreferences("workspace", 0))
        ModuleSettings.setAllowBackgroundActions(true)
        runBlocking { test(shell) }
        assertFalse(shell.walk().any { it.isDirectory && it.name.startsWith("run-") })
    } finally {
        ShizukuSettings.setPreferencesForTesting(null)
        Shizuku.onBinderReceived(before, RuntimeEnvironment.getApplication().packageName)
    }
}

// Exercise the manager's real launch, cpio and cleanup commands with file-backed
// Binder streams. Only redirect Android's temp path and emulate shell ownership.
private class LocalModuleShell(
    private val temp: TemporaryFolder,
    private val shell: File
) : IShizukuService.Default() {
    override fun getUid() = 2000
    override fun checkSelfPermission() = true

    override fun newProcess(cmd: Array<String>, env: Array<String>?, cwd: String?): IRemoteProcess {
        check(cmd.take(2) == listOf("sh", "-c") && cwd == "/data/local/tmp")
        if (cmd[2].contains("/data/local/tmp/shevery/bin/adb")) return IRemoteProcess.Default()
        val stage = cmd[2] == ModuleShellWorkspace.stageScript || cmd[2] == AxPluginRuntime.stageScript
        fun local(path: String) = path.replace("/data/local/tmp", shell.path)
        val args = cmd.map(::local).toMutableList()
        args[2] = "stat() { echo 2000:700; }\n" + args[2]
        val input = temp.newFile()
        val stdout = temp.newFile()
        val stderr = temp.newFile()
        val builder = ProcessBuilder(args).directory(shell)
            .redirectInput(input).redirectOutput(stdout).redirectError(stderr)
        builder.environment()["GATE"] = shell.path
        env?.filterNot { it.startsWith("PATH=") }?.forEach {
            builder.environment()[it.substringBefore('=')] = local(it.substringAfter('='))
        }
        return object : IRemoteProcess.Default() {
            private val written = CountDownLatch(if (stage) 1 else 0)
            private val process by lazy {
                check(written.await(5, TimeUnit.SECONDS))
                builder.start()
            }

            override fun getOutputStream() = object : ParcelFileDescriptor(open(input, MODE_WRITE_ONLY)) {
                override fun close() {
                    super.close()
                    written.countDown()
                }
            }

            override fun getInputStream(): ParcelFileDescriptor {
                // File-backed descriptors need a complete result before the first read.
                if (!process.waitFor(20, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    error("Shell fixture timed out")
                }
                return ParcelFileDescriptor.open(stdout, ParcelFileDescriptor.MODE_READ_ONLY)
            }

            override fun getErrorStream() = ParcelFileDescriptor.open(stderr, ParcelFileDescriptor.MODE_READ_ONLY)
            override fun waitForTimeout(timeout: Long, unit: String) = process.waitFor(timeout, TimeUnit.valueOf(unit))
            override fun exitValue() = process.exitValue()
            override fun destroy() { process.destroy() }
        }
    }
}
