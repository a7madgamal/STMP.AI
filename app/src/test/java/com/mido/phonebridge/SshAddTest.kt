package com.mido.phonebridge

import com.mido.phonebridge.core.SshAdd
import com.mido.phonebridge.core.SshAddRequest
import com.mido.phonebridge.core.VaultState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule that decides whether `POST /ssh/add` may raise a card — with the biometric case first,
 * because that is the requirement Mido named: *"request my fingerprint regardless of gate settings"*.
 *
 * The gate enforces the finger (`Route.requiresBiometric` + no exception offer). THIS decides the
 * one state the gate cannot recover from: a phone with no finger enrolled, where the modal would
 * block APPROVE forever and the caller would read `approval_timeout` as a human ignoring them.
 */
class SshAddTest {

    private val req = SshAddRequest(
        name = "evox2",
        host = "100.99.67.14",
        user = "ahmed",
        port = 22,
        description = "the house NUC",
    )

    private fun decide(
        nameExists: Boolean = false,
        vaultState: VaultState.State = VaultState.State.UNLOCKABLE,
        promptReachable: Boolean = true,
        biometricUsable: Boolean = true,
    ) = SshAdd.decide(req, nameExists, vaultState, promptReachable, biometricUsable)

    @Test
    fun `a new name on a healthy phone opens the form`() {
        assertTrue(decide() is SshAdd.Outcome.OpenForm)
    }

    @Test
    fun `no enrolled finger refuses with biometric_required, not a timeout`() {
        val refuse = decide(biometricUsable = false) as SshAdd.Outcome.Refuse
        assertEquals("biometric_required", refuse.code)
        assertEquals(403, refuse.status)
        assertTrue(
            "the refusal must say why it cannot be approved on a tap",
            refuse.detail.contains("fingerprint"),
        )
    }

    @Test
    fun `the biometric refusal outranks an unreachable prompt`() {
        // Both are true on a locked phone with no finger enrolled. The finger is the more
        // actionable fact, and answering `prompt_unreachable` would send the human to the wrong
        // setting.
        val refuse = decide(biometricUsable = false, promptReachable = false) as SshAdd.Outcome.Refuse
        assertEquals("biometric_required", refuse.code)
    }

    @Test
    fun `an existing name is refused and NO card is raised`() {
        val refuse = decide(nameExists = true) as SshAdd.Outcome.Refuse
        assertEquals("name_exists", refuse.code)
        assertEquals(409, refuse.status)
        assertTrue(refuse.detail.contains("SSH screen"))
    }

    @Test
    fun `a duplicate name wins over a dead vault`() {
        val refuse = decide(
            nameExists = true,
            vaultState = VaultState.State.INVALIDATED,
        ) as SshAdd.Outcome.Refuse
        assertEquals("name_exists", refuse.code)
    }

    @Test
    fun `every dead vault state refuses with vault_dead`() {
        for (state in listOf(
            VaultState.State.UNRECOVERABLE,
            VaultState.State.ORPHANED,
            VaultState.State.INVALIDATED,
        )) {
            val refuse = decide(vaultState = state) as SshAdd.Outcome.Refuse
            assertEquals("state $state", "vault_dead", refuse.code)
        }
    }

    @Test
    fun `an unreachable prompt refuses instead of timing out`() {
        val refuse = decide(promptReachable = false) as SshAdd.Outcome.Refuse
        assertEquals("prompt_unreachable", refuse.code)
        assertEquals(403, refuse.status)
    }

    @Test
    fun `a first run still opens the form`() {
        assertTrue(decide(vaultState = VaultState.State.ABSENT) is SshAdd.Outcome.OpenForm)
    }
}
