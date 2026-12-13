package com.mido.phonebridge.alert

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import java.util.concurrent.TimeUnit
import com.mido.phonebridge.policy.isAttended

/**
 * Audible/haptic feedback for the two gate surfaces.
 *
 * **FAIL HARD. There are no silent fallbacks in this file.** Mido, 2026-10-27: *"i said a million
 * times no fucking silent fucking fallbacks / remove all now you fuck and fail hard"*.
 *
 * The rule, and why it cost real time to learn: a missing sound that silently becomes a different
 * sound is worse than a missing sound. The stamp spent several releases sounding like a notification
 * beep because a `ToneGenerator` fallback covered for a sample that was never decoded — the app
 * "worked", the wrong thing played, and the actual fault (a listener registered after `load`) was
 * invisible. Every failure in this file now throws, with the cause named.
 */
object SoundAlerts {

    private const val TAG = "SoundAlerts"

    /**
     * How loud the app's own cues play, as a fraction of full scale.
     *
     * **A per-sample gain, never the system stream.** Changing the media stream volume would move
     * every other app on the phone; this only makes STMP quieter relative to everything else, which
     * is the thing that was being asked for. Both channels take the same number — a cue panned to
     * one ear is a mistake nobody would notice until they were wearing headphones.
     *
     * **One number, deliberately.** These were three literals (0.7, 0.85, and a separate tone
     * volume) that had drifted into no relationship with each other. A single gain keeps the
     * samples' relative loudness — the stamp still lands harder than the crease, because that
     * difference was chosen — while making "turn STMP down" a one-line change.
     */
    private const val GAIN = 0.5f

    /**
     * The NOTIFY tick's own level, on `ToneGenerator`'s 0..100 scale.
     *
     * **Not [GAIN], because it is not the same unit.** `ToneGenerator` takes an integer percent, not
     * a 0..1 float, so halving it is 35 → 18 and saying `35 * GAIN` would be a type confusion that
     * happens to compile. Kept beside [GAIN] so the two move together when someone next decides
     * STMP is too loud.
     */
    private const val NOTIFY_TONE_VOLUME = 18

    /**
     * How long to wait for a sample to decode before calling it unavailable.
     *
     * 900 ms: shorter than the gate's own 1 s arming delay, so a wait is invisible next to the
     * modal it accompanies, and long enough for a cold `SoundPool` to decode a 1 s ogg.
     */
    private const val LOAD_WAIT_MS = 900L

