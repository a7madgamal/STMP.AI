package com.mido.phonebridge.core

import com.mido.phonebridge.policy.Mode
import org.json.JSONObject

/**
 * A HTTP route exposed by a plugin.
 *
 * Gating is NOT a plugin choice: the server always runs every route through the
 * approval gate first. A plugin cannot opt out.
 *
 * [describe] is the human label the approval modal shows for this route. It is
 * REQUIRED, not defaulted: a route the gate cannot describe must not exist, so
 * making it a construction-time requirement turns "I forgot the modal branch"
 * into a compile error instead of a runtime `undescribed_route` 500 (that is
 * exactly how `/calendar/events` shipped — the route existed, the description
 * did not, and the gate refused it only when a request arrived).
 *
 * [verb] classifies what the route DOES. REQUIRED and for the same reason: a
 * route nobody classified cannot be labelled, cannot be audited, and cannot be
 * governed. Deliberately NOT derived from the HTTP method — `POST
 * /notifications/{id}/action` is EXECUTE, not write, and `POST
 * /gmail/messages/{id}/trash` is DELETE, not write. Inferring was the bug class
 * the old gate-side table already cost this project.
 */
/**
 * One query parameter a route ACCEPTS.
 *
 * **Declared, not inferred.** Before this existed, a route's parameters were only knowable by
 * reading its handler, so a caller had to guess names: `GET /gmail/messages?maxResults=10` looked
 * right, was silently ignored, and returned the default 20. Nothing said so — an unknown parameter
 * and an absent one were indistinguishable (Mido, 2026-11-20: *"did you use the endpoint wrong or
 * is it a bug?"*).
 *
 * The list is the contract in both directions: `/help` documents exactly these, and dispatch
 * REFUSES any parameter not listed. Guessing becomes a loud error instead of a wrong answer.
 */
/**
 * The `account` parameter, declared on every route that acts on a Google account.
 *
 * **Declared as optional on purpose, and that is not the same as "never required".** Whether a
 * caller must send it depends on how many accounts exist, which lives on disk — so it cannot be
 * a constant here. `ParamSpec.required` is left false and `AuthManager.accountRequirement` is the
 * single authority on presence: the dispatcher refuses with `account_required` when it says so,
 * and `/help` asks the SAME function to describe the route. One authority, two readers.
 *
 * Declaring it is still load-bearing: it makes `/help` truthful about the name, and it makes
 * `checkParams` accept the parameter instead of refusing it as unknown.
 */
val ACCOUNT_PARAM = ParamSpec(
    "account",
    "Which Google account to act as, as the full email address (see GET /help for the list). " +
        "Required when more than one account is connected; omit it when exactly one is.",
)

data class ParamSpec(
    val name: String,
    /** What it does, in the words the caller needs. Shown by `/help`. */
    val describe: String,
    /** `string`, `int`, `bool`, or `enum:a|b|c`. Types the documentation and the refusal hint. */
    val type: String = "string",
    /** True when the route cannot work without it. */
    val required: Boolean = false,
    /** The value used when it is absent. Empty when the route treats absence as "no filter". */
    val default: String = "",
    /** Allowed values, for a constrained string. Empty means any. */
    val allowed: List<String> = emptyList(),
)

/**
 * A request's query parameters, WRAPPED so an undeclared name cannot be read.
 *
 * **This is what makes documentation drift impossible rather than merely tested for.**
 *
 * The rule before this was enforced on the way OUT — dispatch refused a parameter name the route
 * had not declared — which fixed the caller's side of a wrong parameter. The other half is a
 * HANDLER reading a name its route never declared: a typo like `query["maximum"]` where the
 * declaration says `max` compiles, runs, returns null, and produces a silently wrong answer. A
 * test that greps source for the strings cannot catch it reliably (it reported two false positives
 * on Calendar's helper-read parameters and would have to be deleted).
 *
 * So the map itself refuses. A read of an undeclared name throws at the point of the bug, naming
 * the parameter and the declared alternatives — the same information `unknown_param` gives a
 * caller, given to the developer instead.
 *
 * [declared] is the route's own [Route.params] names. Iteration is restricted to them too, so a
 * handler looping `query.keys` cannot see a name the route never accepted. The RAW request map is
 * kept separately ([raw]) purely so dispatch can detect and refuse the extras.
 */
