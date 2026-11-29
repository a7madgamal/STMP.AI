package com.mido.phonebridge

/**
 * What the phone may claim about the bridge, as a pure state machine.
 *
 * **Why it exists.** On 2026-11-29 the phone showed the server green while the tailnet address
 * answered `Connection refused`, with `tailscale status` reporting the device `active; direct` — the
 * host was reachable and the socket was not. The old predicate returned `true` whenever no probe had
 * run yet ("trust the bind") and was seeded `true` on a successful bind, so a service that bound and
 * then lost its address kept claiming health having never accepted one connection.
 *
 * **The rule:** green requires a successful connect that is still recent. "We have not checked" is
 * its own state, not a pass, and a rebind invalidates the old evidence because the old address's
 * success says nothing about the new one.
 *
 * Pure on purpose: the probe itself needs a socket and a thread, but the decision about what the
 * result MEANS is the part that was wrong, so it is the part that gets a unit test.
 */
object Liveness {

    enum class State(
        /** May the status surface paint green? */
        val isGreen: Boolean,
        /** Is this "not yet known" rather than "broken"? The wording differs. */
        val isPending: Boolean,
    ) {
        /** Bound, but no successful connect since the bind. Not a failure — not yet a fact. */
        VERIFYING(isGreen = false, isPending = true),

        /** A recent probe connected. The only state allowed to say the bridge works. */
        SERVING(isGreen = true, isPending = false),

        /** Down, refused, or the evidence is too old to mean anything. */
        NOT_ANSWERING(isGreen = false, isPending = false),
    }

    /** Evidence older than this many watchdog intervals means the watchdog itself stopped. */
    const val STALE_INTERVALS: Int = 3

    fun of(
        serverUp: Boolean,
        lastProbeAtMs: Long?,
        lastProbeOk: Boolean,
        nowMs: Long,
        intervalMs: Long,
        /** False when the last probe predates the most recent rebind — see the class comment. */
        lastProbeAfterRebind: Boolean = true,
    ): State {
        if (!serverUp) return State.NOT_ANSWERING
        // No probe at all: the watchdog has not had a chance to run. Unknown, not healthy.
        if (lastProbeAtMs == null) return State.VERIFYING
        // A success from the OLD bind is not evidence about the new address.
        if (!lastProbeAfterRebind) return State.VERIFYING
        val age = nowMs - lastProbeAtMs
        if (age > intervalMs * STALE_INTERVALS) return State.NOT_ANSWERING
        return if (lastProbeOk) State.SERVING else State.NOT_ANSWERING
    }
}
