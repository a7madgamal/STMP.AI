package com.mido.phonebridge

import com.mido.phonebridge.core.SecretAdd
import com.mido.phonebridge.core.SecretAddRequest
import com.mido.phonebridge.core.VaultState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule that decides whether `POST /secrets/add` may raise a consent card — and, when it may not,
 * which refusal it gives.
 *
 * **Why every refusal case also asserts the outcome is a Refuse, not just a code.** The route's whole
 * job is to NOT write, so a bug makes it silently do nothing — which reads exactly like success on a
 * phone that is slow. The 0.58.8 vault defect was that shape, took three releases to find, and cost
 * a human's patience. Enumerating the outcomes means a regression is a red test rather than a
 * "nothing happened" report.
 */
class SecretAddTest {

    private val req = SecretAddRequest(
        name = "todoist",
        docs = "https://developer.todoist.com/api/v1/",
        key = "https://app.todoist.com/app/settings/integrations/developer",
        hosts = listOf("api.todoist.com"),
    )

    private val healthy = VaultState.State.UNLOCKABLE

    @Test
    fun `a new name on a healthy vault with a reachable prompt opens the form`() {
        val out = SecretAdd.decide(req, nameExists = false, vaultState = healthy, promptReachable = true)
        assertTrue(out is SecretAdd.Outcome.OpenForm)
    }

    @Test
    fun `an existing name is refused and NO card is raised`() {
        val out = SecretAdd.decide(req, nameExists = true, vaultState = healthy, promptReachable = true)
        val refuse = out as SecretAdd.Outcome.Refuse
        assertEquals("name_exists", refuse.code)
        assertEquals(409, refuse.status)
        // The sentence must point somewhere useful: refusing without a next step is the dead tap in
        // prose form.
        assertTrue(refuse.detail.contains("Secrets screen"))
    }

    @Test
    fun `a duplicate name wins over a dead vault, so the refusal names what the caller can fix`() {
        val out = SecretAdd.decide(
            req, nameExists = true,
            vaultState = VaultState.State.INVALIDATED, promptReachable = true,
        )
        assertEquals("name_exists", (out as SecretAdd.Outcome.Refuse).code)
    }

    @Test
    fun `every dead vault state refuses with vault_dead and names the reset`() {
        for (state in listOf(
            VaultState.State.UNRECOVERABLE,
            VaultState.State.ORPHANED,
            VaultState.State.INVALIDATED,
        )) {
            val out = SecretAdd.decide(req, nameExists = false, vaultState = state, promptReachable = true)
            val refuse = out as SecretAdd.Outcome.Refuse
            assertEquals("state $state must refuse", "vault_dead", refuse.code)
            assertEquals(409, refuse.status)
            assertTrue(
                "state $state must say what to do",
                refuse.detail.contains("Reset the vault"),
            )
        }
    }

    @Test
    fun `a first run still opens the form — SAVE is what creates the vault`() {
        val out = SecretAdd.decide(
            req, nameExists = false,
            vaultState = VaultState.State.ABSENT, promptReachable = true,
        )
        assertTrue(out is SecretAdd.Outcome.OpenForm)
    }

    @Test
    fun `an unreachable prompt refuses instead of timing out later`() {
        val out = SecretAdd.decide(req, nameExists = false, vaultState = healthy, promptReachable = false)
        val refuse = out as SecretAdd.Outcome.Refuse
        assertEquals("prompt_unreachable", refuse.code)
        assertEquals(403, refuse.status)
        assertTrue(refuse.detail.contains("Draw over apps"))
    }

    @Test
    fun `widening compares hosts case-insensitively`() {
        // A hostname is case-insensitive, so `API.Todoist.com` is the SAME destination: warning
        // about it would train the human to ignore the warning.
        assertFalse(SecretAdd.widens(listOf("API.Todoist.com"), listOf("api.todoist.com")))
    }

    @Test
    fun `a host that is not already permitted widens`() {
        assertTrue(SecretAdd.widens(listOf("api.todoist.com", "evil.example"), listOf("api.todoist.com")))
    }

    @Test
    fun `narrowing is not widening`() {
        assertFalse(SecretAdd.widens(listOf("api.todoist.com"), listOf("api.todoist.com", "extra.example")))
    }

    @Test
    fun `no hosts is not widening — there is no boundary to move`() {
        assertFalse(SecretAdd.widens(emptyList(), emptyList()))
    }

    @Test
    fun `the widening sentence names the secret`() {
        assertTrue(SecretAdd.wideningSentence("todoist").contains("todoist"))
    }
}
