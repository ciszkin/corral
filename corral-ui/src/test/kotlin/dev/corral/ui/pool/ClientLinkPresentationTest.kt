package dev.corral.ui.pool

import dev.corral.ui.data.ClientLinkCopy
import dev.corral.ui.data.ClientLinkKey
import dev.corral.ui.data.ClientLinkLine
import dev.corral.ui.data.ClientLinkSnapshot
import dev.corral.ui.data.ClientLinkStatus
import dev.corral.ui.data.clientLinkFailed
import dev.corral.ui.icons.Icons
import dev.corral.ui.resources.Res
import dev.corral.ui.resources.doctor_status_fail
import dev.corral.ui.resources.doctor_status_info
import dev.corral.ui.resources.doctor_status_ok
import dev.corral.ui.resources.doctor_status_skipped
import dev.corral.ui.resources.doctor_status_warn
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The headless half of the Doctor rendering: every fact has a label, a word and an icon shape. */
class ClientLinkPresentationTest {

    @Test fun everyFactKeyAndAuthoredCopyHasABundleString() {
        val labels = ClientLinkKey.entries.map { clientLinkLabelRes(it) }
        assertEquals(ClientLinkKey.entries.size, labels.toSet().size, "each fact needs its own label")
        val copies = ClientLinkCopy.entries.map { clientLinkCopyRes(it) }
        assertEquals(ClientLinkCopy.entries.size, copies.toSet().size, "each authored line needs its own copy")
    }

    @Test fun statusVocabularyKeepsWordsAndShapesDistinct() {
        assertEquals(Res.string.doctor_status_ok, clientLinkStatusRes(ClientLinkStatus.OK))
        assertEquals(Res.string.doctor_status_fail, clientLinkStatusRes(ClientLinkStatus.FAIL))
        assertEquals(Res.string.doctor_status_warn, clientLinkStatusRes(ClientLinkStatus.WARN))
        assertEquals(Res.string.doctor_status_skipped, clientLinkStatusRes(ClientLinkStatus.SKIP))
        assertEquals(Res.string.doctor_status_info, clientLinkStatusRes(ClientLinkStatus.INFO))

        assertEquals(Icons.CheckCircle, clientLinkStatusIcon(ClientLinkStatus.OK))
        assertEquals(Icons.AlertTriangle, clientLinkStatusIcon(ClientLinkStatus.FAIL))
        assertEquals(Icons.AlertTriangle, clientLinkStatusIcon(ClientLinkStatus.WARN))
        assertEquals(Icons.MinusCircle, clientLinkStatusIcon(ClientLinkStatus.SKIP))
        assertEquals(Icons.Info, clientLinkStatusIcon(ClientLinkStatus.INFO))
    }

    /**
     * F2: client-link rows and daemon LayerRows share ONE status→(icon, tint, word) table. FAIL is
     * the household AlertTriangle + doctor_status_fail vocabulary; ok/skipped/warn are unchanged.
     */
    @Test fun clientLinkAndDaemonLayerRowsShareTheSameStatusMapping() {
        val fail = doctorStatusMapping("fail")
        assertNotNull(fail)
        assertEquals(Icons.AlertTriangle, fail.icon)
        assertEquals(Res.string.doctor_status_fail, fail.word)
        assertEquals(DoctorTone.ERROR, fail.tone)
        assertEquals(fail, doctorStatusMapping(clientLinkStatusKey(ClientLinkStatus.FAIL)))
        assertEquals(fail.icon, clientLinkStatusIcon(ClientLinkStatus.FAIL))
        assertEquals(fail.word, clientLinkStatusRes(ClientLinkStatus.FAIL))

        val cases = listOf(
            Triple("ok", ClientLinkStatus.OK, DoctorTone.POSITIVE),
            Triple("skipped", ClientLinkStatus.SKIP, DoctorTone.MUTED),
            Triple("warn", ClientLinkStatus.WARN, DoctorTone.WARNING),
        )
        cases.forEach { (daemonName, clientStatus, tone) ->
            val daemon = doctorStatusMapping(daemonName)
            val client = doctorStatusMapping(clientLinkStatusKey(clientStatus))
            assertNotNull(daemon, "missing daemon mapping for $daemonName")
            assertEquals(daemon, client, "client and daemon rows must share $daemonName")
            assertEquals(tone, daemon.tone)
            assertEquals(daemon.icon, clientLinkStatusIcon(clientStatus))
            assertEquals(daemon.word, clientLinkStatusRes(clientStatus))
        }
        assertEquals(Icons.CheckCircle, doctorStatusMapping("ok")?.icon)
        assertEquals(Res.string.doctor_status_ok, doctorStatusMapping("ok")?.word)
        assertEquals(Icons.MinusCircle, doctorStatusMapping("skipped")?.icon)
        assertEquals(Res.string.doctor_status_skipped, doctorStatusMapping("skipped")?.word)
        assertEquals(Icons.AlertTriangle, doctorStatusMapping("warn")?.icon)
        assertEquals(Res.string.doctor_status_warn, doctorStatusMapping("warn")?.word)
    }

    @Test fun clientLinkFailedIsTrueOnlyForAFail() {
        fun snapshot(status: ClientLinkStatus) =
            ClientLinkSnapshot(true, listOf(ClientLinkLine(ClientLinkKey.DAEMON, status)))

        assertTrue(clientLinkFailed(snapshot(ClientLinkStatus.FAIL)))
        assertFalse(clientLinkFailed(snapshot(ClientLinkStatus.WARN)))
        assertFalse(clientLinkFailed(snapshot(ClientLinkStatus.OK)))
        assertFalse(clientLinkFailed(null))
    }

    @Test fun theSectionPutsClientRowsBeforeTheDaemonLayersAndDimsOnlyTheDaemonSide() {
        val source = Path.of("src/main/kotlin/dev/corral/ui/pool/DoctorSection.kt").toFile().readText()
        val clientCaption = source.indexOf("DoctorCaption(Icons.Monitor")
        val daemonCaption = source.indexOf("DoctorCaption(Icons.Server")
        val daemonLayers = source.indexOf("doctor.layers.forEachIndexed")
        val daemonAlpha = source.indexOf("Modifier.alpha(if (stale) 0.6f else 1f)")

        assertTrue(clientCaption >= 0, "the client-link caption is gone")
        assertTrue(daemonCaption > clientCaption, "the daemon caption must follow the client rows")
        assertTrue(daemonLayers > daemonCaption, "the shipped daemon layers follow the caption")
        assertTrue(daemonAlpha > clientCaption, "the stale dim must wrap only the daemon side")
        assertTrue(
            source.indexOf("clientLink.lines.forEach") < daemonCaption,
            "client rows are prepended, never interleaved with daemon rows",
        )
    }

    @Test fun theRailBadgeAlsoReadsClientLinkFailures() {
        val source = Path.of("src/main/kotlin/dev/corral/ui/app/AppScreen.kt").toFile().readText()
        assertTrue(source.contains("clientLinkFailed(poolState.clientLink)"))
    }
}
