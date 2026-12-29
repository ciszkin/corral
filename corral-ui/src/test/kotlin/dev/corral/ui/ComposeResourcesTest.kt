package dev.corral.ui

import dev.corral.ui.app.RoleSource
import dev.corral.ui.app.roleSourceText
import dev.corral.ui.resources.JetBrainsMono_Regular
import dev.corral.ui.resources.Res
import dev.corral.ui.resources.app_name
import dev.corral.ui.resources.queue_waited
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.w3c.dom.Element

class ComposeResourcesTest {
    private val enStrings = Path.of("src/main/composeResources/values/strings.xml")
    private val beStrings = Path.of("src/main/composeResources/values-be/strings.xml")

    @Test fun resourceAccessorsAndFontAreGenerated() {
        assertNotNull(Res.string.app_name)
        assertNotNull(Res.string.queue_waited)
        assertNotNull(Res.font.JetBrainsMono_Regular)
    }

    // Compose's getString() resolves through an AWT/Skiko environment (needs a display),
    // so these assert the resource XML directly — the suite stays headless/offline.
    @Test fun screenshotsDeniedStringHasNoLiteralEscape() {
        val text = stringValue(enStrings, "banner_screenshots_denied")
        assertFalse(text.contains('\\'), "apostrophe must not be backslash-escaped: $text")
        assertTrue(text.contains("CORRAL_SCREENSHOT_OBSERVERS"), text)
    }

    @Test fun belarusianRailLabelIsTranslated() {
        assertEquals("Devices", stringValue(enStrings, "rail_devices"))
        assertEquals("Прылады", stringValue(beStrings, "rail_devices"))
    }

    @Test fun belarusianHasEveryEnglishKey() {
        assertEquals(stringKeys(enStrings), stringKeys(beStrings))
    }

    @Test fun versionStringsExistInBothLanguages() {
        listOf("settings_version", "settings_version_unknown", "settings_version_mismatch").forEach { name ->
            assertTrue(stringValue(enStrings, name).isNotBlank(), "en missing or blank: $name")
            assertTrue(stringValue(beStrings, name).isNotBlank(), "be missing or blank: $name")
        }
    }

    @Test fun updateSwitchStringsExistInBothLanguages() {
        listOf("settings_update_check_desc", "settings_switch_on", "settings_switch_off").forEach { name ->
            assertTrue(stringValue(enStrings, name).isNotBlank(), "en missing or blank: $name")
            assertTrue(stringValue(beStrings, name).isNotBlank(), "be missing or blank: $name")
        }
    }

    @Test fun updateStringsExistInBothLanguages() {
        val names = listOf(
            "update_section", "update_source", "update_source_desc",
            "update_current", "update_latest", "update_check_now", "update_install",
            "update_state_current", "update_state_available", "update_state_disabled",
            "update_state_not_checked", "update_state_unreachable", "update_state_http",
            "update_state_unparseable", "update_state_cause_unknown", "update_state_unknown",
            "update_check_failed", "update_installing", "update_installed", "update_install_failed",
            "update_confirm_title", "update_confirm_body", "update_pill",
        )
        names.forEach { name ->
            assertTrue(stringValue(enStrings, name).isNotBlank(), "en missing or blank: $name")
            assertTrue(stringValue(beStrings, name).isNotBlank(), "be missing or blank: $name")
        }
    }

    /**
     * I7 in the console (S4's D9): the DEMO banner, the status-bar pill, the disabled update row and
     * the disabled live view all read from the resource bundles, so the label exists in **both**
     * languages — BE is still a draft pending owner review, and a missing key would fail the
     * "every English key" row below anyway. This row pins the English words a docs pass will quote.
     */
    @Test fun demoLabelsExistInBothLanguagesAndSayWhatTheyAre() {
        listOf("demo_banner", "demo_status_pill", "demo_update_disabled", "demo_live_disabled", "doctor_layer_demo")
            .forEach { name ->
                assertTrue(stringValue(enStrings, name).isNotBlank(), "en missing or blank: $name")
                assertTrue(stringValue(beStrings, name).isNotBlank(), "be missing or blank: $name")
            }
        assertEquals("DEMO", stringValue(enStrings, "demo_status_pill"))
        assertTrue(stringValue(enStrings, "demo_banner").contains("simulated"), stringValue(enStrings, "demo_banner"))
        assertEquals("disabled in demo", stringValue(enStrings, "demo_update_disabled"))
        assertTrue(stringValue(enStrings, "demo_live_disabled").contains("scrcpy"),
            stringValue(enStrings, "demo_live_disabled"))
    }

    @Test fun pluralQuantitiesMatchTheLanguage() {        val en = pluralQuantities(enStrings)
        val be = pluralQuantities(beStrings)
        assertTrue(en.isNotEmpty(), "expected plurals in the English table")
        assertEquals(en.keys, be.keys, "plural names must match across languages")
        en.forEach { (name, quantities) -> assertEquals(setOf("one", "other"), quantities, "en plural $name") }
        be.forEach { (name, quantities) ->
            assertEquals(setOf("one", "few", "many", "other"), quantities, "be plural $name")
        }
    }

