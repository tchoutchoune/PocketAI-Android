package com.pocketai.app

import org.junit.Assert.*
import org.junit.Test

class PromptBudgetTest {
    @Test fun reservesSpaceBeforeAcceptingPrompt() {
        assertTrue(PromptBudget.fits(1984, 2048))
        assertFalse(PromptBudget.fits(1985, 2048))
        assertFalse(PromptBudget.fits(2048, 2048))
        assertFalse(PromptBudget.fits(-1, 2048))
        assertFalse(PromptBudget.fits(0, 63))
    }

    @Test fun preservesUnicodeAtExcerptBoundary() {
        val text = "é😀!"
        assertEquals("", PromptBudget.excerpt(text, 0))
        assertEquals("é", PromptBudget.excerpt(text, 2))
        assertEquals("é😀", PromptBudget.excerpt(text, 3))
        assertEquals(text, PromptBudget.excerpt(text, 999))
    }
}
