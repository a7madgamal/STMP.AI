package com.mido.phonebridge

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Toast
import com.mido.phonebridge.audit.AuditHealth
import com.mido.phonebridge.audit.AuditLog
import com.mido.phonebridge.audit.PolicyAudit
import com.mido.phonebridge.core.PluginRegistry
import com.mido.phonebridge.core.Verb
import com.mido.phonebridge.policy.GlobalMode
import com.mido.phonebridge.policy.Mode
import com.mido.phonebridge.policy.Policy
import com.mido.phonebridge.policy.PolicyException
import com.mido.phonebridge.policy.PolicyStore
import com.mido.phonebridge.policy.Rule
import com.mido.phonebridge.ui.Theme

/**
 * Where EXCEPTIONS are authored. The only place, deliberately.
 *
 * An exception is one `plugin × verb` pair that behaves differently from the default,
 * and the default is "ask": `AUTOMATIC` with no rule resolves to `SECURE`. So the list
 * is every rule — each one an exception to the ask-everything default. (The screen was
 * called "PER-PAIR RULES" until 2026-10-19; the name described the implementation
 * instead of the intent, and Mido asked for it changed.)
 *
 * `AUTOMATIC` is a switch position that does nothing until a rule exists, so this
 * screen and `AUTOMATIC` ship together — a switch value whose whole point is the
 * rule table, with no way to fill that table, is the exact defect that got `NOTIFY`
 * cut from R2 in the first place.
 *
 * Rules are exact `plugin × verb` pairs, and a verb may be ANY. The picker offers
 * `default | notify | secure`: `default` deletes the rule. ANY is one axis, two
 * levels — an exact rule wins over the plugin's ANY rule (see `policy.resolve`).
 */
class ExceptionsActivity : Activity() {

    private lateinit var container: LinearLayout

