package dev.corral

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

object TrackParser {
    fun parse(text: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>(); var i = 0
        while (i + 4 <= text.length) {
            val len = text.substring(i, i + 4).toIntOrNull(16) ?: break
            if (i + 4 + len > text.length) break
            i += 4
            val body = text.substring(i, i + len); i += len
            body.trim().ifEmpty { continue }.lines().forEach { line ->
                val (serial, state) = line.split('\t', limit = 2) + listOf("")
                out += serial to state
            }
        }
        return out
    }
}

/**
 * The inventory seam. `DeviceMonitor` is the real one (adb, or the fake file); `DemoWorld` is the
 * in-JVM demo pool. Consumers never see this type — `main()` hands them a `() -> List<Device>`.
 */
interface DeviceSource {
    val devices: List<Device>
    /** Fires (best-effort) after every inventory change — Main wires it to queue dispatch. */
    var onChange: (suspend () -> Unit)?
    fun start()
}

/**
 * Keeps a volatile inventory from `adb track-devices` (or a fake file — test seam).
 * Restarts the subprocess with 2s backoff on death. Enriches new serials via getprop.
 * ponytail: getprop is best-effort; missing model is cosmetic, not fatal.
 */
class DeviceMonitor(private val adbPath: String,
                    private val fakeDevicesFile: String? = null,
                    private val scope: CoroutineScope,
                    private val argvFor: (List<String>) -> List<String> = { commandArgv(it) },
                    // Test seam: a fake `track-devices` stream factory, tried before fakeDevicesFile and
                    // the real subprocess. Each call is one (re)connect, so an empty stream means silent.
                    private val trackStream: (() -> InputStream)? = null) : DeviceSource {
    companion object {
        /** How often booting emulators are re-polled (review 62 F1: boot completes after `device`). */
        const val BOOT_POLL_MS = 1000L
    }

    @Volatile override var devices: List<Device> = emptyList(); private set

    /** Serializes read-modify-write updates: the track loop and the boot poll both write [devices]. */
    private fun updateDevices(transform: (List<Device>) -> List<Device>) {
        synchronized(this) { devices = transform(devices) }
    }

    override var onChange: (suspend () -> Unit)? = null

    override fun start() {
        scope.launch { bootPollLoop() }
        scope.launch {
            var proc: Process? = null
            coroutineContext[Job]?.invokeOnCompletion { proc?.destroy() }
            while (true) {
                try {
                    val stream: InputStream = when {
                        trackStream != null -> trackStream.invoke()
                        fakeDevicesFile != null -> fakeStream()
                        else -> {
                            proc = ProcessBuilder(argvFor(listOf(adbPath, "track-devices"))).start()
                            proc!!.inputStream
                        }
                    }
                    stream.use { readLoop(it) }
                } catch (_: Exception) { /* subprocess died or file replaced; loop */ }
                delay(2000)
            }
        }
    }

    /**
     * `track-devices` is silent when boot completes: an emulator is already `device` (adbd up) long
     * before Android finishes booting, and the device list does not change at the flip. So while any
     * emulator is `device` and unbooted, re-read `sys.boot_completed` until it flips, then notify.
     */
    private suspend fun bootPollLoop() {
        while (true) {
            delay(BOOT_POLL_MS)
            val pending = devices.filter { it.state == "device" && it.transport == "emulator" && !it.booted }
            if (pending.isEmpty()) continue
            var flipped = false
            pending.forEach { if (checkBoot(it.serial)) flipped = true }
            if (flipped) onChange?.let { runCatching { it() } }
        }
    }

    private fun fakeStream(): InputStream {
        val f = File(fakeDevicesFile!!)
        val body = if (f.exists()) f.readText().trim().lines()
            .joinToString("") { "${it.replace(' ', '\t')}\n" } else ""
        // Frame the raw text as ONE track-devices message so readLoop can parse it.
        return (body.length.toString(16).padStart(4, '0') + body).byteInputStream()
    }

    private suspend fun readLoop(stream: InputStream) {
        val reader = stream.bufferedReader()
        while (true) {
            val head = reader.read4Hex() ?: break
            val body = reader.readNChars(head) ?: break
            updateDevices { prev ->
                TrackParser.parse(head.toString(16).padStart(4, '0') + body).map { (s, st) ->
                    val cols = st.trim().split(Regex("\\s+"))   // fake seam: [state, model?, os?, avd?]
                    prev.firstOrNull { it.serial == s }?.copy(state = cols[0])
                        ?: Device(s, cols[0], model = cols.getOrNull(1),
                                  osVersion = cols.getOrNull(2), avd = cols.getOrNull(3))
                }
            }
            devices.filter { it.state == "device" && it.model == null }.forEach { enrich(it.serial) }
            devices.filter { it.state == "device" && it.transport == "emulator" && it.avd == null }
                .forEach { enrichAvd(it.serial) }
            devices.filter { it.state == "device" && it.transport == "emulator" && !it.booted }
                .forEach { checkBoot(it.serial) }
            onChange?.let { runCatching { it() } }
        }
    }

    private fun enrich(serial: String) = runCatching {
        val p = ProcessBuilder(argvFor(listOf(adbPath, "-s", serial, "shell",
            "getprop ro.product.model; getprop ro.build.version.release"))).start()
        if (!p.waitFor(2, TimeUnit.SECONDS)) { p.destroy(); return@runCatching }
        val out = p.inputStream.bufferedReader().readText().lines().filter { it.isNotBlank() }
        if (out.size == 2) updateDevices { prev -> prev.map {
            if (it.serial == serial) it.copy(model = out[0].trim(), osVersion = out[1].trim()) else it } }
    }

    private fun enrichAvd(serial: String) = runCatching {
        val p = ProcessBuilder(argvFor(listOf(adbPath, "-s", serial, "emu", "avd", "name"))).start()
        if (!p.waitFor(2, TimeUnit.SECONDS)) { p.destroy(); return@runCatching }
        p.inputStream.bufferedReader().readLines().firstOrNull { it.isNotBlank() }?.let { name ->
            updateDevices { prev -> prev.map { if (it.serial == serial) it.copy(avd = name.trim()) else it } }
        }
    }

    private fun checkBoot(serial: String): Boolean = runCatching {
        val p = ProcessBuilder(argvFor(listOf(adbPath, "-s", serial, "shell", "getprop sys.boot_completed"))).start()
        if (!p.waitFor(2, TimeUnit.SECONDS)) { p.destroy(); return@runCatching false }
        if (p.inputStream.bufferedReader().readText().trim() == "1") {
            updateDevices { prev -> prev.map { if (it.serial == serial) it.copy(booted = true) else it } }
            true
        } else false
    }.getOrDefault(false)

    private fun BufferedReader.read4Hex(): Int? {
        val h = readNChars(4) ?: return null
        return h.toIntOrNull(16)
    }
    private fun BufferedReader.readNChars(n: Int): String? {
        val cb = CharArray(n); var read = 0
        while (read < n) { val c = read(cb, read, n - read); if (c == -1) return null; read += c }
        return String(cb)
    }
}
