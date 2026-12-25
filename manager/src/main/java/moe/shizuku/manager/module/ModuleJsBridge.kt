package moe.shizuku.manager.module

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import android.webkit.JavascriptInterface
import org.json.JSONObject
import moe.shizuku.manager.utils.isAtOrBelow
import java.io.BufferedInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

class ModuleJsBridge(
    private val module: AdbModule,
    private val webView: android.webkit.WebView,
    private val commandReviewer: ModuleCommandReviewer? = null
) {

    private val privilege = ModuleSettings.getModulePrivilege(module.id)
    @Volatile private var closed = false
    internal fun close() { closed = true }

    private fun validUrl(currentUrl: String?): Boolean {
        val uri = android.net.Uri.parse(currentUrl ?: return false)
        return uri.scheme == "https" && uri.host == moduleWebHost(module.id) &&
            (module.axeronPluginVersion != null || uri.pathSegments.take(2) == listOf("modules", module.id))
    }

    private fun isOriginValid(): Boolean {
        if (closed) return false
        val latch = java.util.concurrent.CountDownLatch(1)
        var url: String? = null
        webView.post {
            url = webView.url
            latch.countDown()
        }
        try {
            latch.await(1000, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            return false
        }
        return !closed && validUrl(url)
    }

    @JavascriptInterface
    fun toast(message: String) {
        if (!isOriginValid()) return
        webView.post {
            android.widget.Toast.makeText(webView.context, message, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    @JavascriptInterface
    fun getModuleInfo(): String {
        if (!isOriginValid()) return "{}"
        return JSONObject().apply {
            put("ok", true)
            put("id", module.id)
            put("name", module.name)
            put("version", module.version ?: "")
            put("versionCode", module.versionCode ?: 0)
            put("author", module.author ?: "")
            put("enabled", module.enabled)
            put("webRoot", module.webRoot?.absolutePath ?: "")
            val runtime = if (module.axeronPluginVersion != null) module.installationToken?.let {
                AxPluginRuntime.directory(module, privilege.requiredUid(android.os.Process.myUid()), it)
            } else null
            put("moduleDir", (runtime ?: module.directory).absolutePath)
            put("axeronPlugin", module.axeronPluginVersion ?: JSONObject.NULL)
            put("privilege", privilege.name)
            put("accessMode", ModuleSettings.getAccessMode().value)
            put("trusted", ModuleSettings.isModuleTrusted(module.id))
            put("background", ModuleSettings.canRunBackground(module))
            put("permissions", JSONObject().apply {
                put("action", ModuleSettings.canRunAction(module))
                put("service", ModuleSettings.canRunService(module))
                put(
                    "webBridge",
                    ModuleSettings.canExposeWebBridge(module) &&
                        (module.declaresShellBridge || ModuleSettings.isModuleTrusted(module.id))
                )
                put("webNetwork", ModuleSettings.canUseWebNetwork(module))
                put("webDownload", ModuleSettings.canDownloadWebFiles(module))
                put("declaresShellBridge", module.declaresShellBridge)
            })
        }.toString()
    }

    @JavascriptInterface
    fun exec(command: String): String {
        if (!isOriginValid()) return shellError("Permission denied: Origin mismatch.")
        return execInternal(command, ExecOptions())
    }

    @JavascriptInterface
    fun run(command: String): String = exec(command)

    @JavascriptInterface
    fun shell(command: String): String = exec(command)

    @JavascriptInterface
    fun execute(command: String): String = exec(command)

    @JavascriptInterface
    fun execWithOptions(command: String, optionsJson: String): String {
        if (!isOriginValid()) return shellError("Permission denied: Origin mismatch.")
        return try {
            execInternal(command, parseExecOptions(optionsJson))
        } catch (e: Exception) {
            shellError(e.message ?: "Invalid exec options.")
        }
    }

    /** Async callbacks are delivered only to the original local WebUI origin. */
    @JavascriptInterface
    fun axExecAsync(command: String, options: String, callback: String, spawn: Boolean): Boolean {
        if (module.axeronPluginVersion == null || !isOriginValid() ||
            callback.length !in 1..128 || !callback.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*"))) return false
        return try {
            axExecutor.execute {
                if (closed || !isOriginValid()) return@execute
                val result = runCatching {
                    execInternal(command, parseExecOptions(options), if (spawn) { stream, chunk ->
                        deliverAx(callback, "data", stream, chunk)
                    } else null)
                }.getOrElse { shellError(it.message ?: "Command failed.") }
                val json = JSONObject(result)
                val code = json.optInt("exitCode", EXIT_ERROR)
                if (spawn) {
                    if (code != 0) deliverAx(callback, "error", "", json.optString("stderr"), code)
                    deliverAx(callback, "exit", "", "", code)
                } else {
                    deliverAx(callback, "result", json.optString("stdout"), json.optString("stderr"), code)
                }
            }
            true
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            false
        }
    }

    private fun deliverAx(callback: String, event: String, first: String, second: String, code: Int = 0) {
        val name = JSONObject.quote(callback)
        val a = JSONObject.quote(first)
        val b = JSONObject.quote(second)
        val body = when (event) {
            "data" -> "if (c && c[$a] && typeof c[$a].emit === 'function') c[$a].emit('data', $b);"
            "error" -> "if (c && typeof c.emit === 'function') c.emit('error', {exitCode:$code,message:$b});"
            "exit" -> "if (c && typeof c.emit === 'function') c.emit('exit', $code);"
            else -> "if (typeof c === 'function') c($code,$a,$b);"
        }
        webView.post {
            if (!closed && validUrl(webView.url)) {
                webView.evaluateJavascript("(function(){const c=window[$name];$body})()", null)
            }
        }
    }

    @JavascriptInterface
    fun axExit() {
        if (isOriginValid()) webView.post { (webView.context as? android.app.Activity)?.finish() }
    }

    @JavascriptInterface
    fun axFullScreen(enabled: Boolean) {
        if (!isOriginValid()) return
        webView.post {
            val activity = webView.context as? android.app.Activity ?: return@post
            val controller = androidx.core.view.WindowCompat.getInsetsController(activity.window, webView)
            if (enabled) controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            else controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    @JavascriptInterface
    fun download(url: String, relativeWebPath: String): String {
        if (!isOriginValid()) {
            return JSONObject().apply {
                put("ok", false)
                put("url", url)
                put("path", relativeWebPath)
                put("error", "Permission denied: Origin mismatch.")
            }.toString()
        }
        val result = JSONObject()
        return try {
            ensureModuleUsableForWebFiles()
            val outFile = resolveWebFile(relativeWebPath)
            val bytes = downloadHttpsToFile(url, outFile)
            result.apply {
                put("ok", true)
                put("url", url)
                put("path", relativeWebPath)
                put("bytes", bytes)
            }.toString()
        } catch (e: Exception) {
            result.apply {
                put("ok", false)
                put("url", url)
                put("path", relativeWebPath)
                put("error", e.message ?: "Download failed.")
            }.toString()
        }
    }

    private fun execInternal(command: String, options: ExecOptions, onStream: ((String, String) -> Unit)? = null): String {
        if (closed) return shellError("WebUI is closed.")
        if (command.isBlank()) {
            return shellError("Command is blank.")
        }

        if (!module.enabled) {
            return shellError("Module is disabled.")
        }

        val trusted = ModuleSettings.isModuleTrusted(module.id)
        if (!module.declaresShellBridge && !trusted) {
            return shellError("Permission denied: module.prop must declare usesShellBridge=true.")
        }
        if (!ModuleSettings.canExposeWebBridge(module)) {
            return shellError("Permission denied: WebUI shell bridge is blocked by module access policy.")
        }
        val confirmed = (module.axeronPluginVersion != null && !trusted) || privilege != ModulePrivilege.ADB || ModuleSettings.canUseWebNetwork(module) || ModuleSettings.recommandForWebUi()
        if (confirmed) {
            val approved = commandReviewer?.confirmCommand(
                ModuleCommandRequest(
                    module = module,
                    source = ModuleCommandSource.WEB_UI,
                    command = command
                )
            ) ?: false
            if (!approved) {
                return shellError("Command rejected by ReCommand.")
            }
        }

        val result = JSONObject()
        return try {
            val service = privilege.service()
            if (privilege == ModulePrivilege.ADB) AdbModuleManager.ensureAdbShim(service)
            val (workspace, relativeCwd) = runBlocking(Dispatchers.IO) {
                ModuleShellWorkspace.prepare(module, service) { current ->
                    require(ModuleSettings.getModulePrivilege(current.id) == privilege) { "Module privilege changed. Reopen WebUI." }
                    val currentTrusted = ModuleSettings.isModuleTrusted(current.id)
                    require((current.declaresShellBridge || currentTrusted) && ModuleSettings.canExposeWebBridge(current)) {
                        "Permission denied: module access policy changed."
                    }
                    // A page opened before a module replacement must not suddenly acquire
                    // permission to run on new content with looser confirmation settings.
                    require(confirmed || !((current.axeronPluginVersion != null && !currentTrusted) || ModuleSettings.canUseWebNetwork(current) || ModuleSettings.recommandForWebUi())) { "Module policy changed. Reopen WebUI and try again." }
                    if (current.axeronPluginVersion != null) {
                        val runtime = AxPluginRuntime.directory(current, service.uid, checkNotNull(current.installationToken))
                        val raw = options.cwd
                        val relative = when {
                            raw.isBlank() || raw == "." || raw == runtime.absolutePath -> ""
                            raw.startsWith(runtime.absolutePath + "/") -> raw.removePrefix(runtime.absolutePath + "/")
                            raw.startsWith("/") -> raw
                            else -> raw
                        }
                        if (relative.startsWith("/")) File(relative) else File(if (relative.isBlank()) "." else cleanRelativePath(relative))
                    } else resolveModuleDirectory(current.directory, options.cwd).relativeTo(current.directory)
                }
            }
            workspace.use {
                val cwd = if (relativeCwd.isAbsolute) relativeCwd else workspace.directory.resolve(relativeCwd)
                val env = buildEnvironment(ModuleSettings.getAccessMode(), workspace.directory, cwd, options.extraEnv)
                val wrappedCommand = buildString {
                    if (module.axeronPluginVersion != null) appendLine(AxPluginRuntime.helpers) else appendLine("ui_print() { echo \"\$@\"; }")
                    appendLine("cd \"\$SHIZUKU_EXEC_CWD\" || exit 1")
                    appendLine(command)
                }
                val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(options.timeoutSeconds)
                val remote = service.newProcess(arrayOf("sh", "-c", wrappedCommand), env, "/data/local/tmp")
                try {
                    val stdoutPfd = remote.inputStream
                    val stderrPfd = remote.errorStream
                    val stdout = AtomicReference("")
                    val stderr = AtomicReference("")
                    val stdoutThread = thread(isDaemon = true, name = "webui-stdout") {
                        runCatching { stdout.set(readStreamTail(stdoutPfd, onStream?.let { callback -> { chunk -> callback("stdout", chunk) } })) }
                    }
                    val stderrThread = thread(isDaemon = true, name = "webui-stderr") {
                        runCatching { stderr.set(readStreamTail(stderrPfd, onStream?.let { callback -> { chunk -> callback("stderr", chunk) } })) }
                    }
                    val stdinPfd = remote.outputStream
                    val stdinError = AtomicReference<Exception?>(null)
                    val stdinThread = thread(isDaemon = true, name = "webui-stdin") {
                        try {
                            ParcelFileDescriptor.AutoCloseOutputStream(stdinPfd).use { output ->
                                output.write(options.stdin.toByteArray(Charsets.UTF_8))
                            }
                        } catch (e: Exception) {
                            stdinError.set(e)
                        }
                    }
                    val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    val finished = remote.waitForTimeout(remaining, TimeUnit.MILLISECONDS.name)
                    val exitCode = if (finished) remote.exitValue() else EXIT_TIMEOUT
                    if (!finished) {
                        runCatching { remote.destroy() }
                        runCatching { stdinPfd.close() }
                        runCatching { stdoutPfd.close() }
                        runCatching { stderrPfd.close() }
                    }
                    for (streamThread in listOf(stdinThread, stdoutThread, stderrThread)) {
                        val budget = deadline - SystemClock.elapsedRealtime()
                        if (budget > 0) streamThread.join(budget)
                    }
                    if (stdinThread.isAlive) runCatching { stdinPfd.close() }
                    if (stdoutThread.isAlive) runCatching { stdoutPfd.close() }
                    if (stderrThread.isAlive) runCatching { stderrPfd.close() }
                    result.apply {
                        put("ok", finished && exitCode == 0 && !stdinThread.isAlive && stdinError.get() == null)
                        put("exitCode", exitCode)
                        put("stdout", stdout.get())
                        put("stderr", stderr.get().ifBlank { stdinError.get()?.message.orEmpty() })
                        put("timedOut", !finished)
                    }.toString()
                } finally {
                    runCatching { remote.destroy() }
                }
            }
        } catch (e: Exception) {
            shellError(e.message ?: "Unknown error")
        }
    }

    private fun buildEnvironment(
        mode: ModuleSettings.AccessMode,
        moduleDir: File,
        cwd: File,
        extraEnv: Map<String, String>
    ): Array<String> {
        val reservedKeys = setOf(
            "MODDIR",
            "MODPATH",
            "SHIZUKU_EXEC_CWD",
            "ASH_STANDALONE",
            "SHIZUKU_MODULE_ID",
            "SHIZUKU_MODULE_MODE",
            "SHIZUKU_MODULE_TRUSTED",
            "SHIZUKU_MODULE_BACKGROUND",
            "AXERON",
            "AXERONVER",
            "AXERON_PLUGIN",
            "API",
            "BOOTMODE",
            "ARCH",
            "PATH",
            "IFS",
            "ENV",
            "BASH_ENV"
        )
        val env = linkedMapOf<String, String>()
        extraEnv.forEach { (key, value) ->
            val upper = key.uppercase()
            if (upper !in reservedKeys && !upper.startsWith("LD_") && !upper.startsWith("SHIZUKU_")) {
                env[key] = value
            }
        }
        env["MODDIR"] = moduleDir.absolutePath
        env["MODPATH"] = moduleDir.absolutePath
        env["SHIZUKU_EXEC_CWD"] = cwd.absolutePath
        env["ASH_STANDALONE"] = "1"
        env["SHIZUKU_MODULE_ID"] = module.id
        env["SHIZUKU_MODULE_MODE"] = mode.value
        env["SHIZUKU_MODULE_TRUSTED"] = if (ModuleSettings.isModuleTrusted(module.id)) "1" else "0"
        env["SHIZUKU_MODULE_BACKGROUND"] = if (ModuleSettings.canRunBackground(module)) "1" else "0"
        env["AXERON"] = "true"
        env["AXERONVER"] = "1.0.0"
        env["AXERON_PLUGIN"] = module.id
        env["BOOTMODE"] = "true"
        env["API"] = android.os.Build.VERSION.SDK_INT.toString()
        env["ARCH"] = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        env["PATH"] = AdbModuleManager.moduleExecutionPath(moduleDir, privilege == ModulePrivilege.ADB)
        if (module.axeronPluginVersion != null) {
            AxPluginRuntime.environment(module, moduleDir, privilege.requiredUid(android.os.Process.myUid())).forEach {
                env[it.substringBefore('=')] = it.substringAfter('=')
            }
        }
        return env.map { (key, value) -> "$key=$value" }.toTypedArray()
    }

    private fun parseExecOptions(raw: String): ExecOptions {
        if (raw.isBlank()) return ExecOptions()

        val json = JSONObject(raw)
        val timeout = json.optLong("timeoutSeconds", DEFAULT_SCRIPT_SECONDS)
            .coerceIn(MIN_SCRIPT_SECONDS, MAX_SCRIPT_SECONDS)
        val stdin = json.optString("stdin", "")
        require(stdin.length <= MAX_STDIN_CHARS) { "stdin is too large." }

        val cwd = if (json.has("cwd")) json.optString("cwd", "") else ""
        val envJson = json.optJSONObject("env")
        val extraEnv = linkedMapOf<String, String>()
        if (envJson != null) {
            val keys = envJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                require(ENV_KEY_REGEX.matches(key)) { "Invalid env key: $key" }
                require(extraEnv.size < MAX_EXTRA_ENV_COUNT) { "Too many env variables." }
                val value = envJson.optString(key, "")
                require(value.length <= MAX_ENV_VALUE_CHARS) { "Env value is too large: $key" }
                extraEnv[key] = value
            }
        }

        return ExecOptions(
            timeoutSeconds = timeout,
            stdin = stdin,
            cwd = cwd,
            extraEnv = extraEnv
        )
    }

    private fun readStreamTail(fd: ParcelFileDescriptor, onChunk: ((String) -> Unit)?): String {
        if (onChunk == null) ModuleNative.readPfdTail(fd, MAX_OUTPUT_CHARS)?.let { return it }
        return ParcelFileDescriptor.AutoCloseInputStream(fd).reader(Charsets.UTF_8).use { reader ->
            val buffer = CharArray(DEFAULT_BUFFER_SIZE)
            val tail = StringBuilder()
            while (true) {
                val read = reader.read(buffer)
                if (read <= 0) break
                onChunk?.invoke(String(buffer, 0, read))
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

    private fun resolveModuleDirectory(moduleDir: File, relativePath: String): File {
        if (relativePath.isBlank() || relativePath == ".") return moduleDir
        val clean = cleanRelativePath(relativePath)
        val directory = File(moduleDir, clean)
        ensureInside(moduleDir, directory)
        require(directory.isDirectory) { "cwd is not a directory: $relativePath" }
        return directory
    }

    private fun ensureModuleUsableForWebFiles() {
        require(module.enabled) { "Module is disabled." }
        require(module.webRoot?.isDirectory == true) { "Module has no WebUI root." }
        require(module.declaresShellBridge || ModuleSettings.isModuleTrusted(module.id)) {
            "module.prop must declare usesShellBridge=true."
        }
        require(ModuleSettings.canUseWebNetwork(module) || ModuleSettings.isModuleTrusted(module.id)) {
            "WebUI network access is blocked by module access policy."
        }
        require(ModuleSettings.canDownloadWebFiles(module)) { "WebUI download is blocked by module access policy." }
    }

    private fun resolveWebFile(relativeWebPath: String): File {
        val root = module.webRoot ?: error("Module has no WebUI root.")
        val clean = cleanRelativePath(relativeWebPath)
        val extension = clean.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        require(extension in setOf("css", "json", "txt", "png", "jpg", "jpeg", "webp", "gif", "woff", "woff2", "ttf", "otf")) {
            "WebUI downloads can only write data, styles, images, and fonts."
        }
        val file = File(root, clean)
        ensureInside(root, file)
        require(!file.isDirectory) { "Destination is a directory." }
        return file
    }

    private fun cleanRelativePath(path: String): String {
        val clean = path.replace('\\', '/').trim('/')
        require(clean.isNotBlank()) { "Path is blank." }
        val parts = clean.split('/')
        require(parts.none { it.isBlank() || it == "." || it == ".." }) { "Unsafe path: $path" }
        return clean
    }

    private fun ensureInside(root: File, file: File) {
        require(file.isAtOrBelow(root)) { "Path escapes module directory." }
    }

    private fun downloadHttpsToFile(rawUrl: String, outFile: File): Long {
        var current = parseHttpsUrl(rawUrl)
        var redirects = 0

        while (true) {
            val connection = (current.openConnection() as HttpsURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = NETWORK_TIMEOUT_MS
                readTimeout = NETWORK_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Shizuku-Module-WebUI/1.0")
            }

            try {
                val code = connection.responseCode
                if (code in REDIRECT_CODES) {
                    redirects++
                    require(redirects <= MAX_REDIRECTS) { "Too many redirects." }
                    val location = connection.getHeaderField("Location")
                        ?: throw IllegalStateException("Redirect without Location header.")
                    current = parseHttpsUrl(URL(current, location).toString())
                    continue
                }

                require(code in 200..299) { "HTTP $code while downloading $current" }
                val parent = outFile.parentFile ?: error("Destination has no parent directory.")
                parent.mkdirs()
                val tmp = File.createTempFile("download-", ".tmp", parent)
                var total = 0L
                try {
                    BufferedInputStream(connection.inputStream).use { input ->
                        tmp.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                total += read.toLong()
                                require(total <= MAX_DOWNLOAD_BYTES) { "Downloaded file is too large." }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                    if (outFile.exists()) outFile.delete()
                    check(tmp.renameTo(outFile)) { "Unable to save downloaded file." }
                    return total
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun parseHttpsUrl(raw: String): URL {
        val url = URL(raw.trim())
        require(url.protocol.equals("https", ignoreCase = true)) { "Only HTTPS URLs are allowed." }
        require(!url.host.isNullOrBlank()) { "URL host is blank." }
        return url
    }

    private fun shellError(message: String): String {
        return JSONObject().apply {
            put("ok", false)
            put("exitCode", EXIT_ERROR)
            put("stdout", "")
            put("stderr", message)
            put("timedOut", false)
        }.toString()
    }

    private data class ExecOptions(
        val timeoutSeconds: Long = DEFAULT_SCRIPT_SECONDS,
        val stdin: String = "",
        val cwd: String = "",
        val extraEnv: Map<String, String> = emptyMap()
    )

    companion object {
        private val axExecutor = java.util.concurrent.ThreadPoolExecutor(
            0, 4, 30, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
            { task -> Thread(task, "ax-webui").apply { isDaemon = true } }
        )
        private const val EXIT_ERROR = -1
        private const val EXIT_TIMEOUT = 124
        private const val DEFAULT_SCRIPT_SECONDS = 120L
        private const val MIN_SCRIPT_SECONDS = 1L
        private const val MAX_SCRIPT_SECONDS = 600L
        private const val MAX_OUTPUT_CHARS = 64 * 1024
        private const val MAX_STDIN_CHARS = 64 * 1024
        private const val MAX_EXTRA_ENV_COUNT = 32
        private const val MAX_ENV_VALUE_CHARS = 4096
        private const val MAX_DOWNLOAD_BYTES = 20L * 1024L * 1024L
        private const val NETWORK_TIMEOUT_MS = 15_000
        private const val MAX_REDIRECTS = 5
        private val ENV_KEY_REGEX = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val REDIRECT_CODES = setOf(
            HttpURLConnection.HTTP_MOVED_PERM,
            HttpURLConnection.HTTP_MOVED_TEMP,
            HttpURLConnection.HTTP_SEE_OTHER,
            307,
            308
        )
    }
}