class QueryParams(
    private val declared: Set<String>,
    private val backing: Map<String, String>,
) : Map<String, String> by backing {

    /** The request's actual parameters, including any the route did not declare. */
    val raw: Map<String, String> get() = backing

    override fun get(key: String): String? {
        if (key !in declared) {
            throw IllegalStateException(
                "handler read query parameter '$key', which this route does not declare. " +
                    "Declared: ${declared.sorted().ifEmpty { "none" }}. " +
                    "Either the declaration is missing it or the handler has a typo — and either " +
                    "way this would have been a silent wrong answer, so it is a crash in debug."
            )
        }
        return backing[key]
    }

    override fun containsKey(key: String): Boolean {
        // Same rule: asking whether an undeclared name is present is the first half of reading it.
        if (key !in declared) {
            throw IllegalStateException(
                "handler checked for query parameter '$key', which this route does not declare. " +
                    "Declared: ${declared.sorted().ifEmpty { "none" }}."
            )
        }
        return backing.containsKey(key)
    }

    /** Only declared names that are actually present, so iteration matches the declaration. */
    override val keys: Set<String> get() = backing.keys.filterTo(mutableSetOf()) { it in declared }
}

data class Route(
    val method: String,          // "GET" | "POST" | "DELETE"
    val path: String,            // e.g. "/notifications", "/gmail/messages/{id}"
    /** Human label for the approval modal, e.g. "List your calendar events". */
    val describe: String,
    /** What this route does: the audit label, and (R2) the policy key. */
    val verb: Verb,
    /**
     * Every query parameter this route accepts, and NOTHING else.
     *
     * Enforced before the gate: an undeclared parameter refuses with `unknown_param`, naming the
     * parameter and the ones that would have worked. The effect is that this list cannot drift from
     * the handler without a request failing — the same reason [describe] and [verb] are required
     * rather than defaulted.
     *
     * An empty list means the route takes no query parameters, so ANY query string is refused.
     * That is the honest default: a route that forgot to declare its parameters fails loudly on
     * first use rather than quietly ignoring input.
     */
    val params: List<ParamSpec> = emptyList(),
    /**
     * Whether the audit records the RESPONSE body for this route.
     *
     * True for everything except `/debug`, which returns the log itself. Recording
     * that would copy the log into the log on every call — self-referential, and at
     * the 32 KiB blob cap it quietly eats a third of the 20 MB retention budget in
     * under a hundred calls. The record still keeps the outcome, status and summary;
     * its `responseBody` is simply empty, and `storedResponseBody` says so.
     */
    val auditResponseBody: Boolean = true,
    /**
     * Whether the audit records the REQUEST body for this route.
     *
     * True for everything except a route that carries a file. An upload streams arbitrary bytes
     * and the audit stores the body verbatim (capped at 32 KiB) — so without this, the first
     * 32 KB of the user's document would be written permanently into an append-only log. That is
     * a content leak into a place nobody thinks to look, and Drive makes it happen with real
     * documents rather than test payloads.
     *
     * The mirror of [auditResponseBody], and deliberately a SEPARATE flag: one is about bytes
     * going out, the other about bytes coming in, and a single flag would force them to move
     * together when only one route needs either.
     */
    val auditRequestBody: Boolean = true,
    /**
     * A REDACTED COPY of the reply, for the audit only. Null means "store the reply as-is".
     *
     * **Why this exists rather than a flag.** `auditResponseBody` can only say keep or drop, and
     * contacts needs neither: the caller must receive real phone numbers (a search that returns
     * masked ones is useless), while the append-only log must not become an address book of people
     * who never installed this app. Drop-the-body would lose the evidence that the lookup happened;
     * keep-it loses the numbers. So the route hands the audit a DIFFERENT object — same shape, one
     * field renamed (`number` → `numberRedacted`, so nobody can mistake a mask for a real number).
     *
     * **The response is untouched.** The transform runs on a separate object built for the log;
     * the caller's bytes are never rewritten, which is the property that makes this safe to add to
     * one route without auditing what every other route does with its reply.
     *
     * Runs in the single dispatch site next to `auditResponseBody` (Mido, 2026-11-02: *"audit both
     * but keep number half redacted"*).
     */
    val auditResponseTransform: ((org.json.JSONObject) -> org.json.JSONObject)? = null,
    /**
     * Whether this route receives the raw request body as a STREAM instead of parsed JSON.
     *
     * **Independent of [auditRequestBody] on purpose.** This one is about MEMORY: the normal path
     * calls `readRawBody`, which buffers the entire body into a String — fine for a JSON request,
     * fatal for a 200 MB file. This flag says "do not buffer, hand the handler the input stream".
     * The audit flag says "do not record it". An upload wants both, for two unrelated reasons.
     *
     * A streaming route receives `Req.bodyStream` and an EMPTY `Req.body`; it must read from the
     * stream. Nothing parses it for you, which is the point — the caller's bytes are the payload.
     */
    val streamsRequest: Boolean = false,
    /**
     * Whether this route's approval is DESCRIBED by the on-device model.
     *
     * True for everything that asks a human to decide something, because the whole
     * point of the AI is to say what is being approved in plain words. False for
     * routes where inference adds nothing and its absence must not block the route:
     * the diagnostic endpoints (`/debug`, `/logs`) exist to explain a broken bridge,
     * so depending on the model — the thing most likely to be broken — makes the
     * route useless exactly when it is needed (reported on device 2026-10-19: *"debug
     * call waited for the model"*).
     *
     * **This is also the model-readiness exemption.** A route that needs no AI needs
     * no model, so it is served while the bridge is otherwise not-ready — which is
     * why `debug`/`logs` no longer need a separate hard-coded plugin list. One flag,
     * one consequence, nothing to keep in sync (Mido, 2026-10-19: *"we need to be able
     * to disable AI summary for some endpoints"*).
     */
    val aiSummary: Boolean = true,
    /**
     * Pre-gate validation, run BEFORE the approval modal can open.
     *
     * Input that can never succeed must never cost the human a tap: `count=-1`
     * on a read is the caller's mistake, and asking someone to approve it is
     * noise in the strict sense — it can only end in a 400.
     *
     * Throwing [PluginError] here is recorded as `REJECTED_INVALID` (a 4xx, so
     * noise) and answers immediately. A route with nothing to check leaves it
     * null; a route whose input lives in the body is already covered because
     * [Plugin.describeRows] runs pre-gate too.
     */
    val validate: ((Req) -> Unit)? = null,
    /**
     * Resolve the verb from the REQUEST, for routes whose meaning depends on the payload
     * rather than the path.
     *
     * The broker is the reason this exists. One route — `POST /secrets/{name}/call` — carries
     * every third-party call, so a static [verb] of `EXECUTE` keyed policy, the audit label,
     * the exception button and the AI facts all on `todoist/EXECUTE`. That made "reads only"
     * inexpressible: an exception tapped while reading also silenced DELETEs, because the pair
     * had no read in it. Mido, 2026-10-19: *"I clicked meaning it as a read only operation."*
     *
     * Null means "the static [verb] is the answer", which is right for every route whose path
     * already names the effect (`/gmail/messages/{id}/trash` is DELETE, not WRITE).
     *
     * **Called once per request, and its result is used everywhere** — policy, audit, label,
     * exception offer, AI facts. Six call sites reading one value is the whole point: they
     * cannot disagree about what the request was.
     */
    val verbFor: ((Req) -> Verb)? = null,
    /**
     * Whether this request needs a password the human types at the modal.
     *
     * **The password never arrives over HTTP.** It is typed on the phone, held only in the
     * modal and the gate, and handed to the handler in memory. There is deliberately no
     * request field for it: a caller that could supply it would make it a credential in
     * transit, which is the exact thing this design exists to avoid.
     *
     * Dynamic like [verbFor], and for the same reason — one route can need a password for
     * some requests and not others. `POST /ssh/{name}` runs any command, so whether a
     * password is needed depends on whether the command invokes `sudo`, which is a property
     * of the payload, not the path.
     *
     * **Called pre-gate**, next to [validate], so the policy floor is decided before the
     * modal opens. Null means "never", which is right for every route but SSH.
     */
    val needsPassword: ((Req) -> Boolean)? = null,
    /**
     * Whether this route reads a value stored in the secret vault.
     *
     * **Why a declared flag rather than letting the plugin throw.** A locked vault used to be
     * discovered while approval rows were being built — `describeRows` reads the key to name the
     * target — and that happens pre-gate, so the request died in milliseconds with `secret_locked`
     * and **no prompt at all**. The caller saw a refusal it could do nothing about, and the human
     * was never asked. Reported 2026-11-11: the bridge was used four times to promote a release
     * and answered `secret_locked` every time, which read as "your attention is the problem".
     *
     * Declaring it lets dispatch ask for the unlock BEFORE it builds rows, so the request survives
     * its own setup. It is a fact about the route, not about a payload, so it is a plain `Boolean`
     * rather than the `((Req) -> Boolean)` shape [needsPassword] needs.
     *
     * **Unlocking is not approving.** The fingerprint only opens the vault; the request still goes
     * to its normal gate afterwards, where the human reads the real target and taps APPROVE.
     */
    val needsVault: Boolean = false,
    /**
     * Whether this route SKIPS the approval gate entirely.
     *
     * **The only such route in the app, and it should stay that way.** Every other route asks a
     * human first — that is the product. This exists for one case (Mido, 2026-10-31: *"no card or
     * even notification for those"*) where asking would defeat the purpose: an attention cue
     * whose whole job is to get someone to look at the phone cannot itself require them to look
     * at the phone.
     *
     * Because it bypasses the gate, the honest framing is that anyone on the tailnet can fire
     * it. That is acceptable ONLY because such a route can do exactly one thing — make a short
     * noise — and nothing else. If a future route wants this flag and can read, write or execute,
     * the flag is the wrong tool; the answer is a policy rule, not an exemption.
     *
     * It still goes through:
     *  - route resolution (unknown paths and cues 404 before anything happens),
     *  - `validate` (bad input costs nothing),
     *  - the audit, as a normal record with a normal outcome (Mido: *"it still logs as other
     *    requests"*) — no special outcome, no marker, because a unique outcome value would make
     *    it impossible to read the log as one list of requests.
     */
    val gateExempt: Boolean = false,
    /**
     * The strictest gate mode this route may ever run under.
     *
     * **A FLOOR, not a default.** The resolved mode is raised to this when it is quieter, and
     * never lowered — a policy rule cannot make a route quieter than its floor, and neither can a
     * `DONT_DISTURB` global. Same shape as the password floor: the human's rules choose *how* a
     * pair is asked about, and a route can only insist on being asked properly.
     *
     * **Why this exists rather than a policy rule.** The diagnostic routes need to answer when the
     * app is broken — that was the reason for their exception — but three of them leak more than a
     * broken app needs to: `/debug` carries the account email, the gate policy and a request
     * history; `/secrets` names every credential and the hosts it may reach. Left to a rule, those
     * are quiet by default and the quiet is invisible in review. A floor states the requirement on
     * the route itself, where the next person adding a field can see it.
     *
     * **`/health` is the escape hatch this buys.** Version, build, uptime, free bytes and server
     * state, all non-sensitive, all answerable with no card — so "is it running and which build"
     * still works on a wedged phone, and the rich diagnostics can afford to demand a tap.
     */
    val minMode: Mode? = null,
    /**
     * This route can only be approved with a LIVE FINGER, whatever the gate preference says.
     *
     * **Why a second flag rather than a stricter [minMode].** `minMode = PARANOID` forces the modal,
     * but the biometric itself is a global preference (`policy.fingerprintForModals`) — so a route
     * could get its modal and still be approved on a plain tap, and the human could relax that for
     * every route at once while trying to relax it for one. Mido, 2026-12-13, on the SSH add route:
     * *"request my fingerprint regardless of gate settings"*.
     *
     * A true here is an ABSOLUTE floor, applied beside [GateFloor] so it cannot be lowered by a
     * rule, a preference, or a `WHITELIST` exception tap (`ApprovalGate.exceptionOfferFor` returns
     * null for such a route for exactly that reason).
     *
     * The route must ALSO refuse pre-gate when no finger is enrolled — otherwise the modal blocks
     * APPROVE forever and the caller sees `approval_timeout`, which reads as a human ignoring them.
     * See `SshAdd.decide`.
     */
    val requiresBiometric: Boolean = false,
    val handler: suspend (Req) -> Resp
) {
    /**
     * The verb this request actually carries.
     *
     * Defaults to [verb] so a route with no resolver behaves exactly as before — the change is
     * opt-in per route, not a rewrite of the gate.
     */
    fun effectiveVerb(req: Req): Verb = verbFor?.invoke(req) ?: verb

    /**
     * Refuse any query parameter this route did not declare.
     *
     * **FAIL HARD, before the gate.** Mido, 2026-11-20, after `?maxResults=10` returned 20 rows
     * with no complaint: *"fail hard on ANY unexpected params with a clear error response"*.
     *
     * The failure mode this removes is not a crash, it is a WRONG ANSWER. Every route used to read
     * the parameters it knew and ignore the rest, so a caller with the name slightly wrong got a
     * default and no signal — and then reasoned about data that was not what it asked for. Silence
     * is the one response that cannot be debugged from the caller's side.
     *
     * Runs here rather than in each handler because a rule repeated 43 times is a rule that is
     * wrong 43 different ways. It is also pre-gate: a request that can never succeed must not cost
     * a human a tap.
     *
     * @throws PluginError `unknown_param`, listing what WAS accepted, so the repair is visible.
     */
    fun checkParams(req: Req) {
        // **Reads `raw`, not the wrapper.** [QueryParams.get] refuses undeclared names, and its
        // `keys` hides them — which is right for a handler but useless here: this function's whole
        // job is to SEE the extras and answer them. The wrapper guards the handler; this guards
        // the caller.
        val actual = req.query.raw
        if (actual.isEmpty()) return
        val declared = params.map { it.name }.toSet()
        val unknown = actual.keys.filter { it !in declared }
        if (unknown.isEmpty()) return

        // Name what went wrong AND what would have worked. "unknown parameter" alone leaves the
        // caller guessing a second time, which is the same failure one step later.
        val accepted = if (declared.isEmpty()) {
            "this route accepts NO query parameters"
        } else {
            "accepted: ${params.joinToString(", ") { p ->
                if (p.required) "${p.name} (required)" else p.name
            }}"
        }
        throw PluginError(
            "unknown_param",
            "unknown query parameter${if (unknown.size == 1) "" else "s"} " +
                "${unknown.joinToString(", ") { "'$it'" }} — $accepted",
        )
    }
}

