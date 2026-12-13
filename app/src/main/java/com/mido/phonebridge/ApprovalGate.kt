package com.mido.phonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.mido.phonebridge.core.PluginError
import com.mido.phonebridge.core.Verb
import com.mido.phonebridge.policy.GlobalMode
import com.mido.phonebridge.policy.Mode
import com.mido.phonebridge.policy.Rule
import com.mido.phonebridge.policy.exceptionModeFor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The security gate. Every HTTP request must call await() and get a human
 * approve/deny before anything is read or executed.
 *
 * A request posts a full-screen-intent notification. The ApprovalActivity
 * renders details and calls approve()/deny(). On timeout -> deny.
 */
object ApprovalGate {
    private const val TAG = "ApprovalGate"

    const val CHANNEL_ID = "approval"

    /**
     * How long the human has to decide, in seconds.
     *
     * **Ninety, because DENY now has a reason sheet behind a long-press.** Sixty was enough
     * for one tap; a long-press, a sentence and a submit is not a sixty-second thought, and a
     * window that expires under the thumb makes the reason usable only when it was never
     * needed.
     *
     * **One number, not two.** The auto-deny latch, the draining bar and `/help` all read this
     * constant, so the bar cannot disagree with the deadline — the failure mode that a second
     * "display" number always eventually produces. Every modal gets the same window whether or
     * not the sheet is ever opened: a deadline that moves would have to wake a latch that is
     * already waiting, which is a loop and a second source of truth for "time left" in exchange
     * for thirty seconds nobody was using.
     */
    const val TIMEOUT_SECONDS = 90L

    /**
     * How long past its own budget a summary may still report as Loading before the gate
     * declares it failed.
     *
     * Positive so a fetch that answers at exactly its budget is not killed by scheduling
     * jitter — the summary should win a photo finish. Small, because everything past the
     * budget is time the human spends staring at disabled buttons with no way to decide.
     */
    const val AI_DEADLINE_SLACK_MS = 2_000L

    /**
     * How a request left the gate. Returned, never thrown: the caller has to write
     * an audit record for every outcome, and an exception path is a place a record
     * gets forgotten. One call site today, and R2 (the `OFF` switch, removed in 0.12.0)
     * and R3 (`NOTIFY` has a different clock) both needed a gate that just hands back an
     * answer.
     */
    sealed class GateResult {
        /** The human approved (biometric included, when required). */
        data class Approved(
            val enqueuedAt: Long,
            val shownAt: Long,
            val decidedAt: Long,
            val queueDepth: Int
        ) : GateResult()

        /**
         * The human tapped DENY.
         *
         * [reason] is the text they typed in the reason sheet, or null for a plain one-tap
         * deny. It travels to the caller in the 403 `detail`, which is why it is on the result
         * rather than only in the audit record: a reason the requesting agent cannot read is a
         * reason nobody acts on. Null means "no reason given", never an empty string — the
         * submit control refuses an empty field, so the two cases cannot be confused.
         */
        data class Denied(
            val enqueuedAt: Long,
            val shownAt: Long,
            val decidedAt: Long,
            val queueDepth: Int,
            val reason: String? = null,
        ) : GateResult()

        /** Nobody decided inside the window. Automatically denied. */
        data class TimedOut(
            val enqueuedAt: Long,
            val shownAt: Long,
            val expiredAt: Long,
            val queueDepth: Int
        ) : GateResult()

        /**
         * The human approved AND typed the password this request needs.
         *
         * Distinct from [Approved] because the caller has one more thing to do: feed the
         * password to the command's stdin. It is carried on the result rather than read
         * from the pending request so the dispatcher can zero it at the single place that
         * consumes it — a value with two owners is a value that never gets wiped.
         */
        data class ApprovedWithPassword(
            val password: CharArray,
            val enqueuedAt: Long,
            val shownAt: Long,
            val decidedAt: Long,
            val queueDepth: Int
        ) : GateResult()

        /**
         * The human tapped the exception button: the request is approved AND an exception
         * was written for its pair.
         *
         * Distinct from [Approved] because the caller has one more job — persist the rule.
         * The decision and the policy change are ONE tap, so the write and the record
         * happen together at the single dispatch site, never in the UI.
         */
        data class ApprovedWithException(
            val rule: Rule,
            val enqueuedAt: Long,
            val shownAt: Long,
            val decidedAt: Long,
            val queueDepth: Int
        ) : GateResult()
    }

    /**
     * The state of this request's AI summary.
     *
     * The modal appears BEFORE the model answers (Mido, 2026-10-19: the buttons enable on
     * the fetch, not on a fixed timer), so "is there a summary yet" has to be readable
     * while the human is looking at the prompt. The Activity reads it live on its own tick,
     * the same way it reads [waitingBehindCurrent] — one live source rather than a value
     * pushed at build time, which would be stale the instant it mattered.
     */
    sealed class AiState {
        /** The fetch is running. Buttons stay disabled and the UI shows it is working. */
        object Loading : AiState()

        /** The model answered. Buttons enable now, and the clock starts. */
        class Ready(val summary: com.mido.phonebridge.ai.RequestSummary) : AiState()

        /**
         * The model is present but this call failed.
         *
         * The modal is UNLOCKED and the failure is shown (Mido, 2026-10-19: *"if AI fails
         * show error but unlock modal for user"*). This is not a weakening of fail-hard:
         * a MISSING model still refuses the whole bridge with `503` before a modal is ever
         * built. This is the transient case — one call failed on a model that is installed
         * and proven — and a human staring at dead buttons because of it is a dead end,
         * not a safety property. Nothing is cached, so the next request tries again.
         */
        class Failed(val detail: String) : AiState()

        /** The route declares `aiSummary = false`: there is nothing to wait for. */
        object NotNeeded : AiState()
    }

