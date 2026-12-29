package dev.corral

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * A stable identity for the machine this process runs on. The daemon compares a lease's host id
 * with its own: a PID is a liveness signal only on the machine that can see it, so a remote
 * claimant's PID must never be looked up here (review 54 §5).
 *
 * The source is the platform's machine id: `/etc/machine-id` (or its D-Bus sibling) on POSIX, the
 * registry's `MachineGuid` on Windows. When neither is readable, a UUID persisted under
 * `~/.corral/host-id` keeps the identity stable across restarts for this user. A daemon and a CLI
 * on the same machine therefore agree, while a device host gets a different value by construction.
 */
object HostIdentity {
    val id: String by lazy { machineId() ?: persistedId() }

    private fun machineId(): String? =
        (if (isWindows()) windowsMachineGuid() else posixMachineId())?.takeIf { it.isNotBlank() }

    private fun posixMachineId(): String? =
        listOf(Path.of("/etc/machine-id"), Path.of("/var/lib/dbus/machine-id"))
            .firstNotNullOfOrNull { p ->
                runCatching { Files.readString(p).trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
            }

    private fun windowsMachineGuid(): String? = runCatching {
        val p = ProcessBuilder("reg", "query", "HKLM\\SOFTWARE\\Microsoft\\Cryptography", "/v", "MachineGuid")
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        Regex("MachineGuid\\s+REG_SZ\\s+(\\S+)").find(out)?.groupValues?.get(1)
    }.getOrNull()

    private fun persistedId(): String {
        val file = Path.of(System.getProperty("user.home"), ".corral", "host-id")
        runCatching { Files.readString(file).trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() }?.let { return it }
        val fresh = UUID.randomUUID().toString()
        runCatching {
            Files.createDirectories(file.parent)
            Files.writeString(file, "$fresh\n")
        }
        return fresh
    }

    private fun isWindows() =
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
}
