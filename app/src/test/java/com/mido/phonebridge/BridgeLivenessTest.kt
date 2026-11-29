package com.mido.phonebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the phone's screen is allowed to claim about the bridge.
 *
 * **The defect this exists for.** On 2026-11-29 the phone showed the server green while
 * `100.66.66.102:8787` answered `Connection refused` from the tailnet and `tailscale status` showed
 * the device `active; direct` — a 300 ms round trip, so the host was there and the socket was not.
 * The old `isVerifiedAlive()` returned `true` when `lastProbeAtMs == 0L` ("no probe yet, trust the
 * bind") and was seeded `true` on a successful bind, so a service that bound and then lost its
 * address kept claiming health with zero successful connects.
 *
 * **The rule this encodes:** green requires a real connect, recently, and a rebind invalidates the
 * old evidence because the old address's success says nothing about the new one.
 *
 * Written BEFORE the fix: case 1 and the rebind case fail on the old predicate.
 */
class BridgeLivenessTest {

    private val interval = 60_000L

    /** The new state machine, as a pure function of the four facts the service already holds. */
    private fun state(
        serverUp: Boolean,
        lastProbeAtMs: Long?,
        lastProbeOk: Boolean,
        nowMs: Long,
        lastProbeAfterRebind: Boolean = true,
    ): Liveness.State = Liveness.of(
        serverUp = serverUp,
        lastProbeAtMs = lastProbeAtMs,
        lastProbeOk = lastProbeOk,
        nowMs = nowMs,
        intervalMs = interval,
        lastProbeAfterRebind = lastProbeAfterRebind,
    )

    @Test
    fun `bound but never probed is verifying, not serving`() {
        // The bug in one line: "we have not checked" is not "it works".
        assertEquals(Liveness.State.VERIFYING, state(serverUp = true, lastProbeAtMs = null, lastProbeOk = false, nowMs = 1_000L))
    }

    @Test
    fun `a recent successful probe is serving`() {
        assertEquals(
            Liveness.State.SERVING,
            state(serverUp = true, lastProbeAtMs = 60_000L, lastProbeOk = true, nowMs = 70_000L),
        )
    }

    @Test
    fun `a recent failed probe is not answering`() {
        assertEquals(
            Liveness.State.NOT_ANSWERING,
            state(serverUp = true, lastProbeAtMs = 60_000L, lastProbeOk = false, nowMs = 70_000L),
        )
    }

    @Test
    fun `evidence older than three intervals is not health`() {
        // A stale success means the watchdog stopped, not that the bridge still works.
        assertEquals(
            Liveness.State.NOT_ANSWERING,
            state(serverUp = true, lastProbeAtMs = 1_000L, lastProbeOk = true, nowMs = 1_000L + interval * 4),
        )
    }

    @Test
    fun `a rebind after a success returns to verifying`() {
        // The old address's success must not vouch for the new one — that is the exact case the
        // refused-8787-with-a-green-light was made of.
        assertEquals(
            Liveness.State.VERIFYING,
            state(
                serverUp = true,
                lastProbeAtMs = 60_000L,
                lastProbeOk = true,
                nowMs = 70_000L,
                lastProbeAfterRebind = false,
            ),
        )
    }

    @Test
    fun `but a probe from AFTER the rebind counts again`() {
        assertEquals(
            Liveness.State.SERVING,
            state(
                serverUp = true,
                lastProbeAtMs = 65_000L,
                lastProbeOk = true,
                nowMs = 70_000L,
                lastProbeAfterRebind = true,
            ),
        )
    }

    @Test
    fun `server down is never green`() {
        assertEquals(
            Liveness.State.NOT_ANSWERING,
            state(serverUp = false, lastProbeAtMs = 60_000L, lastProbeOk = true, nowMs = 70_000L),
        )
    }

    @Test
    fun `only SERVING is allowed to paint green`() {
        assertTrue(Liveness.State.SERVING.isGreen)
        for (s in listOf(Liveness.State.VERIFYING, Liveness.State.NOT_ANSWERING)) {
            assertFalse("$s must not paint green", s.isGreen)
        }
    }

    @Test
    fun `VERIFYING is not a failure and must not read as one`() {
        // A fresh start is not a fault. The wording differs so the human is not sent hunting.
        assertFalse(Liveness.State.VERIFYING.isGreen)
        assertTrue(Liveness.State.VERIFYING.isPending)
        assertFalse(Liveness.State.NOT_ANSWERING.isPending)
    }
}
