package moe.shizuku.manager.module.update

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class AppUpdateFileProvider : FileProvider()

internal object AppUpdateApk {
    const val MIME_TYPE = "application/vnd.android.package-archive"
    private val retentionMs = TimeUnit.DAYS.toMillis(1)

    private fun directory(context: Context) = File(context.cacheDir, "update-apks")

    fun createTemporaryFile(context: Context): File {
        val directory = directory(context)
        if (!directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Unable to create the update cache")
        }
        val expireBefore = System.currentTimeMillis() - retentionMs
        directory.listFiles()?.forEach { if (it.lastModified() < expireBefore) it.delete() }
        return File.createTempFile("shevery-", ".apk", directory)
    }

    fun cachedFile(context: Context, name: String): File = directory(context).resolve(name)

    fun displayName(version: String?): String =
        if (version != null && version.matches(Regex("[A-Za-z0-9._-]+"))) {
            "Shevery-$version.apk"
        } else {
            "Shevery-update.apk"
        }

    fun viewIntent(context: Context, apk: File, displayName: String): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update-apk", apk, displayName)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, MIME_TYPE)
            clipData = ClipData.newRawUri(displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
