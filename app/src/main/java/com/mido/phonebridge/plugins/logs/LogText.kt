package com.mido.phonebridge.plugins.logs

/**
 * Where a logcat dump actually starts, and how to cut it.
 *
 * **The bug this exists for, stated plainly.** `GET /logs` returned a 545-byte body that began
 * `--------- beginning of (HKS)001ACBCC…` and contained no log lines at all. That is **not**
 * logcat output: it is the app's own encrypted-preferences file, read as text. `logcat -d` prints
 * its separator lines only when the buffer is empty, so the request looked successful — 200, one
 * "line", zero content — and the whole lifecycle diagnosis was blocked for days behind an
 * unreadable blob. Reported repeatedly from 2026-12-09: *"fetch logs"*, then *"fix the fucking
 * logs! what do you blob?"*.
 *
 * Two independent causes, and both must be fixed or the blob returns:
 *
 *  1. **Only the app's own UID is readable** since Android 4.1 without `READ_LOGS`. Writing the
 *     log through the platform logger cannot be relied on inside a rate/lifetime-limited app, so
 *     this build keeps its OWN ring buffer in memory (`Debug`) and this reads that, not `logcat`.
 *  2. **`logcat -d` without a buffer argument** returns the header block with no entries when the
 *     main buffer has rotated, which is what produced a 200 that contained nothing.
 *
 * The pure part is here so the decisions — what counts as a log line, what a truncated answer
 * looks like, what the summary says — are unit-testable without a device.
 */
object LogText {

    /**
     * The exact prefix Android's `logcat` uses for a section separator, e.g.
     * `--------- beginning of main`.
     *
     * Matched as a PREFIX, and deliberately not as "the line starts with dashes": a real log line
     * can begin with a dash, and dropping those would be the same class of silent loss as the blob.
     */
    const val SEPARATOR_PREFIX = "--------- beginning of"

    /** True for a `logcat` section separator. */
    fun isSeparator(line: String): Boolean = line.startsWith(SEPARATOR_PREFIX)

    /**
     * The placeholder `Debug.dump()` prints for an empty ring.
     *
     * Without this, "no log yet" would come back as a log LINE — one entry of prose in a field a
     * caller parses, which is the same lie the separator produced in a different costume.
     */
    const val EMPTY_PLACEHOLDER = "(no log yet)"

    /** True for the empty-ring placeholder. */
    fun isEmptyPlaceholder(line: String): Boolean = line.trim() == EMPTY_PLACEHOLDER

    /**
     * The lines worth returning: no blanks, no separators.
     *
     * @return the kept lines. Never null — "no logs" is an empty list, which is a true answer.
     */
    fun keep(raw: String): List<String> = raw.lineSequence()
        .filter { it.isNotBlank() }
        .filterNot { isSeparator(it) }
        .filterNot { isEmptyPlaceholder(it) }
        .toList()

    /** The kept lines containing [filter], or all of them when the filter is blank. */
    fun filter(lines: List<String>, filter: String?): List<String> =
        if (filter.isNullOrBlank()) lines else lines.filter { it.contains(filter) }

    /**
     * Is this answer EMPTY IN A WAY THAT MEANS SOMETHING WENT WRONG?
     *
     * **The distinction the blob hid.** Zero log lines with `totalCaptured == 0` after the app has
     * been running is not "nothing happened" — it is "the buffer this route reads is not the buffer
     * being written". Saying so costs one sentence; leaving the caller to interpret an empty list
     * cost days.
     */
    fun looksBroken(totalCaptured: Int, appHasRun: Boolean): Boolean =
        totalCaptured == 0 && appHasRun

    /** The one sentence a caller reads when [looksBroken] is true. */
    fun brokenHint(): String =
        "no log lines were captured even though the app has been running: the route is reading " +
            "the wrong source. See GET /debug for the counter, and report this build."
}
