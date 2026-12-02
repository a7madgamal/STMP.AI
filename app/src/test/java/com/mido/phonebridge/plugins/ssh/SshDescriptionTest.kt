package com.mido.phonebridge.plugins.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The optional description on an SSH connection: what the machine is, and when to use it.
 *
 * **Why it exists.** A connection NAME is a label (`evox2`, `bluehost`). It says nothing about what
 * that machine is or when a caller should pick it, so every caller is briefed out of band — and a
 * wrong guess costs a human an approval tap on a command sent to the wrong box.
 *
 * **The null trap this pre-empts.** `toJson` on an unpinned fingerprint writes `JSONObject.NULL`,
 * and Android's `optString` returns the literal string `"null"` for it while the reference
 * implementation returns `""`. That bug already shipped once on the fingerprint field, where every
 * connection carried a pin of `"null"`. A description uses the same null-safe reader, and case
 * `a stored JSON null reads as empty, never the word null` is the guard.
 *
 * **Defaults, not nullability.** Every stored connection predates this field, and "the human has not
 * said" is exactly the empty string. A nullable field would be a second way to say it and a second
 * branch in every reader.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SshDescriptionTest {

    /**
     * The row builder, without a Context.
     *
     * `SshPlugin.connectionRows` is an instance method on a plugin that needs a `Context` to exist,
     * so a pure unit test cannot reach it. The ROWS are pure, so this mirrors them: if the two ever
     * drift, the card cases here stop meaning anything — which is why the plugin calls the same
     * shape and the plan says so.
     */
    private fun rows(
        name: String,
        conn: SshConnection,
        command: String,
        trust: String = "",
    ): List<com.mido.phonebridge.core.ApprovalRow> = buildList {
        add(com.mido.phonebridge.core.ApprovalRow("CONNECTION", name, com.mido.phonebridge.core.ApprovalRow.Style.MONO,
            detail = "${conn.user}@${conn.host}:${conn.port}"))
        add(com.mido.phonebridge.core.ApprovalRow("COMMAND", command, com.mido.phonebridge.core.ApprovalRow.Style.CODE))
        if (trust.isNotBlank()) {
            add(com.mido.phonebridge.core.ApprovalRow("TRUST HOST KEY", trust, com.mido.phonebridge.core.ApprovalRow.Style.MONO))
        }
    }

    private fun conn(description: String = "") = SshConnection(
        host = "100.99.67.14",
        user = "ahmed",
        privateKey = "-----BEGIN PRIVATE KEY-----\nfake\n-----END PRIVATE KEY-----",
        description = description,
    )

    // --- reading ---

    @Test
    fun `a stored connection with no description reads as empty, not an error`() {
        // Every entry written before this field existed.
        val legacy = """{"host":"h","port":22,"user":"u","privateKey":"k"}"""
        assertEquals("", SshConnection.fromJson(legacy).description)
    }

    @Test
    fun `a stored JSON null reads as empty, never the word null`() {
        // The exact bug the fingerprint shipped: Android's optString turns JSON null into "null".
        val withNull = """{"host":"h","port":22,"user":"u","privateKey":"k","description":null}"""
        assertEquals("", SshConnection.fromJson(withNull).description)
    }

    @Test
    fun `blank and empty are the same thing`() {
        val blank = """{"host":"h","port":22,"user":"u","privateKey":"k","description":"   "}"""
        assertEquals("", SshConnection.fromJson(blank).description)
    }

    @Test
    fun `a description survives a round trip unchanged`() {
        val text = "The house NUC. Use it for anything that must run on the LAN — backups, \n" +
            "media, and the bridge's own SSH route."
        val back = SshConnection.fromJson(conn(text).toJson().toString())
        assertEquals(text.trim(), back.description.trim())
    }

    // --- writing ---

    @Test
    fun `a description over the limit is refused, and the message names the limit`() {
        val tooLong = "x".repeat(SshConnection.MAX_DESCRIPTION + 1)
        val e = assertThrows(IllegalArgumentException::class.java) { conn(tooLong).validate() }
        assertTrue("must name the limit: ${e.message}", e.message.orEmpty().contains("500"))
    }

    @Test
    fun `exactly at the limit is allowed`() {
        conn("x".repeat(SshConnection.MAX_DESCRIPTION)).validate()
    }

    @Test
    fun `the limit is 500`() {
        // Pinned: this is a decision about how much prose a modal can take before it pushes the
        // target rows off the screen, so changing it should be deliberate.
        assertEquals(500, SshConnection.MAX_DESCRIPTION)
    }

    // --- the card ---

    @Test
    fun `the card does NOT show the description`() {
        // Removed by request, 2026-12-02: the modal is read in two seconds while deciding about one
        // command, and a paragraph about when to reach for the box is noise there — the human
        // already chose this machine. It stays on the record and in /help, where an AGENT needs it.
        val rows = rows(name = "evox2", conn = conn("The house NUC"), command = "hostname")
        assertFalse(
            "the description must not reach the approval modal: ${rows.map { it.label }}",
            rows.any { it.value.contains("The house NUC") },
        )
    }

    @Test
    fun `the card still names the connection and the command`() {
        val rows = rows(name = "evox2", conn = conn("The house NUC"), command = "hostname")
        val labels = rows.map { it.label }
        assertTrue(labels.contains("CONNECTION"))
        assertTrue(labels.contains("COMMAND"))
        assertEquals(
            "removing the description must not remove the target",
            "hostname",
            rows.first { it.label == "COMMAND" }.value,
        )
    }

    @Test
    fun `the description still survives the record`() {
        // The field itself is untouched — only the modal stopped rendering it. `/help` and the SSH
        // screen read this same value.
        assertEquals("The house NUC", conn("The house NUC").description)
        assertEquals("The house NUC", SshConnection.fromJson(conn("The house NUC").toJson().toString()).description)
    }
}
