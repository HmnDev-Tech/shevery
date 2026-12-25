package moe.shizuku.manager.module

import java.io.File
import java.io.OutputStream

// Stream a newc archive for Android's cpio. Only module payload files go to the
// shell; no shell-writable data is copied back to the installation.
internal class ModuleSnapshot(directory: File, private val ownerUid: Int = 2000) {
    private val root = directory.canonicalFile.also {
        require(it == directory.parentFile?.canonicalFile?.resolve(directory.name) && it.isDirectory)
    }
    private val excluded = setOf("logs/action-last.log", "logs/service-last.log", ".source.prop", "disable", AxPluginRuntime.TOKEN_FILE, AxPluginRuntime.ACTIVE_FILE)
    private val entries = root.walkTopDown()
        .onEnter {
            require(it.canonicalFile == it) { "Unexpected link in module." }
            true
        }
        .onFail { _, error -> throw error }
        .associateBy { it.relativeTo(root).invariantSeparatorsPath }
        .filterKeys { it !in excluded }
        .toSortedMap()

    init {
        require(entries.size <= 4096) { "Module workspace has too many entries." }
        var total = 0L
        for ((path, file) in entries) {
            require(file.canonicalFile == file && (file.isDirectory || file.isFile)) { "Invalid module file: $path" }
            if (file.isFile) {
                total += file.length()
                require(total <= 128L * 1024 * 1024) { "Module workspace is too large." }
            }
        }
    }

    fun writeTo(output: OutputStream) {
        var inode = 0
        fun pad(length: Long) {
            repeat(((4 - length % 4) % 4).toInt()) { output.write(0) }
        }
        fun record(path: String, mode: Int, size: Long, write: () -> Unit = {}) {
            val name = path.toByteArray()
            require(size in 0..Int.MAX_VALUE.toLong())
            val fields = listOf(++inode, mode, ownerUid, ownerUid, 1, 0, size, 0, 0, 0, 0, name.size + 1, 0)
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
        record("TRAILER!!!", 0, 0)
    }
}
