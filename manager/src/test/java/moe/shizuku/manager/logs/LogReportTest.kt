package moe.shizuku.manager.logs

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.service.WatchdogManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogReportTest {
    @Test
    fun preservesAppAndSheveryServiceEntries() {
        val own = line("started")
        val service = line("connected", pid = 222, tag = "ShizukuServer")
        val other = line("private data", pid = 333, tag = "OtherApp")
        assertEquals(listOf(own, service), parseSheveryLogs(listOf(own, service, other), 123).map { it.line })
    }

    @Test
    fun unrelatedLinesDoNotFallBackIntoReport() {
        val unrelated = line("Shevery mentioned in message only", pid = 999, tag = "OtherApp")
        assertTrue(parseSheveryLogs(listOf(unrelated, "logcat: unable to read"), 123).isEmpty())
    }

    @Test
    fun aggregatesOnlyAdjacentMatchingEntriesIncludingTrailingDuplicates() {
        val failure = line("Timeout", "E")
        val ready = line("Ready")
        val entries = parseSheveryLogs(listOf(failure, failure, ready, failure, failure, failure), 123)

        assertEquals(listOf(2, 1, 3), entries.map { it.occurrences })
        assertTrue(entries.first().exportText().endsWith("[×2]"))
        assertEquals(ready, entries[1].exportText())
    }

    @Test
    fun differentLevelsAndProcessesStaySeparate() {
        val lines = listOf(
            line("Timeout", "W"),
            line("Timeout", "E"),
            line("Timeout", "E", pid = 222)
        )
        assertEquals(lines, parseSheveryLogs(lines, 123).map { it.line })
    }

    @Test
    fun droppedUnrelatedEntryBreaksDeduplication() {
        val own = line("Timeout", "W")
        val other = line("unrelated", pid = 333, tag = "OtherApp")
        assertEquals(listOf(1, 1), parseSheveryLogs(listOf(own, other, own), 123).map { it.occurrences })
    }

    @Test
    fun searchIgnoresCaseAndOuterWhitespaceAndCombinesWithIssueFilter() {
        val warning = line("socket timeout", "W")
        val info = line("socket ready")
        val other = line("permission denied", "E")
        val report = LogReport("Diagnostics", parseSheveryLogs(listOf(warning, info, other), 123))

        assertEquals(listOf(warning), report.matchingEntries("  SOCKET ", true).map { it.line })
        assertEquals(2, report.matchingEntries("socket", false).size)
        assertEquals(2, report.matchingEntries("  ", true).size)
        assertTrue(report.matchingEntries("unmatched", false).isEmpty())
    }

    @Test
    fun retainsFatalAndExceptionLinesInTheIssueFilter() {
        val entries = parseSheveryLogs(listOf(
            line("message", "F"),
            line("message", "A"),
            line("Caused by: IllegalStateException"),
            line("ready")
        ), 123)
        assertEquals(listOf(true, true, true, false), entries.map { it.issue })
    }

    @Test
    fun capsCaptureAtMostRecent300Entries() {
        val entries = parseSheveryLogs((1..320).map { line("entry $it") }, 123)
        assertEquals(300, entries.size)
        assertEquals(line("entry 21"), entries.first().line)
        assertEquals(line("entry 320"), entries.last().line)
    }

    @Test
    fun exportContainsFullReportEvenWithNoSearchMatches() {
        val warning = line("socket timeout", "W")
        val report = LogReport("Build: debug", parseSheveryLogs(listOf(warning), 123))

        assertTrue(report.matchingEntries("no match", issuesOnly = true).isEmpty())
        assertEquals("=== SHEVERY DIAGNOSTICS ===\nBuild: debug\n\n=== RECENT SHEVERY LOGS ===\n$warning", report.exportText())
    }

    @Test
    fun exportDistinguishesEmptyBufferFromUnavailableBuffer() {
        val empty = LogReport("Diagnostics", emptyList())
        val unavailable = empty.copy(logcatAvailable = false)
        assertFalse(empty.exportText().contains("unavailable"))
        assertTrue(unavailable.exportText().contains("Android log buffer unavailable."))
    }

    @Test
    fun binderLossReportDistinguishesUnavailableStateFromFalse() {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val loss = WatchdogManager.BinderLossDiagnostic(
            timestampMillis = 0,
            interactive = false,
            keyguardLocked = null,
            lastLaunchMode = ShizukuSettings.LaunchMethod.ADB,
            tcpMode = true
        )
        assertEquals(
            "Last unexpected Binder loss observed by manager: 1970-01-01 00:00:00.000 +0000, " +
                "interactive=false, keyguardLocked=unknown, lastLaunchMode=ADB, tcpMode=true",
            formatBinderLossDiagnostic(loss, format)
        )
    }

    private fun line(message: String, level: String = "I", pid: Int = 123, tag: String = "Shevery"): String =
        "11-30 16:00:00.000  $pid  456 $level $tag: $message"
}
