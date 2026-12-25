package moe.shizuku.manager.module

import android.os.Process
import androidx.annotation.StringRes
import com.hamondev.shevery.api.SheveryPrivilege
import moe.shizuku.manager.R
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import rikka.shizuku.server.api.RemoteProcessHolder
import java.io.File

/** Execution identity is independent of the module's access policy. */
enum class ModulePrivilege(@param:StringRes val labelRes: Int) {
    USER(R.string.modules_privilege_user),
    ADB(R.string.modules_privilege_adb),
    ROOT(R.string.modules_privilege_root);

    internal fun requiredUid(appUid: Int): Int = when (this) {
        USER -> appUid
        ADB -> 2000
        ROOT -> 0
    }

    internal fun requireUid(actual: Int, appUid: Int) {
        check(actual == requiredUid(appUid)) {
            "Requested $name privileges but the available process UID is $actual."
        }
    }

    internal fun service(): IShizukuService {
        val service = if (this == USER) {
            UserModuleProcess
        } else {
            val binder = SheveryPrivilege.getBinder() ?: Shizuku.getBinder()
                ?: error("Start Shevery in $name mode before running this module.")
            IShizukuService.Stub.asInterface(binder)
        }
        requireUid(service.uid, Process.myUid())
        return service
    }
}

/** Not registered or exported as a Binder service. Runs with the app's existing UID. */
private object UserModuleProcess : IShizukuService.Default() {
    override fun getUid(): Int = Process.myUid()

    override fun newProcess(cmd: Array<String>, env: Array<String>?, cwd: String?): IRemoteProcess {
        require(cmd.firstOrNull() == "sh")
        val args = cmd.toMutableList().apply { this[0] = "/system/bin/sh" }
        val builder = ProcessBuilder(args)
        val variables = builder.environment()
        if (env != null) {
            variables.clear()
            env.forEach { value -> variables[value.substringBefore('=')] = value.substringAfter('=') }
        }
        builder.directory(File(variables["MODDIR"] ?: cwd ?: error("Missing module directory.")))
        return RemoteProcessHolder(builder.start(), null)
    }
}
