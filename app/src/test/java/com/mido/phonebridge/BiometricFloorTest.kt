package com.mido.phonebridge

import com.mido.phonebridge.core.BiometricFloor
import com.mido.phonebridge.core.Verb
import com.mido.phonebridge.core.Route
import com.mido.phonebridge.core.Resp
import com.mido.phonebridge.policy.GlobalMode
import com.mido.phonebridge.policy.Mode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Request my fingerprint regardless of gate settings" — the three mechanisms that make it true,
 * pinned separately because each can be removed without the others noticing.
 *
 * Mido, 2026-12-13, on `POST /ssh/add`. The requirement is easy to satisfy ONCE, by hand; the point
 * of these tests is that it stays satisfied when someone edits the gate for an unrelated reason.
 */
class BiometricFloorTest {

    private fun route(requiresBiometric: Boolean) = Route(
        method = "POST",
        path = "/test",
        describe = "test",
        verb = Verb.WRITE,
        requiresBiometric = requiresBiometric,
    ) { Resp(200, org.json.JSONObject().put("ok", true)) }

    // --- 1. A route's own demand cannot be lowered by a preference -------------------------------

    @Test
    fun `a requiresBiometric route asks for a finger even when the preference is off`() {
        // The expression the dispatcher uses. Pinned as a function so the `||` cannot quietly
        // become `&&`: with `&&`, this route would be approvable on a plain tap whenever
        // `fingerprintForModals` was off — which is exactly "regardless of gate settings" failing.
        assertTrue(BiometricFloor.requiredFor(route(requiresBiometric = true), Mode.DONT_DISTURB, false))
        assertTrue(BiometricFloor.requiredFor(route(requiresBiometric = true), Mode.PARANOID, false))
        assertFalse(BiometricFloor.requiredFor(route(requiresBiometric = false), Mode.PARANOID, false))
        assertTrue(BiometricFloor.requiredFor(route(requiresBiometric = false), Mode.PARANOID, true))
    }

    // --- 2. No exception tap can relax it afterwards ---------------------------------------------

    @Test
    fun `no exception is offered on a route that requires a finger`() {
        // An exception tap writes a DONT_DISTURB rule for this plugin × verb, so ONE tap here
        // would let every future card for the route be approved without a scan. Under WHITELIST —
        // the one global mode that offers exceptions at all — the offer must be absent.
        assertNull(
            ApprovalGate.exceptionOfferFor(
                globalMode = GlobalMode.WHITELIST,
                plugin = "ssh-add",
                verb = Verb.WRITE,
                resolvedMode = Mode.PARANOID,
                needsPassword = false,
                requiresBiometric = true,
            )
        )
        // And the ordinary route still gets one, so this test cannot pass by the feature being dead.
        assertNotNull(
            ApprovalGate.exceptionOfferFor(
                globalMode = GlobalMode.WHITELIST,
                plugin = "ssh-add",
                verb = Verb.WRITE,
                resolvedMode = Mode.PARANOID,
                needsPassword = false,
                requiresBiometric = false,
            )
        )
    }

    // --- 3. The route declares it, so the two above apply to it ----------------------------------

    @Test
    fun `the ssh add route carries the floor`() {
        val source = File("src/main/java/com/mido/phonebridge/plugins/ssh/SshAddPlugin.kt").readText()
        assertTrue(source.contains("requiresBiometric = true"))
    }

    @Test
    fun `the dispatcher honours the floor`() {
        // A source scan in the dispatcher, where the expression lives: `||` and the route's own
        // flag, not a mode test. Deleting the floor from the route is caught above; deleting it
        // from the dispatcher is caught here.
        val source = File("src/main/java/com/mido/phonebridge/BridgeService.kt").readText()
        assertEquals(
            "the dispatcher must take the answer from BiometricFloor, not rebuild it inline",
            true,
            source.contains("BiometricFloor.requiredFor("),
        )
    }
}
