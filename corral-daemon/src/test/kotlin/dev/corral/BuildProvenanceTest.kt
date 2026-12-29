package dev.corral

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BuildProvenanceTest {
    private fun rec(pkg: String, code: String? = "42", name: String? = "1.2.3") =
        InstallRecord(pkg, name, code, 1L, "agent-a")

    private val dumpsysOk =
        "  versionCode=42 minSdk=24 targetSdk=34\n    versionName=1.2.3\n"

    private class ShellStub(var code: Int = 0, var out: String = "") : (List<String>) -> Pair<Int, String> {
        val calls = mutableListOf<List<String>>()
        override fun invoke(argv: List<String>): Pair<Int, String> {
            calls.add(argv)
            return code to out
        }
    }

    // --- record / expected ---

    @Test fun expectedIsNewestFirstWithCapFour() {
        val p = BuildProvenance("adb")
        listOf("a", "b", "c", "d").forEach { p.record("dev1", rec(it)) }
        assertEquals(listOf("d", "c", "b", "a"), p.expected("dev1").map { it.packageName })
        p.record("dev1", rec("e"))   // 5th distinct package evicts the oldest
        assertEquals(listOf("e", "d", "c", "b"), p.expected("dev1").map { it.packageName })
    }

    @Test fun reRecordingSamePackageMovesItToNewest() {
        val p = BuildProvenance("adb")
        p.record("dev1", rec("a"))
        p.record("dev1", rec("b"))
        p.record("dev1", rec("a"))
        assertEquals(listOf("a", "b"), p.expected("dev1").map { it.packageName })
    }

    @Test fun serialsAreIsolated() {
        val p = BuildProvenance("adb")
        p.record("dev1", rec("a"))
        p.record("dev2", rec("b"))
        assertEquals(listOf("a"), p.expected("dev1").map { it.packageName })
        assertEquals(listOf("b"), p.expected("dev2").map { it.packageName })
    }

    @Test fun expectedIsEmptyForUnknownSerial() = assertEquals(emptyList(), BuildProvenance("adb").expected("dev9"))

    // --- parseDumpsysPackage ---

    @Test fun parserReadsVersionCodeAndName() = assertEquals("42" to "1.2.3", parseDumpsysPackage(dumpsysOk))

    @Test fun parserReturnsNullsOnGarbage() = assertEquals(null to null, parseDumpsysPackage("no versions here"))

    // --- check ---

    @Test fun checkReturnsMatchOnIdenticalIds() {
        val shell = ShellStub(out = dumpsysOk)
        val p = BuildProvenance("adb", now = { 77L }, shell = shell)
        p.record("dev1", rec("com.example.app"))
        val r = p.check("dev1")
        assertEquals("match", r.packages.single().status)
        assertTrue(!r.stale)
        assertEquals(77L, r.checkedAt)
        assertEquals(1, r.trackedPackages)
        assertEquals(listOf("adb", "-s", "dev1", "shell", "dumpsys", "package", "com.example.app"), shell.calls.single())
    }

    @Test fun checkIsStaleOnVersionCodeBump() {
        val shell = ShellStub(out = dumpsysOk.replace("versionCode=42", "versionCode=43"))
        val p = BuildProvenance("adb", shell = shell)
        p.record("dev1", rec("com.example.app"))
        val r = p.check("dev1")
        assertEquals("stale", r.packages.single().status)
        assertTrue(r.stale)
    }

    @Test fun checkIsStaleOnVersionNameOnlyDifference() {
        val shell = ShellStub(out = dumpsysOk.replace("versionName=1.2.3", "versionName=1.2.4"))
        val p = BuildProvenance("adb", shell = shell)
        p.record("dev1", rec("com.example.app"))
        assertEquals("stale", p.check("dev1").packages.single().status)
    }

    @Test fun checkIsUnreadableWhenShellExitsNonZero() {
        val shell = ShellStub(code = 1, out = "error: device offline")
        val p = BuildProvenance("adb", shell = shell)
        p.record("dev1", rec("com.example.app"))
        val pkg = p.check("dev1").packages.single()
        assertEquals("unreadable", pkg.status)
        assertEquals("error: device offline", pkg.detail)
        assertTrue(!p.check("dev1").stale)
    }

    @Test fun checkIsUnreadableWhenOutputHasNoVersions() {
        val shell = ShellStub(out = "some package text with no version lines")
        val p = BuildProvenance("adb", shell = shell)
        p.record("dev1", rec("com.example.app"))
        assertEquals("unreadable", p.check("dev1").packages.single().status)
    }

    @Test fun checkIsUnreadableWhenExpectedRecordCarriesNoVersionIds() {
        val shell = ShellStub(out = dumpsysOk)
        val p = BuildProvenance("adb", shell = shell)
        p.record("dev1", rec("com.example.app", code = null, name = null))
        assertEquals("unreadable", p.check("dev1").packages.single().status)
        assertTrue(shell.calls.isEmpty())   // nothing to compare -> no adb call
    }

    @Test fun untrackedSerialHasEmptyPackagesAndIsNotStale() {
        val shell = ShellStub()
        val r = BuildProvenance("adb", shell = shell).check("dev9")
        assertEquals(0, r.trackedPackages)
        assertEquals(emptyList(), r.packages)
        assertTrue(!r.stale)
        assertTrue(shell.calls.isEmpty())
    }
}
