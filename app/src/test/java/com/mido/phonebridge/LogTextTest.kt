package com.mido.phonebridge

import com.mido.phonebridge.plugins.logs.LogText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `GET /logs` returned a 545-byte blob beginning `--------- beginning of (HKS)…` and no log lines,
 * for days. Reported from 2026-12-09, and again as *"fix the fucking logs! what do you blob?"* once
 * it blocked a diagnosis.
 *
 * **The blob was `logcat -d` output with an empty body.** Android shows an app only its own UID's
 * entries since 4.1, so on this device `logcat -d -t N` printed its section separator and stopped —
 * a 200 that meant nothing, which is the worst shape a diagnostic can fail in. The route now reads
 * the app's own ring buffer, and this file pins the two decisions that blob hid.
 */
class LogTextTest {

    @Test
    fun `a logcat separator is not a log line`() {
        // The exact line from the broken response. Filtering it out is what turns "one line that
        // is not a line" into an honest empty answer with a hint.
        assertTrue(LogText.isSeparator("--------- beginning of main"))
        assertTrue(LogText.isSeparator("--------- beginning of (HKS)001ACBCC"))
        assertFalse(LogText.isSeparator("12:01:22  service onCreate"))
    }

    @Test
    fun `a real log line that starts with dashes survives`() {
        // Deliberately NOT "the line starts with a dash": that would drop genuine entries, which
        // is the same class of silent loss as the blob.
        assertFalse(LogText.isSeparator("--- retrying in 5s"))
        assertEquals(1, LogText.keep("--- retrying in 5s").size)
    }

    @Test
    fun `keep drops blanks and separators, and keeps order`() {
        val raw = "12:00:01  a\n\n--------- beginning of main\n12:00:02  b\n"
        assertEquals(listOf("12:00:01  a", "12:00:02  b"), LogText.keep(raw))
    }

    @Test
    fun `an empty dump keeps nothing — a true answer, not a failure`() {
        assertEquals(emptyList<String>(), LogText.keep("(no log yet)"))
    }

    @Test
    fun `the filter is a plain contains, and blank means everything`() {
        val lines = listOf("aaa ssh/add", "bbb", "ccc ssh/add")
        assertEquals(2, LogText.filter(lines, "ssh/add").size)
        assertEquals(3, LogText.filter(lines, "").size)
        assertEquals(3, LogText.filter(lines, null).size)
    }

    @Test
    fun `zero lines from a running app is the broken-source case, and says so`() {
        // The distinction the blob hid: "nothing happened" and "reading the wrong buffer" are
        // different facts, and only one of them is a bug.
        assertTrue(LogText.looksBroken(totalCaptured = 0, appHasRun = true))
        assertFalse(LogText.looksBroken(totalCaptured = 1, appHasRun = true))
        assertFalse(LogText.looksBroken(totalCaptured = 0, appHasRun = false))
        assertTrue(LogText.brokenHint().contains("wrong source"))
    }
}
