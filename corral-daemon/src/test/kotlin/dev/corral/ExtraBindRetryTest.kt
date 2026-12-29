package dev.corral

import java.nio.channels.UnresolvedAddressException
import java.net.BindException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ExtraBindRetryTest {
    @Test fun retriesEvery30SecondsWithOneAsciiLinePerFailureAndOneOnSuccess() = runBlocking {
        val logs = mutableListOf<String>()
        val pauses = mutableListOf<Long>()
        var attempts = 0
        val retry = ExtraBindRetry(
            host = "100.64.24.55",
            port = 8798,
            start = {
                attempts++
                when (attempts) {
                    1 -> throw BindException("Cannot assign requested address")
                    2 -> throw RuntimeException("connector start failed", UnresolvedAddressException())
                    else -> Unit
                }
            },
            log = { logs += it },
            pause = { pauses += it },
        )

        retry.run()

        assertEquals(3, attempts)
        assertEquals(listOf(30_000L, 30_000L), pauses, "the retry interval is 30 seconds between attempts")
        assertEquals(3, logs.size, "one line per failed attempt plus one success line: $logs")
        assertEquals(
            "corral: CORRAL_BIND 100.64.24.55 not available yet (Cannot assign requested address) - retrying; loopback stays up",
            logs[0],
        )
        assertEquals(
            "corral: CORRAL_BIND 100.64.24.55 not available yet (address not resolved) - retrying; loopback stays up",
            logs[1],
        )
        assertEquals("corral: CORRAL_BIND 100.64.24.55 is now serving on port 8798", logs[2])
        logs.forEach { line ->
            assertTrue(line.all { it.code in 0x20..0x7E }, "log must be printable ASCII: $line")
            assertFalse(line.contains("\tat"), "no stack trace lines: $line")
            assertFalse(line.contains("Exception"), "no stack trace class names quoted: $line")
        }
    }

    @Test fun ipv6LoopbackExtraRetriesWhileLoopbackServes() = runBlocking {
        val logs = mutableListOf<String>()
        var attempts = 0
        val retry = ExtraBindRetry(
            host = "::1",
            port = 8798,
            start = {
                attempts++
                if (attempts == 1) throw BindException("Cannot assign requested address") else Unit
            },
            log = { logs += it },
            pause = {},
        )
        retry.run()
        assertEquals(2, attempts)
        assertEquals(2, logs.size)
        assertEquals(
            "corral: CORRAL_BIND ::1 not available yet (Cannot assign requested address) - retrying; loopback stays up",
            logs[0],
        )
        assertEquals("corral: CORRAL_BIND ::1 is now serving on port 8798", logs[1])
        logs.forEach { line ->
            assertTrue(line.all { it.code in 0x20..0x7E }, line)
            assertFalse(line.contains("\tat"), line)
        }
    }

    @Test fun unavailableAddressReasonAndAsciiHostAreSanitized() = runBlocking {
        val logs = mutableListOf<String>()
        var attempts = 0
        val retry = ExtraBindRetry(
            host = "bad\u2014host",
            port = 8798,
            start = {
                attempts++
                if (attempts == 1) throw BindException("Cannot assign requested address") else Unit
            },
            log = { logs += it },
            pause = {},
        )
        retry.run()
        assertEquals(2, logs.size)
        assertTrue(logs[0].contains("CORRAL_BIND bad?host not available yet"), logs[0])
        assertTrue(logs[0].contains("retrying; loopback stays up"), logs[0])
        assertTrue(logs[1].contains("CORRAL_BIND bad?host is now serving on port 8798"), logs[1])
        logs.forEach { line -> assertTrue(line.all { it.code in 0x20..0x7E }, line) }
    }
}
