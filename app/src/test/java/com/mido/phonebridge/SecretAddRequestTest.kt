package com.mido.phonebridge

import com.mido.phonebridge.core.PluginError
import com.mido.phonebridge.core.SecretAddRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `POST /secrets/add`'s request: the fields a caller may send, and the ones it may never.
 *
 * **The central claim under test is an absence.** Mido, 2026-12-09: *"NEVER THE SECRET FIELDS!
 * CRITICAL"*. An absence is exactly what a review forgets and a later "convenience" refactors away,
 * so each value-ish name gets its own case: if someone deletes one entry from
 * `SecretAddRequest.VALUE_LIKE`, one test goes red and names the field.
 */
// Robolectric, for `org.json`: the bare-JVM stub throws "not mocked" on every `put`, and this test
// is about what a real body parses to. Same runtime as `AuditCodecTest`.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SecretAddRequestTest {

    private fun body(vararg pairs: Pair<String, Any?>): JSONObject =
        JSONObject().apply { for ((k, v) in pairs) put(k, v) }

    private fun refusal(b: JSONObject): PluginError {
        try {
            SecretAddRequest.parse(b)
        } catch (e: PluginError) {
            return e
        }
        fail("expected a refusal, got a parsed request")
        throw IllegalStateException("unreachable")
    }

    @Test
    fun `the four fields parse`() {
        val r = SecretAddRequest.parse(
            body(
                "name" to "todoist",
                "docs" to "https://developer.todoist.com/api/v1/",
                "key" to "https://app.todoist.com/app/settings/integrations/developer",
                "hosts" to JSONArray(listOf("api.todoist.com")),
            )
        )
        assertEquals("todoist", r.name)
        assertEquals(listOf("api.todoist.com"), r.hosts)
    }

    /**
     * One case per name, deliberately. A parameterised loop would hide WHICH name was dropped when
     * the set is edited, and the set is the security control.
     */
    @Test
    fun `every name that means 'here is the credential' is refused`() {
        for (field in listOf(
            "value", "secret", "token", "apiKey", "api_key", "api-key",
            "password", "passwd", "clientSecret", "client_secret", "client-secret",
            "key_value", "keyvalue", "credential", "credentials", "bearer",
        )) {
            val e = refusal(body("name" to "x", field to "s3cr3t"))
            assertEquals("field '$field' must be refused by code", "value_not_accepted", e.code)
            assertTrue(
                "the refusal must name '$field' so the caller can repair it",
                e.message.orEmpty().contains(field),
            )
        }
    }

    @Test
    fun `the value refusal wins over unknown_field, so the message names the real problem`() {
        // A caller that sent a token AND a typo must be told about the token: that is the one that
        // would have been stored if this route had a field for it.
        val e = refusal(body("name" to "x", "value" to "s", "hostz" to "a.com"))
        assertEquals("value_not_accepted", e.code)
    }

    @Test
    fun `an unknown field is refused and named`() {
        val e = refusal(body("name" to "x", "hostz" to "a.com"))
        assertEquals("unknown_field", e.code)
        assertTrue(e.message.orEmpty().contains("hostz"))
        assertTrue(
            "the refusal must list what IS accepted",
            e.message.orEmpty().contains("name"),
        )
    }

    @Test
    fun `a missing name is refused`() {
        assertEquals("bad_request", refusal(body("docs" to "https://a.com")).code)
    }

    @Test
    fun `a name that the vault would refuse is refused here, before a card`() {
        // The vault's own rule is the authority; this route must not invent a second one, so it
        // delegates and the refusal arrives at the same place a save would have failed — but with
        // no human interrupt spent on it.
        val e = refusal(body("name" to "Not A Valid Name"))
        assertTrue(e.code.isNotEmpty())
    }

    @Test
    fun `a non-https docs or key link is refused`() {
        assertEquals(
            "bad_request",
            refusal(body("name" to "x", "docs" to "http://example.com")).code,
        )
    }

    @Test
    fun `an invalid host rule is refused`() {
        // The card renders the hosts and the allowlist is the boundary, so a rule that could not be
        // stored must never reach a human as something approvable.
        val e = refusal(body("name" to "x", "hosts" to JSONArray(listOf("not a host//"))))
        assertTrue(e.code.isNotEmpty())
    }

    @Test
    fun `hosts accept the dialog's comma-separated shape too`() {
        val r = SecretAddRequest.parse(body("name" to "x", "hosts" to "api.todoist.com, api.x.com ,"))
        assertEquals(listOf("api.todoist.com", "api.x.com"), r.hosts)
    }

    @Test
    fun `duplicate hosts collapse so the card cannot list one twice`() {
        val r = SecretAddRequest.parse(
            body("name" to "x", "hosts" to JSONArray(listOf("a.com", "A.com", "a.com")))
        )
        assertEquals(listOf("a.com"), r.hosts)
    }

    @Test
    fun `no hosts is legal — a secret that may reach nothing`() {
        val r = SecretAddRequest.parse(body("name" to "x"))
        assertEquals(emptyList<String>(), r.hosts)
    }
}
