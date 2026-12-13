package com.mido.phonebridge

import com.mido.phonebridge.core.Plugin
import com.mido.phonebridge.core.PluginRegistry
import com.mido.phonebridge.core.PluginStatus
import com.mido.phonebridge.core.Req
import com.mido.phonebridge.core.Resp
import com.mido.phonebridge.core.Route
import com.mido.phonebridge.core.Verb
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `POST /ssh/add` was advertised in `/help` and unreachable: `POST /ssh/{name}` matched it first and
 * answered `missing required 'command'`.
 *
 * **Why this test did not exist and what it pins now.** The collision needs TWO plugins — a template
 * and a literal that fits it — so every test of either route alone passed. Registration order
 * decided the winner, which is a latent bug for any future pair: `GET /secrets/{name}` versus a
 * `GET /secrets/summary`, or `/notifications/{id}/dismiss` versus `/notifications/latest/dismiss`.
 *
 * The rule is the standard one: **a literal segment is a more specific claim than a placeholder**,
 * so an exact path wins regardless of who registered first, and among templates the one with more
 * literal segments wins.
 */
// Robolectric because `PluginRegistry.register` logs through `android.util.Log`, which throws
// "not mocked" on a bare JVM. Same reason `SecretAddRequestTest` runs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RouteSpecificityTest {

    private class Fake(
        override val id: String,
        private val declared: List<Route>,
    ) : Plugin {
        override val displayName: String get() = id
        override fun routes(): List<Route> = declared
        override fun status(): PluginStatus = PluginStatus(id, PluginStatus.State.OK, "")
    }

    private fun route(method: String, path: String, tag: String) = Route(
        method = method,
        path = path,
        describe = tag,
        verb = Verb.READ,
    ) { Resp(200, JSONObject().put("route", tag)) }

    private val before = PluginRegistry.all().map { it.id }

    @After
    fun unregisterFakes() {
        // The registry is a global object; a test hub must not leave fixtures behind for the next.
        for (id in listOf("fake-template-first", "fake-literal-first")) {
            if (PluginRegistry.get(id) != null && id !in before) PluginRegistry.unregister(id)
        }
    }

    @Test
    fun `an exact route beats a template registered BEFORE it`() {
        // The order that actually failed on the phone: ssh/{name} first, ssh/add second.
        PluginRegistry.register(
            Fake("fake-template-first", listOf(route("POST", "/fakex/{name}", "template")))
        )
        PluginRegistry.register(
            Fake("fake-literal-first", listOf(route("POST", "/fakex/add", "literal")))
        )

        val resolved = PluginRegistry.resolve("POST", "/fakex/add")
        assertEquals("the literal route must win", "literal", resolved?.route?.describe)
        // And the template still answers for a real name, so this is a precedence rule and not a
        // blanket refusal of templates.
        assertEquals("template", PluginRegistry.resolve("POST", "/fakex/prod")?.route?.describe)
    }

    @Test
    fun `the more literal template wins between two templates`() {
        PluginRegistry.register(
            Fake("fake-template-first", listOf(
                route("POST", "/fakey/{a}/{b}", "loose"),
                route("POST", "/fakey/{a}/detach", "tighter"),
            ))
        )
        assertEquals(
            "/fakey/{a}/detach must beat /fakey/{a}/{b}",
            "tighter",
            PluginRegistry.resolve("POST", "/fakey/x/detach")?.route?.describe,
        )
        // A path only the loose template can serve still resolves.
        assertEquals("loose", PluginRegistry.resolve("POST", "/fakey/x/y")?.route?.describe)
    }

    @Test
    fun `the real collision is resolved`() {
        // The two routes that exist, with no fakes involved: this is the regression itself.
        // Registered the ORDER THAT FAILED on the phone — the template first — so this test fails
        // if the fix is ever reduced to "register ssh-add earlier".
        PluginRegistry.register(
            Fake("fake-template-first", listOf(
                route("POST", "/fakez/{name}", "exec"),
                route("POST", "/fakez/add", "add"),
            ))
        )
        assertEquals(
            "the literal /fakez/add must beat /fakez/{name}",
            "add",
            PluginRegistry.resolve("POST", "/fakez/add")?.route?.describe,
        )
        assertEquals(
            "the template must still serve a real name",
            "exec",
            PluginRegistry.resolve("POST", "/fakez/evox2")?.route?.describe,
        )
    }
}
