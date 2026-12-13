package com.mido.phonebridge.plugins.secrets

import android.content.Context
import android.content.Intent
import com.mido.phonebridge.Debug
import com.mido.phonebridge.SecretsActivity
import com.mido.phonebridge.core.ApprovalRow
import com.mido.phonebridge.core.Plugin
import com.mido.phonebridge.core.PluginError
import com.mido.phonebridge.core.PluginStatus
import com.mido.phonebridge.core.Req
import com.mido.phonebridge.core.Resp
import com.mido.phonebridge.core.Route
import com.mido.phonebridge.core.SecretAdd
import com.mido.phonebridge.core.SecretAddRequest
import com.mido.phonebridge.core.SecretVault
import com.mido.phonebridge.core.Verb
import com.mido.phonebridge.core.VaultState
import com.mido.phonebridge.policy.Mode
import org.json.JSONObject

/**
 * `POST /secrets/add` — a route that OFFERS a new secret to the phone and refuses to write one.
 *
 * **The two rules, from Mido 2026-12-09:** *"opens a prefilled add dialogue, BUT NEVER THE SECRET
 * FIELDS! CRITICAL"* and *"never automatically or silently change config"*. Both are structural:
 *
 *  - the value cannot arrive ([SecretAddRequest] has no field for it and refuses a body that tries),
 *  - and **this file contains no write at all**. It raises a consent card and, once the human has
 *    picked OPEN, hands the metadata to the ordinary dialog in an Activity. SAVE in that dialog is
 *    the only write in the whole path, and it is not code that lives here.
 *
 * `SecretAddRouteSourceTest` scans this file for any write entry point, so "add a convenience save"
 * is a build failure rather than a review note.
 *
 * **Why the gate stays on** (Mido, 2026-12-09: "A"): the route returns nothing sensitive and writes
 * nothing, so it *could* be exempt — but its whole power is a human interrupt. Exempt, any caller on
 * the tailnet could put a form on the screen at a moment of its choosing, with hosts it picked. The
 * gate makes the intent legible in the same place as every other request, and the card names the
 * caller.
 */
class SecretAddPlugin(private val ctx: Context) : Plugin {

    override val id = "secrets-add"
    override val displayName = "Secrets (add)"

    override fun routes(): List<Route> = listOf(
        Route(
            "POST",
            "/secrets/add",
            "Offer a new secret — opens a prefilled form, adds nothing",
            // WRITE, not READ: it changes what the human is looking at and it exists to lead to a
            // config change. Folding it under READ would let a "reads only" policy silently pop
            // forms, which is the opposite of what that policy promises.
            Verb.WRITE,
            // A tap. The metadata is a map of what exists and where its credential may go, and the
            // card that shows it is a prompt aimed at a human.
            minMode = Mode.PARANOID,
            // **The body is NOT audited.** It is deliberately free of credentials, but the audit is
            // append-only and this route's payload is the caller's proposal — nothing useful to keep,
            // and keeping it would let an operator re-read a form that was cancelled. The record
            // still has the caller, the outcome and the name.
            auditRequestBody = false,
            // Validate BEFORE the gate: a body carrying a value, an unknown field, a bad name, a
            // non-https link or an invalid host can never succeed, so it must not cost a tap.
            validate = { req -> validate(req) },
        ) { req -> add(req) }
    )

    /**
     * Pre-gate refusals. Does what has to be answered without a human, and nothing that needs one.
     *
     * The vault-state and prompt-reachability checks are NOT here: `validate` runs before the gate,
     * and both of those belong to the decision the gate's approval covers. They are answered in the
     * handler via [SecretAdd.decide] — after the human has seen the metadata, which is the moment
     * they are meaningful (a card approved on a phone that just went to sleep must still refuse).
     */
    private fun validate(req: Req) {
        SecretAddRequest.parse(req.body)
    }

    /**
     * The card's own content, from the validated request.
     *
     * Every line is verbatim and labelled: the human approves the real metadata, and a crafted body
     * must not look benign. The widening warning is the one judgement on the card, and it is decided
     * by a tested rule — see `SecretAdd.decide`.
     */
    override fun describeRows(req: Req): List<ApprovalRow> {
        val r = SecretAddRequest.parse(req.body)
        val rows = mutableListOf(
            ApprovalRow("name", r.name),
            ApprovalRow("where to get the key", r.key.ifBlank { "(not given)" }),
            ApprovalRow("docs", r.docs.ifBlank { "(not given)" }),
            ApprovalRow(
                "may reach",
                if (r.hosts.isEmpty()) "nothing — no host allowed" else r.hosts.joinToString(", ")
            ),
        )
        // A brand-new secret has no boundary to widen, so this line only appears when it is true.
        // Say it plainly rather than inferring from the host list: one host is not visibly "wider"
        // than nothing at a glance.
        if (SecretAdd.widens(r.hosts, existing = emptyList())) {
            rows.add(ApprovalRow("note", "PUTS A CREDENTIAL BEYOND THE PHONE'S OWN NETWORK"))
        }
        return rows
    }

