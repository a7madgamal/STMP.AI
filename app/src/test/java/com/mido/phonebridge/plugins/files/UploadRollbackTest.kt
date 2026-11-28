package com.mido.phonebridge.plugins.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The sentence a failed upload answers with.
 *
 * **Why the cause is in it.** On 2026-11-28 two uploads died part-way (4.6 MB and 3.2 MB of a
 * 10.4 MB APK) and the response said only "upload failed after N of M bytes — nothing was kept".
 * The exception class is the one fact that separates a SAF write failure from a closed socket from
 * an OOM, and it had been discarded precisely when it was the only clue available. These tests pin
 * that it survives, and that the two boxes that differ on a human's screen still differ.
 */
class UploadRollbackTest {

    @Test
    fun `removed keeps the nothing-was-kept sentence`() {
        val msg = UploadRollback.failureMessage(10, 100, removed = true)
        assertTrue(msg, msg.contains("nothing was kept"))
    }

    @Test
    fun `not removed says a partial file may remain`() {
        val msg = UploadRollback.failureMessage(10, 100, removed = false)
        assertTrue(msg, msg.contains("partial file may remain"))
        assertTrue("must not claim nothing was kept: $msg", !msg.contains("nothing was kept"))
    }

    @Test
    fun `the cause class is included`() {
        val msg = UploadRollback.failureMessage(10, 100, removed = true, cause = IOException("boom"))
        assertTrue(msg, msg.contains("IOException"))
        assertTrue(msg, msg.contains("boom"))
    }

    @Test
    fun `a wrapped cause names both`() {
        val wrapped = RuntimeException("outer", IllegalStateException("inner"))
        val msg = UploadRollback.failureMessage(10, 100, removed = true, cause = wrapped)
        assertTrue(msg, msg.contains("RuntimeException"))
        assertTrue("the inner cause is usually the real fault: $msg", msg.contains("IllegalStateException"))
    }

    @Test
    fun `no cause leaves the sentence clean`() {
        assertEquals(
            "upload failed after 10 of 100 bytes — nothing was kept",
            UploadRollback.failureMessage(10, 100, removed = true),
        )
    }

    @Test
    fun `a huge message is truncated, not copied whole`() {
        val huge = "x".repeat(5000)
        val msg = UploadRollback.failureMessage(1, 2, removed = true, cause = IOException(huge))
        assertTrue("a provider can put a whole URI in getMessage: ${msg.length} chars", msg.length < 700)
    }
}