    /**
     * One labelled row in the modal: a short label and its value, plus an optional
     * style hint so a plugin never has to teach the Activity about itself. The
     * Activity renders rows and nothing else — it has no idea whether the data came
     * from a notification, Gmail, or Calendar.
     */
    class Row(
        val label: String,
        val value: String,
        val style: Style = Style.NORMAL,
        /**
         * A second line under [value], drawn smaller.
         *
         * The exact target behind a friendly name — `ahmed@100.99.67.14:22` under `evox2`. A
         * renderer weights the two so the pairing is obvious without a second label competing
         * for the reader's attention.
         */
        val detail: String = "",
    ) {
        enum class Style {
            /** Ordinary value, body text colour. */
            NORMAL,
            /** Monospace + selectable — ids, addresses, raw targets. */
            MONO,
            /** Long free text (a message body, an event description): full, wrapped. */
            LONG,
            /** A consequence the human must not miss (mutating target). */
            WARN,
            /**
             * A shell command: monospace, syntax-coloured, broken at token boundaries.
             *
             * Distinct from [LONG] on purpose. `LONG` is prose and renders in the handwritten
             * face — right for a message body, unreadable for a command. This is the style the
             * SSH card asks for, and the Activity is the only place that knows how to draw it
             * (it owns the palette; the library emits zsh style keys, not colours).
             */
            CODE,
            /**
             * A JSON body: monospace, pretty-printed, syntax-coloured, `\/` removed.
             *
             * Display only. The string that is sent or stored is never touched — this only
             * decides how a copy of it is drawn. The Activity owns the palette; the detector
             * lives in [com.mido.phonebridge.ui.JsonCode].
             */
            JSON
        }
    }

    /**
     * A titled group of rows. Sections are the only structure the modal knows;
     * plugins compose them freely. A section with no rows must never be rendered
     * (an empty header is a defect).
     */
    class Section(
        val title: String,
        val rows: List<Row>
    )

    /**
     * The modal's exception offer: the rule to write for THIS request's pair, plus the
     * label for the button.
     *
     * Carrying the finished [rule] (rather than the pair, leaving the UI to assemble one)
     * is deliberate: the Activity then does no policy reasoning at all — it renders
     * [label] and hands [rule] back. Every decision about what the exception MEANS stays
     * on the gate/dispatch side, where it is unit-tested and audited.
     */
    class ExceptionOffer(val rule: Rule, val label: String)

    /**
     * The exception the modal may offer for this request, or null when it must not.
     *
     * **Only under `WHITELIST`.** `resolve()` reads the rule table in that mode alone, so
     * under a forced `PARANOID`/`DONT_DISTURB` a written rule is inert — offering the button
     * there would be offering a tap that changes nothing. Rather than flip the switch behind
     * the human's back (Mido's call, 2026-10-19: *"it should work with automatic and that's
     * it"*), the offer is simply absent and the button does not render.
     *
     * **Never for a request that needs a password.** The exception button approves through
     * [resolveWithException], which carries no password: offering it on a sudo modal let one
     * tap approve with an empty field, skipping the password path entirely, and write a rule
     * that relaxes the whole plugin/verb pair from a prompt the human opened for one sudo
     * command. A password request is approvable only through APPROVE + the typed password.
     *
     * Lives here rather than in the dispatcher so the password rule and the mode rule cannot
     * drift apart: this is the single place that decides whether the button may exist.
     *
     * The mode is the OTHER one — see [exceptionModeFor] — so the label always names the
     * behaviour the tap will produce.
     */
    fun exceptionOfferFor(
        globalMode: GlobalMode,
        plugin: String,
        verb: Verb,
        resolvedMode: Mode,
        needsPassword: Boolean,
        /**
         * The route demands a live finger on every approval.
         *
         * **Then no exception may be offered, and the reason is the same as [needsPassword]'s.**
         * An exception tap writes a rule that makes this `plugin × verb` DONT_DISTURB from then on —
         * so one tap here would let a FUTURE card for the same route be approved without a finger,
         * silently undoing the floor on the exact route that asked for it. The tap carries no scan,
         * so offering it would be a way around the requirement with a friendlier label.
         */
        requiresBiometric: Boolean = false
    ): ExceptionOffer? {
        if (needsPassword) return null
        if (requiresBiometric) return null
        if (globalMode != GlobalMode.WHITELIST) return null
        val exceptionMode = exceptionModeFor(resolvedMode)
        return ExceptionOffer(
            rule = Rule(plugin, verb, exceptionMode),
            // **The label names the OUTCOME, not the mode.** "ALWAYS NOTIFY" read as jargon:
            // NOTIFY is an internal mode name, and "always notify me" says nothing about what
            // the human will actually get. Mido, 2026-11-15: *"change Always notify button text,
            // it's not clear"*. So it says what happens next time: a card, or an ask.
            label = if (exceptionMode == Mode.DONT_DISTURB) "USE CARD FROM NOW ON" else "ASK FROM NOW ON"
        )
    }

    /**
     * Everything the modal needs to state, in human terms, exactly what is being
     * requested. Built from the RESOLVED action + live notification, never from
     * the raw request, so the modal can't understate what will happen.
     *
     * The gate's own chrome (requester, account, action label, countdown, buttons)
     * is fixed and identical on every route. Plugins contribute [sections] only.
     */
    class ApprovalView(
        val requester: String,
        val account: String,
        val actionLabel: String,
        val appLabel: String,
        val notifTitle: String,
        val notifSender: String,
        val notifText: String,
        val messageCount: Int,
        val replyText: String?,
        /** Other action buttons available on the same notification (labels). */
        val options: List<String> = emptyList(),
        /** Optional query filters the request carried (e.g. count/package). */
        val filters: Map<String, String> = emptyMap(),
        /**
         * Verbatim target fields for a mutating route (send/trash/modify), exactly
         * as sent, structured as labelled rows so each fact is readable on its own
         * line. Never reformatted or summarised: the human approves the real target,
         * and a crafted body must not look benign in the popup.
         *
         * Kept as a plain list of rows; [sections] is the general form and this
         * remains for callers that only need the target block.
         */
        val destructive: List<Row> = emptyList(),
        /**
         * The plugin-facing content: ordered sections of rows rendered by the same
         * component for every route. When empty, the Activity falls back to the
         * named fields above (notifications keep their current rendering).
         */
        val sections: List<Section> = emptyList(),
        /**
         * True when the modal must bind APPROVE to a biometric confirmation. Set by
         * the GATE, never decided by the Activity: the UI renders the flag, it does
         * not compute it — same principle as the rows. Currently TRUE for EVERY
         * request, reads included (biometric is part of the modal for now).
         */
        val requiresBiometric: Boolean = true,
        /**
         * The third-button offer, or null when the modal must not offer one.
         *
         * Decided by the GATE, rendered by the Activity — same split as
         * [requiresBiometric]. It is non-null only when the switch is `AUTOMATIC`,
         * because that is the only mode that reads the rule table: under a forced
         * `SECURE`/`NOTIFY` a written rule is inert, so offering the button there would
         * be offering a tap that changes nothing.
         */
        val exceptionOffer: ExceptionOffer? = null,
        /**
         * True when the modal must collect a password from the human.
         *
         * Decided by the GATE, rendered by the Activity — same split as
         * [requiresBiometric]. A route that needs a password is forced to `SECURE` by
         * the dispatcher, so this is never true on a `NOTIFY` card: there is no Activity
         * there and a five-second silence cannot type a password.
         */
        val needsPassword: Boolean = false,
        /** Seconds until auto-deny, for the countdown UI. */
        val timeoutSeconds: Long = TIMEOUT_SECONDS,
        // NOTE: there are no AI fields here any more. The summary arrives AFTER this view is
        // built (Mido, 2026-10-19), so it cannot be part of it — a field that is always blank
        // by construction is a field that lies about what the view knows. The modal renders
        // the AI live from ApprovalGate.currentAiState() instead.
    )

