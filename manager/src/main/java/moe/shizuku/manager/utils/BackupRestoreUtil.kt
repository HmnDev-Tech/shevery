package moe.shizuku.manager.utils

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.sync.withLock
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.module.AdbModuleManager
import moe.shizuku.manager.module.ModuleSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object BackupRestoreUtil {

    private const val MAX_ENTRIES = 4096
    private const val MAX_TOTAL_BYTES = 128L * 1024L * 1024L
    private const val MAX_JSON_BYTES = 2L * 1024L * 1024L
    private const val MAX_ARCHIVE_BYTES = 144L * 1024L * 1024L

    suspend fun backup(context: Context, outputStream: OutputStream) = AdbModuleManager.storageMutex.withLock {
        val zipOutputStream = ZipOutputStream(outputStream)
        try {
            // 1. Backup Settings (the connector token has its own file and is never exported)
            val settingsJson = JSONObject()
            val allPrefs = ShizukuSettings.getPreferences().all
            for ((key, value) in allPrefs) {
                if (value == null) continue
                if (isLocalOnlySetting(key) || ShizukuSettings.isRetiredSetting(key)) continue
                val entryObj = JSONObject()
                when (value) {
                    is Boolean -> {
                        entryObj.put("type", "Boolean")
                        entryObj.put("value", value)
                    }
                    is Int -> {
                        entryObj.put("type", "Int")
                        entryObj.put("value", value)
                    }
                    is Long -> {
                        entryObj.put("type", "Long")
                        entryObj.put("value", value)
                    }
                    is Float -> {
                        entryObj.put("type", "Float")
                        entryObj.put("value", value.toDouble())
                    }
                    is String -> {
                        entryObj.put("type", "String")
                        entryObj.put("value", value)
                    }
                    is Set<*> -> {
                        entryObj.put("type", "StringSet")
                        val array = JSONArray()
                        for (item in value) {
                            if (item is String) {
                                array.put(item)
                            }
                        }
                        entryObj.put("value", array)
                    }
                }
                settingsJson.put(key, entryObj)
            }
            zipOutputStream.putNextEntry(ZipEntry("settings.json"))
            zipOutputStream.write(settingsJson.toString(2).toByteArray(Charsets.UTF_8))
            zipOutputStream.closeEntry()

            // 2. Backup modules
            val modulesRoot = AdbModuleManager.modulesRoot(context)
            if (modulesRoot.exists() && modulesRoot.isDirectory) {
                modulesRoot.walkTopDown()
                    .onEnter { it.parentFile != modulesRoot || !it.name.startsWith(".") }
                    .forEach { file ->
                        if (file == modulesRoot) return@forEach
                        val relativePath = file.relativeTo(modulesRoot).path.replace('\\', '/')
                        val entryName = "modules/$relativePath" + if (file.isDirectory) "/" else ""
                        zipOutputStream.putNextEntry(ZipEntry(entryName))
                        if (file.isFile) {
                            file.inputStream().use { input ->
                                input.copyTo(zipOutputStream)
                            }
                        }
                        zipOutputStream.closeEntry()
                    }
            }
        } finally {
            zipOutputStream.finish()
        }
    }

    suspend fun restore(context: Context, inputStream: InputStream) {
        val archive = File.createTempFile("shevery-backup-", ".zip", context.cacheDir)
        try {
            archive.outputStream().use { inputStream.copyZipBytesTo(it, MAX_ARCHIVE_BYTES) }
            AdbModuleManager.storageMutex.withLock { restoreArchive(context, archive) }
        } finally {
            archive.delete()
        }
    }

    private fun restoreArchive(context: Context, archive: File) {
        val modulesRoot = AdbModuleManager.modulesRoot(context)
        val parent = checkNotNull(modulesRoot.parentFile)
        val staging = File(parent, ".restore-${System.nanoTime()}")
        check(staging.mkdir()) { "Unable to create the restore staging directory." }

        var extractedBytes = 0L
        val extractedPaths = mutableSetOf<String>()
        var hasModules = false
        var settings: SharedPreferences.Editor? = null

        try {
            ZipFile(archive).use { zip ->
                require(zip.size() in 1..MAX_ENTRIES) { "Backup has an invalid number of entries." }
                for (entry in zip.entries().asSequence()) {
                    val cleanName = entry.name.replace('\\', '/').trimEnd('/')
                    require(cleanName.split('/').none { it.isBlank() || it == "." || it == ".." }) {
                        "Unsafe path in backup: ${entry.name}"
                    }
                    require(extractedPaths.add(cleanName)) { "Duplicate backup entry: ${entry.name}" }
                    when {
                        cleanName == "settings.json" -> {
                            settings = prepareSettings(JSONObject(readEntryText(zip, entry)))
                        }
                        // App grants in older archives are intentionally ignored.
                        cleanName.startsWith("modules/") -> {
                            val relativePath = cleanName.removePrefix("modules/")
                            // Older backups could include leftover installation directories.
                            if (relativePath.startsWith(".")) continue
                            hasModules = true
                            val outFile = File(staging, relativePath)
                            ensureInside(staging, outFile)
                            if (entry.isDirectory) {
                                check(outFile.isDirectory || outFile.mkdirs())
                            } else {
                                val directory = checkNotNull(outFile.parentFile)
                                check(directory.isDirectory || directory.mkdirs())
                                extractedBytes += outFile.outputStream().use {
                                    zip.copyVerifiedEntryTo(entry, it, MAX_TOTAL_BYTES - extractedBytes)
                                }
                            }
                        }
                    }
                }
            }
            require(settings != null || hasModules) { "No Shevery settings or modules found." }

            if (hasModules) {
                staging.listFiles().orEmpty().forEach { directory ->
                    if (directory.resolve("module.prop").exists()) {
                        val module = requireNotNull(AdbModuleManager.readModule(directory)) {
                            "Invalid module metadata in ${directory.name}."
                        }
                        require(module.id == directory.name) { "Module ID does not match its directory." }
                        val action = module.actionScript?.relativeTo(directory)?.path
                        AdbModuleManager.markScriptsExecutable(directory, action)
                    }
                }
                staging.setReadable(true, false)
                staging.setExecutable(true, false)
                synchronized(AdbModuleManager) {
                    val backup = File(parent, AdbModuleManager.MODULES_RESTORE_BACKUP)
                    check(backup.deleteRecursively()) { "Unable to clear the old restore directory." }
                    val prefs = ShizukuSettings.getPreferences()
                    val editor = settings ?: prefs.edit()
                    // Commit removal of Full Trust together with the restored preferences.
                    editor.remove(ModuleSettings.KEY_TRUSTED_MODULES)
                    check(modulesRoot.renameTo(backup)) { "Unable to stage the current modules directory." }
                    var activated = false
                    try {
                        check(staging.renameTo(modulesRoot)) { "Unable to activate the restored modules directory." }
                        activated = true
                        commitSettings(prefs, editor, trustOnly = settings == null)
                    } catch (failure: Throwable) {
                        try {
                            if (activated) {
                                check(modulesRoot.renameTo(staging)) { "Unable to remove restored modules; previous modules retained in ${backup.name}." }
                            }
                            check(backup.renameTo(modulesRoot)) { "Unable to recover modules from ${backup.name}." }
                        } catch (rollbackFailure: Throwable) {
                            failure.addSuppressed(rollbackFailure)
                        }
                        throw failure
                    }
                    backup.deleteRecursively()
                }
                AdbModuleManager.notifyModulesChanged()
            } else {
                settings?.let { commitSettings(ShizukuSettings.getPreferences(), it) }
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    // Android applies editor changes to its in-memory map before reporting
    // whether the disk write succeeded. Restore that previous map on failure.
    internal fun commitSettings(
        preferences: SharedPreferences,
        editor: SharedPreferences.Editor,
        trustOnly: Boolean = false
    ) {
        fun touched(key: String) = if (trustOnly) key == ModuleSettings.KEY_TRUSTED_MODULES
            else !isLocalOnlySetting(key) || key == ModuleSettings.KEY_TRUSTED_MODULES
        val previous = preferences.all.filterKeys(::touched)
        val failure = try {
            if (editor.commit()) return
            IllegalStateException("Unable to save restored settings.")
        } catch (e: RuntimeException) {
            e
        }
        try {
            val rollback = preferences.edit()
            (preferences.all.keys.filter(::touched) - previous.keys).forEach { rollback.remove(it) }
            previous.forEach { (key, value) ->
                when (value) {
                    is Boolean -> rollback.putBoolean(key, value)
                    is Int -> rollback.putInt(key, value)
                    is Long -> rollback.putLong(key, value)
                    is Float -> rollback.putFloat(key, value)
                    is String -> rollback.putString(key, value)
                    is Set<*> -> rollback.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
            check(rollback.commit()) { "Unable to persist previous settings." }
        } catch (e: RuntimeException) {
            failure.addSuppressed(e)
        }
        throw failure
    }

    private fun readEntryText(zip: ZipFile, entry: ZipEntry): String {
        val out = ByteArrayOutputStream()
        zip.copyVerifiedEntryTo(entry, out, MAX_JSON_BYTES)
        return out.toString("UTF-8")
    }

    private fun isLocalOnlySetting(key: String): Boolean =
        key == ShizukuSettings.AUTH_TOKEN || key == ModuleSettings.KEY_TRUSTED_MODULES ||
            key == ShizukuSettings.RETIRED_FEATURE_DATA_REMOVED

    private fun ensureInside(root: File, file: File) {
        val rootPath = root.canonicalFile.toPath()
        val filePath = file.canonicalFile.toPath()
        require(filePath.startsWith(rootPath)) { "Path escapes the restore directory." }
    }

    private fun prepareSettings(json: JSONObject): SharedPreferences.Editor {
        val preferences = ShizukuSettings.getPreferences()
        val editor = preferences.edit()
        for (key in preferences.all.keys) {
            if (!isLocalOnlySetting(key)) editor.remove(key)
        }
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (isLocalOnlySetting(key) || ShizukuSettings.isRetiredSetting(key)) continue
            val entryObj = json.getJSONObject(key)
            when (entryObj.getString("type")) {
                "Boolean" -> editor.putBoolean(key, entryObj.getBoolean("value"))
                "Int" -> editor.putInt(key, entryObj.getInt("value"))
                "Long" -> editor.putLong(key, entryObj.getLong("value"))
                "Float" -> editor.putFloat(key, entryObj.getDouble("value").toFloat())
                "String" -> editor.putString(key, entryObj.getString("value"))
                "StringSet" -> {
                    val array = entryObj.getJSONArray("value")
                    val set = mutableSetOf<String>()
                    for (i in 0 until array.length()) {
                        set.add(array.getString(i))
                    }
                    editor.putStringSet(key, set)
                }
                else -> error("Unsupported setting type for $key.")
            }
        }
        return editor
    }
}
