package dev.corral

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class DeviceMonitorTest {

    @Test fun parsesFullSnapshotMessages() {
        val payload = "dev1\tdevice\n192.168.1.5:5555\toffline\nemulator-5554\tdevice\n"
        val hex = payload.length.toString(16).padStart(4, '0')
        assertEquals(
            listOf("dev1" to "device", "192.168.1.5:5555" to "offline", "emulator-5554" to "device"),
            TrackParser.parse("$hex$payload"))
    }

    @Test fun transportClassified() {
        val d = TrackParser.parse("0011emulator-1\tdevice").first().let { Device(it.first, it.second) }
        assertEquals("emulator", d.transport)
        assertEquals("wifi", Device("192.168.1.5:5555", "device").transport)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun zeroDevicesEmptyAndClaimFails() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val f = dir.resolve("devices")
        f.writeText("")
        val m = DeviceMonitor(TestBinaries.deviceMonitorAdb(dir.toPath()).toString(), f.path, backgroundScope)
        m.start()
        runCurrent()
        assertTrue(m.devices.isEmpty())

        // the same empty inventory at the lease seam: no device to claim, and the
        // requestClaim failure the CLI renders as "no connected device matches"
        val lm = LeaseManager({ emptyList() }, null, { 1000L })
        assertNull(lm.claim("dev1", "agentA"))
        val busy = runCatching { lm.requestClaim(Selector(serial = "dev1"), "agentA") }
            .exceptionOrNull() as LeaseBusyException
        assertEquals(0, busy.matching)
        assertTrue(busy.busy.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun fixtureEditsAppearAndDisappear() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val f = dir.resolve("devices")
        f.writeText("dev1 device\ndev2 device\n")
        val m = DeviceMonitor(TestBinaries.deviceMonitorAdb(dir.toPath()).toString(), f.path, backgroundScope)
        m.start()
        runCurrent()
        assertEquals(listOf("dev1", "dev2"), m.devices.map { it.serial })

        f.writeText("dev1 device\ndev3 device\n")          // dev3 connects, dev2 disconnects
        advanceTimeBy(2001); runCurrent()
        assertEquals(listOf("dev1", "dev3"), m.devices.map { it.serial })

        f.writeText("dev3 device\n")                       // dev1 disconnects
        advanceTimeBy(2001); runCurrent()
        assertEquals(listOf("dev3"), m.devices.map { it.serial })

        f.writeText("dev1 device\n")                       // dev1 reconnects, same serial
        advanceTimeBy(2001); runCurrent()
        assertEquals(listOf("dev1"), m.devices.map { it.serial })   // exactly one entry, not a duplicate
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun unauthorizedAndOfflineExcluded() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val f = dir.resolve("devices")
        f.writeText("dev1 unauthorized\ndev2 offline\ndev3 device\n")
        val m = DeviceMonitor(TestBinaries.deviceMonitorAdb(dir.toPath()).toString(), f.path, backgroundScope)
        m.start()
        runCurrent()
        val bySerial = m.devices.associateBy { it.serial }
        assertFalse(bySerial.getValue("dev1").usable())
        assertFalse(bySerial.getValue("dev2").usable())
        assertTrue(bySerial.getValue("dev3").usable())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun fakeColumnsParseAndOnChangeFires() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val f = dir.resolve("devices")
        f.writeText("dev1 device Pixel_6 13\nemulator-5554 device Pixel_6 13 Pixel6AVD\n")
        var fired = 0
        val m = DeviceMonitor(TestBinaries.deviceMonitorAdb(dir.toPath()).toString(), f.path, backgroundScope)
        m.onChange = { fired++ }
        m.start()
        runCurrent()
        val d1 = m.devices.first { it.serial == "dev1" }
        assertEquals("device", d1.state); assertEquals("Pixel_6", d1.model)
        assertEquals("13", d1.osVersion); assertNull(d1.avd)
        val emu = m.devices.first { it.serial == "emulator-5554" }
        assertEquals("emulator", emu.transport); assertEquals("Pixel6AVD", emu.avd)
        assertTrue(fired >= 1)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun emulatorAvdPopulated() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val f = dir.resolve("devices")
        f.writeText("emulator-5554 device\n")
        val m = DeviceMonitor(TestBinaries.deviceMonitorAdb(dir.toPath()).toString(), f.path, backgroundScope)
        m.start()
        runCurrent()
        val emu = m.devices.first { it.serial == "emulator-5554" }
        assertEquals("emulator", emu.transport)
        assertEquals("Pixel_6", emu.model)
        assertEquals("13", emu.osVersion)
        assertEquals("Pixel6AVD", emu.avd)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun enrichmentFailureStillLists() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val f = dir.resolve("devices")
        f.writeText("emulator-5554 device\n")
        val failing = TestBinaries.deviceMonitorAdb(dir.toPath(), failSerial = "emulator-5554")
        val m = DeviceMonitor(failing.toString(), f.path, backgroundScope)
        m.start()
        runCurrent()
        val emu = m.devices.first { it.serial == "emulator-5554" }
        assertEquals("device", emu.state)
        assertNull(emu.model)
    }

    private fun bootFake(dir: File, value: String): File =
        TestBinaries.deviceMonitorAdb(dir.toPath(), booted = value).toFile()

    /** One framed `track-devices` message, then EOF: a fake stream that sends it once and stays silent. */
    private fun oneFrameThenSilent(body: String): () -> InputStream {
        val hex = body.length.toString(16).padStart(4, '0')
        var connects = 0
        return {
            connects++
            if (connects == 1) (hex + body).byteInputStream() else ByteArrayInputStream(ByteArray(0))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun emulatorFirstSightIsUnbootedThenFlips() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val f = dir.resolve("devices")
        f.writeText("emulator-5554 device\n")
        val m = DeviceMonitor(bootFake(dir, "0").path, f.path, backgroundScope)
        m.start()
        runCurrent()
        assertFalse(m.devices.first { it.serial == "emulator-5554" }.booted)

        bootFake(dir, "1")
        advanceTimeBy(2001); runCurrent()
        assertTrue(m.devices.first { it.serial == "emulator-5554" }.booted)
    }

    // Review 62 F1: a booting emulator only sends the one `device` track-devices line; boot
    // completion is silent, so the monitor must re-check sys.boot_completed on its own timer.
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun emulatorBootFlipIsPolledWithoutAnotherTrackMessage() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val log = dir.resolve("adb.log")
        val adb = TestBinaries.deviceMonitorAdb(dir.toPath(), booted = "", log = log.toPath()).toString()
        var fired = 0
        val m = DeviceMonitor(adb, null, backgroundScope, trackStream = oneFrameThenSilent("emulator-5554\tdevice\n"))
        m.onChange = { fired++ }
        m.start()
        runCurrent()
        assertEquals("device", m.devices.single { it.serial == "emulator-5554" }.state)
        assertFalse(m.devices.single { it.serial == "emulator-5554" }.booted)
        assertEquals(1, log.readText().lines().count { it.contains("sys.boot_completed") })
        val firedBeforeFlip = fired

        TestBinaries.deviceMonitorAdb(dir.toPath(), booted = "1", log = log.toPath())   // Android finishes booting
        advanceTimeBy(DeviceMonitor.BOOT_POLL_MS + 1); runCurrent()                  // stream still silent; < 2s reconnect
        assertTrue(m.devices.single { it.serial == "emulator-5554" }.booted)
        assertTrue(log.readText().lines().count { it.contains("sys.boot_completed") } >= 2)
        assertEquals(firedBeforeFlip + 1, fired)
    }

    // Control: the fast path stays — a device already booted at the first check is marked at once.
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun emulatorAlreadyBootedAtFirstCheckIsImmediate() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val adb = TestBinaries.deviceMonitorAdb(dir.toPath(), booted = "1").toString()
        val m = DeviceMonitor(adb, null, backgroundScope, trackStream = oneFrameThenSilent("emulator-5554\tdevice\n"))
        m.start()
        runCurrent()
        assertTrue(m.devices.single { it.serial == "emulator-5554" }.booted)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun physicalDevicesAreNeverBootPolled() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val f = dir.resolve("devices")
        f.writeText("dev1 device\ndev2 device\n")
        val log = dir.resolve("adb.log")
        val w = TestBinaries.deviceMonitorAdb(dir.toPath(), log = log.toPath())
        val m = DeviceMonitor(w.toString(), f.path, backgroundScope)
        m.start()
        runCurrent()
        advanceTimeBy(2001); runCurrent()
        val calls = log.readText()
        assertTrue(calls.isNotBlank())
        assertFalse(calls.lines().any { it.contains("sys.boot_completed") })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `win device monitor routes enrichment argv through the seam and wraps a bat via cmd`() = runTest {
        val dir = createTempDirectory("corral").toFile()
        val f = dir.resolve("devices")
        f.writeText("emulator-5554 device\n")
        val adb = "C:\\bin\\fake-adb.bat"
        val logical = mutableListOf<List<String>>()
        val wrapped = mutableListOf<List<String>>()
        val seam: (List<String>) -> List<String> = { argv ->
            logical += argv
            wrapped += commandArgv(argv, windows = true, resolve = { "C:\\bin\\fake-adb.bat" })
            listOf("corral-row113-no-such-adb")
        }
        val m = DeviceMonitor(adb, f.path, backgroundScope, argvFor = seam)
        m.start()
        runCurrent()
        assertEquals(listOf(
            listOf(adb, "-s", "emulator-5554", "shell",
                "getprop ro.product.model; getprop ro.build.version.release"),
            listOf(adb, "-s", "emulator-5554", "emu", "avd", "name"),
            listOf(adb, "-s", "emulator-5554", "shell", "getprop sys.boot_completed"),
        ), logical)
        assertEquals(listOf(
            listOf("cmd.exe", "/c",
                "\"\"C:\\bin\\fake-adb.bat\" -s emulator-5554 shell \"getprop ro.product.model; getprop ro.build.version.release\"\""),
            listOf("cmd.exe", "/c",
                "\"\"C:\\bin\\fake-adb.bat\" -s emulator-5554 emu avd name\""),
            listOf("cmd.exe", "/c",
                "\"\"C:\\bin\\fake-adb.bat\" -s emulator-5554 shell \"getprop sys.boot_completed\"\""),
        ), wrapped)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `win device monitor routes track-devices argv through the seam and wraps a bat via cmd`() = runTest {
        val adb = "C:\\bin\\fake-adb.bat"
        val logical = mutableListOf<List<String>>()
        val wrapped = mutableListOf<List<String>>()
        val seam: (List<String>) -> List<String> = { argv ->
            logical += argv
            wrapped += commandArgv(argv, windows = true, resolve = { "C:\\bin\\fake-adb.bat" })
            listOf("corral-row113-no-such-adb")
        }
        // No fake inventory file: start() takes the real `adb track-devices` subprocess branch, whose
        // spawn must go through the same seam as the three enrichment calls.
        val m = DeviceMonitor(adb, null, backgroundScope, argvFor = seam)
        m.start()
        runCurrent()
        assertEquals(listOf(listOf(adb, "track-devices")), logical)
        assertEquals(
            listOf(listOf("cmd.exe", "/c", "\"\"C:\\bin\\fake-adb.bat\" track-devices\"")),
            wrapped,
        )
    }
}