/** Incoming request handed to a route handler (post-approval). */
class Req(
    val method: String,
    val path: String,
    /**
     * The query parameters — a [QueryParams], not a plain map.
     *
     * The type is the guarantee: a handler cannot reach an undeclared name without a crash, so a
     * route's declaration and its handler cannot diverge quietly. Dispatch builds this with the
     * route's declared names, which is the only place that knows them.
     */
    val query: QueryParams,
    val pathParams: Map<String, String>,
    val body: JSONObject,
    val remote: String,
    /**
     * The raw body, for a route that declares `streamsRequest = true`.
     *
     * Null on every ordinary route — those get their body parsed into [body]. A route that reads
     * this must NOT also expect [body] to hold anything: the stream is the payload, and the JSON
     * object stays empty by design rather than by accident.
     */
    val bodyStream: java.io.InputStream? = null,
    /**
     * The declared `Content-Length` of the request body, or -1 when absent.
     *
     * A streaming route needs this: Drive's resumable upload requires the exact size on the PUT,
     * and the alternative is a `size` query parameter the caller must remember to send and keep
     * truthful. Reading what the transport already knows is one fewer thing to get wrong — and a
     * wrong length fails the upload rather than truncating it, which is the safe direction.
     */
    val bodyLength: Long = -1L
) {
    /**
     * The sudo password the human typed at the modal, or null.
     *
     * Set by the dispatcher immediately before the handler runs, and ZEROED immediately
     * after — see `BridgeService`'s single handler call site. A `CharArray` rather than a
     * `String` because a String cannot be wiped: it lives until the GC decides otherwise,
     * and its contents survive in the heap meanwhile.
     *
     * Mutable for one reason: the value does not exist when this request object is built.
     * The body is parsed and the gate opens AFTER construction, so the password arrives
     * later and is attached here rather than in a second Req.
     */
    var secretInput: CharArray? = null

    /**
     * The Google account this request acts as, resolved BEFORE the gate opened.
     *
     * Set by the dispatcher from the plugin's `resolveAccount` hook, so the approval view can
     * name it and the handler cannot pick a different one later. Null on every non-Google
     * route, and also null on a Google route when no account could be resolved — in which case
     * the request was already refused and no handler ran.
     *
     * Mutable for the same reason as [secretInput]: the value depends on state read after the
     * request is constructed, and building a second Req would duplicate the whole body.
     */
    var googleAccount: GoogleAccounts.Account? = null
}