    private suspend fun add(req: Req): Resp {
        val r = SecretAddRequest.parse(req.body)

        val decision = SecretAdd.decide(
            request = r,
            nameExists = SecretVault.has(ctx, r.name),
            vaultState = SecretVault.state(ctx),
            promptReachable = PromptSurfaceCapability.reachable(ctx),
        )
        when (val d = decision) {
            is SecretAdd.Outcome.Refuse -> {
                Debug.log("secrets/add refused: ${d.code} ('${r.name}')")
                throw PluginError(d.code, d.detail)
            }
            is SecretAdd.Outcome.OpenForm -> {
                openForm(req, r, d.widens)
                Debug.log("secrets/add opened the form for '${r.name}'")
                // Thin on purpose: the HTTP answer is NOT the truth about whether a secret was
                // added. The human's SAVE is. A caller that assumes otherwise is told so by the
                // field name, and can confirm with GET /secrets.
                return Resp(
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("opened", true)
                        .put("name", r.name)
                )
            }
        }
    }

    /**
     * Hand the validated metadata to the ordinary screen, which opens the ordinary dialog.
     *
     * Started from the SERVICE, so it needs a window of opportunity: a background Activity start is
     * normally refused. [WindowNav] owns that judgement and the fallback, so this route does not
     * grow a second copy of it.
     */
    private fun openForm(req: Req, r: SecretAddRequest, widens: Boolean) {
        val intent = Intent(ctx, SecretsActivity::class.java).apply {
            action = SecretsActivity.ACTION_ADD_PREFILLED
            // The metadata travels as a plain bundle, NOT as a credential: there is none to send.
            // `putExtra` per field rather than a JSON blob so the dialog's four strings come out
            // typed, with no parse that could quietly mangle a host rule.
            putExtra(SecretsActivity.EXTRA_NAME, r.name)
            putExtra(SecretsActivity.EXTRA_DOCS, r.docs)
            putExtra(SecretsActivity.EXTRA_KEY_LINK, r.key)
            putExtra(SecretsActivity.EXTRA_HOSTS, r.hosts.joinToString(", "))
            putExtra(SecretsActivity.EXTRA_WIDENS, widens)
            // WHO offered it. A form that appears on its own must be attributable, or the human has
            // no way to tell a request they just made from one they did not.
            putExtra(SecretsActivity.EXTRA_CALLER, req.remote)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

        // Started from a SERVICE, so the platform may refuse a background Activity launch — this
        // is the same wall `ApprovalGate` hits, and it is caught rather than swallowed so the
        // caller is told the form did not open. The approval is not spent: nothing was written.
        try {
            ctx.startActivity(intent)
        } catch (e: Exception) {
            Debug.log("secrets/add could not open the form: ${e.javaClass.simpleName}: ${e.message}")
            throw PluginError(
                "prompt_unreachable",
                "The approval was given but the phone refused to open the form " +
                    "(${e.javaClass.simpleName}). Open STMP and use Secrets → + Add."
            )
        }
        Debug.log("secrets/add delivered the prefill to SecretsActivity")
    }

    override fun status(): PluginStatus = PluginStatus(
        "Secrets (add)",
        PluginStatus.State.OK,
        "POST /secrets/add · opens a form, never stores",
    )
}

/**
 * Can this phone raise a card right now?
 *
 * Delegates to `PromptSurface`, which already owns the rule (overlay permission, or full-screen
 * intent) and its remedy sentence. Exists as a named function so the route reads as a decision
 * rather than a boolean expression, and so the capability is checked ONCE.
 */
internal object PromptSurfaceCapability {
    fun reachable(ctx: Context): Boolean =
        com.mido.phonebridge.PromptSurface.of(
            fullScreenIntent = com.mido.phonebridge.ApprovalGate.canUseFullScreenIntent(ctx),
            overlayGranted = android.provider.Settings.canDrawOverlays(ctx),
        ) != null
}
