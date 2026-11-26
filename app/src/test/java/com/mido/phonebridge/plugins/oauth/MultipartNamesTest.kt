package com.mido.phonebridge.plugins.oauth

import com.mido.phonebridge.core.PluginError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The part-name rule that guards the multipart header block.
 *
 * **Asymmetric on purpose, like `SudoCommandTest`.** A false NEGATIVE (refusing a name that would
 * have been harmless) costs a caller a retry with a legal name. A false POSITIVE writes the
 * caller's bytes into `Content-Disposition: form-data; name="…"` — a `\r\n` there ends the header
 * block early and starts a part of the caller's choosing, and a bare `"` closes the quoted string.
 * So every accept test is also a leak test, and the reject tests are the ones that must never
 * regress.
 */
class MultipartNamesTest {

    // --- what must pass, because a provider needs it ---

    @Test
    fun `plain name passes through unchanged`() {
        assertEquals("file", MultipartNames.requireToken("file", "field"))
    }

    @Test
    fun `dots dashes and underscores are a part name`() {
        assertEquals("addon-file_2026.1", MultipartNames.requireToken("addon-file_2026.1", "field"))
    }

    @Test
    fun `digits and mixed case are fine`() {
        assertEquals("ChannelA9", MultipartNames.requireToken("ChannelA9", "field"))
    }

    @Test
    fun `absent is null, not an error`() {
        assertNull(MultipartNames.requireToken(null, "field"))
        assertNull(MultipartNames.requireToken("", "field"))
    }

    // --- what must never pass ---

    @Test
    fun `CRLF is refused, because it ends the header block`() {
        rejects("file\r\nContent-Disposition: form-data; name=\"evil\"")
    }

    @Test
    fun `a bare newline is refused`() {
        rejects("file\nX-Injected: 1")
    }

    @Test
    fun `a quote is refused, because it closes the quoted string`() {
        rejects("file\"; filename=\"other.bin")
    }

    @Test
    fun `a space is refused, because a token has none`() {
        rejects("file name")
    }

    @Test
    fun `a path separator is refused`() {
        rejects("../file")
        rejects("dir\\file")
    }

    @Test
    fun `non-ascii is refused`() {
        rejects("málaga")
    }

    @Test
    fun `the refusal names the key and shows the character escaped`() {
        val e = runCatching { MultipartNames.requireToken("a\rb", "fields") }.exceptionOrNull()
            as? PluginError ?: error("expected a PluginError")
        assertEquals("bad_request", e.code)
        val msg = e.message.orEmpty()
        // `\r` is shown as the two characters, not written raw into a log line.
        assert(msg.contains("'fields'")) { "the message must name the parameter: $msg" }
        assert(msg.contains("\\r")) { "the message must escape the offending character: $msg" }
    }

    private fun rejects(raw: String) {
        val e = runCatching { MultipartNames.requireToken(raw, "field") }.exceptionOrNull()
        val error = e as? PluginError
        assertEquals("'$raw' must be refused", "bad_request", error?.code)
    }
}
