package com.mido.phonebridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * The upload verb: what it defaults to, what it allows, and that it refuses the rest BEFORE a byte
 * is sent.
 *
 * **Why this test exists.** A store splits "create" from "attach" across two verbs. The OAuth and JWT
 * upload routes hard-coded `POST`, so AMO's source attach — `PATCH /versions/<v>/` — was answered
 * `405 Method POST not allowed` only after the whole archive had been streamed. The fix is a
 * whitelist, and a whitelist nobody pins is a whitelist that grows by accident or loses a verb in a
 * refactor. Three claims are worth a test each: the default, the transport, and the pre-gate refusal.
 */
class UploadMethodTest {

    @Test
    fun `the default is POST`() {
        assertEquals("POST", UploadMethod.resolve(null))
        assertEquals("POST", UploadMethod.resolve(""))
        assertEquals("POST", UploadMethod.resolve("   "))
    }

    @Test
    fun `PATCH is allowed, because an attach is not a create`() {
        assertEquals("PATCH", UploadMethod.resolve("PATCH"))
        assertEquals("PATCH", UploadMethod.resolve("patch"))
        assertEquals("PATCH", UploadMethod.resolve("  Patch  "))
    }

    @Test
    fun `PUT is allowed`() {
        assertEquals("PUT", UploadMethod.resolve("PUT"))
    }

    @Test
    fun `POST is allowed explicitly`() {
        assertEquals("POST", UploadMethod.resolve("POST"))
    }

    // --- the refusal direction: these must never reach the wire ---

    @Test
    fun `GET and HEAD are refused, because neither carries a body`() {
        for (verb in listOf("GET", "HEAD")) {
            rejects(verb)
        }
    }

    @Test
    fun `DELETE is refused, because an upload must not destroy its target`() {
        rejects("DELETE")
    }

    @Test
    fun `an invented verb is refused`() {
        rejects("FROBNICATE")
    }

    @Test
    fun `the refusal is bad_request, not a server fault`() {
        // A 5xx would send a caller looking for a bug in the app; this is the caller's input.
        val e = runCatching { UploadMethod.resolve("TRACE") }.exceptionOrNull() as? PluginError
            ?: error("expected a PluginError")
        assertEquals("bad_request", e.code)
    }

    @Test
    fun `the refusal names the accepted set, so the repair needs no second guess`() {
        val msg = runCatching { UploadMethod.resolve("TRACE") }.exceptionOrNull()?.message.orEmpty()
        for (verb in UploadMethod.ALLOWED) {
            assert(msg.contains(verb)) { "the refusal must list $verb, said: $msg" }
        }
        assert(msg.contains("TRACE")) { "the refusal must name what was sent, said: $msg" }
    }

    @Test
    fun `the whitelist is exactly three verbs`() {
        // Pinned deliberately: adding a fourth is a decision about what an upload route may do, and
        // it should break this test so nobody slips one in alongside an unrelated change.
        assertEquals(setOf("POST", "PATCH", "PUT"), UploadMethod.ALLOWED)
    }

    @Test
    fun `the card label keeps POST plain and marks the others`() {
        assertEquals("POST", UploadMethod.label("POST"))
        assertEquals("PATCH (not a create)", UploadMethod.label("PATCH"))
        assertEquals("PUT (not a create)", UploadMethod.label("PUT"))
    }

    private fun rejects(raw: String) {
        try {
            UploadMethod.resolve(raw)
            fail("'$raw' must be refused — it can never carry a file successfully")
        } catch (e: PluginError) {
            assertEquals("bad_request", e.code)
        }
    }
}