/**
 * A response body: either JSON, or raw bytes with their own content type.
 *
 * **Why a separate type instead of overloading `JSONObject`.** Every plugin route used to return
 * `Resp(status, JSONObject)` and the server wrote `application/json`. Drive is files, so a
 * download has to emit the file's own bytes and content type — which cannot be expressed as an
 * object without base64 and a 33% tax. An explicit sealed variant makes "this is a stream" a fact
 * the compiler checks, rather than a null field someone has to remember to test.
 */
sealed interface RespPayload {
    /** A JSON object. The shape every existing route returns. */
    class Json(val body: org.json.JSONObject) : RespPayload

    /**
     * Raw bytes.
     *
     * @param input the bytes. The HTTP layer closes it.
     * @param contentType the file's own type, e.g. `application/pdf`. Never guessed from the
     *   path — Drive tells us, and a wrong type makes a document unopenable on the caller side.
     * @param lengthBytes the exact length, or -1 when unknown (chunked). Drive reports a size for
     *   a download, so we send it; knowing the length is what lets a caller show a progress bar
     *   and detect a truncated transfer.
     */
    class Stream(
        val input: java.io.InputStream,
        val contentType: String,
        val lengthBytes: Long = -1L,
    ) : RespPayload
}

/** Response from a handler. Plugin never touches HTTP status juggling beyond this. */
class Resp private constructor(
    val status: Int,
    val payload: RespPayload,
) {
    /**
     * The JSON body, for the ordinary case.
     *
     * Returns an empty object for a [RespPayload.Stream]. That is deliberate and safe here only
     * because the caller checks [isStream] first: the audit records this value, and a streaming
     * route declares `auditResponseBody = false`, so nothing consumes it. Use [payload] when the
     * distinction matters.
     */
    val body: JSONObject
        get() = (payload as? RespPayload.Json)?.body ?: JSONObject()

    /** True when the response is raw bytes rather than JSON. */
    val isStream: Boolean get() = payload is RespPayload.Stream

    constructor(status: Int, body: JSONObject) : this(status, RespPayload.Json(body))

    companion object {
        fun ok(body: JSONObject = JSONObject()) = Resp(200, body.put("ok", true))
        fun error(status: Int, code: String, detail: String) =
            Resp(status, JSONObject().put("ok", false).put("error", code).put("detail", detail))

        /** Raw bytes with their own content type. See [RespPayload.Stream]. */
        fun stream(
            status: Int,
            input: java.io.InputStream,
            contentType: String,
            lengthBytes: Long = -1L,
        ): Resp = Resp(status, RespPayload.Stream(input, contentType, lengthBytes))
    }
}

