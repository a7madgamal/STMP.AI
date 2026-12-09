package com.mido.phonebridge

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every way the bridge service can stop itself, and whether that stop is a DECISION.
 *
 * **Why this exists.** The bridge only answered while the app was in the foreground on a new Honor
 * phone (reported 2026-12-09), and one of the two candidate causes is the service stopping itself
 * on backgrounding. There are five `stopSelf()` sites; four are deliberate refusals that name their
 * reason, and **one is `onTimeout`, which fires when Android 15 decides a `specialUse` foreground
 * service has run too long** — a stop the app should not treat as "the user is done".
 *
 * A source scan, like `CredentialScreenShapeTest`, because a service needs a Context. The rule it
 * pins is simple and load-bearing: **a stop that the SYSTEM drove must not be indistinguishable
 * from a stop the USER asked for**, or `START_STICKY` cannot tell them apart either.
 *
 * Written BEFORE the fix: `onTimeout` does not log a distinguishable reason today.
 */
class BridgeStopSitesTest {

    private val service: String =
        File("src/main/java/com/mido/phonebridge/BridgeService.kt").readText()

    /** Every `stopSelf()` call, with a little context to identify it. */
    private fun stopSites(): List<String> {
        val lines = service.lines()
        val out = mutableListOf<String>()
        lines.forEachIndexed { i, line ->
            if (line.contains("stopSelf()") && !line.trimStart().startsWith("*") &&
                !line.trimStart().startsWith("//")
            ) {
                out.add(lines.subList(maxOf(0, i - 3), minOf(lines.size, i + 1)).joinToString("\n"))
            }
        }
        return out
    }

    @Test
    fun `every stopSelf site names its reason`() {
        // A bare `stopSelf()` leaves "why did the bridge stop?" unanswered — which is exactly the
        // question that made this week's investigation slow. Each site must log first.
        for (site in stopSites()) {
            assertTrue(
                "this stopSelf() has no reason logged before it:\n$site",
                site.contains("Debug.log(") || site.contains("postStatusNotification("),
            )
        }
    }

    @Test
    fun `onTimeout is distinguished from a user stop`() {
        // The one stop the SYSTEM drives. It must say so with a stable token the log reader can
        // find, and it must NOT be treated as "the user turned the bridge off" — that distinction
        // is what a later lifecycle fix hangs on.
        val block = service.substringAfter("override fun onTimeout(").substringBefore("override fun onDestroy(")
        assertTrue("onTimeout must log", block.contains("Debug.log("))
        assertTrue(
            "onTimeout's log must carry a greppable token so a log reader can tell it from a user stop",
            block.contains("SYSTEM_STOP") || block.contains("system requires stop"),
        )
    }

    @Test
    fun `a stopped-by-user distinction exists in the service`() {
        // `START_STICKY` restarts a service the SYSTEM destroyed; it does not restart one stopped
        // with stopSelf(). For that difference to be useful, the service must know which it was.
        assertTrue(
            "the service needs a record of whether the stop was requested by the user",
            service.contains("userRequestedStop") || service.contains("stoppedByUser"),
        )
    }
}
