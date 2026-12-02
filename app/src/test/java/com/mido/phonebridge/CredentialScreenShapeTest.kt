package com.mido.phonebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * One screen, one list, and ADD that adds.
 *
 * **The defect this pins.** The JWT screen ended up with TWO lists of the same kind (a credential
 * list plus an Upload-folder section), so "ADD" read as opening another list instead of inserting a
 * row. And the four credential screens never shared a shape — some listed on the main screen, some
 * behind a tap, Secrets had two ADD buttons. Mido, 2026-11-29: *"I expected add to just add not show
 * yet another list"* and *"some show list on main screen and some don't — it's complete crap"*.
 *
 * **A source scan, like `HelpContractTest`'s route pin**, because these Activities need a Context and
 * a live vault. The scan answers the structural question the user actually complained about: does
 * this screen contain more than one list?
 *
 * Written BEFORE the fix: the `exactly one list container` case fails on today's `JwtActivity`.
 */
class CredentialScreenShapeTest {

    private val screens = listOf(
        "SshActivity.kt",
        "JwtActivity.kt",
        "OauthActivity.kt",
        "SecretsActivity.kt",
    )

    private fun source(name: String): String =
        File("src/main/java/com/mido/phonebridge/$name").readText()

    @Test
    fun `every credential screen has exactly one list container`() {
        for (name in screens) {
            val src = source(name)
            val declarations = Regex("lateinit var listContainer: LinearLayout")
                .findAll(src).count()
            assertEquals("$name must declare exactly one list container", 1, declarations)
        }
    }

    @Test
    fun `the list container is added to the content exactly once`() {
        for (name in screens) {
            val src = source(name)
            val additions = Regex("content\\.addView\\(listContainer\\)").findAll(src).count()
            assertEquals("$name must attach its list to the content once", 1, additions)
        }
    }

    @Test
    fun `no screen creates a second list-shaped section`() {
        // Two `sectionHeader` calls where one of them introduces another container is exactly the
        // duplicate Mido hit. A section header is fine — a second LIST is not.
        for (name in screens) {
            val src = source(name)
            // **Only the BARE `sectionHeader(` counts.** The first version of this regex matched
            // `sectionHeaderWithAction(` too, so a screen using the header control reported two
            // headers and the test passed for the wrong reason — and OAuth's leftover "Upload
            // folder" section slipped through. A guard that cannot fail is not a guard; this one
            // now counts real sections and nothing else.
            val headers = Regex("Theme\\.sectionHeader\\(").findAll(src).count()
            assertTrue(
                "$name has $headers bare section headers — a screen owns ONE list, and everything " +
                    "else is a header control (sectionHeaderWithAction) or a line of state",
                headers == 0,
            )
        }
    }

    @Test
    fun `ADD is a header control, not a full-width block button`() {
        // The decision Mido made: the `+` lives in the section header row. A screen that still
        // carries a full-width ADD button is one that has not been converted, and would keep
        // making the page read as a stack of lists.
        for (name in screens) {
            val src = source(name)
            assertTrue(
                "$name still has a full-width ADD button: " +
                    "theme.button(... rate line — convert it to the header `+`",
                !src.contains("Theme.ButtonStyle.SUCCESS) { addDialog() }"),
            )
        }
    }

    @Test
    fun `every screen routes its add through one entry point`() {
        for (name in screens) {
            val src = source(name)
            assertTrue(
                "$name must have a single `addRow()` header control",
                src.contains("fun addRow("),
            )
        }
    }
}