/** Thrown by handlers to signal a loud, coded failure. */
class PluginError(val code: String, message: String) : Exception(message)

/**
 * A plugin bundles a Google service (or any capability): its scopes, its routes,
 * and its UI status card. Adding a service later = adding one plugin.
 */
interface Plugin {
    /** Stable id, e.g. "notifications", "gmail". */
    val id: String

    /** Human label for the UI. */
    val displayName: String

    /**
     * Whether this plugin is ON for a human who has never touched the toggle.
     *
     * Applies only to a FIRST run. Once a choice is stored that choice wins — including
     * "off" — so an update can never re-enable something the human deliberately turned off.
     *
     * Defaults to true: a plugin that arrives switched off is a plugin nobody finds. A plugin
     * whose default should be off says so here rather than having the UI decide.
     */
    val enabledByDefault: Boolean
        get() = true

    /**
     * Every plugin is toggleable; there is no "required" flag.
     *
     * Mido, 2026-11-04: *"all plugins should be toggleable no exceptions"*.
     *
     * The old rule carved out `help`, `debug` and `logs` on the argument that they are how a
     * broken bridge is diagnosed, so disabling them removes the tool that explains the failure.
     * That reasoning is real but it produced the worse outcome: a screen with switches that look
     * identical and four of them silently refuse to move. A control that cannot be used and does
     * not say why reads as a bug, and it was reported as one.
     *
     * The safety it was protecting is already carried elsewhere and does not depend on this:
     * a disabled plugin still ANSWERS, refusing with `plugin_disabled`, so turning off `help`
     * cannot make routes 404 — it makes them explain that they are off. That is recoverable from
     * the same screen, by the same switch.
     */
    /** OAuth scopes this plugin needs. Empty for local-only plugins. */
    val scopes: List<String>
        get() = emptyList()

