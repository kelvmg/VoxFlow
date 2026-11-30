package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * Undo removes exactly the processed fragment the keyboard put before the
 * cursor. Editors disagree about the separator space, so the match must
 * tolerate a missing edge space but never delete anything else.
 */
public class InsertedFragmentTest {

    @Test
    public void keepsTheExactFragment() {
        assertEquals(" Добрый день! ",
                InsertedFragment.matchBeforeCursor("текст Добрый день! ", " Добрый день! "));
    }

    @Test
    public void toleratesATrimmedTrailingSpace() {
        assertEquals("Добрый день!",
                InsertedFragment.matchBeforeCursor("текст Добрый день!", "Добрый день! "));
    }

    @Test
    public void toleratesADroppedLeadingSpace() {
        assertEquals("Добрый день! ",
                InsertedFragment.matchBeforeCursor("текстДобрый день! ", " Добрый день! "));
    }

    @Test
    public void toleratesBothSpacesBeingGone() {
        assertEquals("Добрый день!",
                InsertedFragment.matchBeforeCursor("текстДобрый день!", " Добрый день! "));
    }

    @Test
    public void refusesWhenTheCursorMovedAway() {
        assertNull(InsertedFragment.matchBeforeCursor(
                "Добрый день! ещё", "Добрый день! "));
        assertNull(InsertedFragment.matchBeforeCursor(
                "совсем другой текст", "Добрый день! "));
    }

    @Test
    public void neverDeletesABareSeparator() {
        assertNull(InsertedFragment.matchBeforeCursor("текст ", " "));
        assertNull(InsertedFragment.matchBeforeCursor(" ", "  "));
    }

    @Test
    public void handlesAnEmptyOrMissingBuffer() {
        assertNull(InsertedFragment.matchBeforeCursor(null, "текст"));
        assertNull(InsertedFragment.matchBeforeCursor("", "текст"));
        assertNull(InsertedFragment.matchBeforeCursor("текст", ""));
        assertNull(InsertedFragment.matchBeforeCursor("текст", null));
    }

    @Test
    public void matchesTheWholeField() {
        assertEquals("Привет", InsertedFragment.matchBeforeCursor("Привет", "Привет"));
    }
}
