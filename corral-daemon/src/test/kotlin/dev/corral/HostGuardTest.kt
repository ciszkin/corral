package dev.corral

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HostGuardTest {
    private fun ip(text: String): InetAddress = parseIpLiteral(text) ?: error("fixture is not an IP literal: $text")

    private val localIps = listOf(
        ip("100.64.24.55"),
        ip("192.168.100.9"),
        ip("fd7a:115c:a1e0::1"),
    )
    private val allow = HostAllowList(
        localAddresses = { localIps },
        hostNames = { listOf("win-g86e4bg8rlb.tail9b11c4.ts.net", "WIN-G86E4BG8RLB") },
    )

    @Test fun loopbackNamesAndLoopbackIpsPass() {
        listOf(
            "127.0.0.1", "127.0.0.1:8798", "127.0.0.2:8798",
            "localhost", "LOCALHOST", "LocalHost:8798", "localhost.",
            "[::1]:8798",
        ).forEach { assertTrue(allow.allows(it), "loopback Host must pass: $it") }
    }

    @Test fun localInterfaceIpLiteralsPass() {
        listOf(
            "100.64.24.55", "100.64.24.55:8798",
            "192.168.100.9", "192.168.100.9:8798",
            "[fd7a:115c:a1e0::1]:8798",
            "http://100.64.24.55:8798",
            "https://[fd7a:115c:a1e0::1]:8798",
        ).forEach { assertTrue(allow.allows(it), "local interface IP must pass: $it") }
    }

    @Test fun machineHostnamePassesWithOrWithoutDomainSuffixAndCaseInsensitively() {
        listOf(
            "win-g86e4bg8rlb",
            "WIN-G86E4BG8RLB:8798",
            "win-g86e4bg8rlb.tail9b11c4.ts.net",
            "WIN-G86E4BG8RLB.TAIL9B11C4.TS.NET:8798",
            "win-g86e4bg8rlb.tail9b11c4.ts.net.",
            "http://win-g86e4bg8rlb.tail9b11c4.ts.net:8798",
        ).forEach { assertTrue(allow.allows(it), "machine hostname must pass: $it") }

        val shortOnly = HostAllowList(localAddresses = { emptyList() }, hostNames = { listOf("labhost") })
        assertTrue(shortOnly.allows("LABHOST:8798"))
    }

    @Test fun loopbackOnlyScopeRejectsInterfaceIpsAndMachineNames() {
        val loopback = HostAllowList.loopbackOnly
        listOf("localhost", "LOCALHOST:8798", "127.0.0.1", "127.0.0.2:8798", "[::1]:8798").forEach {
            assertTrue(loopback.allows(it), "loopback list must keep allowing $it")
        }
        listOf("100.64.24.55", "100.64.24.55:8798", "192.168.100.9", "win-g86e4bg8rlb",
            "win-g86e4bg8rlb.tail9b11c4.ts.net", "evil.example").forEach {
            assertFalse(loopback.allows(it), "loopback list must refuse widened/foreign value $it")
        }
    }

    @Test fun hostGuardScopeFollowsTheConfiguredBind() {
        val widened = HostAllowList(localAddresses = { localIps }, hostNames = { listOf("win-g86e4bg8rlb") })
        assertTrue(hostAllowListFor("127.0.0.1", widened = { widened }) === HostAllowList.loopbackOnly)
        assertTrue(hostAllowListFor("localhost", widened = { widened }) === HostAllowList.loopbackOnly)
        assertTrue(hostAllowListFor("::1", widened = { widened }) === HostAllowList.loopbackOnly)
        assertTrue(hostAllowListFor("0.0.0.0", widened = { widened }) === widened,
            "all-interfaces bind is non-loopback and uses the widened list")
        assertTrue(hostAllowListFor("::", widened = { widened }) === widened)
        assertTrue(hostAllowListFor("100.64.24.55", widened = { widened }) === widened)
        assertTrue(widened.allows("100.64.24.55"))
        assertTrue(widened.allows("win-g86e4bg8rlb"))
    }

    @Test fun namesAndInterfaceAddressesAreReReadPerCheck() {
        val ips = mutableListOf<InetAddress>()
        val names = mutableListOf<String>()
        val dynamic = HostAllowList(localAddresses = { ips }, hostNames = { names })
        assertFalse(dynamic.allows("100.64.24.55"))
        assertFalse(dynamic.allows("newhost"))

        ips += ip("100.64.24.55")
        names += "newhost.example.ts.net"
        assertTrue(dynamic.allows("100.64.24.55"))
        assertTrue(dynamic.allows("newhost"))
        assertTrue(dynamic.allows("NEWHOST.EXAMPLE.TS.NET:8798"))
    }

    @Test fun reverseDnsCanonicalNameIsNotInTheDefaultNameList() {
        val canonical = runCatching { InetAddress.getLocalHost().canonicalHostName }
            .getOrNull()?.trim()?.lowercase()?.removeSuffix(".")
        val osNames = machineHostNames().map { it.trim().lowercase().removeSuffix(".") }.toSet()
        if (canonical != null && canonical.contains('.') && canonical !in osNames) {
            assertFalse(HostAllowList().allows(canonical),
                "getCanonicalHostName() must not widen the allow-list: $canonical")
        }
        assertTrue(bindHostIsLoopback("127.0.0.1"))
        assertTrue(bindHostIsLoopback("127.0.0.2"))
        assertTrue(bindHostIsLoopback("localhost"))
        assertTrue(bindHostIsLoopback("::1"))
        assertFalse(bindHostIsLoopback("0.0.0.0"))
        assertFalse(bindHostIsLoopback("100.64.24.55"))
        assertTrue(bindHostIsWildcard("0.0.0.0"))
        assertTrue(bindHostIsWildcard("::"))
        assertFalse(bindHostIsWildcard("127.0.0.1"))
    }

    @Test fun foreignDomainsAndForeignIpLiteralsFail() {
        listOf(
            "evil.example", "evil.example:8798", "webhook.site",
            "localhost.evil.example", "win-g86e4bg8rlb.evil.example",
            "evil-win-g86e4bg8rlb", "win-g86e4bg8rlb.tail9b11c4.ts.net.evil.example",
            "100.64.24.56", "100.64.24.56:8798", "8.8.8.8:8798",
            "[2001:db8::1]:8798", "0.0.0.0", "",
        ).forEach { assertFalse(allow.allows(it), "foreign Host must be refused: $it") }
    }

    @Test fun missingHostAndHostWithTrailingColonFailUnlessLoopback() {
        assertFalse(allow.allows(""))
        assertFalse(allow.allows(":8798"))
        assertFalse(allow.allows("evil.example:8798:extra"))
    }

    @Test fun bindHostValidAcceptsIpLiteralsAndDnsNames() {
        listOf(
            "127.0.0.1", "0.0.0.0", "100.64.24.55", "192.168.100.9",
            "::1", "::", "fd7a:115c:a1e0::1",
            "localhost", "win-g86e4bg8rlb", "win-g86e4bg8rlb.tail9b11c4.ts.net",
            "Win-G86E4BG8RLB",
        ).forEach { assertTrue(bindHostValid(it), "valid bind host: $it") }
    }

    @Test fun bindHostValidRejectsGarbageAndAmbiguousNumericForms() {
        listOf(
            "", "   ", "not a host!", "400.1.1.1", "1.2.3", "1.2.3.4.5", "01.2.3.4",
            "999.1.1.1", "[::1]", "::1::", "host/path", "http://127.0.0.1",
            "a..b", "-bad", "bad-", "bad_host", "127.0 .1", "bad\nline",
        ).forEach { assertFalse(bindHostValid(it), "invalid bind host: $it") }
    }

    @Test fun resolveBindHostDefaultsToLoopbackAndHonoursFileOverEnv() {
        val defaults = DaemonConfig(fileValues = emptyMap(), inherited = emptyMap())
        assertEquals("127.0.0.1", resolveBindHost(defaults))
        assertEquals("127.0.0.1", DaemonConfig(fileValues = emptyMap(), inherited = emptyMap()).get("CORRAL_BIND"))

        val fromFile = DaemonConfig(
            fileValues = mapOf("CORRAL_BIND" to "0.0.0.0"),
            inherited = mapOf("CORRAL_BIND" to "100.64.24.55"),
        )
        assertEquals("0.0.0.0", resolveBindHost(fromFile), "file wins over environment")

        val fromEnv = DaemonConfig(
            fileValues = emptyMap(),
            inherited = mapOf("CORRAL_BIND" to "100.64.24.55"),
        )
        assertEquals("100.64.24.55", resolveBindHost(fromEnv))
        assertEquals("win-g86e4bg8rlb.tail9b11c4.ts.net",
            resolveBindHost(DaemonConfig(fileValues = emptyMap(),
                inherited = mapOf("CORRAL_BIND" to "win-g86e4bg8rlb.tail9b11c4.ts.net"))))
    }

    @Test fun resolveBindHostFailsFastOnGarbageWithPureAsciiMessage() {
        val fileBad = DaemonConfig(fileValues = mapOf("CORRAL_BIND" to "not a host!"), inherited = emptyMap())
        val fileError = assertFailsWith<IllegalStateException> { resolveBindHost(fileBad) }
        val fileMessage = fileError.message.orEmpty()
        assertTrue(fileMessage.contains("CORRAL_BIND"), fileMessage)
        assertTrue(fileMessage.contains("not a valid bind address or host name"), fileMessage)
        assertTrue(fileMessage.contains("127.0.0.1"), fileMessage)
        assertTrue(fileMessage.all { it.code in 0x20..0x7E }, "message must be printable ASCII: $fileMessage")

        val envBad = DaemonConfig(fileValues = emptyMap(), inherited = mapOf("CORRAL_BIND" to "bad host!"))
        assertNotNull(assertFailsWith<IllegalStateException> { resolveBindHost(envBad) }.message)

        val unicodeBad = DaemonConfig(
            fileValues = mapOf("CORRAL_BIND" to "bad\u2014host"),
            inherited = emptyMap(),
        )
        val unicodeMessage = assertFailsWith<IllegalStateException> { resolveBindHost(unicodeBad) }.message.orEmpty()
        assertTrue(unicodeMessage.all { it.code in 0x20..0x7E }, "non-ASCII input must not leak to stderr: $unicodeMessage")
        assertTrue(unicodeMessage.contains("bad?host"), unicodeMessage)
    }

    @Test fun daemonConfigUsabilityUsesTheBindValidator() {
        val c = DaemonConfig(fileValues = emptyMap(), inherited = emptyMap())
        assertTrue(c.usable("CORRAL_BIND", "100.64.24.55"))
        assertTrue(c.usable("CORRAL_BIND", "0.0.0.0"))
        assertTrue(c.usable("CORRAL_BIND", "win-g86e4bg8rlb"))
        assertFalse(c.usable("CORRAL_BIND", "not a host!"))
        assertFalse(c.usable("CORRAL_BIND", ""))
    }
}