    /**
     * The settings this plugin owns, as DATA for one shared renderer.
     *
     * Empty is the normal case: most plugins have nothing to configure. A plugin that returns
     * entries gets a settings screen without writing any UI — see [PluginSetting] for why these
     * are descriptors rather than views.
     */
    fun settings(): List<PluginSetting> = emptyList()

    /**
     * The Android runtime permissions this plugin needs, with the reason shown to the human.
     *
     * Declared rather than discovered, so the request can be raised the moment a route needs it
     * and the explanation comes from the same place as the requirement.
     */
    fun permissions(): List<PluginPermission> = emptyList()

    /**
     * System accesses this plugin needs that are NOT runtime permissions.
     *
     * Each of these is a screen in Android Settings, not a dialog, so a `requestPermissions`
     * call for one does nothing at all. Declared separately from [permissions] for exactly that
     * reason: the remedy differs, and a representation that could serve both would produce a
     * button that silently fails.
     */
    fun specialAccess(): List<SpecialAccess> = emptyList()

    /** The routes this plugin contributes. */
    fun routes(): List<Route>

    /**
     * The verbatim, human-readable target rows the approval modal shows for a
     * request to this plugin — the facts the human must see to decide.
     *
     * Owned by the PLUGIN, not the gate: only the plugin knows its request shapes
     * and can (if needed) fetch live data to name the target. The gate calls this
     * and renders whatever it returns — it never hard-codes a route's rows, which
     * is what let two routes sharing a path template be confused for each other.
     *
     * Implement this by calling [rowsFor]. Do NOT hand-write a `when` with an
     * `else -> emptyList()` fallback: that single value used to mean both "this is
     * a read, correctly empty" AND "I forgot this route", and the second silently
     * emptied the modal (shipped that way from v0.2.48 to v0.2.50). [rowsFor]
     * makes the two cases distinct and throws on the second.
     */
    fun describeRows(req: Req): List<ApprovalRow> = emptyList()