    private val seq = AtomicLong(1000)

    /** A pending request waiting for the human. */
    class Pending(
        val requestId: Long,
        val latch: CountDownLatch,
        val detail: org.json.JSONObject? = null,
        val view: ApprovalView? = null,
        val remote: String = "",
        val endpoint: String = "",
        val summary: String = "",
        val account: String = "—",
        /** When the 60s clock started. Kept on the pending request (not stamped
         *  per-intent) so a re-show on return to the app reuses the ORIGINAL
         *  deadline rather than restarting a fresh window. */
        val createdAtMs: Long = System.currentTimeMillis(),
        /** When the popup actually appeared (the clock the human saw). */
        @Volatile var shownAtMs: Long = 0L,
        /** Requests already waiting behind this one when it enqueued. */
        val queueDepthAtEnqueue: Int = 0,
        /**
         * Facts for the AI fetch, or null when the route declares `aiSummary = false`.
         * Null is the ONLY reason there is no summary — it is not a failure signal.
         */
        val aiFacts: com.mido.phonebridge.ai.RequestFacts? = null,
        /** How long the fetch may take before the buttons enable regardless. */
        val aiFetchCapMs: Long = com.mido.phonebridge.ai.SummaryProvider.SECURE_BUDGET_MS,
        /**
         * Live summary state, read by the Activity each tick. Starts Loading when a fetch
         * is coming, and is set to NotNeeded at post time when it is not.
         */
        @Volatile var aiState: AiState = AiState.Loading,

        /**
         * When [startAiFetch] actually began, or 0 before it did.
         *
         * Exists so the Loading deadline is measured from the real start rather than from
         * `shownAtMs`: the fetch begins when the request becomes the one on screen, which can
         * be seconds after the modal object was built, and timing from the wrong zero would
         * expire a fetch that had not started yet.
         */
        @Volatile var fetchStartedAtMs: Long = 0L,
        /**
         * When the decision buttons went live — the instant the human could actually
         * decide. 0 until then, which is the UI's signal to show the loading state instead
         * of a countdown.
         *
         * The 60s clock runs from HERE, not from [createdAtMs] (Mido, 2026-10-19: *"60 at
         * enable"*). Otherwise a slow model would spend the human's decision time before
         * they could use any of it.
         */
        @Volatile var enabledAtMs: Long = 0L,
        @Volatile var decidedAtMs: Long = 0L,
        @Volatile var approved: Boolean? = null,
        /**
         * Set when the human tapped the exception button: the exact rule to persist for
         * this request's pair. Carried on the pending request so [await] can hand it to
         * the caller, which is the ONLY place policy is written. Non-null implies
         * [approved] is true — the tap approves and writes in one gesture.
         */
        @Volatile var exceptionRule: Rule? = null,

        /**
         * The text the human typed in the reason sheet, or null for a plain deny.
         *
         * Written by [resolveWithReason], carried here so the single return site in [await]
         * can put it on [GateResult.Denied]. Like [exceptionRule], this is the Activity
         * SIGNALLING a choice, not the UI writing anything: the caller decides what to do with
         * it.
         */
        @Volatile var denyReason: String? = null,

        /**
         * True when this request cannot proceed without a password the human types.
         *
         * Distinct from [requiresBiometric]: a fingerprint proves presence, a password
         * proves knowledge, and this request needs the second one because sudo does.
         */
        val needsPassword: Boolean = false,

        /**
         * The typed password, or null.
         *
         * A `CharArray` because a `String` cannot be wiped: it would sit in the heap
         * until the collector got round to it. The Activity fills this on approve, the
         * dispatcher reads it once and zeroes it, and nothing else may touch it — it is
         * never logged, never audited and never sent over HTTP.
         */
        @Volatile var password: CharArray? = null
    ) {
        /**
         * The longest this request can legitimately take: the misclick guard, the fetch, then a
         * full window.
         *
         * Derived rather than hardcoded, so a fetch that is allowed to run long cannot
         * silently exceed the wait the server is doing on the other side of the latch.
         *
         * **The guard term is load-bearing, not padding.** The decision clock starts at
         * `enabledAtMs`, which is now at least `shownAtMs + MISCLICK_GUARD_MS`. Without adding
         * the guard here, a no-AI request would arm at +3s and then be given 60s of countdown —
         * 63s of legitimate life against a 60s latch. The caller would see a timeout at the exact
         * moment the human still had the guard left to decide, and the UI would show a window that
         * the server had already given up on.
         */
        fun maxWaitMs(): Long =
            ArmGuard.MISCLICK_GUARD_MS +
                if (aiFacts == null) TIMEOUT_SECONDS * 1000L
                else aiFetchCapMs + TIMEOUT_SECONDS * 1000L

        /**
         * When [latch.await] actually began waiting — the zero point of the countdown.
         *
         * Not `createdAtMs` (enqueue can be minutes before anything is shown) and not `shownAtMs`
         * (the head can be shown, then have its modal closed and reopened). This is the only
         * instant that means "from here, the request gets [maxWaitMs] and then gives up", so it is
         * the only honest reference for a dial that claims to show time left.
         *
         * 0 until the wait begins.
         */
        @Volatile var waitStartedAtMs: Long = 0L

        /** Milliseconds left before this request times out; 0 before the wait starts. */
        fun remainingMs(nowMs: Long): Long {
            val started = waitStartedAtMs
            if (started == 0L) return maxWaitMs()
            return (started + maxWaitMs() - nowMs).coerceAtLeast(0L)
        }
    }