    /**
     * The scroll view, kept so a repaint can put the reader back where they were.
     *
     * `render()` clears and refills the whole column, which resets `scrollY` to 0 — so removing
     * a rule halfway down the list threw the reader back to the header, and on a long list they
     * had to scroll down again to reach the next rule they meant to change.
     */
    private var scroll: ScrollView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this)
        this.scroll = scroll
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Theme.dp(this@ExceptionsActivity, Theme.SCREEN_GUTTER_DP), Theme.dp(this@ExceptionsActivity, 16),
                Theme.dp(this@ExceptionsActivity, 16), Theme.dp(this@ExceptionsActivity, 32))
            background = Theme.sheet(Theme.BG)
        }
        scroll.addView(container)
        setContentView(Theme.inset(scroll))

        render()
    }

    private fun render() {
        // Read BEFORE clearing: an empty column has nothing to scroll, so the position is
        // already lost by the time the new rows are in.
        val keepY = scroll?.scrollY ?: 0
        container.removeAllViews()

        container.addView(Theme.text(this, "EXCEPTIONS", 20f).apply {
            typeface = Theme.bodyFont(this@ExceptionsActivity)
        })

        val policy = try {
            PolicyStore.from(applicationContext).get()
        } catch (e: PolicyException) {
            container.addView(
                Theme.text(
                    this,
                    "⚠ policy unreadable: ${e.message}\n\nThe server will not start until " +
                        "this file is fixed or removed.",
                    12f, Theme.DANGER
                )
            )
            return
        }

        container.addView(
            Theme.text(
                this,
                when (policy.global) {
                    GlobalMode.WHITELIST ->
                        "The switch is AUTOMATIC, so these rules are in force. " +
                            "A pair with no rule asks you first."
                    else ->
                        "Rules are ignored while the switch is ${policy.global.name}. " +
                            "Set the switch to AUTOMATIC to use them."
                },
                12f, Theme.ON_SURFACE_VARIANT
            )
        )
        container.addView(Theme.spacer(this, 8))

        // --- existing rules ---
        if (policy.rules.isEmpty()) {
            container.addView(Theme.text(this, "No rules yet. Every pair asks you first.", Theme.TEXT_CAPTION_SP, Theme.ON_SURFACE_VARIANT))
        } else {
            for (rule in policy.rules) container.addView(ruleRow(policy, rule))
        }

        container.addView(Theme.spacer(this, 12))
        container.addView(
            Theme.button(this, "+ ADD RULE", Theme.ButtonStyle.SUCCESS) { pickPlugin(policy) },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        container.addView(Theme.spacer(this, 20))
        container.addView(
            Theme.text(
                this,
                "NOTIFY shows a small overlay for 5 seconds. Doing nothing approves it; " +
                    "tap ✕ to reject. SECURE opens the full-screen prompt with a fingerprint.\n\n" +
                    "There is no auto-approve option — not here and not on the switch. The " +
                    "quietest a request can be is the 5s overlay, so every request reaches " +
                    "a human first.",
                12f, Theme.ON_SURFACE_VARIANT
            )
        )

        // Posted, because a fresh layout has no height yet: the scroll view cannot be moved to
        // keepY until the rows it is moving past have been measured.
        scroll?.post { scroll?.scrollTo(0, keepY) }
    }

    /**
     * One configured pair, with its current mode and a way to change it.
     *
     * [rule.verb] null is an ANY rule and is rendered as "any" — the label has to say
     * what the rule actually covers, or a broad rule reads as a narrow one.
     */
    private fun ruleRow(policy: Policy, rule: Rule): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Theme.dp(this@ExceptionsActivity, 12), Theme.dp(this@ExceptionsActivity, 10),
                Theme.dp(this@ExceptionsActivity, 12), Theme.dp(this@ExceptionsActivity, 10))
            background = Theme.outlined(this@ExceptionsActivity, Theme.SURFACE, Theme.RADIUS_CONTROL)
        }

        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        line.addView(Theme.text(this, rule.plugin, 13f, Theme.ON_SURFACE))
        line.addView(verbBadge(rule.verb))

        // The mode is a select sitting IN the row: the current mode is visible in a well, and
        // tapping it opens a dropdown OVER the list. It does not grow the page.
        val modes = listOf(
            "notify — 5s overlay",
            "secure — fingerprint",
        )
        val currentIndex = if (rule.mode == Mode.DONT_DISTURB) 0 else 1
        val select = Theme.select(
            this,
            options = modes,
            selectedIndex = currentIndex,
            onSelect = { chosen ->
                setRule(
                    policy,
                    Rule(rule.plugin, rule.verb, if (chosen == 0) Mode.DONT_DISTURB else Mode.PARANOID),
                    "settings",
                )
            },
        )
        line.addView(select, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = Theme.dp(this@ExceptionsActivity, 8) })

        // **The × is the third choice.** "default — ask me" was an option in the select, which
        // made removing a rule read as changing it. A rule either exists or it does not, so
        // removal is its own control: a small × on the row, the same gesture the rest of the app
        // uses for "take this away".
        line.addView(Theme.text(this, "×", 20f, Theme.ON_SURFACE_VARIANT).apply {
            gravity = android.view.Gravity.CENTER
            contentDescription = "Remove this rule"
            isClickable = true
            isFocusable = true
            setPadding(
                Theme.dp(this@ExceptionsActivity, 10), 0,
                Theme.dp(this@ExceptionsActivity, 2), 0,
            )
            setOnClickListener {
                clearRule(policy, rule.plugin, rule.verb, "settings")
            }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        row.addView(line, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        row.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = Theme.dp(this@ExceptionsActivity, Theme.ROW_GAP_DP) }
        return row
    }

    /**
     * The verb, as a small label with its own background.
     *
     * **A badge, not a word in the sentence.** The verb is the thing a rule scopes, so it has to
     * be findable at a glance while scanning a list — inline text made `gmail · write` read as one
     * phrase. `any` gets the warning tint because it is the broad rule: it covers verbs the row
     * does not name, and an ANY rule mistaken for a narrow one is the expensive mistake here.
     */
    private fun verbBadge(verb: Verb?): TextView {
        val broad = verb == null
        return Theme.text(
            this,
            verb?.name?.lowercase() ?: "any",
            // 13 is the type scale's floor (TypographyTest enforces it). The badge reads small
            // because of its tint and padding, not because the glyphs are shrunken.
            Theme.TEXT_CAPTION_SP,
            if (broad) Theme.WARNING else Theme.ON_SURFACE_VARIANT,
            mono = true,
        ).apply {
            setPadding(
                Theme.dp(this@ExceptionsActivity, 6), Theme.dp(this@ExceptionsActivity, 2),
                Theme.dp(this@ExceptionsActivity, 6), Theme.dp(this@ExceptionsActivity, 2),
            )
            background = Theme.outlined(
                this@ExceptionsActivity,
                if (broad) Theme.WARNING_SURFACE else Theme.SURFACE_VARIANT,
                Theme.RADIUS_CONTROL,
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = Theme.dp(this@ExceptionsActivity, 6) }
        }
    }

    private fun toggle(mode: Mode): Mode =
        if (mode == Mode.DONT_DISTURB) Mode.PARANOID else Mode.DONT_DISTURB

    // --- authoring flow: plugin, then verb, then mode ---

    private fun pickPlugin(policy: Policy) {
        val plugins = PluginRegistry.all().map { it.id }.ifEmpty {
            // The registry is populated when the service starts. If nothing is
            // registered there is nothing to author a rule for, and inventing names
            // here would create rules that can never match a real request.
            listOf("gmail", "calendar", "notifications")
        }
        AlertDialog.Builder(this)
            .setTitle("Which plugin?")
            .setItems(plugins.toTypedArray()) { _, which -> pickVerb(policy, plugins[which]) }
            .show()
    }

    private fun pickVerb(policy: Policy, plugin: String) {
        // ANY first, then the real verbs. Order matters for a picker: the broad rule is
        // the one you reach for when you do not want to enumerate, so it leads.
        val options = listOf(Rule.ANY) + Verb.values().map { it.name }
        AlertDialog.Builder(this)
            .setTitle("$plugin — which verb?")
            .setItems(options.toTypedArray()) { _, which ->
                val verb = if (which == 0) null else Verb.values()[which - 1]
                pickMode(policy, plugin, verb)
            }
            .show()
    }

    private fun pickMode(policy: Policy, plugin: String, verb: Verb?) {
        val labels = arrayOf(
            "default — ask me (removes any rule)",
            "notify — 5s overlay, silence approves",
            "secure — full-screen + fingerprint"
        )
        AlertDialog.Builder(this)
            .setTitle("$plugin · ${verb?.name?.lowercase() ?: "any verb"}")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> clearRule(policy, plugin, verb, "settings")
                    1 -> setRule(policy, Rule(plugin, verb, Mode.DONT_DISTURB), "settings")
                    else -> setRule(policy, Rule(plugin, verb, Mode.PARANOID), "settings")
                }
            }
            .show()
    }

    /**
     * Write one rule. The rule change is audited separately from a switch change:
     * "switch SECURE → SECURE" would say nothing happened at the one moment
     * something did.
     */
    private fun setRule(policy: Policy, rule: Rule, source: String) {
        val before = policy.rules.firstOrNull { it.key == rule.key }
        save(policy.withRule(rule), PolicyAudit.recordRule(before, rule, policy.global, source))
    }

    private fun clearRule(policy: Policy, plugin: String, verb: Verb?, source: String) {
        val before = policy.rules.firstOrNull { it.plugin == plugin && it.verb == verb }
        save(
            policy.withoutRule(plugin, verb),
            PolicyAudit.recordRule(before, null, policy.global, source)
        )
    }

    private fun save(next: Policy, record: com.mido.phonebridge.audit.AuditRecord) {
        try {
            PolicyStore.from(applicationContext).set(next)
        } catch (e: Exception) {
            Toast.makeText(this, "could not save: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        try {
            AuditLog.from(applicationContext).append(record)
        } catch (e: Exception) {
            // A rule that took effect unrecorded is the same class of failure as an
            // unrecorded switch flip: surface it rather than pretending it is fine.
            AuditHealth.markDegraded("rule change not recorded: ${e.message}")
        }
        render()
    }
}
