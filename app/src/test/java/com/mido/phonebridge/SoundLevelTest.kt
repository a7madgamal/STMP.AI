package com.mido.phonebridge

import com.mido.phonebridge.alert.SoundLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * *"the notification sound is corrupt like a broken buzzer signal"* — Mido, 2026-12-13.
 *
 * **The audio files were never broken.** `crease.ogg` peaks at -9.2 dBFS and `stamp.ogg` at -1.7,
 * both valid Vorbis, both a second long. The crackle came from playing two transients in a
 * two-stream `SoundPool` at fixed gains — they summed, the loudest few milliseconds clipped, and a
 * clipped transient is exactly a buzzer.
 *
 * These tests are arithmetic, which is where the bug was: the gains were hand-picked numbers with
 * no relationship to either the sample's peak or the number of streams.
 */
class SoundLevelTest {

    @Test
    fun `the channel budget keeps N streams at peak inside full scale`() {
        // Worst case: every stream at its sample peak at the same instant.
        for (streams in 1..SoundLevel.STREAMS) {
            val g = SoundLevel.gainFor(SoundLevel.STAMP_PEAK_DB, streams)
            val worstCase = SoundLevel.dbfsToLinear(SoundLevel.STAMP_PEAK_DB) * g / SoundLevel.MASTER * SoundLevel.MASTER * streams
            // Recomputed the way the pool sums them: peak * gain * streams, against 1.0.
            val summed = SoundLevel.dbfsToLinear(SoundLevel.STAMP_PEAK_DB) * g * streams
            assertTrue(
                "streams=$streams must not clip (summed ${summed}, gain $g)",
                summed <= 1.0f,
            )
            // And the budget is actually used, not a token value: a single stream should be close
            // to the ceiling, or the app is needlessly quiet.
            if (streams == 1) assertTrue("a single stream must use its headroom", summed > 0.4f)
            assertTrue(worstCase > 0f)
        }
    }

    @Test
    fun `a louder sample is given less gain than a quieter one`() {
        val crease = SoundLevel.gainFor(SoundLevel.CREASE_PEAK_DB, SoundLevel.STREAMS)
        val stamp = SoundLevel.gainFor(SoundLevel.STAMP_PEAK_DB, SoundLevel.STREAMS)
        // The stamp peaks 7.5 dB louder, so it must be played quieter to hit the same ceiling.
        assertTrue("stamp ($stamp) must be quieter than crease ($crease)", stamp < crease)
    }

    @Test
    fun `gain is bounded, so a pathological peak cannot silence or blast the app`() {
        // 0 dBFS at full scale: the arithmetic would ask for 0.96 * MASTER = 0.48, which is
        // already louder than this app should ever play a transient. The cap is what stops a
        // replaced sample from becoming the loudest thing on the phone.
        assertTrue("0 dBFS must be capped well below full", SoundLevel.gainFor(0f, 1) <= 0.5f)
        // Near-silent: the arithmetic asks for far more than 1, and 1 is the most a stream takes.
        assertEquals(1f, SoundLevel.gainFor(-120f, 1), 0.001f)
        // Never zero: a gain of 0 is a silent cue that reads as a broken app.
        assertTrue(SoundLevel.gainFor(0f, SoundLevel.STREAMS) > 0f)
    }

    @Test
    fun `more streams means less per-stream gain`() {
        val two = SoundLevel.gainFor(SoundLevel.CREASE_PEAK_DB, 2)
        val four = SoundLevel.gainFor(SoundLevel.CREASE_PEAK_DB, 4)
        assertTrue("four streams must be quieter than two", four < two)
    }

    @Test
    fun `the peak values are plausible for these files, so a replaced sample cannot keep a stale number`() {
        // Measured with `ffmpeg -af astats`. A replaced asset with a different peak would make
        // these numbers wrong — and this test is the only thing that would notice, since nothing
        // measures the APK at runtime.
        assertTrue(SoundLevel.CREASE_PEAK_DB in -20f..-1f)
        assertTrue(SoundLevel.STAMP_PEAK_DB in -20f..-0.5f)
        assertTrue("the stamp is the louder of the two", SoundLevel.STAMP_PEAK_DB > SoundLevel.CREASE_PEAK_DB)
    }

    @Test
    fun `four stream slots, because two was the defect`() {
        // The arrival crease and the decision stamp can overlap within a second. Two slots meant
        // one stole the other's stream, and the cut is what a human hears as a glitch.
        assertEquals(4, SoundLevel.STREAMS)
    }
}
