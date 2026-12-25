package moe.shizuku.manager.module

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import moe.shizuku.manager.module.update.ModuleInstaller
import moe.shizuku.manager.utils.copyZipBytesTo
import moe.shizuku.manager.utils.copyVerifiedEntryTo
import okhttp3.OkHttpClient
import okhttp3.Request

object AdbModuleManager {

    private const val MODULES_DIR = "adb_modules"
    internal const val MODULES_RESTORE_BACKUP = ".modules-before-restore"
    private const val DISABLE_FILE = "disable"
    private const val MAX_OUTPUT_CHARS = 48 * 1024
    private const val MAX_EXTRACTED_BYTES = 32L * 1024L * 1024L
    internal const val MAX_ARCHIVE_BYTES = 40L * 1024L * 1024L
    private const val MAX_PROP_BYTES = 256L * 1024L
    private const val MAX_ENTRY_COUNT = 512
    private const val SCRIPT_TIMEOUT_SECONDS = 60L
    @Volatile
    private var servicesStartedForBinder = false

    val idRegex = Regex("[A-Za-z][A-Za-z0-9._-]{1,63}")
    fun isValidModuleId(id: String): Boolean = idRegex.matches(id)
    internal val storageMutex = Mutex()

    // Process-wide scope so downloads, ZIP installs, and module scripts are never
    // cancelled when a Composable dialog/screen leaves the composition.
    val operationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _modulesReloadTick = MutableStateFlow(0)
    val modulesReloadTick: StateFlow<Int> = _modulesReloadTick.asStateFlow()

    fun notifyModulesChanged() {
        _modulesReloadTick.value = _modulesReloadTick.value + 1
    }

    enum class ConsoleKind {
        INSTALL,
        ACTION,
        SERVICE
    }

    // Live output for streaming module actions and installations (KernelSU Next style)
    private val serviceProcesses = mutableMapOf<String, moe.shizuku.server.IRemoteProcess>()
    private val _runningServices = MutableStateFlow(setOf<String>())
    val runningServices = _runningServices.asStateFlow()

    fun stopService(moduleId: String): Boolean {
        val process = synchronized(serviceProcesses) { serviceProcesses[moduleId] } ?: return false
        return runCatching { process.destroy() }.isSuccess
    }

    private val _liveOutput = MutableStateFlow<LiveModuleOutput?>(null)
    val liveOutput: StateFlow<LiveModuleOutput?> = _liveOutput.asStateFlow()
    private val sessionLogLock = Any()
    private val sessionLogBuffer = StringBuilder()

    data class LiveModuleOutput(
        val moduleId: String,
        val moduleName: String,
        val text: String,
        val running: Boolean,
        val kind: ConsoleKind = ConsoleKind.ACTION,
        val subtitle: String = "",
        val progress: Float? = null,
        val succeeded: Boolean = false,
        val exitCode: Int? = null,
        val module: AdbModule? = null
    )

    @Synchronized
    fun modulesRoot(context: Context): File {
        val filesDir = context.filesDir
        // The installation stays private. ADB execution uses ModuleShellWorkspace.
        return File(filesDir, MODULES_DIR).apply {
            val backup = File(filesDir, MODULES_RESTORE_BACKUP)
            if (!exists() && backup.exists()) {
                check(backup.renameTo(this)) { "Unable to recover the previous modules directory." }
            }
            mkdirs()
        }
    }

