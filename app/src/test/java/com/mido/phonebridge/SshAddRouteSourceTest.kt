package com.mido.phonebridge

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `POST /ssh/add` must be able to RAISE a form and must not be able to create a connection.
 *
 * **The requirement is an absence, so the test is a source scan.** Mido, 2026-12-13: *"make sure it
 * can never be automatically added"*. The line that would break it is one convenience call —
 * `SecretVault.put` after the human approves, "because the form feels slow" — and no unit test can
 * see it, because the object under test is not the thing that drifts. Same technique as
 * `BridgeStopSitesTest` and `SecretAddRouteSourceTest`.
 */
class SshAddRouteSourceTest {

    private val route: String =
        File("src/main/java/com/mido/phonebridge/plugins/ssh/SshAddPlugin.kt").readText()

    private val activity: String =
        File("src/main/java/com/mido/phonebridge/SshActivity.kt").readText()

    /** Strip comments, so the scan cannot be satisfied by prose that mentions a write. */
    private fun code(text: String): String = text.lines()
        .map { it.substringBefore("//").let { l -> if (l.trimStart().startsWith("*")) "" else l } }
        .joinToString("\n")

    @Test
    fun `the route never creates a connection or a key`() {
        val body = code(route)
        for (write in listOf(
            "SecretVault.put(",
            "SecretVault.destroy(",
            "SecretVault.lock(",
            "SshKeygen.generate(",
            "SshConnection(",
        )) {
            assertFalse(
                "the add route must not call '$write': its only side effect is a consent card",
                body.contains(write),
            )
        }
    }

    @Test
    fun `the route demands a fingerprint, and says so on itself`() {
        // The requirement, pinned at its one declaration. If someone deletes this line the modal
        // falls back to a global preference and a plain tap — the exact thing Mido ruled out.
        assertTrue(
            "POST /ssh/add must set requiresBiometric = true",
            code(route).contains("requiresBiometric = true"),
        )
        assertTrue("the route must declare a PARANOID floor", code(route).contains("minMode = Mode.PARANOID"))
        assertFalse("the route must not be gate-exempt", code(route).contains("gateExempt = true"))
    }

    @Test
    fun `the handover carries no key and no pin`() {
        // The prefill is where a credential COULD sneak in, so the scan covers the Intent rather
        // than trusting the request type alone.
        val body = code(route)
        for (bad in listOf("EXTRA_PRIVATE_KEY", "EXTRA_KEY", "EXTRA_FINGERPRINT", "putExtra(\"key\"")) {
            assertFalse("the prefill must never carry '$bad'", body.contains(bad))
        }
    }

    @Test
    fun `the Activity side defines no key or pin prefill extra`() {
        val body = code(activity)
        for (bad in listOf("EXTRA_PRIVATE_KEY", "prefill_key", "EXTRA_FINGERPRINT", "prefill_fingerprint")) {
            assertFalse("SshActivity must not define '$bad'", body.contains(bad))
        }
    }
}
