package com.mido.phonebridge.alert

import kotlin.math.pow

/**
 * How loud a sample may actually play, given its own headroom.
 *
 * **The defect this exists for.** Mido, 2026-12-13: *"the notification sound is corrupt like a
 * broken buzzer signal"*. The samples are fine — `crease.ogg` peaks at -9.2 dB, `stamp.ogg` at
 * -1.7 dB, both valid Vorbis. What made it sound broken was the **polyphony**: one `SoundPool` with
 * `maxStreams = 2`, played at gain 0.35 for the arrival crease and 0.42 for the stamp. Two very
 * short, transient sounds layered within a few milliseconds — a card arriving, then a finger
 * arriving — sum in the output stage, and the transients that were already the loudest thing in the
 * sample clip into the crackle that reads as a buzzer.
 *
 * **Why this is a pure object.** The decision "may these two play at the same time, and at what
 * gain" is testable arithmetic; `SoundPool` is not. The arithmetic is where the bug lived.
 *
 * The rule is not "turn it down". It is: **a transient sound gets its own stream slot and its
 * headroom**, and two transients never share one.
 */
object SoundLevel {

    /** The app's master gain. One number, so "STMP is too loud" is a one-line change. */
    const val MASTER = 0.5f

    /**
     * Peak level of a sample, in dBFS, as measured with `astats`.
     *
     * Recorded here because the value is a property of the ASSET, and the asset lives in the APK
     * where nothing can measure it at runtime cheaply. `SoundLevelTest` asserts each number is
     * plausible for its file, so a replaced sample cannot keep a stale measurement silently.
     */
    const val CREASE_PEAK_DB = -9.2f
    const val STAMP_PEAK_DB = -1.7f

    /**
     * The gain a sample may be played at so that [streams] simultaneous copies cannot clip.
     *
     * Headroom arithmetic on a linear scale: the worst case is every stream at its peak at the same
     * instant, so the per-stream gain is `1 / streams` of what a single stream may use. Using the
     * peak rather than RMS is deliberate — a clip is an instantaneous event, and the RMS of a
     * 1-second crease says nothing about the 3 ms that crackles.
     */
    fun gainFor(peakDb: Float, streams: Int): Float {
        require(streams >= 1) { "streams must be at least 1, got $streams" }
        val linearPeak = dbfsToLinear(peakDb)
        // The budget is 96% of full scale, not 100%: an inter-sample peak on a transient can
        // exceed the sample peak, and leaving 4% costs nothing audible.
        val budget = 0.96f
        val perStream = budget / (linearPeak * streams)
        return (perStream * MASTER).coerceIn(0.02f, 1f)
    }

    /** dBFS to linear amplitude (0 dBFS == 1.0). */
    fun dbfsToLinear(db: Float): Float = 10.0.pow(db / 20.0).toFloat()

    /**
     * Stream slots the pool needs: **one per DISTINCT transient sound**, because they can overlap.
     *
     * Two was the bug — the arrival crease and the decision stamp are different events that a fast
     * human can produce within a second, and the second one either steals the first's slot (a cut
     * sound, which sounds like a glitch) or is dropped (no feedback, which the human reads as the
     * app being slow). Four gives each sound a slot plus room for a retry.
     */
    const val STREAMS = 4
}
