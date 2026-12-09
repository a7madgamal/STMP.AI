package com.mido.phonebridge

import com.mido.phonebridge.ui.ServerStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The precedence guard for [ServerStatus].
 *
 * This exists because the bug it covers was invisible by construction: the render order put
 * `!serverUp` before `lastError`, and `BridgeService` stops itself on a refused bind — so the
 * exact situation that produces an error also produces `serverUp=false`, and the reason was
 * never reached. The user saw "Tap START SERVER to begin" after every failed tap and reported
 * *"i click start server nothing happens"*. Mido, 2026-10-20: *"on server fail user should see
 * clear error"*.
 *
 * **The fail-a-start case is first on purpose.** It is the one branch that was broken, and a
 * test ordered by importance is read in the order the bugs matter.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ServerStatusTest {

    @Test
    fun `a stopped server carrying an error is FAILED, not STOPPED`() {
        // The regression, stated as an input: the service bound nothing (so serverUp is
        // false) and left the reason behind. Both true at once is NORMAL, not an edge case.
        val state = ServerStatus.state(
            serverUp = false,
            alive = false,
            listenerOk = true,
            notifOk = true,
            lastError = "No Tailscale address on this phone.",
        )
        assertEquals(ServerStatus.State.FAILED, state)
    }

    @Test
    fun `FAILED beats STOPPED even when the listener and permission are healthy`() {
        // A refused bind says nothing about the other two, so they must not mask the failure.
        assertEquals(
            ServerStatus.State.FAILED,
            ServerStatus.state(
                serverUp = false, alive = false, listenerOk = true, notifOk = true,
                lastError = "Could not bind port 8787: bind failed",
            ),
        )
        assertEquals(
            ServerStatus.State.FAILED,
            ServerStatus.state(
                serverUp = false, alive = false, listenerOk = false, notifOk = false,
                lastError = "Could not bind port 8787: bind failed",
            ),
        )
    }

    @Test
    fun `a quiet stopped server is STOPPED and offers the tap`() {
        val state = ServerStatus.state(
            serverUp = false, alive = false, listenerOk = true, notifOk = true, lastError = "",
        )
        assertEquals(ServerStatus.State.STOPPED, state)
        // The control is a switch now, not a button — there is no "START SERVER" to tap.
        assertEquals("Switch the server on to begin", ServerStatus.detail(state, "", "", 8787))
    }

    @Test
    fun `a running server is never FAILED, even with a stale error string`() {
        // A successful bind clears lastError, so this pairing should not occur. If it ever
        // does, "running" is the fact a human needs most — a failure state here would make a
        // serving bridge look dead.
        assertEquals(
            ServerStatus.State.RUNNING_HEALTHY,
            ServerStatus.state(
                serverUp = true, alive = true, listenerOk = true, notifOk = true,
                lastError = "stale reason",
            ),
        )
        assertEquals(
            ServerStatus.State.RUNNING_ATTENTION,
            ServerStatus.state(
                serverUp = true, alive = true, listenerOk = false, notifOk = true,
                lastError = "stale reason",
            ),
        )
    }

    @Test
    fun `RUNNING_HEALTHY needs all three, and each missing one is ATTENTION`() {
        assertEquals(
            ServerStatus.State.RUNNING_HEALTHY,
            ServerStatus.state(
                serverUp = true, alive = true, listenerOk = true, notifOk = true, lastError = "",
            ),
        )
        assertEquals(
            ServerStatus.State.RUNNING_ATTENTION,
            ServerStatus.state(
                serverUp = true, alive = true, listenerOk = true, notifOk = false, lastError = "",
            ),
        )
        assertEquals(
            ServerStatus.State.RUNNING_ATTENTION,
            ServerStatus.state(
                serverUp = true, alive = true, listenerOk = false, notifOk = true, lastError = "",
            ),
        )
    }

    @Test
    fun `a server that claims up but fails a real connect is UNRESPONSIVE, not healthy`() {
        // THE 2026-10-25 BUG, as an input. `serverUp` is an assertion set once after start();
        // it stayed true while every caller got Connection refused, and the app painted green.
        // Every other signal is healthy here on purpose: the listener is connected and the
        // notification permission is granted, so only `alive` can catch it.
        val state = ServerStatus.state(
            serverUp = true, alive = false, listenerOk = true, notifOk = true, lastError = "",
        )
        assertEquals(ServerStatus.State.UNRESPONSIVE, state)
        // Must NOT say "Running": that word is the lie being fixed.
        assertTrue(!ServerStatus.title(state).contains("Running"))
        assertEquals("● Not answering the self-check", ServerStatus.title(state))
        // The checklist row must not contradict the hero above it.
        assertTrue(!ServerStatus.checklistValue(state, "100.64.0.11", 8787).contains("running"))
    }

    @Test
    fun `UNRESPONSIVE outranks the attention pair`() {
        // A dead listener is not worth mentioning while the server itself is not answering:
        // the human can only act on one thing at a time, and this is the bigger one.
        assertEquals(
            ServerStatus.State.UNRESPONSIVE,
            ServerStatus.state(
                serverUp = true, alive = false, listenerOk = false, notifOk = false, lastError = "",
            ),
        )
    }

    @Test
    fun `UNRESPONSIVE detail names the address it should be answering on`() {
        val state = ServerStatus.State.UNRESPONSIVE
        val detail = ServerStatus.detail(state, "", "100.64.0.11", 8787)
        assertTrue(detail.contains("100.64.0.11:8787"))
        // A stale tailnet address is the likeliest cause, so say it is being handled.
        assertTrue(detail.contains("retrying"))
    }

    @Test
    fun `the failed title and detail say what happened`() {
        val err = com.mido.phonebridge.BridgeService.NO_ADDRESS_MESSAGE
        val state = ServerStatus.state(
            serverUp = false, alive = false, listenerOk = true, notifOk = true, lastError = err,
        )
        assertEquals("● Could not start", ServerStatus.title(state))
        // Verbatim: the reason is the payload. Paraphrasing it would mean two strings to keep
        // in step, and the one on screen would be the one nobody tested.
        assertEquals(err, ServerStatus.detail(state, err, "", 8787))
    }

    @Test
    fun `the checklist row does not say 'stopped' during a failure`() {
        // "stopped" under a red "Could not start" reads like a contradiction; the row points
        // at the reason instead.
        val failed = ServerStatus.state(
            serverUp = false, alive = false, listenerOk = true, notifOk = true, lastError = "boom",
        )
        assertTrue(ServerStatus.checklistValue(failed, "", 8787).contains("error"))
        assertEquals("stopped", ServerStatus.checklistValue(ServerStatus.State.STOPPED, "", 8787))
        assertEquals(
            "running on 100.64.0.11:8787",
            ServerStatus.checklistValue(ServerStatus.State.RUNNING_HEALTHY, "100.64.0.11", 8787),
        )
    }

    @Test
    fun `every state has a distinct title`() {
        // Two states sharing a title is how "could not start" would silently become "stopped"
        // again — the enum would still be right while the screen told the old story.
        val titles = ServerStatus.State.entries.map { ServerStatus.title(it) }
        assertEquals(titles.size, titles.toSet().size)
    }

    @Test
    fun `a bound server whose self-check has not run yet is VERIFYING, not a failure`() {
        // The defect this pins: 0.56.0 required a real connect before claiming health, correctly,
        // but rendered the wait as "Not answering". A working bridge painted red is worse than a
        // slow honest label.
        val state = ServerStatus.state(
            serverUp = true,
            alive = false,
            listenerOk = true,
            notifOk = true,
            lastError = "",
            verifying = true,
        )
        assertEquals(ServerStatus.State.VERIFYING, state)
        assertEquals("● Checking…", ServerStatus.title(state))
        assertTrue(ServerStatus.detail(state, "", "100.0.0.1", 8787).contains("curring") ||
            ServerStatus.detail(state, "", "100.0.0.1", 8787).contains("Verifying"))
    }

    @Test
    fun `VERIFYING outranks healthy, so an unverified bind is never green`() {
        val state = ServerStatus.state(
            serverUp = true,
            alive = true,
            listenerOk = true,
            notifOk = true,
            lastError = "",
            verifying = true,
        )
        assertEquals(ServerStatus.State.VERIFYING, state)
    }

    @Test
    fun `VERIFYING outranks unresponsive, because there is nothing to call failed yet`() {
        val state = ServerStatus.state(
            serverUp = true,
            alive = false,
            listenerOk = false,
            notifOk = false,
            lastError = "",
            verifying = true,
        )
        assertEquals(ServerStatus.State.VERIFYING, state)
    }

    @Test
    fun `RUNNING_ATTENTION names the gap instead of saying needs attention`() {
        // "Running - needs attention" told the human the server was fine and something was wrong,
        // with no way to tell WHAT. The row that says what is missing is already on the screen
        // (notification access, notifications, draw-over-apps); the hero should name the first gap.
        // WITH the gap it must name it; WITHOUT one it must still not fall back to the vague phrase.
        val title = ServerStatus.title(ServerStatus.State.RUNNING_ATTENTION, "notification access is off")
        val bare = ServerStatus.title(ServerStatus.State.RUNNING_ATTENTION)
        assertFalse("the fallback must not be the vague phrase: $bare", bare.contains("needs attention"))
        assertFalse("must not be the vague phrase: $title", title.contains("needs attention"))
        assertTrue("must still read as running: $title", title.contains("Running"))
        assertTrue("must name the gap: $title", title.contains("notification access") || title.contains("notifications") || title.contains("draw-over"))
    }

    @Test
    fun `the battery gap outranks the notification gaps`() {
        // A bridge optimised away by an OEM is not a notification problem: if the server is
        // suspended, no card can appear because nothing is listening. Honor, 2026-12-09.
        // The ordering lives in HomeFragment's `gap` chain, so this pins the CONTRACT the hero
        // titles must support: all four gaps produce a distinct, non-vague title.
        val gaps = listOf(
            "battery optimisation is on — the bridge may stop in the background",
            "notification access is off",
            "app notifications are off",
            "draw-over-apps is off",
        )
        for (g in gaps) {
            val t = ServerStatus.title(ServerStatus.State.RUNNING_ATTENTION, g)
            assertTrue("must name the gap: $t", t.contains(g))
            assertFalse("must not be the vague phrase: $t", t.contains("needs attention"))
        }
    }
}