    /**
     * Shared dispatch for [describeRows]. Enforces the one rule every plugin obeys:
     *
     *  - a READ route (see [reads]) returns no rows — correctly empty, not a failure;
     *  - a WRITE route returns the rows that name its target;
     *  - ANYTHING ELSE throws: not a read and not a write the plugin recognizes is a
     *    server defect (a route must have been added without its rows, or the key is
     *    wrong), so it fails loud and coded — `internal_error` → 500 — BEFORE any
     *    modal, rather than rendering an empty approval the human cannot judge.
     *
     * Keyed on `method to route-path-template` (NOT the concrete path): the plugin
     * knows its routes by the template it registered, e.g. `/calendar/events/{id}`.
     *
     * @param reads route-path templates this plugin serves as reads (empty rows).
     * @param writes map of `"METHOD /template"` to a row builder.
     */
    fun rowsFor(
        req: Req,
        reads: Set<String>,
        writes: Map<String, (Req) -> List<ApprovalRow>>
    ): List<ApprovalRow> {
        val key = "${req.method.uppercase()} ${req.path}"
        // AN EXPLICIT ENTRY WINS, even for a GET.
        //
        // A read used to carry no target at all, which was right when reads were "list my
        // messages" — there is nothing to name. Drive broke that assumption: `GET
        // /drive/files/{id}/content` DOWNLOADS a specific file, and the human approving it is
        // deciding about that file, not about a listing. A card with no rows asked someone to
        // approve an opaque id (Mido, 2026-10-21: *"i need full file details: full path and name,
        // size"*).
        //
        // So the rule is now: if the plugin DECLARED rows for this route, render them. Only when
        // it did not does the read default apply. A forgotten entry for a WRITE still throws,
        // which is the guarantee that mattered — an approval nobody can judge must not exist.
        val builder = writes[key]
        if (builder != null) return builder(req)
        if (req.method.equals("GET", ignoreCase = true) || key in reads) {
            // A read with nothing declared has no target to approve. If a GET is NOT in `reads`
            // that is still not an error — GET routes never mutate, so empty is correct.
            return emptyList()
        }
        throw PluginError(
            "internal_error",
            "plugin '${id}' has no approval rows for $key (read '${req.path}'? " +
                "add it to reads, or add a write entry)"
        )
    }

