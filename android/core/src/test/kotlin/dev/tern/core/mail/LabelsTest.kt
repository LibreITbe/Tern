package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LabelsTest {
    @Test
    fun whichKeywordsAreLabels() {
        for (k in listOf("\$label1", "\$Label5", "work", "to_do", "project-x")) assertTrue(isLabelKeyword(k), k)
        for (k in listOf("\$seen", "\$flagged", "\$followup-123", "\$hasnoattachment", "\$MailFlagBit0", "\$label6", "", "a(b")) {
            assertFalse(isLabelKeyword(k), k)
        }
    }

    @Test
    fun keywordsForNewLabels() {
        assertEquals("project_x", keywordFor("Project X"))
        assertEquals("facturen_2026", keywordFor("Facturen 2026!"))
        assertEquals("label", keywordFor("  "))
        assertEquals("caf", keywordFor("Café"))
        assertTrue(isLabelKeyword(keywordFor("Ünïcode *stuff*")))
    }

    @Test
    fun replyLaterIsCachedButNoLabel() {
        assertTrue(isCachedKeyword("\$replylater") && isCachedKeyword("\$label1") && isCachedKeyword("work"))
        assertTrue(!isLabelKeyword("\$replylater") && !isCachedKeyword("\$seen"))
        assertEquals(REPLY_LATER, resolveLabel(defaultLabels(), "\$ReplyLater"))
    }

    @Test
    fun labelNamesResolveToKeywords() {
        val defs = defaultLabels()
        assertEquals("\$label2", resolveLabel(defs, "work"))
        assertEquals("\$label4", resolveLabel(defs, "\$label4"))
        assertEquals("project_x", resolveLabel(defs, "Project X"))
    }

    @Test
    fun normalizingDropsBadDefinitions() {
        val defs = defaultLabels() + listOf(
            LabelDef("\$seen", "Seen", "#000000"),
            LabelDef("x", "X", "red"),
            LabelDef("\$label1", "Dup", "#000000"),
        )
        assertEquals(defaultLabels(), normalizeLabels(defs))
    }

    @Test
    fun assignmentKeywords() {
        assertEquals("\$assigned:bob@tern.test", assignedKeyword(" Bob@Tern.Test "))
        assertNull(assignedKeyword("not an address"))
        assertTrue(isCachedKeyword("\$assigned:bob@tern.test"))
        assertTrue(isCachedKeyword(TEAM_NOTE))
        assertEquals("bob@tern.test", assignee(listOf("\$seen", "\$assigned:bob@tern.test")))
        assertEquals("\$assigned:bob@tern.test", resolveLabel(emptyList(), "\$assigned:Bob@Tern.test"))
    }
}
