package com.mido.phonebridge.plugins.ssh

import android.content.Context
import android.content.Intent
import com.mido.phonebridge.Debug
import com.mido.phonebridge.Fingerprint
import com.mido.phonebridge.SshActivity
import com.mido.phonebridge.core.ApprovalRow
import com.mido.phonebridge.core.Plugin
import com.mido.phonebridge.core.PluginError
import com.mido.phonebridge.core.PluginStatus
import com.mido.phonebridge.core.Req
import com.mido.phonebridge.core.Resp
import com.mido.phonebridge.core.Route
import com.mido.phonebridge.core.SecretVault
import com.mido.phonebridge.core.SshAdd
import com.mido.phonebridge.core.SshAddRequest
import com.mido.phonebridge.core.Verb
import com.mido.phonebridge.policy.Mode
import org.json.JSONObject

/**
 * `POST /ssh/add` — a route that OFFERS a new SSH connection and cannot create one.
 *
 * **The two rules Mido set on 2026-12-13:**
 * *"make sure it can never be automatically added and request my fingerprint regardless of gate
 * settings"*. Both are structural, not remembered:
 *
 *  - **Never automatic**: this file contains no write at all — no `SecretVault.put`, no
 *    `SshKeygen.generate`. `SshAddRouteSourceTest` scans for exactly that. The only write in the
 *    whole path is `generate key` in `SshActivity`'s dialog, on a human tap.
 *  - **Always a finger**: `requiresBiometric = true` is an absolute floor beside `GateFloor`, and
 *    `ApprovalGate.exceptionOfferFor` returns null for such a route so no exception tap can relax it
 *    later. A phone with no enrolled finger is refused pre-gate with `biometric_required`, because
 *    otherwise the modal blocks APPROVE forever and the caller sees a timeout.
 *
 * **No key material and no pin, in either direction.** The key pair is generated on the phone; the
 * pin is set by the first real connection. A body carrying either is refused by name, not ignored.
 */
class SshAddPlugin(private val ctx: Context) : Plugin {

    override val id = "ssh-add"
    override val displayName = "SSH (add)"

    override fun routes(): List<Route> = listOf(
        Route(
            "POST",
            "/ssh/add",
            "Offer an SSH connection — opens a prefilled form, adds nothing",
            // WRITE: it exists to lead to a config change, and folding it under READ would let a
            // "reads only" policy quietly put forms in front of the human.
            Verb.WRITE,
            // A tap, and outranks every policy: this route is a human interrupt by construction.
            minMode = Mode.PARANOID,
            // **The requirement Mido named.** Without this the modal would be raised but could be
            // approved on a plain tap whenever `fingerprintForModals` was off.
            requiresBiometric = true,
            // The payload is the caller's proposal — it should not be re-readable from an
            // append-only log. The record keeps the caller, the name, the host and the outcome.
            auditRequestBody = false,
            // Validate BEFORE the gate: a body with a key, a pin, an unknown field or a malformed
            // name can never succeed, so it must not cost a tap — let alone a fingerprint.
            validate = { req -> SshAddRequest.parse(req.body) },
        ) { req -> offer(req) }
    )

    /**
     * The card's content, from the validated request.
     *
     * **Host and user come FIRST**, and the description is labelled as the caller's words and put
     * after them. A description is prose written by whoever is asking, so a paragraph at the top of
     * a card can make a hostile target read as friendly. What the connection will actually do is
     * `user@host`, and that is what a human must be able to read before anything else.
     */
    override fun describeRows(req: Req): List<ApprovalRow> {
        val r = SshAddRequest.parse(req.body)
        val rows = mutableListOf(
            ApprovalRow("connects to", "${r.user}@${r.host}:${r.port}"),
            ApprovalRow("name", r.name),
        )
        if (r.description.isNotBlank()) {
            rows.add(ApprovalRow("the caller says", r.description))
        }
        // Always, even when the host is one already in use: approving here generates a NEW keypair,
        // so it is not "edit a connection", it is "install a credential".
        rows.add(ApprovalRow("warning", "this creates a NEW key pair on this phone"))
        return rows
    }

    private suspend fun offer(req: Req): Resp {
        val r = SshAddRequest.parse(req.body)

        val decision = SshAdd.decide(
            request = r,
            nameExists = SecretVault.has(ctx, "ssh-${r.name}"),
            vaultState = SecretVault.state(ctx),
            // Reuse the gate's own capability check AND its executable version of the biometric
            // rule, so this route cannot disagree with what the modal will actually do.
            promptReachable = com.mido.phonebridge.ApprovalGate.canPresentPrompt(ctx),
            biometricUsable = Fingerprint.status(ctx) is Fingerprint.Status.Usable,
        )

        when (val d = decision) {
            is SshAdd.Outcome.Refuse -> {
                Debug.log("ssh/add refused: ${d.code} ('${r.name}')")
                throw PluginError(d.code, d.detail)
            }
            SshAdd.Outcome.OpenForm -> {
                openForm(req, r)
                Debug.log("ssh/add opened the form for '${r.name}'")
                // Thin on purpose: the HTTP answer is not the truth about whether a connection was
                // created. `generate key` in the dialog is. `GET /help`'s sshConnections is the
                // authority, and the field name says so.
                return Resp(
                    200,
                    JSONObject().put("ok", true).put("opened", true).put("name", r.name)
                )
            }
        }
    }

    private fun openForm(req: Req, r: SshAddRequest) {
        val intent = Intent(ctx, SshActivity::class.java).apply {
            action = SshActivity.ACTION_ADD_PREFILLED
            // Metadata only. There is deliberately no key extra and no fingerprint extra — the two
            // things this route refuses to accept cannot appear in its handover either.
            putExtra(SshActivity.EXTRA_NAME, r.name)
            putExtra(SshActivity.EXTRA_HOST, r.host)
            putExtra(SshActivity.EXTRA_USER, r.user)
            putExtra(SshActivity.EXTRA_PORT, r.port)
            putExtra(SshActivity.EXTRA_DESCRIPTION, r.description)
            // WHO offered it: a form that appears on its own must be attributable.
            putExtra(SshActivity.EXTRA_CALLER, req.remote)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

        try {
            ctx.startActivity(intent)
        } catch (e: Exception) {
            // A background Activity start from a SERVICE can be refused. Say so, and be explicit
            // that nothing was created — the approval is not spent on a failed launch.
            Debug.log("ssh/add could not open the form: ${e.javaClass.simpleName}: ${e.message}")
            throw PluginError(
                "prompt_unreachable",
                "The approval was given but the phone refused to open the form " +
                    "(${e.javaClass.simpleName}). Open STMP and use SSH → + Add."
            )
        }
        Debug.log("ssh/add delivered the prefill to SshActivity")
    }

    override fun status(): PluginStatus = PluginStatus(
        "SSH (add)",
        PluginStatus.State.OK,
        "POST /ssh/add · opens a form, never creates",
    )
}