    /**
     * The Google account this request acts as, or null when the route does not touch Google.
     *
     * **Called by the dispatcher BEFORE the approval view exists**, which is the whole reason
     * this is a plugin hook rather than something a handler does: a handler runs after the human
     * has decided, so an account resolved there can only be reported after the fact. Resolving
     * here means the modal names the account the request will actually use.
     *
     * Returning null on a Google route is a refusal, not a default: the dispatcher treats it as
     * `account_required`/`no_accounts` per [AuthManager.accountRequirement]. A plugin must never
     * return "whichever account exists" — that is exactly the behaviour multi-account removes.
     */
    fun resolveAccount(req: Req): GoogleAccounts.Account? = null

    /** UI status card data. */
    fun status(): PluginStatus
}

/**
 * One labelled row in the approval modal, as produced by a plugin.
 *
 * [label] is the short caption (e.g. "TITLE"), [value] the fact itself, and
 * [style] a hint for how to render it (see the Activity's row renderer).
 */
data class ApprovalRow(
    val label: String,
    val value: String,
    val style: Style = Style.WARN,
    /**
     * A second line under [value], rendered in a smaller face.
     *
     * For a fact that qualifies the value without being equal to it: the exact address behind a
     * connection's friendly name, a full path behind a file name. Kept as its own field rather
     * than concatenated into [value] so the renderer can weight the two — a label and its detail
     * at the same size read as two separate facts.
     *
     * Blank means there is no second line, not an empty one: an empty line under every row would
     * add height to the whole card for nothing.
     */
    val detail: String = "",
) {
    enum class Style {
        NORMAL,
        /** Monospace + selectable — ids, addresses, raw targets. */
        MONO,
        /** Long free text: a message body, an event description. Full, wrapped. */
        LONG,
        /** A consequence the human must not miss (mutating target). */
        WARN,

        /**
         * A shell command: monospace, syntax-coloured, split at token boundaries.
         *
         * **Distinct from [LONG] on purpose.** `LONG` is prose and renders in the handwritten
         * face, which is right for a message body and unreadable for a command. This style is
         * the one the SSH card needs, and it is also what makes the render "the exact string
         * that will run" readable rather than merely present.
         */
        CODE,

        /**
         * A JSON body: monospace, pretty-printed, syntax-coloured, with `\/` removed.
         *
         * **Display only, like [CODE].** The string sent, stored and re-parsed is the one the
         * caller supplied; this style only decides how a copy of it is drawn. Distinct from
         * [LONG] because a JSON document in the handwritten face is unreadable, and distinct
         * from [MONO] because flat monospace makes a 40-line response a wall.
         */
        JSON,
    }
}

/** What the home screen shows for a plugin. */
data class PluginStatus(
    val title: String,
    val state: State,
    val detail: String = ""
) {
    enum class State { OK, NEEDS_ATTENTION, OFF, ERROR }
}
