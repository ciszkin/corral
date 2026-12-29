package dev.corral.ui

import java.io.BufferedReader
import java.io.StringReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MonitorTokenInputTest {
    private fun reader(text: String): BufferedReader = BufferedReader(StringReader(text))

    @Test fun readsOneMonitorTokenLineAndStripsCrLfAndWhitespace() {
        assertEquals("monitor-token-value", readMonitorTokenFromStdin(reader("monitor-token-value\r\n")))
        assertEquals("monitor-token-value", readMonitorTokenFromStdin(reader("  monitor-token-value  \n")))
    }

    @Test fun missingOrBlankTokenReturnsNullSoTheConsoleFailsClosed() {
        assertNull(readMonitorTokenFromStdin(reader("")))
        assertNull(readMonitorTokenFromStdin(reader("\r\n")))
        assertNull(readMonitorTokenFromStdin(reader("   \n")))
    }
}