    @Volatile
    private var current: Pending? = null

    /**
     * Install a Pending as the on-screen request, for tests only.
     *
     * A seam rather than reflection: [currentAiState] is now the place a stuck Loading is
     * detected, and that logic is only worth having if it can be exercised. Reaching it
     * through `post()` would need a real Activity, a notification channel and a screen —
     * which is precisely the setup that made this bug invisible for so long.
     *
     * Takes a nullable argument so a test can also clear the slot.
     */
    @androidx.annotation.VisibleForTesting
    internal fun setCurrentForTest(p: Pending?) {
        current = p
    }

    /**
     * FIFO queue of requests waiting for the human. The head is [current] (on
     * screen); the tail waits its turn. Sized by demand, no cap.
     */
    private val queue = java.util.ArrayDeque<Pending>()

    /**
     * Live count of requests waiting behind the one on screen. Read by the modal
     * on every countdown tick, so the label is correct the instant a follower
     * queues — never a value sampled once at enqueue time (that snapshot was 0
     * for a request that became head while the follower was still arriving, so
     * the label never appeared).
     */
    fun waitingBehindCurrent(): Int = synchronized(this) { (queue.size - 1).coerceAtLeast(0) }

    /**
     * The head request's countdown, as `(remainingMs, totalMs)`, or null when nothing waits.
     *
     * **The gate owns the clock; the tip only reads it.** The alternative — the overlay starting
     * its own timer when it shows — is wrong in three ways that all make the dial lie:
     *
     *  - it assumed a 60s window, while the latch actually waits `maxWaitMs()`, which adds the
     *    misclick guard and the AI fetch budget. The dial would empty seconds before the request
     *    actually expired.
     *  - the tip is destroyed and recreated whenever the sheet opens and is folded back, and a
     *    fresh timer would jump the dial back to full on a request that had already been waiting.
     *  - with a queue, the head changes while the tip survives, so the dial must retarget without
     *    the overlay being told.
     *
     * Reading the live value every tick fixes all three by construction rather than by being
     * careful in three places.
     */
    fun headCountdown(nowMs: Long = System.currentTimeMillis()): Pair<Long, Long>? {
        val p = synchronized(this) { current } ?: return null
        return Pair(p.remainingMs(nowMs), p.maxWaitMs())
    }

    /** Notify after membership settles. Never called under the gate lock. */
    private fun publishPending() {
        PendingDecisionChanges.publish(pendingSnapshots() +
            com.mido.phonebridge.notify.NotifyOverlay.pendingSnapshots())
    }

    /** Display-only copies, FIFO. Never exposes a Pending, latch or resolver. */
    fun pendingSnapshots(): List<PendingDecisionSnapshot> = synchronized(this) {
        queue.map { pending ->
            PendingDecisionSnapshot(
                id = "secure-${pending.requestId}",
                caller = pending.view?.requester?.ifBlank { pending.remote } ?: pending.remote,
                action = pending.view?.actionLabel?.ifBlank { pending.summary } ?: pending.summary,
                endpoint = pending.endpoint,
                verb = endpointVerb(pending.endpoint),
                state = if (current?.requestId == pending.requestId) "On the approval sheet" else "Waiting in line",
                enqueuedAtMs = pending.createdAtMs,
                awaitingSinceMs = pending.createdAtMs,
            )
        }
    }

    private fun endpointVerb(endpoint: String): String = when {
        endpoint.startsWith("GET ") -> "Read"
        endpoint.startsWith("DELETE ") -> "Delete"
        endpoint.startsWith("POST ") || endpoint.startsWith("PUT ") ||
            endpoint.startsWith("PATCH ") -> "Write"
        else -> "Request"
    }

    /** How many requests are waiting behind the one on screen (0 when none). */
    private fun waitingBehind(): Int = waitingBehindCurrent()

    /** Full detail JSON for the currently pending request, for the UI. */
    fun currentDetailJson(): String? = current?.detail?.toString(2)

    /** Structured WHAT/ON payload for the currently pending request, if any. */
    fun currentView(): ApprovalView? = current?.view

    /**
     * The live summary state for the request on screen.
     *
     * NotNeeded when nothing is pending, so a stale modal cannot show a loading state for
     * a request that is already gone.
     */
    fun currentAiState(): AiState {
        val p = current ?: return AiState.NotNeeded
        val state = p.aiState
        if (state !is AiState.Loading) return state

        // **A LOADING STATE WITH NO DEADLINE IS A DEAD END.** `aiState` starts as Loading and
        // only [startAiFetch] ever moves it, from inside a worker thread. Anything that kills
        // that thread before its own try block — or leaves it parked on something the model's
        // internal budget does not cover — leaves the modal saying "summarising…" with disabled
        // buttons and no way out. The human cannot even deny: the buttons are dead.
        //
        // This is the same defect the NOTIFY card had (fixed 0.43.68 by giving its tick a
        // deadline), and it is worth stating why the fix lives HERE rather than in the
        // Activity's tick: the Activity is one of several readers, and a bound enforced by
        // whichever UI happens to poll would be absent for every other reader. The state
        // accessor is the single place a reader can get a Loading that has expired.
        val startedAt = p.fetchStartedAtMs
        if (startedAt > 0L) {
            val elapsed = System.currentTimeMillis() - startedAt
            if (elapsed > p.aiFetchCapMs + AI_DEADLINE_SLACK_MS) {
                com.mido.phonebridge.Debug.log(
                    "approval[${p.requestId}] summary still Loading after ${elapsed}ms " +
                        "(cap ${p.aiFetchCapMs}ms); unlocking the modal with a stated failure"
                )
                // Not a silent downgrade: the modal shows this, and the buttons unlock so the
                // human can still decide. Same shape as a normal Failed, so nothing downstream
                // needs to know this one came from a watchdog.
                val failed = AiState.Failed(
                    "the model did not answer within " +
                        com.mido.phonebridge.ai.SummaryFailure.humanMs(p.aiFetchCapMs)
                )
                p.aiState = failed
                if (p.enabledAtMs == 0L) {
                    p.enabledAtMs = ArmGuard.armAt(p.shownAtMs, System.currentTimeMillis())
                }
                return failed
            }
        }
        return state
    }

