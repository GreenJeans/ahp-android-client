package dev.ahpclient.app

import dev.ahpclient.direct.HostExportEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImportSummaryTest {
    @Test
    fun `every count is said, with the reasons`() {
        val bad = HostExportEntry.Invalid("“Lab”", "That is not a valid address.")
        assertEquals(
            """
            Added 3 hosts. The app may not act on them until you allow it, per host.
            Skipped 1 host already present.
            Left out 2 hosts over the limit of 20.
            Could not save 1 host on this device.
            Skipped 1 invalid:
            • “Lab”: That is not a valid address.
            """.trimIndent(),
            ImportSummary.Done(3, 1, listOf(bad), 2, 1).describe(),
        )
    }

    @Test
    fun `what did not happen is not mentioned`() {
        assertEquals("No hosts were added.", ImportSummary.Done(0, 0, emptyList(), 0, 0).describe())
        assertEquals("Added 1 host. The app may not act on it until you allow it, per host.", ImportSummary.Done(1, 0, emptyList(), 0, 0).describe())
        assertEquals("why", ImportSummary.Refused("why").describe())
    }

    @Test
    fun `a long list of invalid entries is cut short and says so`() {
        val lines = ImportSummary.Done(0, 0, List(500) { HostExportEntry.Invalid("Entry $it", "bad") }, 0, 0).describe().lines()
        assertTrue(lines.size < 30)
        assertEquals("• and 480 more", lines.last())
    }
}
