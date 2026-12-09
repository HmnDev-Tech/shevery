package moe.shizuku.manager.logs

import java.util.Locale

internal data class LogEntry(
    val line: String,
    val issue: Boolean,
    val occurrences: Int = 1
) {
    fun exportText(): String =
        if (occurrences == 1) line else "$line [×$occurrences]"
}

internal data class LogReport(
    val diagnostics: String,
    val entries: List<LogEntry>,
    val logcatAvailable: Boolean = true
) {
    fun matchingEntries(query: String, issuesOnly: Boolean): List<LogEntry> {
        val term = query.trim()
        return entries.filter { (!issuesOnly || it.issue) && it.line.contains(term, ignoreCase = true) }
    }

    fun exportText(): String = buildString {
        appendLine("=== SHEVERY DIAGNOSTICS ===")
        appendLine(diagnostics)
        appendLine()
        appendLine("=== RECENT SHEVERY LOGS ===")
        if (!logcatAvailable) appendLine("Android log buffer unavailable.")
        entries.forEach { appendLine(it.exportText()) }
    }.trimEnd()
}

private val threadtime = Regex(
    """^\s*\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+(\d+)\s+\d+\s+([VDIWEFA])\s+(.+?):\s?(.*)$"""
)
private val issueLevels = setOf("W", "E", "F", "A")
private val issueMarkers = listOf("Exception", "FATAL", "Caused by:", "ANR in ")
private val serviceTags = listOf("shevery", "shizuku", "dhizuku", "errorprotect")

internal fun parseSheveryLogs(lines: List<String>, appPid: Int): List<LogEntry> {
    val entries = mutableListOf<LogEntry>()
    var lastSignature: List<String>? = null
    for (line in lines) {
        val match = threadtime.matchEntire(line) ?: continue
        val (pid, level, rawTag, message) = match.destructured
        val tag = rawTag.trim().lowercase(Locale.ROOT)
        if (pid.toIntOrNull() != appPid && serviceTags.none(tag::contains)) {
            lastSignature = null
            continue
        }
        val signature = listOf(pid, level, tag, message)
        if (signature == lastSignature) {
            val previous = entries.last()
            entries[entries.lastIndex] = previous.copy(occurrences = previous.occurrences + 1)
        } else {
            val issue = level in issueLevels || issueMarkers.any(message::contains)
            entries += LogEntry(line, issue)
        }
        lastSignature = signature
    }
    return entries.takeLast(300)
}