    /** When the on-screen request's buttons went live, or 0 while still loading. */
    fun currentEnabledAtMs(): Long = current?.enabledAtMs ?: 0L

    /**
     * Is [requestId] still the request on screen and undecided?
     *
     * The modal polls this so it can dismiss ITSELF when the gate gives up (the latch
     * expired, or the request was replaced). Without it a loading modal has no countdown
     * to run out and would sit there forever after the server had already answered.
     */
    fun isCurrent(requestId: Long): Boolean {
        val p = current ?: return false
        return p.requestId == requestId && p.approved == null
    }

    /**
     * Put the modal back on screen for the currently pending request. Called when
     * the human returns to the app (MainActivity.onResume). Why it is needed: the
     * approval runs in its OWN recents-hidden task (taskAffinity="",
     * excludeFromRecents=true), so returning via the launcher icon lands on
     * MainActivity — a different screen that knows nothing about the request — and
     * the modal would otherwise sit stranded until its window expires.
     *
     * Rebuilds the SAME intent (original id + original clock), so the countdown
     * continues where it left off. Returns false (no-op) when nothing is waiting,
     * or when the head request has ALREADY been decided and is merely awaiting
     * cleanup — never re-show a request that is already resolved.
     */
    fun relaunchCurrent(ctx: Context): Boolean {
        val p = current ?: return false
        if (p.approved != null) return false
        return try {
            ctx.startActivity(buildApprovalIntent(ctx, p))
            true
        } catch (e: Exception) {
            android.util.Log.w("ApprovalGate", "relaunch failed: ${e.message}")
            false
        }
    }

    /**
     * Called by ApprovalActivity once the human decides.
     *
     * **Refuses an approval for a request that needs a password.** Such a request may only be
     * approved through [resolveWithPassword]; approving it here would let the command reach
     * sudo with nothing on its stdin. Enforced at the gate, not only by the disabled button,
     * so no UI path can approve around the password. A DENY is always accepted.
     */
    fun resolve(requestId: Long, approved: Boolean): Boolean {
        val p = current ?: return false
        if (p.requestId != requestId) return false
        // **Refuses an approval for a request that needs a password.** Such a request may only
        // be approved through [resolveWithPassword]; approving it here would let the command
        // reach sudo with nothing on its stdin. Enforced at the gate, not only by the disabled
        // button, so no UI path can approve around the password. A DENY is always accepted.
        if (approved && p.needsPassword) return false
        p.approved = approved
        p.decidedAtMs = System.currentTimeMillis()
        p.latch.countDown()
        return true
    }

    /**
     * Called by ApprovalActivity when the human submits the reason sheet: deny this request and
     * carry their words back to the caller.
     *
     * **A reasoned deny is still a deny**, so it goes through the same latch and the same
     * `approved = false` as [resolve] — there is no second exit from the gate, and nothing here
     * can approve. [text] is refused when blank rather than stored, because an empty reason is
     * indistinguishable from "no reason" once it reaches the caller, and the sheet's own
     * button is disabled in that case. Refusing it here as well is the same rule enforced at
     * the boundary instead of only in the UI.
     */
    fun resolveWithReason(requestId: Long, text: String): Boolean {
        val p = current ?: return false
        if (p.requestId != requestId) return false
        val reason = text.trim()
        if (reason.isEmpty()) return false
        p.denyReason = reason
        p.approved = false
        p.decidedAtMs = System.currentTimeMillis()
        p.latch.countDown()
        return true
    }

    /**
     * Called by ApprovalActivity when the human taps the exception button: approve this
     * request AND write [rule] for its pair.
     *
     * The rule travels back on the pending request so the CALLER persists it — the
     * Activity renders and signals, it never writes policy. Same split as the modal rows
     * and [ApprovalView.requiresBiometric].
     */
    fun resolveWithException(requestId: Long, rule: Rule): Boolean {
        val p = current ?: return false
        if (p.requestId != requestId) return false
        // Defence in depth behind [exceptionOfferFor]: the exception tap carries no password,
        // so a request that needs one can never be approved through it, offer or not.
        if (p.needsPassword) return false
        p.exceptionRule = rule
        p.approved = true
        p.decidedAtMs = System.currentTimeMillis()
        p.latch.countDown()
        return true
    }

    /**
     * Called by ApprovalActivity when the human approves a request that needs a password.
     *
     * **The password is copied and the caller's array is wiped immediately.** The Activity
     * holds the chars only long enough to hand them over; keeping them there would leave a
     * second live copy in a finishing Activity's memory. The gate owns the copy from here
     * until [await] hands it to the dispatcher, which wipes it again after the handler runs.
     *
     * Refuses when the request does not actually need a password — a mismatch here would
     * mean the modal collected one for a request that never asked, and silently attaching
     * it would feed a secret to a command that does not use sudo.
     */
    fun resolveWithPassword(requestId: Long, password: CharArray): Boolean {
        val p = current ?: return false
        if (p.requestId != requestId) return false
        if (!p.needsPassword) return false
        p.password = password.copyOf()
        p.approved = true
        p.decidedAtMs = System.currentTimeMillis()
        p.latch.countDown()
        return true
    }

