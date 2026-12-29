package dev.corral.ui.data

import dev.corral.Device
import dev.corral.QueueEntry
import dev.corral.StatusResponse
import dev.corral.ui.AvdStatus
import dev.corral.ui.Capabilities
import dev.corral.ui.CorralApi
import dev.corral.ui.CorralClient
import dev.corral.ui.corralClientConfig
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionProbeTest {

    private class StatusApi(
        private val status: suspend () -> StatusResponse = {
            StatusResponse(emptyList(), "/fake/adb", version = "9.9.9")
        },
    ) : CorralApi {
        override suspend fun status(): StatusResponse = status.invoke()
        override suspend fun devices(): List<Device> = error("unused")
        override suspend fun queue(): List<QueueEntry> = error("unused")
        override suspend fun screenshot(serial: String): ByteArray = error("unused")
        override suspend fun forceFree(serial: String) = error("unused")
        override suspend fun config(): ConfigResponse = error("unused")
        override suspend fun putConfig(
            settings: Map<String, String>,
            rules: ConfigRules?,
        ): Result<PutConfigResponse> = error("unused")
        override suspend fun doctor(): DoctorResponse = error("unused")
        override suspend fun emulators(): List<AvdStatus> = error("unused")
        override suspend fun emulatorStart(avd: String) = error("unused")
        override suspend fun emulatorStop(avd: String, force: Boolean) = error("unused")
        override fun events(): Flow<String> = error("unused")
        override fun capabilities(): Capabilities = Capabilities(true)
    }

    @Test fun parsesIpv4AndBracketedIpv6Sockets() {
        assertEquals("corral-lab" to 5037, parseSocketTarget("tcp:corral-lab:5037"))
        assertEquals("::1" to 15037, parseSocketTarget("tcp:[::1]:15037"))
        assertEquals("corral-lab" to 5037, parseSocketTarget("  tcp:corral-lab:5037  "))
    }

    @Test fun rejectsNonTcpSchemelessAndMalformedSockets() {
        listOf(
            "tcp://corral-lab:5037",
            "corral-lab:5037",
            "",
            "tcp:corral-lab",
            "tcp::5037",
            "tcp:corral-lab:0",
            "tcp:corral-lab:70000",
            "tcp:corral-lab:notaport",
            "tcp:[::1:15037",
        ).forEach { assertNull(parseSocketTarget(it), "should reject: $it") }
    }

    @Test fun socketFailuresNameTheSocketNotTheDaemon() = runTest {
        listOf("tcp://host:5037", "host:5037", "").forEach { socket ->
            val outcome = probeSocket(socket) { _, _, _ -> true }
            val failed = assertIs<ProbeOutcome.SocketFailed>(outcome)
            assertTrue(failed.reason.contains("invalid adb socket"), failed.reason)
            assertTrue(failed.reason.contains("tcp:<host>:<port>"), failed.reason)
        }
    }

    @Test fun reachableDaemonAndDeadSocketAreBothReported() = runTest {
        val daemon = probeDaemon(StatusApi())
        val socket = probeSocket("tcp:corral-lab:5037") { _, _, _ -> false }
        val state = ProbeState(daemon = daemon, socket = socket)

        assertIs<ProbeOutcome.DaemonOk>(state.daemon)
        assertEquals("9.9.9", (state.daemon as ProbeOutcome.DaemonOk).version)
        assertIs<ProbeOutcome.SocketFailed>(state.socket)
        assertEquals("tcp:corral-lab:5037", (state.socket as ProbeOutcome.SocketFailed).target)
    }

    @Test fun daemonFailureAndSocketFailureHaveDistinctTypesAndText() = runTest {
        val daemon = probeDaemon(StatusApi { error("connection refused") })
        val socket = probeSocket("tcp:corral-lab:5037") { _, _, _ -> false }

        val daemonFailed = assertIs<ProbeOutcome.DaemonFailed>(daemon)
        val socketFailed = assertIs<ProbeOutcome.SocketFailed>(socket)
        assertTrue(daemonFailed.reason.isNotBlank())
        assertTrue(socketFailed.reason.isNotBlank())
        assertNotEquals(daemonFailed.reason, socketFailed.reason)
    }

    @Test fun a403MapsToTheHostGuardReason() = testApplication {
        application {
            routing {
                get("/api/status") { call.respond(HttpStatusCode.Forbidden) }
            }
        }
        val client = CorralClient("", "probe-owner", createClient { corralClientConfig() })

        val outcome = probeDaemon(client)

        val failed = assertIs<ProbeOutcome.DaemonFailed>(outcome)
        assertEquals("HTTP 403 — the daemon refused the request", failed.reason)
        assertFalse(failed.hostGuard, "an empty body is not the Host-guard sentence")
        assertFalse(failed.screenshotPolicy, "an empty body is not a screenshot-policy denial")
    }

    @Test fun onlyTheExactHostGuardBodyIsClassifiedAsTheGuard() = testApplication {
        application {
            routing {
                get("/api/status") { call.respondText("corral: local only", status = HttpStatusCode.Forbidden) }
            }
        }
        val client = CorralClient("", "probe-owner", createClient { corralClientConfig() })

        val failed = assertIs<ProbeOutcome.DaemonFailed>(probeDaemon(client))

        assertTrue(failed.hostGuard)
        assertTrue(failed.reason.contains("403"), failed.reason)
    }

    @Test fun another403IsNotMislabelledAsTheHostGuard() = testApplication {
        application {
            routing {
                get("/api/status") { call.respondText("screenshots denied", status = HttpStatusCode.Forbidden) }
            }
        }
        val client = CorralClient("", "probe-owner", createClient { corralClientConfig() })

        val failed = assertIs<ProbeOutcome.DaemonFailed>(probeDaemon(client))

        assertFalse(failed.hostGuard)
        assertTrue(failed.screenshotPolicy, "a screenshot-policy 403 is classified as policy, not host guard")
    }

    @Test fun screenshotPolicy403BodyIsClassifiedAsPolicyNotHostGuard() = testApplication {
        application {
            routing {
                get("/api/status") {
                    call.respondText(
                        "corral: monitor cannot screenshot:read dev1 — add it to CORRAL_MONITOR_SCREENSHOTS",
                        status = HttpStatusCode.Forbidden,
                    )
                }
            }
        }
        val client = CorralClient("", "probe-owner", createClient { corralClientConfig() })

        val failed = assertIs<ProbeOutcome.DaemonFailed>(probeDaemon(client))

        assertFalse(failed.hostGuard)
        assertTrue(failed.screenshotPolicy)
    }

    @Test fun monitorTokenProbeToARuleOnlySurfaceSurfaces403Not401() = testApplication {
        var probeAuthorization: String? = null
        application {
            routing {
                get("/api/status") {
                    probeAuthorization = call.request.headers[HttpHeaders.Authorization]
                    when (probeAuthorization) {
                        "Bearer monitor-token" -> call.respondText(
                            "corral: monitor cannot pool:read", status = HttpStatusCode.Forbidden)
                        else -> call.respondText(
                            "corral: access token required", status = HttpStatusCode.Unauthorized)
                    }
                }
            }
        }
        val client = CorralClient("", "probe-owner", createClient { corralClientConfig("monitor-token") })

        val failed = assertIs<ProbeOutcome.DaemonFailed>(probeDaemon(client))

        assertEquals("Bearer monitor-token", probeAuthorization, "the probe request carries the monitor bearer")
        assertEquals("HTTP 403 — the daemon refused the request", failed.reason)
        assertFalse(failed.reason.contains("401"), "a monitor token on a rule-only surface is 403, not 401: ${failed.reason}")
    }

    @Test fun daemonProbeIsBounded() = runTest {
        val slow = StatusApi {
            delay(5_000)
            StatusResponse(emptyList(), "/fake/adb")
        }
        val started = testScheduler.currentTime

        val outcome = probeDaemon(slow, timeoutMs = 50L)

        assertIs<ProbeOutcome.DaemonFailed>(outcome)
        assertTrue((outcome as ProbeOutcome.DaemonFailed).reason.contains("50 ms"), outcome.reason)
        assertTrue(outcome.timeout, "a bounded wait that expired is its own fact")
        assertEquals(50L, testScheduler.currentTime - started, "the probe must not wait past its timeout")
    }

    @Test fun socketConnectSuccessAndFailureAreDistinct() = runTest {
        assertIs<ProbeOutcome.SocketOk>(probeSocket("tcp:h:5037") { _, _, _ -> true })
        assertIs<ProbeOutcome.SocketFailed>(probeSocket("tcp:h:5037") { _, _, _ -> false })
    }
}