    suspend fun listModules(context: Context): List<AdbModule> = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            val root = modulesRoot(context)
            root.listFiles { file -> file.isDirectory && file.name.startsWith(".") && file.name.endsWith(".old") }
                ?.forEach { backup ->
                    val id = backup.name.removePrefix(".").removeSuffix(".old")
                    val target = root.resolve(id)
                    if (isValidModuleId(id) && !target.exists()) {
                        check(backup.renameTo(target)) { "Unable to recover module $id." }
                    }
                }
            root
                .listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
                ?.mapNotNull(::readModule)
                ?.map { module ->
                    val token = if (module.axeronPluginVersion != null) AxPluginRuntime.ensureToken(module.directory) else null
                    module.copy(privilege = ModuleSettings.getModulePrivilege(module.id), installationToken = token)
                }
                ?.sortedWith(compareBy<AdbModule> { !it.enabled }.thenBy { it.name.lowercase(Locale.ROOT) })
                .orEmpty()
        }
    }

    suspend fun install(
        context: Context,
        uri: Uri,
        onLog: (String) -> Unit = {},
        onProgress: (Float?) -> Unit = {},
        expectedModuleId: String? = null,
        expectedVersionCode: Long? = null
    ): AdbModule = withContext(Dispatchers.IO) {
        val temp = File.createTempFile("adb_module_", ".zip", context.cacheDir)
        try {
            onLog("- Copying archive to staging cache...")
            val inputStream = if (uri.scheme.equals("file", ignoreCase = true)) {
                uri.path?.let { File(it).takeIf(File::isFile)?.inputStream() }
            } else {
                context.contentResolver.openInputStream(uri)
            }
            inputStream?.use { input ->
                temp.outputStream().use { output -> input.copyZipBytesTo(output, MAX_ARCHIVE_BYTES) }
            } ?: error("Unable to read selected ZIP file.")

            ZipFile(temp).use { zip ->
                require(zip.size() <= MAX_ENTRY_COUNT) { "Module ZIP has too many files." }
                val allEntries = zip.entries().asSequence().toList()
                onLog("- Opening ZIP archive (${allEntries.size} entries)...")
                val propEntry = allEntries.firstOrNull {
                    !it.isDirectory && it.name.replace('\\', '/').trim('/') == "module.prop"
                } ?: allEntries
                    .filter { !it.isDirectory && it.name.replace('\\', '/').trim('/').endsWith("/module.prop") }
                    .minByOrNull { it.name.count { ch -> ch == '/' || ch == '\\' } }
                    ?: error("module.prop is missing.")

                val propPath = propEntry.name.replace('\\', '/').trim('/')
                val rootPrefix = if (propPath == "module.prop") {
                    ""
                } else {
                    propPath.removeSuffix("module.prop")
                }

                val propBytes = ByteArrayOutputStream()
                zip.copyVerifiedEntryTo(propEntry, propBytes, MAX_PROP_BYTES)
                val props = parseModuleProp(propBytes.toString("UTF-8"))
                validateAxeronMetadata(props)
                val id = props["id"]?.trim().orEmpty()
                require(idRegex.matches(id)) { "Invalid module id: $id" }
                require(expectedModuleId == null || id == expectedModuleId) {
                    "Expected module $expectedModuleId, received $id."
                }
                val propName = props["name"]?.trim().takeUnless { it.isNullOrEmpty() } ?: id
                val propVersion = props["version"]?.trim().takeUnless { it.isNullOrEmpty() } ?: "1.0"
                val propVersionCode = props["versionCode"]?.trim() ?: "1"
                require(expectedVersionCode == null || propVersionCode.toLongOrNull() == expectedVersionCode) {
                    "The archive version does not match the update metadata."
                }
                val propAuthor = props["author"]?.trim().takeUnless { it.isNullOrEmpty() } ?: "Unknown"

                onLog("*********************************************************")
                onLog("* Name: $propName")
                onLog("* ID: $id")
                onLog("* Version: $propVersion ($propVersionCode)")
                onLog("* Author: $propAuthor")
                onLog("*********************************************************")
                onProgress(0.80f)

                val installedModule = storageMutex.withLock {
                    val modulesDir = modulesRoot(context)
                    val target = File(modulesDir, id)
                    val staging = File(modulesDir, ".$id.installing")
                    val backup = File(modulesDir, ".$id.old")
                    if (!target.exists() && backup.exists()) {
                        check(backup.renameTo(target)) { "Unable to recover the previous module." }
                    }
                    if (expectedVersionCode != null) {
                        val currentVersionCode = readModule(target)?.versionCode
                        require(currentVersionCode != null && expectedVersionCode > currentVersionCode) {
                            "Module update must be newer than the installed version."
                        }
                    }
                    val wasTrusted = ModuleSettings.isModuleTrusted(id)
                    val previousFingerprint = if (wasTrusted) moduleFingerprint(target) else null
                    staging.deleteRecursively()
                    check(staging.mkdir()) { "Unable to create the module staging directory." }
                    try {
                        onLog("- Preparing staging directory .${id}.installing...")

                        val extractedPaths = mutableSetOf<String>()
                        var extractedBytes = 0L
                        val totalEntries = allEntries.size.coerceAtLeast(1)
                        allEntries.forEachIndexed { idx, entry ->
                            val normalizedName = entry.name.replace('\\', '/').trim('/')
                            if (normalizedName.isBlank()) return@forEachIndexed
                            val relativeName = if (rootPrefix.isNotEmpty()) {
                                if (!normalizedName.startsWith(rootPrefix)) return@forEachIndexed
                                normalizedName.removePrefix(rootPrefix).trimStart('/')
                            } else {
                                normalizedName
                            }
                            if (relativeName.isBlank()) return@forEachIndexed

                            val cleanName = cleanZipName(relativeName)
                            require(cleanName.substringBefore('/') !in setOf(AxPluginRuntime.TOKEN_FILE, AxPluginRuntime.ACTIVE_FILE, AxPluginRuntime.ARCHIVE_FILE)) { "Reserved internal module entry." }
                            require(extractedPaths.add(cleanName)) { "Duplicate ZIP entry: $cleanName" }
                            val outFile = File(staging, cleanName)
                            ensureInside(staging, outFile)
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                val fileBytes = outFile.outputStream().use { output ->
                                    zip.copyVerifiedEntryTo(entry, output, MAX_EXTRACTED_BYTES - extractedBytes)
                                }
                                extractedBytes += fileBytes
                                onLog("- Extracting: $cleanName (${formatBytes(fileBytes)})")
                                onProgress(0.80f + ((idx + 1).toFloat() / totalEntries.toFloat()) * 0.16f)
                            }
                        }

                        // Preserve existing .source.prop across updates if not included in new ZIP
                        val existingSourceProp = target.resolve(".source.prop")
                        val stagingSourceProp = staging.resolve(".source.prop")
                        if (existingSourceProp.isFile && !stagingSourceProp.exists()) {
                            runCatching { existingSourceProp.copyTo(stagingSourceProp, overwrite = false) }
                        }

                        if (target.resolve(DISABLE_FILE).exists() && !staging.resolve(DISABLE_FILE).exists()) {
                            staging.resolve(DISABLE_FILE).writeText("disabled")
                        }

                        onLog("- Marking module scripts executable...")
                        markScriptsExecutable(staging, props["action"])
                        if (props.containsKey("axeronPlugin")) {
                            temp.copyTo(staging.resolve(AxPluginRuntime.ARCHIVE_FILE), overwrite = false)
                            AxPluginRuntime.newToken(staging)
                            onLog("- Plugin setup will run on first authorized invocation with the selected UID.")
                        }
                        check(readModule(staging)?.id == id) { "Installed module metadata is invalid." }
                        readModule(target)?.takeIf { it.axeronPluginVersion != null }?.let { old ->
                            AxPluginRuntime.retire(old, uninstall = false)
                        }
                        onLog("- Moving module into ${target.absolutePath}...")
                        // Atomic-ish swap: keep the old tree until the new one is in place.
                        check(backup.deleteRecursively()) { "Unable to clear the old module staging directory." }
                        if (wasTrusted && (previousFingerprint == null ||
                                previousFingerprint != moduleFingerprint(staging))) {
                            // Revoke before publishing the replacement directory.
                            ModuleSettings.setModuleTrusted(id, false, persistNow = true)
                            onLog("- Module content changed or could not be verified; Full Trust revoked.")
                        }
                        // Never transfer a privilege grant to replacement ZIP contents.
                        ModuleSettings.setModulePrivilege(id, ModulePrivilege.ADB)
                        if (target.exists()) {
                            check(target.renameTo(backup)) { "Unable to move the existing module aside." }
                        }
                        if (!staging.renameTo(target)) {
                            check(!backup.exists() || backup.renameTo(target)) {
                                "Unable to restore the previous module from ${backup.name}."
                            }
                            error("Unable to move module into storage.")
                        }
                        backup.deleteRecursively()
                        onProgress(1.0f)
                        readModule(target) ?: error("Installed module is unreadable.")
                    } finally {
                        staging.deleteRecursively()
                    }
                }
                notifyModulesChanged()
                installedModule
            }
        } finally {
            temp.delete()
        }
    }

    suspend fun changePrivilege(module: AdbModule, privilege: ModulePrivilege) = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            val current = requireNotNull(readModule(module.directory)) { "Module is no longer installed." }
            require(current.id == module.id && current.versionCode == module.versionCode) {
                "Module has changed. Refresh the list."
            }
            check(module.id !in runningServices.value) { "Stop the running service first." }
            if (current.axeronPluginVersion != null && ModuleSettings.getModulePrivilege(module.id) != privilege) {
                require(module.installationToken == current.installationToken) { "Plugin installation changed. Refresh the list." }
                AxPluginRuntime.retire(current, uninstall = false)
                AxPluginRuntime.newToken(current.directory)
            }
            ModuleSettings.setModulePrivilege(module.id, privilege)
            notifyModulesChanged()
        }
    }

    suspend fun setEnabled(module: AdbModule, enabled: Boolean) = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            val current = requireNotNull(readModule(module.directory)) { "Module is no longer installed." }
            if (current.axeronPluginVersion != null) {
                require(module.installationToken == current.installationToken) { "Plugin installation changed. Refresh the list." }
                if (!enabled) AxPluginRuntime.stop(current)
            }
            val disableFile = module.directory.resolve(DISABLE_FILE)
            if (enabled) {
                disableFile.delete()
            } else {
                disableFile.writeText("disabled")
            }
            notifyModulesChanged()
        }
    }

    suspend fun delete(module: AdbModule) = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            val current = readModule(module.directory)
            if (current?.axeronPluginVersion != null) {
                require(module.installationToken == current.installationToken) { "Plugin installation changed. Refresh the list." }
                AxPluginRuntime.retire(current, uninstall = true)
            }
            ModuleSettings.setModuleTrusted(module.id, false)
            ModuleSettings.setModulePrivilege(module.id, ModulePrivilege.ADB)
            module.directory.deleteRecursively()
            notifyModulesChanged()
        }
    }

    suspend fun runAction(module: AdbModule): ModuleActionResult =
        runModuleScript(module, ConsoleKind.ACTION, live = false)

    suspend fun runActionStreaming(module: AdbModule): ModuleActionResult =
        runModuleScript(module, ConsoleKind.ACTION, live = true)

    suspend fun runService(module: AdbModule): ModuleActionResult =
        runModuleScript(module, ConsoleKind.SERVICE, live = false)

    suspend fun runServiceStreaming(module: AdbModule): ModuleActionResult =
        runModuleScript(module, ConsoleKind.SERVICE, live = true)

    fun launchInstallFromUri(
        context: Context,
        uri: Uri,
        displayName: String = "ZIP Module",
        deleteFile: File? = null,
        onFinished: (Result<AdbModule>) -> Unit = {}
    ) {
        val appContext = context.applicationContext
        beginConsoleSession(
            moduleId = "install",
            moduleName = displayName,
            kind = ConsoleKind.INSTALL,
            subtitle = deleteFile?.name ?: uri.lastPathSegment ?: "module.zip",
            initialBanner = buildString {
                appendLine("*********************************************************")
                appendLine("* Shevery Module Installer")
                appendLine("* Source: ${deleteFile?.name ?: uri.lastPathSegment ?: displayName}")
                appendLine("*********************************************************")
            },
            progress = 0.05f
        )
        operationScope.launch {
            val result = runCatching {
                install(
                    context = appContext,
                    uri = uri,
                    onLog = ::appendConsoleLine,
                    onProgress = ::updateConsoleProgress
                )
            }
            try {
                deleteFile?.delete()
            } catch (_: Exception) {
            }
            result.fold(
                onSuccess = { module ->
                    appendConsoleLine("---------------------------------------------------------")
                    appendConsoleLine("[✓] Installed ${module.name} v${module.version ?: "1.0"} (${module.formattedSize})")
                    appendConsoleLine("*********************************************************")
                    completeConsoleSession(
                        moduleId = module.id,
                        moduleName = module.name,
                        module = module,
                        succeeded = true,
                        exitCode = 0
                    )
                },
                onFailure = { err ->
                    appendConsoleLine("---------------------------------------------------------")
                    appendConsoleLine("[!] Installation failed: ${err.message ?: err.javaClass.simpleName}")
                    appendConsoleLine("*********************************************************")
                    completeConsoleSession(
                        moduleId = "install",
                        moduleName = displayName,
                        module = null,
                        succeeded = false,
                        exitCode = 1
                    )
                }
            )
            onFinished(result)
        }
    }

    fun launchCatalogInstall(
        context: Context,
        moduleId: String,
        moduleName: String,
        owner: String,
        repo: String,
        subPath: String? = null,
        expectedModuleId: String? = null,
        onFinished: (Result<AdbModule>) -> Unit = {}
    ) {
        val appContext = context.applicationContext
        val modeLabel = if (ModuleSettings.getInstallMode() == ModuleSettings.InstallMode.SOURCES) {
            "Build from sources"
        } else {
            "Release ZIP"
        }
        beginConsoleSession(
            moduleId = moduleId,
            moduleName = moduleName,
            kind = ConsoleKind.INSTALL,
            subtitle = "$owner/$repo • $modeLabel",
            initialBanner = buildString {
                appendLine("*********************************************************")
                appendLine("* Shevery Module Installer")
                appendLine("* Module: $moduleName ($moduleId)")
                appendLine("* Source: github.com/$owner/$repo")
                appendLine("*********************************************************")
            },
            progress = 0.01f
        )
        operationScope.launch {
            val result = ModuleInstaller.getInstance().installModule(
                context = appContext,
                moduleId = moduleId,
                owner = owner,
                repo = repo,
                subPath = subPath,
                onLog = ::appendConsoleLine,
                onProgress = ::updateConsoleProgress,
                expectedModuleId = expectedModuleId
            )
            result.fold(
                onSuccess = { module ->
                    appendConsoleLine("---------------------------------------------------------")
                    appendConsoleLine("[✓] Installed ${module.name} v${module.version ?: "1.0"} (${module.formattedSize})")
                    appendConsoleLine("*********************************************************")
                    completeConsoleSession(
                        moduleId = module.id,
                        moduleName = module.name,
                        module = module,
                        succeeded = true,
                        exitCode = 0
                    )
                },
                onFailure = { err ->
                    appendConsoleLine("---------------------------------------------------------")
                    appendConsoleLine("[!] Installation failed: ${err.message ?: err.javaClass.simpleName}")
                    appendConsoleLine("*********************************************************")
                    completeConsoleSession(
                        moduleId = moduleId,
                        moduleName = moduleName,
                        module = null,
                        succeeded = false,
                        exitCode = 1
                    )
                }
            )
            onFinished(result)
        }
    }

    fun launchUrlUpdateInstall(
        context: Context,
        module: AdbModule,
        zipUrl: String,
        newVersion: String,
        newVersionCode: Long? = null,
        onFinished: (Result<AdbModule>) -> Unit = {}
    ) {
        val appContext = context.applicationContext
        beginConsoleSession(
            moduleId = module.id,
            moduleName = module.name,
            kind = ConsoleKind.INSTALL,
            subtitle = "Update -> v$newVersion",
            initialBanner = buildString {
                appendLine("*********************************************************")
                appendLine("* Shevery Module Updater")
                appendLine("* Module: ${module.name} (${module.id})")
                appendLine("* Target version: v$newVersion")
                appendLine("*********************************************************")
            },
            progress = 0.02f
        )
        operationScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    appendConsoleLine("- Downloading update from $zipUrl...")
                    val client = OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS)
                        .callTimeout(120, TimeUnit.SECONDS)
                        .followSslRedirects(false)
                        .build()
                    require(newVersionCode != null) { "Signed module updates require a versionCode." }
                    val request = Request.Builder().url(zipUrl).build()
                    require(request.url.isHttps) { "Module updates require HTTPS." }
                    val cacheDir = File(appContext.cacheDir, "module_zips").apply { mkdirs() }
                    val publicKey = parseModuleProp(module.directory.resolve("module.prop").readText())["updatePublicKey"]
                    require(!publicKey.isNullOrBlank()) {
                        "Direct updates require an installed publisher key. Install a verified ZIP manually."
                    }
                    val key = java.security.KeyFactory.getInstance("RSA").generatePublic(
                        java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(publicKey))
                    )
                    require((key as java.security.interfaces.RSAPublicKey).modulus.bitLength() >= 2048)
                    val verifier = java.security.Signature.getInstance("SHA256withRSA").apply { initVerify(key) }
                    val zipFile = File.createTempFile("module-update-", ".zip", cacheDir)
                    try {
                        client.newCall(request).execute().use { resp ->
                            if (!resp.isSuccessful) throw IllegalStateException("Download failed: HTTP ${resp.code}")
                            val signature = requireNotNull(resp.header("X-Shevery-Module-Signature")) {
                                "Module update signature is missing."
                            }
                            val body = resp.body ?: throw IllegalStateException("Empty response body")
                            val total = body.contentLength()
                            require(total <= MAX_ARCHIVE_BYTES) { "Module update exceeds the archive size limit." }
                            body.byteStream().use { input ->
                                zipFile.outputStream().use { output ->
                                    val buffer = ByteArray(8192)
                                    var downloaded = 0L
                                    var nextMilestone = 25
                                    while (true) {
                                        val read = input.read(buffer)
                                        if (read <= 0) break
                                        downloaded += read
                                        require(downloaded <= MAX_ARCHIVE_BYTES) { "Module update exceeds the archive size limit." }
                                        verifier.update(buffer, 0, read)
                                        output.write(buffer, 0, read)
                                        if (total > 0L) {
                                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                            updateConsoleProgress(0.05f + (pct / 100f) * 0.70f)
                                            if (pct >= nextMilestone && nextMilestone <= 100) {
                                                appendConsoleLine("  ↳ $pct% (${formatBytes(downloaded)} / ${formatBytes(total)})")
                                                nextMilestone += 25
                                            }
                                        }
                                    }
                                }
                            }
                            require(verifier.verify(java.util.Base64.getDecoder().decode(signature))) {
                                "Module update signature does not match the installed publisher key."
                            }
                        }
                        appendConsoleLine("- Downloaded ${zipFile.name} (${formatBytes(zipFile.length())})")
                        install(
                            context = appContext,
                            uri = Uri.fromFile(zipFile),
                            onLog = ::appendConsoleLine,
                            onProgress = ::updateConsoleProgress,
                            expectedModuleId = module.id,
                            expectedVersionCode = newVersionCode
                        )
                    } finally {
                        zipFile.delete()
                    }
                }
            }
            result.fold(
                onSuccess = { updated ->
                    appendConsoleLine("---------------------------------------------------------")
                    appendConsoleLine("[✓] Updated ${updated.name} to v${updated.version ?: newVersion}")
                    appendConsoleLine("*********************************************************")
                    completeConsoleSession(
                        moduleId = updated.id,
                        moduleName = updated.name,
                        module = updated,
                        succeeded = true,
                        exitCode = 0
                    )
                },
                onFailure = { err ->
                    appendConsoleLine("---------------------------------------------------------")
                    appendConsoleLine("[!] Update failed: ${err.message ?: err.javaClass.simpleName}")
                    appendConsoleLine("*********************************************************")
                    completeConsoleSession(
                        moduleId = module.id,
                        moduleName = module.name,
                        module = module,
                        succeeded = false,
                        exitCode = 1
                    )
                }
            )
            onFinished(result)
        }
    }

    fun launchScriptExecution(
        module: AdbModule,
        isService: Boolean,
        onFinished: (Result<ModuleActionResult>) -> Unit = {}
    ) {
        operationScope.launch {
            val result = runCatching {
                if (isService) {
                    runServiceStreaming(module)
                } else {
                    runActionStreaming(module)
                }
            }
            result.onFailure { err ->
                val scriptName = if (isService) {
                    module.serviceScript?.name ?: "service.sh"
                } else {
                    module.actionScript?.name ?: "action.sh"
                }
                val kind = if (isService) ConsoleKind.SERVICE else ConsoleKind.ACTION
                val currentText = _liveOutput.value?.text.orEmpty()
                val failureLog = buildString {
                    if (currentText.isBlank()) {
                        appendLine("*********************************************************")
                        appendLine("* Shevery Module Runner")
                        appendLine("* Module: ${module.name} (${module.id})")
                        appendLine("* Script: $scriptName")
                        appendLine("*********************************************************")
                    } else {
                        append(currentText)
                        if (!currentText.endsWith("\n")) appendLine()
                    }
                    appendLine("---------------------------------------------------------")
                    appendLine("[!] Execution failed: ${err.message ?: err.javaClass.simpleName}")
                    appendLine("*********************************************************")
                }
                _liveOutput.value = LiveModuleOutput(
                    moduleId = module.id,
                    moduleName = module.name,
                    text = failureLog.takeLast(MAX_OUTPUT_CHARS),
                    running = false,
                    kind = kind,
                    subtitle = scriptName,
                    progress = null,
                    succeeded = false,
                    exitCode = -1,
                    module = module
                )
            }
            onFinished(result)
        }
    }

    suspend fun runEnabledServicesIfAllowed(context: Context): List<Pair<AdbModule, ModuleActionResult>> =
        withContext(Dispatchers.IO) {
            if (!Shizuku.pingBinder() || servicesStartedForBinder) {
                return@withContext emptyList()
            }
            servicesStartedForBinder = true
            val eligible = listModules(context)
                .filter { it.enabled && it.hasService && ModuleSettings.canRunService(it) && ModuleSettings.canRunBackground(it) }
            eligible.filter { it.axeronPluginVersion != null }.forEach { module ->
                operationScope.launch { runCatching { runService(module) } }
            }
            eligible.filter { it.axeronPluginVersion == null }
                .mapNotNull { module -> runCatching { module to runService(module) }.getOrNull() }
        }

    fun resetServiceRunGuard() {
        servicesStartedForBinder = false
    }

    private data class ScriptLaunch(val module: AdbModule, val script: File, val content: String)

    private suspend fun runModuleScript(
        module: AdbModule,
        kind: ConsoleKind,
        live: Boolean
    ): ModuleActionResult = withContext(Dispatchers.IO) {
        check(module.enabled) { "Module is disabled." }
        val privilege = ModuleSettings.getModulePrivilege(module.id)
        val service = privilege.service()
        var log: RandomAccessFile? = null
        if (privilege == ModulePrivilege.ADB) ensureAdbShim(service)
        try {
            val (workspace, launch) = ModuleShellWorkspace.prepare(module, service, boot = kind == ConsoleKind.SERVICE) { current ->
                check(ModuleSettings.getModulePrivilege(current.id) == privilege) { "Module privilege changed. Try again." }
                val isService = kind == ConsoleKind.SERVICE
                val script = if (isService) {
                    check(ModuleSettings.canRunService(current) && ModuleSettings.canRunBackground(current)) {
                        "Module service is blocked by module access policy."
                    }
                    current.serviceScript ?: current.directory.resolve("post-fs-data.sh").takeIf { current.axeronPluginVersion != null && it.isFile }
                } else {
                    check(ModuleSettings.canRunAction(current)) { "Module action is blocked by module access policy." }
                    current.actionScript ?: current.directory.resolve("customize.sh").takeIf { current.axeronPluginVersion != null && it.isFile }
                }
                check(script != null && script.isFile) { "Module entry script is no longer available." }
                val content = script.readText().removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
                // Pin the log to this installation too. A replacement can unlink it while
                // the service runs, so reopening the path on exit would target the next install.
                current.logsDir.mkdirs()
                log = RandomAccessFile(if (isService) current.lastServiceLog else current.lastActionLog, "rw")
                ScriptLaunch(current, script, content)
            }
            workspace.use {
                executeModuleScript(launch, checkNotNull(log), live, kind, service, it.directory)
            }
        } finally {
            log?.close()
        }
    }

    private fun executeModuleScript(
        launch: ScriptLaunch,
        logFile: RandomAccessFile,
        live: Boolean,
        kind: ConsoleKind,
        service: IShizukuService,
        workingDirectory: File
    ): ModuleActionResult {
        val (module, script, scriptContent) = launch
        val arch = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val path = moduleExecutionPath(workingDirectory, service.uid == 2000)
        val streamingBuffer = StringBuilder()
        if (live) {
            val header = buildString {
                appendLine("*********************************************************")
                appendLine("* Shevery Module Runner")
                appendLine("* Module: ${module.name} (${module.id}) v${module.version ?: "1.0"}")
                appendLine("* Script: ${script.name} | Arch: $arch")
                appendLine("*********************************************************")
                appendLine("$ sh ${script.name}")
            }
            streamingBuffer.append(header)
            updateLiveOutput(
                module = module,
                text = streamingBuffer.toString(),
                running = true,
                kind = kind,
                subtitle = script.name,
                succeeded = false,
                exitCode = null
            )
        }

        val legacyEnv = arrayOf(
            "MODDIR=${workingDirectory.absolutePath}",
            "MODPATH=${workingDirectory.absolutePath}",
            "ASH_STANDALONE=1",
            "SHIZUKU_MODULE_ID=${module.id}",
            "SHIZUKU_MODULE_MODE=${ModuleSettings.getAccessMode().value}",
            "SHIZUKU_MODULE_TRUSTED=${if (ModuleSettings.isModuleTrusted(module.id)) "1" else "0"}",
            "SHIZUKU_MODULE_BACKGROUND=${if (ModuleSettings.canRunBackground(module)) "1" else "0"}",
            "AXERON=true",
            "AXERONVER=1.0.0",
            "AXERON_PLUGIN=${module.id}",
            "BOOTMODE=true",
            "API=${android.os.Build.VERSION.SDK_INT}",
            "ARCH=$arch",
            "PATH=$path"
        )
        val env = if (module.axeronPluginVersion != null) {
            (legacyEnv + AxPluginRuntime.environment(module, workingDirectory, service.uid))
                .associateBy { it.substringBefore('=') }.values.toTypedArray()
        } else legacyEnv
        val wrappedScript = buildString {
            appendLine("cd \"\$MODDIR\" || exit 1")
            if (module.axeronPluginVersion != null) {
                appendLine(AxPluginRuntime.helpers)
                // Setup and boot hooks were already invoked by prepare, never source them twice.
                appendLine(if (script.name in setOf("customize.sh", "post-fs-data.sh")) ":" else ". \"\$0\"")
            } else {
                appendLine("ui_print() { echo \"\$@\"; }")
                appendLine(scriptContent)
            }
        }
        // The argument after sh -c's command becomes $0, including for nested entry scripts.
        val entry = workingDirectory.resolve(script.relativeTo(module.directory))
        fun startProcess() = service.newProcess(
            arrayOf("sh", "-c", wrappedScript, entry.absolutePath), env, "/data/local/tmp"
        )
        val isService = kind == ConsoleKind.SERVICE
        val remote = if (isService) synchronized(serviceProcesses) {
            check(module.id !in serviceProcesses) { "Module service is already running." }
            startProcess().also {
                serviceProcesses[module.id] = it
                _runningServices.value = serviceProcesses.keys.toSet()
            }
        } else startProcess()
        try {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(remote.getOutputStream()).close() }
            val stdoutPfd = remote.getInputStream()
            val stderrPfd = remote.getErrorStream()
            var stdout = ""
            var stderr = ""
            val stdoutThread = Thread {
                if (live) {
                    val collected = StringBuilder()
                    try {
                        ParcelFileDescriptor.AutoCloseInputStream(stdoutPfd).bufferedReader(Charsets.UTF_8).use { r ->
                            val buffer = CharArray(256)
                            while (true) {
                                val read = r.read(buffer)
                                if (read <= 0) break
                                val chunk = String(buffer, 0, read)
                                val snapshot = synchronized(streamingBuffer) {
                                    collected.appendBounded(chunk)
                                    streamingBuffer.appendBounded(chunk)
                                    stdout = collected.toString()
                                    streamingBuffer.toString()
                                }
                                updateLiveOutput(
                                    module = module,
                                    text = snapshot.takeLast(MAX_OUTPUT_CHARS),
                                    running = true,
                                    kind = kind,
                                    subtitle = script.name,
                                    succeeded = false,
                                    exitCode = null
                                )
                            }
                        }
                    } catch (ignore: Exception) {
                    } finally {
                        stdout = collected.toString()
                    }
                } else {
                    try {
                        stdout = ModuleNative.readPfdTail(stdoutPfd, MAX_OUTPUT_CHARS)
                            ?: readStreamTail(ParcelFileDescriptor.AutoCloseInputStream(stdoutPfd))
                    } catch (ignore: Exception) { }
                }
            }
            val stderrThread = Thread {
                if (live) {
                    val collected = StringBuilder()
                    try {
                        ParcelFileDescriptor.AutoCloseInputStream(stderrPfd).bufferedReader(Charsets.UTF_8).use { r ->
                            val buffer = CharArray(256)
                            while (true) {
                                val read = r.read(buffer)
                                if (read <= 0) break
                                val chunk = String(buffer, 0, read)
                                val snapshot = synchronized(streamingBuffer) {
                                    collected.appendBounded(chunk)
                                    streamingBuffer.appendBounded(chunk)
                                    stderr = collected.toString()
                                    streamingBuffer.toString()
                                }
                                updateLiveOutput(
                                    module = module,
                                    text = snapshot.takeLast(MAX_OUTPUT_CHARS),
                                    running = true,
                                    kind = kind,
                                    subtitle = script.name,
                                    succeeded = false,
                                    exitCode = null
                                )
                            }
                        }
                    } catch (ignore: Exception) {
                    } finally {
                        stderr = collected.toString()
                    }
                } else {
                    try {
                        stderr = ModuleNative.readPfdTail(stderrPfd, MAX_OUTPUT_CHARS)
                            ?: readStreamTail(ParcelFileDescriptor.AutoCloseInputStream(stderrPfd))
                    } catch (ignore: Exception) { }
                }
            }
            stdoutThread.isDaemon = true
            stderrThread.isDaemon = true
            stdoutThread.start()
            stderrThread.start()
            val finished = if (module.axeronPluginVersion != null && isService) {
                // AxManager services may remain foreground processes until explicitly stopped.
                while (!remote.waitForTimeout(SCRIPT_TIMEOUT_SECONDS, TimeUnit.SECONDS.name)) { /* poll Binder */ }
                true
            } else remote.waitForTimeout(SCRIPT_TIMEOUT_SECONDS, TimeUnit.SECONDS.name)
            val exitCode = if (finished) {
                remote.exitValue()
            } else {
                remote.destroy()
                try { stdoutPfd.close() } catch (ignore: Exception) {}
                try { stderrPfd.close() } catch (ignore: Exception) {}
                124
            }
            stdoutThread.join(3000)
            stderrThread.join(3000)
            if (stdoutThread.isAlive) runCatching { stdoutPfd.close() }
            if (stderrThread.isAlive) runCatching { stderrPfd.close() }

            if (live) {
                val footer = buildString {
                    if (streamingBuffer.isNotEmpty() && !streamingBuffer.endsWith("\n")) {
                        appendLine()
                    }
                    if (stdout.isBlank() && stderr.isBlank()) {
                        appendLine("(Process completed with no console output)")
                    }
                    appendLine("---------------------------------------------------------")
                    if (!finished) {
                        appendLine("[!] Process timed out after ${SCRIPT_TIMEOUT_SECONDS}s (exit code 124)")
                    } else if (exitCode == 0) {
                        appendLine("[✓] Process finished with exit code 0")
                    } else {
                        appendLine("[!] Process exited with code $exitCode")
                    }
                    appendLine("*********************************************************")
                }
                val snapshot = synchronized(streamingBuffer) {
                    streamingBuffer.appendBounded(footer)
                    streamingBuffer.toString()
                }
                updateLiveOutput(
                    module = module,
                    text = snapshot.takeLast(MAX_OUTPUT_CHARS),
                    running = false,
                    kind = kind,
                    subtitle = script.name,
                    succeeded = finished && exitCode == 0,
                    exitCode = exitCode
                )
            }

            val result = ModuleActionResult(
                exitCode = exitCode,
                stdout = stdout.takeLast(MAX_OUTPUT_CHARS),
                stderr = stderr.takeLast(MAX_OUTPUT_CHARS)
            )
            writeLastLog(logFile, module, script, result, finished)
            return result
        } finally {
            if (isService) synchronized(serviceProcesses) {
                serviceProcesses.remove(module.id)
                _runningServices.value = serviceProcesses.keys.toSet()
            }
            runCatching { remote.destroy() }
        }
    }

    private fun beginConsoleSession(
        moduleId: String,
        moduleName: String,
        kind: ConsoleKind,
        subtitle: String,
        initialBanner: String,
        progress: Float?
    ) {
        val snapshot = synchronized(sessionLogLock) {
            sessionLogBuffer.clear()
            sessionLogBuffer.append(initialBanner)
            sessionLogBuffer.toString()
        }
        _liveOutput.value = LiveModuleOutput(
            moduleId = moduleId,
            moduleName = moduleName,
            text = snapshot,
            running = true,
            kind = kind,
            subtitle = subtitle,
            progress = progress,
            succeeded = false,
            exitCode = null,
            module = null
        )
    }

    private fun appendConsoleLine(line: String) {
        val snapshot = synchronized(sessionLogLock) {
            sessionLogBuffer.appendBounded(line + "\n")
            sessionLogBuffer.toString()
        }
        val current = _liveOutput.value ?: return
        _liveOutput.value = current.copy(text = snapshot.takeLast(MAX_OUTPUT_CHARS))
    }

    private fun updateConsoleProgress(progress: Float?) {
        val current = _liveOutput.value ?: return
        _liveOutput.value = current.copy(progress = progress?.coerceIn(0f, 1f))
    }

    private fun completeConsoleSession(
        moduleId: String,
        moduleName: String,
        module: AdbModule?,
        succeeded: Boolean,
        exitCode: Int
    ) {
        val snapshot = synchronized(sessionLogLock) { sessionLogBuffer.toString() }
        val current = _liveOutput.value
        _liveOutput.value = LiveModuleOutput(
            moduleId = moduleId,
            moduleName = moduleName,
            text = snapshot.takeLast(MAX_OUTPUT_CHARS),
            running = false,
            kind = current?.kind ?: ConsoleKind.INSTALL,
            subtitle = current?.subtitle.orEmpty(),
            progress = if (succeeded) 1.0f else null,
            succeeded = succeeded,
            exitCode = exitCode,
            module = module
        )
    }

    private fun updateLiveOutput(
        module: AdbModule,
        text: String,
        running: Boolean,
        kind: ConsoleKind = ConsoleKind.ACTION,
        subtitle: String = "",
        succeeded: Boolean = false,
        exitCode: Int? = null
    ) {
        _liveOutput.value = LiveModuleOutput(
            moduleId = module.id,
            moduleName = module.name,
            text = text,
            running = running,
            kind = kind,
            subtitle = subtitle,
            progress = null,
            succeeded = succeeded,
            exitCode = exitCode,
            module = module
        )
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        return String.format(Locale.US, "%.2f MB", kb / 1024.0)
    }

    private fun StringBuilder.appendBounded(chunk: String) {
        append(chunk)
        if (length > MAX_OUTPUT_CHARS * 2) {
            delete(0, length - MAX_OUTPUT_CHARS)
        }
    }

    fun clearLiveOutput() {
        _liveOutput.value = null
    }

    /**
     * Stable digest of the module payload. Used to revoke Full Trust when an update
     * replaces a trusted module with different content.
     */
    private fun moduleFingerprint(directory: File): String? {
        if (!directory.isDirectory) return null
        if (ModuleNative.isAvailable) {
            return ModuleNative.nativeModuleFingerprint(directory.absolutePath)
        }
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val fileDigest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            val files = directory.walkTopDown()
                .onFail { _, exception -> throw exception }
                .filter { it.isFile }
                .sortedBy { it.relativeTo(directory).invariantSeparatorsPath }
            for (file in files) {
                val relative = file.relativeTo(directory).invariantSeparatorsPath
                ensureInside(directory, file)
                digest.update(relative.toByteArray(Charsets.UTF_8))
                digest.update(0)
                BufferedInputStream(file.inputStream()).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        fileDigest.update(buffer, 0, read)
                    }
                }
                digest.update(fileDigest.digest())
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    fun readModule(directory: File): AdbModule? {
        val propFile = directory.resolve("module.prop")
        if (!propFile.isFile || propFile.length() > MAX_PROP_BYTES) return null

        val props = parseModuleProp(propFile.readText())
        if (runCatching { validateAxeronMetadata(props) }.isFailure) return null
        val id = props["id"]?.trim().orEmpty()
        if (!idRegex.matches(id)) return null

        val name = props["name"]?.trim().takeUnless { it.isNullOrEmpty() } ?: id
        val version = props["version"]?.trim().takeUnless { it.isNullOrEmpty() } ?: "1.0"
        val versionCode = props["versionCode"]?.trim()?.toLongOrNull() ?: 1L

        return AdbModule(
            id = id,
            name = name,
            version = version,
            versionCode = versionCode,
            author = props["author"]?.takeIf { it.isNotBlank() },
            description = props["description"]?.takeIf { it.isNotBlank() },
            directory = directory,
            banner = findFirstExistingFile(
                directory,
                props["banner"],
                "banner.png",
                "banner.jpg",
                "banner.jpeg",
                "banner.webp"
            ),
            icon = findFirstExistingFile(
                directory,
                props["icon"],
                "icon.png",
                "icon.jpg",
                "icon.jpeg",
                "icon.webp"
            ) ?: findFirstExistingDir(
                directory,
                props["webui"],
                "webroot",
                "webui",
                "web"
            )?.let { webRoot ->
                findFirstExistingFile(
                    webRoot,
                    "icon.png",
                    "icon.jpg",
                    "icon.webp",
                    "favicon.png",
                    "favicon.ico"
                )
            },
            webRoot = findFirstExistingDir(
                directory,
                props["webui"],
                "webroot",
                "webui",
                "web"
            ),
            declaresShellBridge = props["usesShellBridge"]?.toBooleanStrictOrNull()
                ?: props["shellBridge"]?.toBooleanStrictOrNull()
                ?: (props["axeronPlugin"] != null),
            actionScript = findFirstExistingFile(
                directory,
                props["action"],
                "action.sh",
                "common/action.sh",
                "run.sh",
                "main.sh",
                "exec.sh"
            ),
            serviceScript = findFirstExistingFile(
                directory,
                props["service"],
                "service.sh",
                "common/service.sh",
                "late_start.sh"
            ),
            logsDir = directory.resolve("logs"),
            sizeBytes = directory.walkTopDown()
                .filter { it.isFile }
                .sumOf { it.length() },
            enabled = !directory.resolve(DISABLE_FILE).exists(),
            url = props["url"]?.takeIf { it.isNotBlank() } ?: props["github"]?.takeIf { it.isNotBlank() },
            updateJson = props["updateJson"]?.takeIf { it.isNotBlank() },
            axeronPluginVersion = props["axeronPlugin"]?.toIntOrNull(),
            installationToken = AxPluginRuntime.token(directory)
        )
    }

    internal fun validateAxeronMetadata(props: Map<String, String>) {
        val version = props["axeronPlugin"] ?: return
        require((version.toIntOrNull() ?: -1) in 1..AxPluginRuntime.API_VERSION) {
            "Unsupported AxManager plugin version: $version."
        }
        require(props["versionCode"]?.toLongOrNull() != null) {
            "AxManager plugin requires a numeric versionCode."
        }
    }

    internal fun parseModuleProp(content: String): Map<String, String> {
        return content.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
            .associate {
                val index = it.indexOf('=')
                it.substring(0, index).trim() to it.substring(index + 1).trim()
            }
    }

    private fun cleanZipName(name: String): String {
        val clean = name.replace('\\', '/').trim('/')
        require(clean.isNotBlank()) { "Invalid ZIP entry." }
        val parts = clean.split('/')
        require(parts.none { it.isBlank() || it == "." || it == ".." }) {
            "Unsafe ZIP entry: $name"
        }
        return clean
    }

    private fun ensureInside(root: File, child: File) {
        val rootPath = root.canonicalPath
        val childPath = child.canonicalPath
        require(childPath == rootPath || childPath.startsWith("$rootPath/")) {
            "Unsafe module path: ${child.name}"
        }
    }

    internal fun markScriptsExecutable(directory: File, customAction: String?) {
        val declared = customAction?.trim()?.trim('/')
        directory.walkTopDown().forEach { file ->
            if (file.isDirectory ||
                file.extension.equals("sh", ignoreCase = true) ||
                (file.isFile && file.relativeTo(directory).invariantSeparatorsPath.startsWith("system/bin/")) ||
                (declared != null && file.isFile && file.toRelativeString(directory) == declared)
            ) {
                file.setExecutable(true, true)
            }
        }
    }

    private fun writeLastLog(
        logFile: RandomAccessFile,
        module: AdbModule,
        script: File,
        result: ModuleActionResult,
        finished: Boolean
    ) {
        logFile.setLength(0)
        logFile.write(
            buildString {
                appendLine("module=${module.id}")
                appendLine("script=${script.name}")
                appendLine("exitCode=${result.exitCode}")
                appendLine("timedOut=${!finished}")
                if (result.stdout.isNotBlank()) {
                    appendLine("--- stdout ---")
                    appendLine(result.stdout.trimEnd())
                }
                if (result.stderr.isNotBlank()) {
                    appendLine("--- stderr ---")
                    appendLine(result.stderr.trimEnd())
                }
            }.toByteArray()
        )
    }

    private fun findFirstExistingFile(directory: File, vararg paths: String?): File? {
        return paths.asSequence()
            .filterNotNull()
            .map { it.replace('\\', '/').trim().trim('/') }
            .filter { it.isNotBlank() }
            .mapNotNull { rel ->
                val candidate = directory.resolve(rel)
                runCatching {
                    ensureInside(directory, candidate)
                    candidate.takeIf { it.isFile }
                }.getOrNull()
            }
            .firstOrNull()
    }

    private fun findFirstExistingDir(directory: File, vararg paths: String?): File? {
        return paths.asSequence()
            .filterNotNull()
            .map { it.replace('\\', '/').trim().trim('/') }
            .filter { it.isNotBlank() }
            .mapNotNull { rel ->
                val candidate = directory.resolve(rel)
                runCatching {
                    ensureInside(directory, candidate)
                    candidate.takeIf { it.isDirectory }
                }.getOrNull()
            }
            .firstOrNull()
    }

    private fun readStreamTail(inputStream: java.io.InputStream): String {
        return inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buffer = CharArray(8192)
            val tail = StringBuilder()
            while (true) {
                val read = reader.read(buffer)
                if (read <= 0) break
                tail.append(buffer, 0, read)
                if (tail.length > MAX_OUTPUT_CHARS * 2) {
                    tail.delete(0, tail.length - MAX_OUTPUT_CHARS)
                }
            }
            if (tail.length > MAX_OUTPUT_CHARS) {
                tail.substring(tail.length - MAX_OUTPUT_CHARS)
            } else {
                tail.toString()
            }
        }
    }

    internal fun moduleExecutionPath(directory: File, adb: Boolean): String =
        "${directory.absolutePath}/system/bin:" +
            (if (adb) "/data/local/tmp/shevery/bin:" else "") +
            "/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin"

    fun ensureAdbShim(service: IShizukuService) {
        check(service.uid == 2000) { "ADB shim requires shell UID." }
        runCatching {
            val shimScript = """
                mkdir -p /data/local/tmp/shevery/bin 2>/dev/null
                chmod 0700 /data/local/tmp/shevery /data/local/tmp/shevery/bin 2>/dev/null
                rm -f /data/local/tmp/shevery/bin/adb 2>/dev/null
                cat << 'EOF' > /data/local/tmp/shevery/bin/adb
#!/system/bin/sh
while [ ${'$'}# -gt 0 ]; do
    case "${'$'}1" in
        -s|-H|-P|-L) shift 2 ;;
        -d|-e) shift 1 ;;
        *) break ;;
    esac
done
case "${'$'}1" in
    shell)
        shift
        if [ ${'$'}# -eq 0 ]; then
            exec /system/bin/sh
        else
            exec /system/bin/sh -c "${'$'}*"
        fi
        ;;
    devices)
        echo "List of devices attached"
        echo "shevery-device	device"
        exit 0
        ;;
    version)
        echo "Android Debug Bridge version 1.0.41"
        echo "Version shevery-adb-shim"
        exit 0
        ;;
    get-state|get-serialno)
        echo "shevery-device"
        exit 0
        ;;
    wait-for-device)
        exit 0
        ;;
    push|pull)
        shift
        exec cp -r "${'$'}@"
        ;;
    install)
        shift
        exec pm install "${'$'}@"
        ;;
    uninstall)
        shift
        exec pm uninstall "${'$'}@"
        ;;
    *)
        if [ ${'$'}# -eq 0 ]; then
            exec /system/bin/sh
        else
            exec /system/bin/sh -c "${'$'}*"
        fi
        ;;
esac
EOF
                chmod 0700 /data/local/tmp/shevery/bin/adb 2>/dev/null
            """.trimIndent()
            val proc = service.newProcess(arrayOf("sh", "-c", shimScript), null, "/data/local/tmp")
            proc?.waitForTimeout(5, TimeUnit.SECONDS.name)
        }
    }
}