    /**
     * Block until the human approves/denies. Throws on deny/timeout.
     */
    fun await(
        ctx: Context,
        remote: String,
        endpoint: String,
        summary: String,
        detail: org.json.JSONObject?,
        account: String = "—",
        view: ApprovalView? = null,
        /**
         * Facts to summarise, or null for a route that declares `aiSummary = false`.
         *
         * The fetch happens HERE rather than in the caller, because the modal must be
         * posted before the model answers and only the gate knows when the request
         * actually becomes the one on screen.
         */
        aiFacts: com.mido.phonebridge.ai.RequestFacts? = null,
        aiFetchCapMs: Long = com.mido.phonebridge.ai.SummaryProvider.SECURE_BUDGET_MS,
        /**
         * True when this request cannot proceed without a password typed at the modal.
         *
         * Passed by the dispatcher, which forces such a request to `SECURE` — a `NOTIFY`
         * card has no Activity to collect a keystroke in.
         */
        needsPassword: Boolean = false
    ): GateResult {
        val id = seq.incrementAndGet()

        // **FAIL FAST: a prompt that cannot reach the screen must refuse, not wait.**
        //
        // Reported 2026-11-11: *"i didn't get the modal!"* — `fullScreenIntent` was false and
        // the phone was in another app, so the Activity could not be raised. The request then
        // sat in the queue for the full 60s and answered `approval_timeout`, which reads as
        // "nobody answered" when the truth is "the prompt was never shown". A silent timeout
        // is the worst possible outcome: the human believes they were asked, and the caller
        // believes they were ignored.
        //
        // An overlay window (SYSTEM_ALERT_WINDOW) is what makes a background launch legal, and
        // full-screen intent is what lets the card cross a locked screen or another app. With
        // NEITHER, presenting is impossible — so answer immediately with the reason and the one
        // action that fixes it. The reference precondition is stated once, here, and applies to
        // every path that presents a modal.
        val presentation = PromptSurface.of(
            fullScreenIntent = canUseFullScreenIntent(ctx),
            overlayGranted = com.mido.phonebridge.ui.SystemAccess.overlayGranted(ctx),
        )
        if (presentation == PromptSurface.NONE) {
            Debug.log("gate: refusing — no way to present a prompt (fullScreenIntent=false, overlay=false)")
            throw PluginError(
                "prompt_unreachable",
                "This phone cannot display an approval prompt right now, so the request was " +
                    "refused instead of waiting 60s for an answer nobody could give. Fix: " +
                    PromptSurface.remedy(),
            )
        }

        val behind = synchronized(this) { (queue.size).coerceAtLeast(0) }
        val pending = Pending(
            requestId = id,
            latch = CountDownLatch(1),
            detail = detail,
            view = view,
            remote = remote,
            endpoint = endpoint,
            summary = summary,
            account = account,
            queueDepthAtEnqueue = behind,
            aiFacts = aiFacts,
            aiFetchCapMs = aiFetchCapMs,
            needsPassword = needsPassword
        )

        // Enqueue, then wait for OUR turn. A second concurrent request no longer
        // dies with a fake 408 (the old one-slot behaviour threw TimeoutException,
        // which lied: it had not timed out, another popup was simply open). It now
        // waits behind the current one and gets its own popup in arrival order.
        val shouldPost: Boolean = synchronized(this) {
            queue.addLast(pending)
            if (current == null) {
                current = pending
                true
            } else {
                false
            }
        }
        // Only the request that became head posts. Everyone waits on their latch.
        publishPending()
        try {
            if (shouldPost) {
                postApprovalNotification(ctx, pending)
            }
            // Stamped immediately before the wait, so the countdown and the latch share one zero
            // point. A dial derived from any other instant would drift from the actual deadline.
            pending.waitStartedAtMs = System.currentTimeMillis()
            val ok = pending.latch.await(pending.maxWaitMs(), TimeUnit.MILLISECONDS)
            val decidedAt = if (pending.decidedAtMs > 0) pending.decidedAtMs else System.currentTimeMillis()
            return when {
                !ok || pending.approved == null -> GateResult.TimedOut(
                    enqueuedAt = pending.createdAtMs,
                    shownAt = pending.shownAtMs,
                    expiredAt = decidedAt,
                    queueDepth = pending.queueDepthAtEnqueue
                )
                // The exception tap is checked FIRST: it also sets approved = true, so
                // testing `approved` first would silently downgrade it to a plain approval
                // and lose the rule the human asked for.
                // The password is checked BEFORE the plain approval for the same reason
                // the exception is: both also set `approved = true`, so testing that first
                // would silently downgrade the result and lose the secret the human typed.
                pending.approved == true && pending.password != null ->
                    GateResult.ApprovedWithPassword(
                        password = pending.password!!,
                        enqueuedAt = pending.createdAtMs,
                        shownAt = pending.shownAtMs,
                        decidedAt = decidedAt,
                        queueDepth = pending.queueDepthAtEnqueue
                    )
                pending.approved == true && pending.exceptionRule != null ->
                    GateResult.ApprovedWithException(
                        rule = pending.exceptionRule!!,
                        enqueuedAt = pending.createdAtMs,
                        shownAt = pending.shownAtMs,
                        decidedAt = decidedAt,
                        queueDepth = pending.queueDepthAtEnqueue
                    )
                pending.approved == true -> GateResult.Approved(
                    enqueuedAt = pending.createdAtMs,
                    shownAt = pending.shownAtMs,
                    decidedAt = decidedAt,
                    queueDepth = pending.queueDepthAtEnqueue
                )
                else -> GateResult.Denied(
                    enqueuedAt = pending.createdAtMs,
                    shownAt = pending.shownAtMs,
                    decidedAt = decidedAt,
                    queueDepth = pending.queueDepthAtEnqueue,
                    reason = pending.denyReason,
                )
            }
        } finally {
            // Remove ourselves, promote the next waiter, and post ITS popup.
            val next: Pending? = synchronized(this) {
                queue.remove(pending)
                if (current?.requestId == pending.requestId) {
                    current = queue.peekFirst()
                }
                if (current != null && current!!.requestId != pending.requestId) current else null
            }
            com.mido.phonebridge.notify.ApprovalTipOverlay.hide()
            com.mido.phonebridge.notify.ApprovalTipOverlay.clearAnnouncement()
            cancelNotification(ctx, id)
            if (next != null) {
                postApprovalNotification(ctx, next)
            }
            publishPending()
        }
    }

