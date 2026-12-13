package com.mido.phonebridge.core

import com.mido.phonebridge.policy.Mode

/**
 * Whether a request must be approved with a LIVE FINGER.
 *
 * **One expression, in a pure object, because it has two sources and must honour both.**
 *
 *  - the human's preference (`policy.fingerprintForModals`) — a general level of caution, and
 *  - the route's own demand ([Route.requiresBiometric]) — a fact about THAT route, which no
 *    preference may lower.
 *
 * It used to be written inline in the dispatcher as `mode == PARANOID && fingerprintForModals`.
 * That made "regardless of gate settings" inexpressible: a route could not ask for a finger, and a
 * human relaxing the preference for one route relaxed it for every route at once. Mido, 2026-12-13:
 * *"request my fingerprint regardless of gate settings"*.
 *
 * Extracted rather than duplicated so the dispatcher and `BiometricFloorTest` cannot disagree — the
 * `||` being `&&` by accident is precisely the defect the test pins, and it is a one-character edit.
 */
object BiometricFloor {

    /**
     * @param route the resolved route (its own demand is authoritative)
     * @param mode the mode the policy resolved to
     * @param fingerprintForModals the human's global preference
     */
    fun requiredFor(route: Route, mode: Mode, fingerprintForModals: Boolean): Boolean =
        // The route's own demand first, and as an OR: an ALWAYS-versus-SOMETIMES mistake here
        // either exposes a route that asked for a finger or breaks the preference for every route.
        route.requiresBiometric || (mode == Mode.PARANOID && fingerprintForModals)
}
