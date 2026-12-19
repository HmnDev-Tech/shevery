package moe.shizuku.manager.compat

import java.io.File
import java.io.IOException

/** Each ADB install gets the APK from the current bundle, never an earlier cached copy. */
internal fun <T> withStagedStubApk(directory: File?, apkBytes: ByteArray, install: (File) -> T): T {
    val stagingDirectory = directory ?: throw IOException("external storage unavailable")
    val staged = File.createTempFile("shevery-stub-", ".apk", stagingDirectory)
    try {
        staged.writeBytes(apkBytes)
        return install(staged)
    } finally {
        staged.delete()
    }
}

internal fun stubAdbInstallCommand(staged: File, remoteDir: File, installFlags: String): String {
    fun File.quoted() = "'${absolutePath.replace("'", "'\"'\"'")}'"
    val remote = remoteDir.resolve(staged.name)
    return "tmp=${remote.quoted()}; trap 'rm -f \"\$tmp\"' EXIT; " +
        "cp -f ${staged.quoted()} \"\$tmp\" && pm install $installFlags \"\$tmp\""
}