    private fun postApprovalNotification(
        ctx: Context,
        p: Pending
    ) {
        // The 60s clock and the audit's `shownAt` are the same instant: when the
        // human could first see this request. Stamped here, once, for the modal and
        // for the record.
        p.shownAtMs = p.createdAtMs

        // **NO POSTED NOTIFICATION.** Mido, 2026-11-03: *"I asked before NO NOTIFICATION when
        // showing the modal, it hides it and adds no value"*.
        //
        // It was posted purely to carry a full-screen intent that launches the Activity. That
        // intent then fired the Activity anyway, so the notification only ever existed for the
        // second it took to be replaced by the modal — and while it existed it occupied a
        // notification slot and showed a lock icon for a prompt the human was already reading.
        //
        // The launch below is a direct `startActivity`, which needs no notification at all: the
        // app holds SYSTEM_ALERT_WINDOW, which is a listed background-activity-start exemption.
        // Sound and haptics are fired explicitly further down, so removing the notification
        // does not silence the prompt either.

        // Sound and haptics fire where the request becomes VISIBLE, which is the tip overlay —
        // not here. Putting them here made only the first of a queue audible: a later request
        // reaches this point while a window is already on screen, and the branch below returns
        // early. See [ApprovalTipOverlay.show] for the one place that fires them now.

        val intent = buildApprovalIntent(ctx, p)

        // The summary fetch starts when this request becomes the one ON SCREEN — not at
        // enqueue. A queued request nobody can see yet has no business burning an
        // inference, and the human's clock has not started for it either.
        if (p.aiFacts == null) {
            p.aiState = AiState.NotNeeded
            // THE MISCLICK GUARD (Mido, 2026-10-21: *"when AI is disabled, we need the 3 seconds
            // protection again to avoid misclicking the dialog"*). With no summary to wait for,
            // this used to arm at `shownAtMs` — the instant the modal appeared. A tap already in
            // flight when the card arrives would land on APPROVE.
            //
            // `ArmGuard.armAt` rather than `shownAtMs + MISCLICK_GUARD_MS` inline: the AI path
            // below uses the same function, so the rule that decides when a human may agree to
            // something is
            // stated once. Applying it per-branch is how the two paths drift, and this project
            // has paid for exactly that (the audit flag honoured on one dispatch path only).
            p.enabledAtMs = ArmGuard.armAt(p.shownAtMs, p.shownAtMs)
        } else {
            startAiFetch(ctx, p)
        }

        // Belt-and-braces: also launch the approval activity directly. If the
        // OS honors the full-screen intent, this is a no-op (singleTop). If it
        // doesn't, this still puts the modal on screen instead of silently timing
        // out. On Android 10+ this background start is legal because the app holds
        // SYSTEM_ALERT_WINDOW (a listed background-activity-start exemption), and
        // the Full-screen popup toggle covers the FSI path on Android 14+.
        // **The request rests as an OVERLAY, not as an Activity.**
        //
        // An Activity pauses whatever is behind it, so a resting modal — however narrow and
        // translucent — froze the screen it was supposed to sit on top of. A system overlay window
        // does not: the app below keeps running and every touch outside the strip reaches it.
        //
        // So the flow is: the tip appears here, nothing else launches. Tapping it removes the
        // overlay and launches the Activity, which opens straight to the sheet. The Activity is
        // therefore only ever a modal again, which is what it is good at.
        if (com.mido.phonebridge.notify.ApprovalTipOverlay.isShowing) {
            Debug.log("gate: tip already showing; growing the stack")
            // A queued request only needs the stack to grow.
            com.mido.phonebridge.notify.ApprovalTipOverlay.show(
                ctx, 1 + waitingBehindCurrent(),
            )
            return
        }

        // A window is already on screen (the sheet is open): hand the request to IT. This is what
        // makes a queue of requests reachable — a fresh launch can land in another task and the
        // queued request then has no window to appear in.
        if (deliverToRunningWindow(ctx, intent)) return

        // Nothing is open: rest the request behind the tip. The Activity launches only when the
        // human touches it.
        Debug.log("gate: resting the request behind the tip")
        com.mido.phonebridge.notify.ApprovalTipOverlay.show(ctx, 1 + waitingBehindCurrent())
        // **Once per REQUEST.** `show` above is also the update path and runs on every queue tick,
        // so announcing from it made the arrival sound repeat while a request waited. Keyed on the
        // request id here, which names one arrival exactly once.
        com.mido.phonebridge.notify.ApprovalTipOverlay.announceArrival(ctx, p.requestId)
    }

    /**
     * Fetch the summary in the background, then unlock the modal.
     *
     * The modal is ALREADY on screen when this starts (Mido, 2026-10-19: the buttons enable
     * on the fetch, not on a fixed timer), so the human sees the real request immediately
     * instead of a blank wait.
     *
     * Two things happen when it finishes, and both matter:
     *  - **The buttons enable** ([Pending.enabledAtMs] is stamped). That is the only trigger
     *    now; the old flat arming delay is gone.
     *  - **The 60s clock starts** from that same instant, so a slow model never spends the
     *    human's decision time before they can act on it.
     *
     * A FAILURE also unlocks (see [AiState.Failed]): the modal states the error and lets the
     * human decide. That is not a weakening of fail-hard — a missing model still refuses the
     * whole bridge with 503 before any modal exists. This is one transient call failing on a
     * model that is installed and proven, and a human staring at dead buttons because of it
     * is a dead end rather than a safety property. Nothing is cached, so the next request
     * tries again.
     */
    private fun startAiFetch(ctx: Context, p: Pending) {
        val facts = p.aiFacts ?: return
        p.fetchStartedAtMs = System.currentTimeMillis()
        // Clear first: a reason left from the previous attempt would describe THIS failure
        // with yesterday's cause, which is the same lie as the old timeout fallback.
        com.mido.phonebridge.ai.SummaryFailure.clear()
        Thread({
            val result = try {
                com.mido.phonebridge.ai.AiGateway.summarize(ctx, facts, p.aiFetchCapMs)
            } catch (e: Exception) {
                Log.w(TAG, "summary fetch threw for id=${p.requestId}: ${e.message}")
                null
            }
            // The gate's own reason if it has one, else a plain statement. Never blank:
            // the modal has to say something, and "failed" with no cause is the dead end
            // this whole change exists to remove.
            // NO FALLBACK HERE. `SummaryFailure.take()` returns the reason the failing path
            // actually recorded, or an explicit "nobody stated a reason — this is a defect".
            // The old line was `lastEngineError.ifBlank { "did not answer within <cap>ms" }`,
            // and `lastEngineError` is only set by ENGINE faults — so a guard rejection, a
            // budget overrun and an unparseable reply ALL reported a timeout that never
            // happened. Mido, 2026-11-03: *"I got couldn't summarize in 10000ms but it was
            // never full 10 seconds"*. A wrong cause is worse than none: it aims the next
            // debugging session at the wrong subsystem.
            val failureDetail = if (result == null) com.mido.phonebridge.ai.SummaryFailure.take() else ""
            p.aiState = if (result != null) AiState.Ready(result) else AiState.Failed(failureDetail)
            // Same guard, applied to the moment the summary landed. A summary takes ~1.2s, so the
            // floor usually wins and the guard costs ~1.8s; a slow one is unaffected because
            // `armAt` only ever pushes the time LATER, never earlier.
            val readyAt = System.currentTimeMillis()
            p.enabledAtMs = ArmGuard.armAt(p.shownAtMs, readyAt)
            com.mido.phonebridge.Debug.log(
                "approval[${p.requestId}] AI ${if (result != null) "ready" else "FAILED"} " +
                    "in ${readyAt - p.shownAtMs}ms; buttons live at " +
                    "${p.enabledAtMs - p.shownAtMs}ms; clock starts"
            )
        }, "approval-ai-${p.requestId}").apply { isDaemon = true }.start()
    }