    /**
     * Row 104's identity copy: the role and its limitation live in the resource bundles, so the
     * exact phrase and the source labels exist in both languages. The English labels are also
     * mirrored by the pure helpers the banner builder uses, and this row keeps them from drifting.
     */
    @Test fun roleLabelsExistInBothLanguagesAndSayWhatTheyAre() {
        listOf(
            "role_monitor_banner", "role_monitor_banner_enforced", "role_source_daemon", "role_source_env", "role_source_default",
            "role_pill_host", "role_pill_monitor", "role_daemon_refused", "settings_readonly_monitor",
        ).forEach { name ->
            assertTrue(stringValue(enStrings, name).isNotBlank(), "en missing or blank: $name")
            assertTrue(stringValue(beStrings, name).isNotBlank(), "be missing or blank: $name")
        }
        assertTrue(
            stringValue(enStrings, "role_monitor_banner").contains("read-only by convention, not enforced"),
            stringValue(enStrings, "role_monitor_banner"),
        )
        assertTrue(
            stringValue(enStrings, "role_monitor_banner_enforced").contains("enforced by the daemon"),
            stringValue(enStrings, "role_monitor_banner_enforced"),
        )
        assertTrue(
            stringValue(beStrings, "role_monitor_banner_enforced").contains("enforced by the daemon"),
            stringValue(beStrings, "role_monitor_banner_enforced"),
        )
        assertTrue(stringValue(enStrings, "role_source_default").contains("no daemon capability"))
        assertEquals(stringValue(enStrings, "role_source_default"), roleSourceText(RoleSource.DEFAULT_NO_CAPABILITY))
        assertEquals(stringValue(enStrings, "role_source_daemon"), roleSourceText(RoleSource.DAEMON_CAPABILITY))
        assertEquals(stringValue(enStrings, "role_source_env"), roleSourceText(RoleSource.ENV_OVERRIDE))
        assertTrue(stringValue(enStrings, "role_pill_monitor").startsWith("MONITOR"))
        assertTrue(stringValue(enStrings, "role_pill_host").startsWith("HOST"))
    }

    @Test fun everySourceHasALabelInBothBundles() {        val labels = mapOf(
            "link_source_arg" to "--url",
            "link_source_env" to "CORRAL_URL",
            "link_source_record" to "record",
            "link_source_prefs" to "ui.conf",
            "link_source_default" to "default",
        )
        labels.forEach { (name, expected) ->
            assertEquals(expected, stringValue(enStrings, name))
            assertTrue(stringValue(beStrings, name).isNotBlank(), "be missing or blank: $name")
        }
    }

    /**
     * Row 106's client-link facts: every key the Doctor rows can show exists in both bundles. The
     * row labels, authored copy and Next-step sentences all resolve through `client_link_*`.
     */
    @Test fun clientLinkStringsExistInBothLanguages() {
        listOf(
            "client_link_group_this_machine", "client_link_group_daemon",
            "client_link_label_record", "client_link_label_socket_source", "client_link_label_socket_reach",
            "client_link_label_adb_version", "client_link_label_version", "client_link_label_daemon",
            "client_link_label_link", "client_link_label_hint", "client_link_label_note",
            "client_link_record_parsed", "client_link_record_unparsed",
            "client_link_daemon_reachable", "client_link_daemon_reachable_no_version",
            "client_link_daemon_host_guard", "client_link_daemon_timeout", "client_link_daemon_unreachable",
            "client_link_unavailable",
            "client_link_hint_socket_reach", "client_link_hint_no_socket", "client_link_hint_record",
            "client_link_hint_host_guard", "client_link_hint_unreachable", "client_link_hint_unavailable",
            "client_link_recheck_running", "rail_needs_attention",
            "client_link_daemon_screenshot_policy",
        ).forEach { name ->
            assertTrue(stringValue(enStrings, name).isNotBlank(), "en missing or blank: $name")
            assertTrue(stringValue(beStrings, name).isNotBlank(), "be missing or blank: $name")
        }
        val policy = stringValue(enStrings, "client_link_daemon_screenshot_policy")
        assertTrue(policy.contains("CORRAL_MONITOR_SCREENSHOTS"), policy)
        assertTrue(policy.contains("CORRAL_SCREENSHOT_OBSERVERS"), policy)
        assertFalse(policy.contains("did not answer"), "a policy 403 is not an unanswered daemon: $policy")
        assertFalse(policy.contains("enforced by the daemon"), "a denial banner never claims enforcement: $policy")
        val refused = stringValue(enStrings, "role_daemon_refused")
        assertTrue(refused.contains("The daemon refused a mutating request"), refused)
        assertFalse(refused.contains("enforced by the daemon"), refused)
        assertTrue(
            stringValue(enStrings, "client_link_daemon_host_guard").contains("403"),
            stringValue(enStrings, "client_link_daemon_host_guard"),
        )
        assertFalse(
            stringValue(enStrings, "client_link_daemon_timeout").contains("1 s") ||
                stringValue(enStrings, "client_link_daemon_timeout").contains("1000"),
            "the working timeout is not a promise; do not print its literal value",
        )
    }

    private fun stringKeys(path: Path): Set<String> =
        elements(path, "string").map { it.attributes.getNamedItem("name").nodeValue }.toSet()

    private fun stringValue(path: Path, name: String): String =
        elements(path, "string").first { it.attributes.getNamedItem("name").nodeValue == name }.textContent

    private fun pluralQuantities(path: Path): Map<String, Set<String>> =
        elements(path, "plurals").associate { node ->
            val name = node.attributes.getNamedItem("name").nodeValue
            val items = node.getElementsByTagName("item")
            name to (0 until items.length)
                .map { items.item(it).attributes.getNamedItem("quantity").nodeValue }.toSet()
        }

    private fun elements(path: Path, tag: String): List<Element> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(path.toFile())
        val nodes = doc.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
