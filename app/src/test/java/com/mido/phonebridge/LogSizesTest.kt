package com.mido.phonebridge

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The log sizes: how much is KEPT, and how much is RETURNED.
 *
 * Mido, 2026-12-13: *"increase logs max to 1000, by default show 100 unless a param asks for more"*.
 *
 * Two numbers that look like one and are not:
 *
 *  - `Debug.MAX` — the ring's capacity. How much history EXISTS.
 *  - `GET /logs?lines=` — how much of it comes back. 100 by default, up to the ring's capacity.
 *
 * Conflating them is how a caller ends up asking for 500 while the ring holds 200 and being told
 * "here are 200" as if it were complete — the silent-truncation class this route already fixed once.
 */
class LogSizesTest {

    private val debug: String = File("src/main/java/com/mido/phonebridge/Debug.kt").readText()
    private val route: String =
        File("src/main/java/com/mido/phonebridge/plugins/logs/LogcatPlugin.kt").readText()

    @Test
    fun `the ring holds 1000`() {
        assertTrue("Debug.MAX must be 1000", Regex("const val MAX = 1000").containsMatchIn(debug))
    }

    @Test
    fun `the route returns 100 by default`() {
        assertTrue(
            "DEFAULT_LINES must be 100",
            Regex("const val DEFAULT_LINES = 100").containsMatchIn(route),
        )
    }

    @Test
    fun `the route's ceiling is the ring itself, not a second number`() {
        // A hard-coded 500 beside a 1000-entry ring would refuse requests the buffer could serve,
        // and re-introduce the drift this codebase keeps paying for. The ceiling is DERIVED.
        assertTrue(
            "MAX_LINES must come from Debug.MAX",
            route.contains("const val MAX_LINES = com.mido.phonebridge.Debug.MAX"),
        )
    }

    @Test
    fun `the constants are actually reachable for the test above`() {
        // Guards the two source scans themselves: if these declarations are ever made private the
        // scans silently pass on text that no longer exists.
        assertEquals(1, Regex("const val MAX = ").findAll(debug).count())
        assertEquals(1, Regex("const val DEFAULT_LINES = ").findAll(route).count())
    }
}
