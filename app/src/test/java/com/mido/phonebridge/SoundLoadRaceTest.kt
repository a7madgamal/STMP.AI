package com.mido.phonebridge

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The arrival sound must not be played before its sample has DECODED.
 *
 * *"still buzzer sound! other sounds work normally only the notification one"* — Mido,
 * 2026-12-13.
 *
 * That sentence is the diagnosis. `AudioCues` (the cues that work) waits on a `CountDownLatch`
 * after `load`; `SoundAlerts` (the arrival sound) set a flag in the callback and **played anyway**.
 * An undecoded `SoundPool` id does not fail politely — it emits a fragment of garbage, heard as a
 * buzz. And it only bit the arrival path, because that is the one that plays seconds after a cold
 * start while the pool is still decoding; the tab-switch path replays the very same sample long
 * after.
 *
 * A source scan, because `SoundPool` needs a device: the property is "there is a WAIT between load
 * and play", and that is text.
 */
class SoundLoadRaceTest {

    private val soundAlerts: String =
        File("src/main/java/com/mido/phonebridge/alert/SoundAlerts.kt").readText()

    private val audioCues: String =
        File("src/main/java/com/mido/phonebridge/alert/AudioCues.kt").readText()

    private fun code(text: String): String = text.lines()
        .map { it.substringBefore("//").let { l -> if (l.trimStart().startsWith("*")) "" else l } }
        .joinToString("\n")

    @Test
    fun `the arrival sound waits for the decode instead of trusting a flag`() {
        val body = code(soundAlerts)
        assertTrue(
            "modalAppear must call awaitLoaded: a flag check alone is the race",
            body.contains("awaitLoaded("),
        )
        assertTrue(
            "the wait must be bounded, out of a named constant",
            body.contains("LOAD_WAIT_MS"),
        )
    }

    @Test
    fun `both sounds use the wait, because both can be played cold`() {
        // The stamp is the decision sound; it can fire within the same cold window if a human taps
        // fast, so guarding only the crease would leave the same bug in the other sample.
        val body = code(soundAlerts)
        assertTrue(body.contains("awaitLoaded({ creaseLoaded }"))
        assertTrue(body.contains("awaitLoaded({ stampLoaded }"))
    }

    @Test
    fun `the wait is a latch, not a sleep`() {
        val body = code(soundAlerts)
        assertTrue("a CountDownLatch is what the working cues use", body.contains("CountDownLatch"))
        assertFalse(
            "a poll loop would turn the race into a rarer race",
            body.contains("Thread.sleep"),
        )
        // The callback must wake the waiter, or the latch can only time out.
        assertTrue(body.contains("creaseLatch.countDown()"))
    }

    @Test
    fun `the working cues still wait, so the precedent cannot be quietly removed`() {
        // AudioCues is the reference implementation of this pattern; if its latch goes away, the
        // "it works there" claim behind this fix stops being true.
        assertTrue(code(audioCues).contains("latch.await("))
    }

    @Test
    fun `a failed wait is named, never silently silent and never a fallback beep`() {
        assertTrue(
            "the timeout must throw with its cause",
            code(soundAlerts).contains("not decoded within"),
        )
        // The file's stated rule: on failure it THROWS, it never substitutes another sound. The
        // only ToneGenerator is the NOTIFY beep, which is a beep by design — so the assertion is
        // that awaitLoaded's failure path does not reach it.
        val awaitBody = code(soundAlerts)
            .substringAfter("private fun awaitLoaded")
            .substringBefore("fun stamp(")
        assertFalse("awaitLoaded must not play a substitute", awaitBody.contains("ToneGenerator"))
        assertFalse("awaitLoaded must not call tone(", awaitBody.contains("tone("))
    }
}
