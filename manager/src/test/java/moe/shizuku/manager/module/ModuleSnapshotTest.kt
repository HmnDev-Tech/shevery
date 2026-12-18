package moe.shizuku.manager.module

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class ModuleSnapshotTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun alreadyStagedGenerationIsIndependentOfNextInstallation() {
        val module = temp.newFolder("module")
        val helper = module.resolve("helper.sh").apply { writeText("first") }
        module.resolve("module.prop").writeText("id=module")
        val first = snapshot(module)
        helper.writeText("second")
        module.resolve("empty").mkdir()
        val second = snapshot(module)
        assertEquals("first", first.getValue("files/helper.sh").second)
        assertEquals("second", second.getValue("files/helper.sh").second)
        assertFalse(first.containsKey("files/empty"))
        assertEquals(0x41c0, second.getValue("files/empty").first)
        assertTrue(second.getValue("files/helper.sh").first and 0x40 != 0)
    }

    private fun snapshot(module: File): Map<String, Pair<Int, String>> {
        val stream = ByteArrayOutputStream()
        ModuleSnapshot(module).writeTo(stream)
        val bytes = stream.toByteArray()
        fun number(offset: Int) = bytes.decodeToString(offset, offset + 8).toInt(16)
        fun aligned(value: Int) = (value + 3) and -4
        val records = mutableMapOf<String, Pair<Int, String>>()
        var offset = 0
        while (offset < bytes.size) {
            assertEquals("070701", bytes.decodeToString(offset, offset + 6))
            val mode = number(offset + 14)
            val size = number(offset + 54)
            val nameSize = number(offset + 94)
            val name = bytes.decodeToString(offset + 110, offset + 110 + nameSize - 1)
            val data = aligned(offset + 110 + nameSize)
            if (name == "TRAILER!!!") break
            records[name] = mode to bytes.decodeToString(data, data + size)
            offset = aligned(data + size)
        }
        return records
    }
}
