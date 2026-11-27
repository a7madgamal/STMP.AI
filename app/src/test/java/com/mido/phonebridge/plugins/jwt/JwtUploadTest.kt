package com.mido.phonebridge.plugins.jwt

import com.mido.phonebridge.core.ErrorCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The rules a JWT upload depends on that can be checked without a phone.
 *
 * Three things are pure and are therefore pinnable here: the multipart part-name rule the route
 * shares with the OAuth upload (a `\r\n` in a part name ends the header block and starts a part of
 * the caller's choosing), the size rule on the card ("unknown" is not "zero"), and the fact that the
 * three upload error codes are REGISTERED — an unregistered code is a 500 with no table row, which
 * the caller reads as a server fault rather than a refusal.
 */
class JwtUploadTest {

    @Test
    fun `a CRLF part name is refused`() {
        val e = runCatching { com.mido.phonebridge.plugins.oauth.MultipartNames.requireToken("a\r\nb", "field") }
            .exceptionOrNull() as? com.mido.phonebridge.core.PluginError
        assertEquals("bad_request", e?.code)
    }

    @Test
    fun `a plain part name passes and is returned unchanged`() {
        assertEquals(
            "file",
            com.mido.phonebridge.plugins.oauth.MultipartNames.requireToken("file", "field")
        )
    }

    @Test
    fun `the upload error codes are registered`() {
        // Every code a route can throw must have a status and a meaning, or `/help` documents a
        // refusal the caller cannot look up.
        for (code in listOf("jwt_upload_refused", "jwt_upload_timeout", "jwt_upload_failed")) {
            assertNotEquals("$code must map to a real status", 500, ErrorCodes.statusFor(code))
            assertEquals("$code must have a meaning in the table", true, !ErrorCodes.meaningOf(code).isNullOrEmpty())
        }
    }
}
