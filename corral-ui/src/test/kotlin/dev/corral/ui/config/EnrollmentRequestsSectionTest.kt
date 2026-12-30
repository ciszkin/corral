package dev.corral.ui.config

import dev.corral.ui.data.EnrollmentInfo
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Headless pins for the pending-enrollment cards: pure card text helpers carry the socket IP,
 * the self-reported/unverified hostname, requested role, age/expiry and note; source pins pin the
 * card wiring (monitor-default picker, Approve/Reject intents) and placement in [MachinesSection].
 */
class EnrollmentRequestsSectionTest {
    private val card = EnrollmentInfo(
        requestId = "0123456789abcdef0123456789abcdef",
        name = "laptop",
        hostname = "desk-pc",
        role = "rule",
        note = "ops bench",
        sourceIp = "100.64.0.9",
        ageSeconds = 42,
        pendingExpiresAt = "2026-12-30T16:10:00Z",
    )

    private fun source(path: String) = Path.of("src/main/kotlin/dev/corral/ui/$path").toFile().readText()

    @Test fun cardIdentityShowsSocketIpAndSelfReportedUnverifiedHostname() {
        val text = enrollmentIdentityText(card)
        assertTrue(text.contains("100.64.0.9"), text)
        assertTrue(text.contains("desk-pc"), text)
        assertTrue(text.contains("self-reported, unverified"), text)
        assertTrue(text.indexOf("100.64.0.9") < text.indexOf("desk-pc"), text)
        assertTrue(text.indexOf("desk-pc") < text.indexOf("self-reported, unverified"), text)
    }

    @Test fun cardShowsRequestedRoleNotApprovedRole() {
        assertEquals("requested role: rule", enrollmentRequestedRoleText(card))
        assertEquals("requested role: monitor", enrollmentRequestedRoleText(card.copy(role = "monitor")))
    }

    @Test fun cardShowsAgeAndExpiryAndNote() {
        val timing = enrollmentAgeExpiryText(card)
        assertTrue(timing.contains("42"), timing)
        assertTrue(timing.contains("2026-12-30T16:10:00Z"), timing)

        val file = source("config/EnrollmentRequestsSection.kt")
        assertTrue(file.contains("item.note"), "the card must render the request note")
    }

    @Test fun pickerInitialRoleIsMonitorEvenWhenRuleWasRequested() {
        assertEquals("monitor", initialEnrollmentRole())
        assertFalse(card.role == initialEnrollmentRole(), "requested rule must not preselect rule approval")

        val file = source("config/EnrollmentRequestsSection.kt")
        assertTrue(
            file.contains("remember(item.requestId) { mutableStateOf(initialEnrollmentRole()) }"),
            "each card's picker state must be remembered per requestId and start at initialEnrollmentRole()",
        )
        assertFalse(file.contains("mutableStateOf(item.role)"), "picker must never initialize from requested role")
    }

    @Test fun cardsWireRolePickerApproveRejectAndError() {
        val file = source("config/EnrollmentRequestsSection.kt")
        assertTrue(file.contains("RolePicker(role)"), "the card uses the shared RolePicker")
        val approve = file.indexOf("ConfigIntent.ApproveEnrollment(item.requestId, role)")
        assertTrue(approve >= 0, "Approve must send the picker's selected role, not the requested one")
        assertTrue(file.contains("ConfigIntent.RejectEnrollment(item.requestId)"), "Reject intent wiring")
        assertTrue(file.contains("state.enrollmentError"), "enrollmentError must stay visible near the cards")
        assertTrue(file.contains("self-reported, unverified") || file.contains("enrollmentIdentityText("))
    }

    @Test fun machinesSectionPlacesCardsAboveRowsSharesRolePickerAndCountsPending() {
        val file = source("config/MachinesSection.kt")
        assertTrue(file.contains("fun RolePicker("), "RolePicker must be reusable")
        assertFalse(file.contains("private fun RolePicker("), "RolePicker must no longer be private")

        val sectionStart = file.indexOf("fun MachinesSection(")
        assertTrue(sectionStart >= 0)
        val collapsedGate = file.indexOf("if (!expanded) return", sectionStart)
        val cardsCall = file.indexOf("EnrollmentRequestsSection(", sectionStart)
        val firstRow = file.indexOf("MachineRow(", sectionStart)
        assertTrue(cardsCall > collapsedGate && collapsedGate > sectionStart,
            "cards render in the expanded content")
        assertTrue(cardsCall in 0 until firstRow,
            "cards render above the machine rows: $cardsCall vs $firstRow")

        val pill = file.substring(file.indexOf("CorralPill("), file.indexOf("if (!expanded) return"))
        assertTrue(pill.contains("state.enrollmentRequests.size") && pill.contains("pending"),
            "the Machines pill includes the pending count: $pill")
    }
}
