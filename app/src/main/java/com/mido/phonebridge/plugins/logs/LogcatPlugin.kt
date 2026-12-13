package com.mido.phonebridge.plugins.logs

import android.content.Context
import com.mido.phonebridge.core.ParamSpec
import com.mido.phonebridge.core.Plugin
import com.mido.phonebridge.core.PluginError
import com.mido.phonebridge.core.PluginStatus
import com.mido.phonebridge.core.Req
import com.mido.phonebridge.core.Resp
import com.mido.phonebridge.core.Route
import com.mido.phonebridge.core.Verb
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * `GET /logs` — this app's own logcat, over HTTP.
 *
 * **Own process only.** Since Android 4.1 an app may read only the lines its own UID
 * produced, with no permission, so `logcat` run in-process returns exactly that
 * subset. Reading system or other apps' logs needs `READ_LOGS`, which is
 * signature-level and not grantable — do not ask for it.
 *
 * This is the route for a DRAWN UI. The `NOTIFY` overlay logs its own lifecycle
 * because appearance cannot be inferred from a response body, so "why did the card
 * flash" is answerable here and nowhere else.
 *
 * Both bounds are validated BEFORE the gate, so probing the limit costs no popup:
 * a read the human is asked to approve should never be one that can only fail.
 */
class LogcatPlugin(private val ctx: Context) : Plugin {

    override val id = "logs"

    

    /**

     * **Required. Not a preference.**

     *

     * `logs` is the same argument as `debug`: it is read-only diagnosis. A bridge that will not serve is diagnosed through this route, so it cannot be behind a switch that a caller has no way to throw.

     */

    override val displayName = "Logs"

    override fun routes(): List<Route> = listOf(
        Route(
            "GET", "/logs", "Read this app's own logcat", Verb.READ,
            params = listOf(
                ParamSpec("lines", "How many trailing log lines to return.", type = "int"),
                ParamSpec("filter", "Only lines containing this text."),
            ),
            // The reply IS the log, so storing it would copy the log into the log on
            // every call — the same self-referential growth `/debug` opts out of.
            auditResponseBody = false,
            auditRequestBody = false,
            // No AI: this route exists to explain a broken bridge, so it must not
            // depend on the model, the thing most likely to be broken. This is also
            // what exempts it from the model-readiness gate.
            aiSummary = false,
            validate = { req -> parseLines(req.query["lines"]) }
        ) { req -> read(parseLines(req.query["lines"]), req.query["filter"]) }
    )

    override fun status(): PluginStatus =
        PluginStatus("Logs", PluginStatus.State.OK, "GET /logs?lines=$DEFAULT_LINES")

    /**
     * Validate `?lines`, refusing rather than clamping.
     *
     * A silent clamp was the old behaviour and it lied: `lines=5000` quietly returned
     * 500, so a caller could not tell a truncated answer from a complete one. Out of
     * range is `bad_lines` — a 400, pre-gate, and noise.
     */
    private fun parseLines(raw: String?): Int {
        if (raw == null) return DEFAULT_LINES
        val n = raw.toIntOrNull()
            ?: throw PluginError("bad_lines", "lines must be a number, got '$raw'")
        if (n < 1) throw PluginError("bad_lines", "lines must be at least 1, got $n")
        if (n > MAX_LINES) throw PluginError("bad_lines", "lines must be at most $MAX_LINES, got $n")
        return n
    }

    private fun read(lines: Int, filter: String?): Resp {
        // **THE APP'S OWN RING BUFFER, not `logcat`.**
        //
        // `logcat -d` was the source and it is what produced the blob: the body began with
        // `--------- beginning of (HKS)…` and contained no log lines. Android shows an app only
        // its own UID's entries since 4.1, so on this device `logcat -d` returns the separator
        // block with an empty body — a 200 that means nothing, which cost days of diagnosis
        // ("what do you blob?"). `Debug` already keeps the lines this app writes, in order, with
        // the repeat coalescing that lets a 200-entry ring survive a chatty surface.
        val all = LogText.keep(com.mido.phonebridge.Debug.dump())
        val kept = LogText.filter(all, filter)
        // The tail AFTER filtering, so `lines=50` means the last 50 entries actually available.
        val tail = if (kept.size > lines) kept.takeLast(lines) else kept

        val body = JSONObject()
            .put("lines", tail.size)
            .put("returned", tail.size)
            .put("totalCaptured", all.size)
            .put("filter", filter ?: JSONObject.NULL)
            .put("truncated", kept.size > lines)
            .put("source", SOURCE)
            .put("log", tail.joinToString("\n"))
        if (LogText.looksBroken(all.size, appHasRun = true)) {
            body.put("hint", LogText.brokenHint())
        }
        return Resp.ok(body)
    }

    private companion object {
        /**
         * **100 by default, more on request.**
         *
         * Mido, 2026-12-13: *"increase logs max to 1000, by default show 100 unless a param asks for
         * more"*. The default is what a diagnosis reads at a glance; the ceiling is what the ring
         * can actually hold, so `?lines=` cannot promise entries that were already evicted.
         */
        const val DEFAULT_LINES = 100
        const val MAX_LINES = com.mido.phonebridge.Debug.MAX

        /** Named in the body, so a caller never guesses which source it is reading. */
        const val SOURCE = "debug-ring"
    }
}
