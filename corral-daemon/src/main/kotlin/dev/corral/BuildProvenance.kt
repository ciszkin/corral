package dev.corral

import kotlinx.serialization.Serializable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** What we expect installed on a device, recorded by the wrapper at install time. */
@Serializable
data class InstallRecord(
    val packageName: String,
    val versionName: String? = null,
    val versionCode: String? = null,
    val installedAt: Long,
    val owner: String,
    val source: String = "adb-wrapper",
    val apk: String = "",
)

/** Per-package result of checking an expected record against the device's live dumpsys output. */
@Serializable
data class PackageProvenance(
    val packageName: String,
    val expected: InstallRecord? = null,
    val installedVersionName: String? = null,
    val installedVersionCode: String? = null,
    /** "match" | "stale" | "unreadable" */
    val status: String,
    val detail: String = "",
)

@Serializable
data class BuildProvenanceResponse(
    val serial: String,
    val checkedAt: Long,
    val stale: Boolean,
    val trackedPackages: Int,
    val packages: List<PackageProvenance>,
)

/**
 * Records expected installs per device serial and checks the device against them via
 * `adb -s <serial> shell dumpsys package <pkg>`. Provenance is observational: [check] never
 * throws, it degrades to "unreadable"/"untracked" data, so a screenshot or install path cannot
 * fail because of it. Records survive claim/free and are isolated per serial.
 */
class BuildProvenance(
    private val adbPath: String?,
    private val now: () -> Long = { System.currentTimeMillis() },
    /** argv -> (exitCode, stdout); test seam. Default runs the argv through a 3 s-waited process. */
    private val shell: (List<String>) -> Pair<Int, String> = { argv -> runShell(argv) },
) {
    /** Per serial, expected records newest first, capped at [CAP] distinct packages. */
    private val bySerial = ConcurrentHashMap<String, MutableList<InstallRecord>>()

    fun record(serial: String, rec: InstallRecord) {
        val list = bySerial.computeIfAbsent(serial) { mutableListOf() }
        synchronized(list) {
            list.removeAll { it.packageName == rec.packageName }
            list.add(0, rec)
            while (list.size > CAP) list.removeAt(list.size - 1)
        }
    }

    fun expected(serial: String): List<InstallRecord> {
        val list = bySerial[serial] ?: return emptyList()
        synchronized(list) { return list.toList() }
    }

    /** One dumpsys call per expected record; unknown serials come back untracked, never throwing. */
    fun check(serial: String): BuildProvenanceResponse {
        val expected = expected(serial)
        if (expected.isEmpty()) return BuildProvenanceResponse(serial, now(), stale = false, 0, emptyList())
        val packages = expected.map { checkOne(serial, it) }
        return BuildProvenanceResponse(serial, now(), packages.any { it.status == "stale" }, expected.size, packages)
    }

    private fun prov(expected: InstallRecord, status: String, detail: String = "",
                     installedCode: String? = null, installedName: String? = null) =
        PackageProvenance(expected.packageName, expected, installedName, installedCode, status, detail)

    private fun checkOne(serial: String, expected: InstallRecord): PackageProvenance {
        if (expected.versionCode == null && expected.versionName == null)
            return prov(expected, "unreadable", "expected record carries no version identifiers")
        if (adbPath == null) return prov(expected, "unreadable", "adb path not configured")
        val argv = listOf(adbPath, "-s", serial, "shell", "dumpsys", "package", expected.packageName)
        val (code, out) = try { shell(argv) } catch (_: Exception) {
            return prov(expected, "unreadable", "dumpsys invocation failed")
        }
        if (code != 0)
            return prov(expected, "unreadable",
                out.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "exit $code")
        val (installedCode, installedName) = parseDumpsysPackage(out)
        if (installedCode == null && installedName == null)
            return prov(expected, "unreadable", "no version information in dumpsys output")
        val diffs = mutableListOf<String>()
        expected.versionCode?.takeIf { it != installedCode }?.let { diffs.add("versionCode $it -> $installedCode") }
        expected.versionName?.takeIf { it != installedName }?.let { diffs.add("versionName $it -> $installedName") }
        if (diffs.isNotEmpty())
            return prov(expected, "stale", diffs.joinToString("; "), installedCode, installedName)
        return prov(expected, "match", installedCode = installedCode, installedName = installedName)
    }

    private companion object {
        const val CAP = 4

        fun runShell(argv: List<String>): Pair<Int, String> {
            val pb = ProcessBuilder(commandArgv(argv)).redirectErrorStream(true)
            val out = File.createTempFile("corral-prov", null)
            pb.redirectOutput(out)
            val proc = pb.start()
            val code = if (proc.waitFor(3, TimeUnit.SECONDS)) proc.exitValue() else {
                proc.destroyForcibly(); -1
            }
            val text = out.readText()
            out.delete()
            return code to text
        }
    }
}

/** (versionCode, versionName) from `dumpsys package` output; nulls when the lines are absent. */
internal fun parseDumpsysPackage(text: String): Pair<String?, String?> {
    val code = Regex("""versionCode=(\S+)""").find(text)?.groupValues?.get(1)
    val name = Regex("""versionName=([^\r\n]*)""").find(text)?.groupValues?.get(1)?.trim()
    return code to name
}
