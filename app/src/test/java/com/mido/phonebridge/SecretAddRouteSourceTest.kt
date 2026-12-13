package com.mido.phonebridge

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `POST /secrets/add` must be able to RAISE a form and not be able to STORE anything.
 *
 * **Why a source scan and not a call.** The property is an absence, and the code that would break it
 * is one line: someone adds a "convenience" `SecretVault.put` after the human approves, because the
 * form feels slow. That line would silently turn a consent prompt into an automatic write — exactly
 * what Mido, 2026-12-09, ruled out: *"never automatically or silently change config"*. No unit test
 * can see it, because the object under test is not the thing that drifts.
 *
 * The same technique as `BridgeStopSitesTest` and `CredentialScreenShapeTest`, for the same reason:
 * a rule that lives only in a comment gets deleted with the comment.
 */
class SecretAddRouteSourceTest {

    private val route: String =
        File("src/main/java/com/mido/phonebridge/plugins/secrets/SecretAddPlugin.kt").readText()

    private val activity: String =
        File("src/main/java/com/mido/phonebridge/SecretsActivity.kt").readText()

    /** Strip comments, so the scan cannot be satisfied by prose mentioning a write. */
    private fun code(text: String): String = text.lines()
        .map { it.substringBefore("//").let { l -> if (l.trimStart().startsWith("*")) "" else l } }
        .joinToString("\n")

    @Test
    fun `the route never writes a secret`() {
        val body = code(route)
        for (write in listOf(
            "SecretVault.put(",
            "SecretVault.destroy(",
            "SecretVault.lock(",
            "SecretVault.initialize(",
            "SecretVault.unlock(",
            "registerSecretPlugin(",
        )) {
            assertFalse(
                "the add route must not call '$write': its only side effect is a consent card",
                body.contains(write),
            )
        }
    }

    @Test
    fun `the route carries no value extra`() {
        // The handover to the Activity is where a value COULD sneak in, which is why the scan covers
        // the intent rather than trusting the request type alone.
        val body = code(route)
        for (bad in listOf("EXTRA_VALUE", "putExtra(\"value\"", "putExtra(\"secret\"")) {
            assertFalse("the prefill must never carry a value ('$bad')", body.contains(bad))
        }
    }

    @Test
    fun `the prefill contract has no value field`() {
        // The Activity side: a `value` extra here would undo the whole property in one line.
        val body = code(activity)
        assertFalse(
            "SecretsActivity must not define or read a value prefill extra",
            body.contains("EXTRA_VALUE") || body.contains("prefill_value"),
        )
    }

    @Test
    fun `the route is gated, and its gate is not weakened`() {
        // Mido, 2026-12-09: "A" — the gate stays, because the route's power is a human interrupt.
        assertTrue("the route must declare a gate mode", route.contains("minMode = Mode.PARANOID"))
        assertFalse("the route must not declare itself gate-exempt", route.contains("gateExempt = true"))
    }

    @Test
    fun `the route records the verdict for each refusal, not just a status`() {
        // A route that answers "no" without a reason is the dead tap in HTTP form. Every refusal path
        // in `decide` carries a `detail`, and this asserts the route forwards it.
        assertTrue(route.contains("throw PluginError(d.code, d.detail)"))
    }
}
