package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MergeTest {
    private val eva = MergePerson(firstName = "Eva", name = "Eva <Smit>", email = "eva@northwind.example")

    @Test
    fun fillsPlaceholders() {
        assertEquals(
            "Hi Eva, (eva@northwind.example) {unknown} {",
            fillMerge("Hi {first name}, ({Email}) {unknown} {", eva, false),
        )
        assertEquals(
            "<p>Beste Eva,</p><p>Eva &lt;Smit&gt;</p>",
            fillMerge("<p>Beste {voornaam},</p><p>{naam}</p>", eva, true),
        )
        assertEquals("EvaEva", fillMerge("{FirstName}{first_name}", eva, false))
        assertTrue(hasMergeFields("Dear {first name}"))
        assertTrue(hasMergeFields("{e-mail}"))
        assertFalse(hasMergeFields("{json: 1}"))
        assertFalse(hasMergeFields("no braces"))
    }

    @Test
    fun firstNames() {
        assertEquals("Eva", firstNameFor("Eva", "Dr. E. Smit"))
        assertEquals("Eva", firstNameFor(null, "Eva Smit"))
        assertEquals("Eva", firstNameFor(null, "Smit, Eva"))
        assertEquals("", firstNameFor(null, "eva@x.example"))
        assertEquals("", firstNameFor("  ", null))
    }
}