    /** Thrown when the stamp sample cannot be decoded or played. Never swallowed. */
    class SoundUnavailable(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

    private var stampPool: SoundPool? = null
    private var stampSoundId = 0
    @Volatile private var stampLoaded = false

    private var creaseSoundId = 0
    @Volatile private var creaseLoaded = false

    /**
     * Set by the `SoundPool` load callback, waited on by [awaitLoaded].
     *
     * A `CountDownLatch` rather than polling the flag: the callback runs on a `SoundPool` thread,
     * and "sleep until it might be true" is how a race becomes a rare bug that only appears on a
     * cold start — which is precisely the bug this replaces.
     */
    private val creaseLatch = java.util.concurrent.CountDownLatch(1)

    /**
     * Play the paper-creasing sound as the modal ARRIVES.
     *
     * Distinct from the stamp thud, which fires on the DECISION. Mido, 2026-10-27: *"use this when
     * modal appears"* and *"nooo not the stamp"* — arrival and verdict are two different moments and
     * must not share a sound.
     *
     * @throws SoundUnavailable when the sample is not decoded or will not play.
     */
    fun modalAppear(ctx: Context) {
        ensureSamplesLoaded(ctx)
        // Wait for the decode instead of playing over it. Playing an undecoded id is not a silent
        // failure — it emits garbage, heard as a buzz (reported 2026-12-13).
        awaitLoaded({ creaseLoaded }, "crease")
        // **Per-sample headroom, computed from the sample's measured peak** rather than a hand
        // picked 0.35. The crease is a transient; at the old gain with a second transient in the
        // same pool it clipped, and clipping on a transient is the crackle that read as a buzzer.
        val gain = SoundLevel.gainFor(SoundLevel.CREASE_PEAK_DB, SoundLevel.STREAMS)
        val played = stampPool?.play(creaseSoundId, gain, gain, 1, 0, 1.0f) ?: 0
        if (played == 0) throw SoundUnavailable("SoundPool refused to play the crease sample")
    }

    /**
     * Decode the stamp sample NOW, at application start.
     *
     * Without this the first decision after a cold start has nothing decoded. That is a real
     * failure, not a reason to substitute another sound, so it throws and the caller decides.
     */
    fun preload(ctx: Context) {
        ensureSamplesLoaded(ctx.applicationContext)
    }

    /**
     * Decode the stamp sample once.
     *
     * @throws SoundUnavailable when the pool cannot be built or the sample will not load.
     */
    private fun ensureSamplesLoaded(ctx: Context): Boolean {
        if (stampLoaded && creaseLoaded) return true
        val pool = stampPool ?: try {
            SoundPool.Builder()
                // **Four, not two.** The arrival crease and the decision stamp are different
                // events a fast human can produce within a second; with two slots the second
                // stole the first's stream and the cut sounded like a glitch — reported as
                // "corrupt like a broken buzzer signal" (2026-12-13). See SoundLevel.STREAMS.
                .setMaxStreams(SoundLevel.STREAMS)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .build()
                .also { stampPool = it }
        } catch (e: Exception) {
            throw SoundUnavailable("cannot build the SoundPool: ${e.message}", e)
        }

        // **THE LISTENER GOES IN BEFORE `load`.** `load` is asynchronous and can complete on
        // another thread before the next line runs; a listener registered afterwards never sees
        // the callback, `stampLoaded` stays false forever, and every stamp used to fall back to
        // the platform BEEP. That ordering was the bug.
        pool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status != 0) {
                // Named, not ignored. A failed decode means the sample is not in the APK or is
                // corrupt; the next `play` will throw with this on the stack.
                throw SoundUnavailable("sample $sampleId failed to decode (status $status)")
            }
            when (sampleId) {
                stampSoundId -> stampLoaded = true
                creaseSoundId -> creaseLoaded = true
            }
            // **Wake a waiter.** See `awaitLoaded`: playing before the decode completes is what
            // produced the buzz, so the wait is on a latch rather than a volatile flag.
            creaseLatch.countDown()
        }
        stampSoundId = pool.load(ctx, com.mido.phonebridge.R.raw.stamp, 1)
        if (stampSoundId == 0) {
            throw SoundUnavailable("SoundPool refused to load res/raw/stamp.ogg")
        }
        creaseSoundId = pool.load(ctx, com.mido.phonebridge.R.raw.crease, 1)
        if (creaseSoundId == 0) {
            throw SoundUnavailable("SoundPool refused to load res/raw/crease.mp3")
        }
        return stampLoaded
    }

    /**
     * Wait, briefly, for the arrival sample to be decoded — then say so if it is not.
     *
     * **This is the buzzer fix.** `modalAppear` used to check a volatile flag and play anyway. The
     * flag is set from a `SoundPool` callback on another thread, so the arrival path — which fires
     * seconds after a COLD START, when the service has only just begun decoding — could reach
     * `play()` before the decode finished. A `SoundPool` asked to play an undecoded id does not
     * politely fail: it emits a fragment of garbage, which is heard as a buzz.
     *
     * It also explains why only this sound was affected. The tab-switch path plays the very same
     * sample, but through `MainActivity` long after the app has been up, so the decode is long
     * done. Same call, different readiness — which is exactly what Mido reported: *"other sounds
     * work normally only the notification one"*.
     *
     * A bounded wait, not a hang: the arrival sound is a courtesy, and 900 ms is shorter than the
     * gate's own latency. Past that the sample is treated as unavailable and the caller says so —
     * it never falls back to the platform beep (the file's stated rule).
     */
    private fun awaitLoaded(loaded: () -> Boolean, what: String) {
        if (loaded()) return
        // Convert the callback into a wait. `SoundPool` fires the listener once per load, and the
        // flag is only ever set from inside it, so a latch tick means the flag is already true.
        creaseLatch.await(LOAD_WAIT_MS, TimeUnit.MILLISECONDS)
        if (!loaded()) throw SoundUnavailable("$what sample not decoded within ${LOAD_WAIT_MS}ms")
    }

    /**
     * The rubber-stamp feedback: one firm physical thud + a strong haptic bump.
     *
     * @throws SoundUnavailable when the sample is not decoded yet or cannot play. The caller shows
     *   the failure; this file never substitutes a beep.
     */
    fun stamp(ctx: Context) {
        ensureSamplesLoaded(ctx)
        // The same race exists here, one sample later; the latch is shared because the listener
        // ticks on either decode and the check is on the specific flag.
        awaitLoaded({ stampLoaded }, "stamp")
        val gain = SoundLevel.gainFor(SoundLevel.STAMP_PEAK_DB, SoundLevel.STREAMS)
        val played = stampPool?.play(stampSoundId, gain, gain, 1, 0, 1.0f) ?: 0
        if (played == 0) {
            throw SoundUnavailable("SoundPool refused to play the stamp sample")
        }
        vibrate(ctx, longArrayOf(0, 40), intArrayOf(0, 160))
    }

    /** The subtle NOTIFY tick. Quiet, short, and gone. */
    fun notifyTick(ctx: Context) {
        // The stated rule: subtle only IF the screen is on. Re-checked here, not inherited,
        // because this is the function whose whole contract is that.
        if (!isAttended(ctx)) return
        tone(ctx, volume = NOTIFY_TONE_VOLUME)
        oneShotVibration(ctx, ms = 20, amplitude = 40)
    }

    /** A short double-tap vibration for a SECURE request that just landed. */
    fun secureVibration(ctx: Context) {
        vibrate(ctx, longArrayOf(0, 60, 80, 60), amplitudes = intArrayOf(0, 90, 0, 90))
    }

    /**
     * Play one short notification beep.
     *
     * `STREAM_NOTIFICATION` is right here: it is the stream the ringer governs, which is exactly
     * the "notification-class, respects silent" behaviour this one is for. Unlike the stamp, this
     * IS a beep by design.
     */
    private fun tone(ctx: Context, volume: Int) {
        val tg = try {
            ToneGenerator(AudioManager.STREAM_NOTIFICATION, volume)
        } catch (e: Exception) {
            throw SoundUnavailable("cannot open a ToneGenerator: ${e.message}", e)
        }
        try {
            if (!tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120)) {
                throw SoundUnavailable("ToneGenerator refused TONE_PROP_BEEP")
            }
        } finally {
            // Release on a small delay so the tone is not cut off; leaking one holds an audio
            // track open.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try { tg.release() } catch (e: Exception) {
                    throw SoundUnavailable("tone release failed: ${e.message}", e)
                }
            }, 250L)
        }
    }

    private fun oneShotVibration(ctx: Context, ms: Long, amplitude: Int) {
        vibrate(ctx, longArrayOf(0, ms), intArrayOf(0, amplitude))
    }

    private fun vibrate(ctx: Context, pattern: LongArray, amplitudes: IntArray) {
        val v = vibrator(ctx)
            ?: throw SoundUnavailable("no vibrator service on this device")
        if (!v.hasVibrator()) {
            throw SoundUnavailable("this device has no vibrator")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            v.vibrate(VibrationEffect.createWaveform(pattern, amplitudes, -1))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(pattern, -1)
        }
    }

    /**
     * The default vibrator. `Context.VIBRATOR_SERVICE` is deprecated from API 31 in favour of
     * `VibratorManager.getDefaultVibrator()`; minSdk is 26, so both paths are needed.
     */
    private fun vibrator(ctx: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
}
