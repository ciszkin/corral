package dev.corral

import java.io.IOException
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ScreenshotterTest {
    private fun fixture(vararg devices: Device): Triple<Screenshotter, String, () -> Int> {
        val dir = createTempDirectory("shot")
        val log = dir.resolve("invocations")
        val fakeAdb = TestBinaries.screenAdb(dir, log = log)
        var now = 1_000L
        val shot = Screenshotter({ devices.toList() }, fakeAdb.toString(), { now })
        return Triple(shot, log.toString(), { Files.readAllLines(dir.resolve("invocations")).size })
    }

    @Test fun capturesPngBytes() = runBlocking {
        val (shot, _, _) = fixture(Device("dev1", "device"))
        assertEquals("fake-screen".encodeToByteArray().toList(), shot.capture("dev1").toList())
    }

    @Test fun concurrentCallsShareOneFlight() = runBlocking(Dispatchers.Default) {
        val (shot, _, count) = fixture(Device("dev1", "device"))
        (1..5).map { async { shot.capture("dev1") } }.awaitAll()
        assertEquals(1, count())
    }

    @Test fun windowReusesFreshResult() = runBlocking {
        val (shot, _, count) = fixture(Device("dev1", "device"))
        shot.capture("dev1"); shot.capture("dev1")
        assertEquals(1, count())
    }

    @Test fun pastWindowSpawnsAgain() = runBlocking {
        val dir = createTempDirectory("shot"); val log = dir.resolve("invocations")
        val fakeAdb = TestBinaries.screenAdb(dir, log = log)
        var now = 1_000L
        val shot = Screenshotter({ listOf(Device("dev1", "device")) }, fakeAdb.toString(), { now })
        shot.capture("dev1"); now += SCREENSHOT_WINDOW_MS + 1; shot.capture("dev1")
        assertEquals(2, Files.readAllLines(log).size)
    }

    @Test fun unknownSerialFails(): Unit = runBlocking {
        val (shot, _, _) = fixture(Device("dev1", "device"))
        assertFailsWith<CaptureException.UnknownDevice> { shot.capture("nope") }
    }

    @Test fun unusableDeviceFails(): Unit = runBlocking {
        val (shot, _, _) = fixture(Device("dev1", "offline"))
        assertFailsWith<CaptureException.UnusableDevice> { shot.capture("dev1") }
    }

    @Test fun adbFailurePropagates() = runBlocking {
        val dir = createTempDirectory("shot")
        val fakeAdb = TestBinaries.failingAdb(dir, stderr = "boom", exit = 3)
        val shot = Screenshotter({ listOf(Device("dev1", "device")) }, fakeAdb.toString())
        val e = assertFailsWith<CaptureException.AdbFailure> { shot.capture("dev1") }
        assertTrue("boom" in (e.message ?: ""))
    }

    @Test fun cancelledCaptureDoesNotPoisonFlight() = runBlocking {
        val dir = createTempDirectory("shot")
        val marker = dir.resolve("started")
        val fakeAdb = TestBinaries.blockingScreenAdb(dir, marker)
        val shot = Screenshotter({ listOf(Device("dev1", "device")) }, fakeAdb.toString())
        val hanging = async(Dispatchers.Default) { shot.capture("dev1") }
        var waited = 0
        while (!Files.exists(marker) && waited < 5_000) { delay(10); waited += 10 }
        assertTrue(Files.exists(marker), "fake adb never started")
        hanging.cancel()
        val stopped = withTimeoutOrNull(2_000) { runCatching { hanging.await() }.isFailure }
        assertEquals(true, stopped, "cancelled capture still blocked on adb")
        assertEquals("fake-screen", shot.capture("dev1").decodeToString())
    }

    @Test fun `win screenshotter routes screencap argv through the seam and wraps a bat via cmd`() = runBlocking {
        var logical: List<String>? = null
        var wrapped: List<String>? = null
        val adb = "C:\\bin\\fake-adb.bat"
        val seam: (List<String>) -> List<String> = { argv ->
            logical = argv
            wrapped = commandArgv(argv, windows = true, resolve = { "C:\\Users\\me\\bin\\fake-adb.bat" })
            listOf("corral-row113-no-such-adb")
        }
        val shot = Screenshotter({ listOf(Device("dev1", "device")) }, adb, argvFor = seam)
        assertFailsWith<IOException> { shot.capture("dev1") }
        assertEquals(listOf(adb, "-s", "dev1", "exec-out", "screencap", "-p"), logical)
        assertEquals(
            listOf("cmd.exe", "/c",
                "\"\"C:\\Users\\me\\bin\\fake-adb.bat\" -s dev1 exec-out screencap -p\""),
            wrapped)
    }
}
