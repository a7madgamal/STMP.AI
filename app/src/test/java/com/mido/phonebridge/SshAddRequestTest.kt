package com.mido.phonebridge

import com.mido.phonebridge.core.PluginError
import com.mido.phonebridge.core.SshAddRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `POST /ssh/add`'s request: the five fields a caller may send, and the two kinds it may never.
 *
 * **The central claims under test are absences.** *"A, just make sure it can never be automatically
 * added and request my fingerprint regardless of gate settings"* (Mido, 2026-12-13). A private key
 * or a pin arriving here would each defeat a different protection, so each name gets its own case:
 * delete one entry from the sets and one test goes red naming the field.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SshAddRequestTest {

    private fun body(vararg pairs: Pair<String, Any?>): JSONObject =
        JSONObject().apply { for ((k, v) in pairs) put(k, v) }

    private fun valid() = body(
        "name" to "evox2", "host" to "100.99.67.14", "user" to "ahmed",
    )

    private fun refusal(b: JSONObject): PluginError {
        try {
            SshAddRequest.parse(b)
        } catch (e: PluginError) {
            return e
        }
        fail("expected a refusal, got a parsed request")
        throw IllegalStateException("unreachable")
    }

    @Test
    fun `the five fields parse and the port defaults to 22`() {
        val r = SshAddRequest.parse(
            valid().put("port", 2222).put("description", "the house NUC")
        )
        assertEquals("evox2", r.name)
        assertEquals("100.99.67.14", r.host)
        assertEquals("ahmed", r.user)
        assertEquals(2222, r.port)
        assertEquals("the house NUC", r.description)
        assertEquals(22, SshAddRequest.parse(valid()).port)
    }

    /** One case per name: the set IS the control, and a rename must not shrink it silently. */
    @Test
    fun `every name that means 'here is the private key' is refused`() {
        for (field in listOf(
            "privateKey", "private_key", "private-key", "key", "pem",
            "identity", "identityFile", "identity_file", "identity-file",
            "passphrase", "password", "secret", "private",
        )) {
            val e = refusal(valid().put(field, "-----BEGIN OPENSSH PRIVATE KEY-----"))
            assertEquals("field '$field' must be refused", "key_not_accepted", e.code)
            assertTrue(
                "the refusal must name '$field'",
                e.message.orEmpty().contains(field),
            )
        }
    }

    /** A proposed pin is a different attack from a proposed key, so it gets a different code. */
    @Test
    fun `a proposed host key pin is refused by its own name`() {
        for (field in listOf(
            "hostKeyFingerprint", "host_key_fingerprint", "fingerprint",
            "trustHostKey", "hostKey",
        )) {
            val e = refusal(valid().put(field, "SHA256:abc"))
            assertEquals("field '$field' must be refused", "host_key_not_accepted", e.code)
        }
    }

    @Test
    fun `the key refusal wins over unknown_field`() {
        // A caller that sent a key AND a typo must hear about the key: that is the one that would
        // have been installed if this route had a field for it.
        assertEquals("key_not_accepted", refusal(valid().put("privateKey", "x").put("hostz", "a")).code)
    }

    @Test
    fun `an unknown field is refused and named`() {
        val e = refusal(valid().put("proxyCommand", "nc 1.2.3.4 22"))
        assertEquals("unknown_field", e.code)
        assertTrue(e.message.orEmpty().contains("proxyCommand"))
    }

    @Test
    fun `the dialog's name rule is the only name rule`() {
        assertEquals("bad_request", refusal(valid().put("name", "Not A Name")).code)
        assertEquals("bad_request", refusal(valid().put("name", "")).code)
        // Uppercase is accepted and lowercased: the vault key and the policy key are lowercase,
        // and refusing capitals here while the dialog accepts none would be two rules.
        assertEquals("evox2", SshAddRequest.parse(valid().put("name", "EVOX2")).name)
    }

    @Test
    fun `host and user are required`() {
        assertEquals("bad_request", refusal(valid().put("host", " ")).code)
        assertEquals("bad_request", refusal(valid().put("user", "")).code)
    }

    @Test
    fun `the port must be a real port`() {
        assertEquals("bad_request", refusal(valid().put("port", 0)).code)
        assertEquals("bad_request", refusal(valid().put("port", 70000)).code)
        // A hand-written JSON body often says "22" rather than 22.
        assertEquals(22, SshAddRequest.parse(valid().put("port", "22")).port)
    }

    @Test
    fun `the description shares the connection's own bound`() {
        val longest = "x".repeat(SshAddRequest.MAX_DESCRIPTION)
        assertEquals(longest, SshAddRequest.parse(valid().put("description", longest)).description)
        assertEquals(
            "bad_request",
            refusal(valid().put("description", longest + "x")).code,
        )
    }
}