    /**
     * The ONE place the modal's intent is built. Both the post path and
     * [relaunchCurrent] go through here, so every modal carries the request id and
     * the ORIGINAL clock (p.createdAtMs). A re-show can therefore never present a
     * fresh, reset 60s window.
     */
    private fun buildApprovalIntent(ctx: Context, p: Pending): Intent =
        Intent(ctx, ApprovalActivity::class.java).apply {
            putExtra(ApprovalActivity.EXTRA_ID, p.requestId)
            putExtra(ApprovalActivity.EXTRA_REMOTE, p.remote)
            putExtra(ApprovalActivity.EXTRA_ENDPOINT, p.endpoint)
            putExtra(ApprovalActivity.EXTRA_SUMMARY, p.summary)
            putExtra(ApprovalActivity.EXTRA_ACCOUNT, p.account)
            putExtra(ApprovalActivity.EXTRA_TIMEOUT_SECONDS, p.view?.timeoutSeconds ?: TIMEOUT_SECONDS)
            putExtra(ApprovalActivity.EXTRA_CREATED_AT, p.createdAtMs)
            putExtra(ApprovalActivity.EXTRA_WAITING_BEHIND, waitingBehindCurrent())
            // **NEW_TASK without CLEAR_TASK, and that is the whole change.**
            //
            // The approval surface is one long-lived window: the next request is delivered to the
            // Activity already on screen through `onNewIntent`, so the wedge stack that shows the
            // queue survives the handover instead of dying with the window. `CLEAR_TASK` emptied
            // the task first, which destroyed the Activity and made the stack re-form from
            // nothing on every decision.
            //
            // `singleTop` in the manifest is what routes the launch to `onNewIntent` rather than
            // to a new instance; NEW_TASK stays because this is launched from a background
            // service, where a task is required. Nothing about the request's clock moves: the
            // intent still carries the ORIGINAL `createdAt`, and the deadline is read from the
            // gate, not from this Activity.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

    /**
     * The approval window currently on screen, if any.
     *
     * **Why a reference and not a launch flag.** The next request used to be handed over by
     * launching the Activity again with SINGLE_TOP and hoping the platform routed it to the
     * existing instance. With an empty `taskAffinity` and NEW_TASK required from a background
     * service, that second launch can land in a *different* task — so `singleTop` never fires,
     * `onNewIntent` never runs, and the queued requests simply never appear. Reported from the
     * device: three requests, only the first surfaced.
     *
     * A live reference to the one window that exists is the honest version: if it is on screen the
     * request goes straight into it; if it is not, the launch path is unchanged.
     */
    @Volatile
    private var runningWindow: java.lang.ref.WeakReference<ApprovalActivity>? = null

    /** Called by the Activity itself, so the gate never guesses which window is live. */
    fun registerWindow(activity: ApprovalActivity?) {
        runningWindow = activity?.let { java.lang.ref.WeakReference(it) }
    }

    /**
     * Hand [p]'s intent to the running window, or report that there was none.
     *
     * Must run on the main thread: it rebuilds the card.
     */
    private fun deliverToRunningWindow(ctx: Context, intent: Intent): Boolean {
        val activity = runningWindow?.get() ?: return false
        if (activity.isFinishing || activity.isDestroyed) return false
        // **Only if the sheet is actually ON SCREEN.** A stale reference to an Activity that is
        // paused behind another app would swallow the request: the tip is torn down and the human
        // sees nothing at all. `hasWindowFocus` is the honest test of "this window is the one being
        // looked at", and a paused Activity fails it.
        if (!activity.hasWindowFocus()) {
            Debug.log("gate: ignoring a window that is not on screen; resting the tip instead")
            return false
        }
        return try {
            activity.runOnUiThread { activity.onNewRequest(intent) }
            true
        } catch (e: Exception) {
            android.util.Log.w("ApprovalGate", "handover to the running window failed: ${e.message}")
            false
        }
    }

    /** Whether the app may post full-screen intents (Android 14+). */
    /**
     * Can this phone present an approval card at all?
     *
     * **One definition, used by the gate and by any route that needs to know before enqueueing.**
     * `POST /ssh/add` asks this to refuse with `prompt_unreachable` instead of spending a
     * fingerprint on a card that could never be drawn — and asking the same function the gate asks
     * is what stops the route's answer from disagreeing with what the modal actually does.
     */
    fun canPresentPrompt(ctx: Context): Boolean = PromptSurface.of(
        fullScreenIntent = canUseFullScreenIntent(ctx),
        overlayGranted = com.mido.phonebridge.ui.SystemAccess.overlayGranted(ctx),
    ) != null

    fun canUseFullScreenIntent(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true    // not a thing before 34
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.canUseFullScreenIntent()
    }

    private fun cancelNotification(ctx: Context, id: Long) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(id.toInt())
    }
}
