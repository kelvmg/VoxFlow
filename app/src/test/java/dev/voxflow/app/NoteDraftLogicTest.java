package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests for canonical note title/body dirty comparison and draft restoration
 * semantics (OVI-049 P1: false draft recovery when saving notes without explicit title).
 */
public class NoteDraftLogicTest {

    private static JournalEntry noteEntry(String title, boolean explicit, String body) {
        return new JournalEntry(
                42L,
                JournalEntry.KIND_NOTE,
                title,
                body,
                "",
                "",
                "",
                0L,
                0L,
                "",
                "",
                "",
                0,
                "",
                "",
                "",
                1_700_000_000_000L,
                1_700_000_000_000L,
                1,
                explicit,
                0L,
                0L,
                "",
                "");
    }

    @Test
    public void storedEditableTitleReturnsEmptyWhenDerivedAutomatically() {
        JournalEntry autoTitled = noteEntry("VoxFlow test", false, "VoxFlow test");
        assertEquals("", NoteEditorActivity.storedEditableTitle(autoTitled));

        JournalEntry explicitTitled = noteEntry("  План встречи  ", true, "Пункт 1");
        assertEquals("План встречи", NoteEditorActivity.storedEditableTitle(explicitTitled));
    }

    @Test
    public void noTitleNoteWithoutEditsIsNeverDirty() {
        assertFalse(NoteEditorActivity.hasNoteEdits(
                "", false, "VoxFlow test",
                "", false, "VoxFlow test"));
    }

    @Test
    public void oldFalseDraftForAutoTitledNoteIsIgnored() {
        JournalEntry saved = noteEntry("VoxFlow test", false, "VoxFlow test");
        JournalStore.NoteDraft legacyFalseDraft = new JournalStore.NoteDraft(
                "d-legacy", 42L, 1, "", false, "VoxFlow test", 0, 0, 1_700_000_001_000L);
        assertFalse("Legacy false draft matching auto-titled note must NOT trigger recovery",
                NoteEditorActivity.isDraftDifferentFromEntry(legacyFalseDraft, saved));
    }

    @Test
    public void realBodyEditDraftForAutoTitledNoteIsDetected() {
        JournalEntry saved = noteEntry("VoxFlow test", false, "VoxFlow test");
        JournalStore.NoteDraft realDraft = new JournalStore.NoteDraft(
                "d-body", 42L, 1, "", false, "VoxFlow test updated", 0, 0, 1_700_000_001_000L);
        assertTrue(NoteEditorActivity.isDraftDifferentFromEntry(realDraft, saved));
    }

    @Test
    public void addingOrChangingOrClearingExplicitTitleIsDetected() {
        JournalEntry autoTitled = noteEntry("VoxFlow test", false, "VoxFlow test");
        JournalStore.NoteDraft addedTitle = new JournalStore.NoteDraft(
                "d-add", 42L, 1, "Заголовок", true, "VoxFlow test", 0, 0, 1_700_000_001_000L);
        assertTrue(NoteEditorActivity.isDraftDifferentFromEntry(addedTitle, autoTitled));

        JournalEntry explicit = noteEntry("Ручной заголовок", true, "VoxFlow test");
        JournalStore.NoteDraft clearedTitle = new JournalStore.NoteDraft(
                "d-clear", 42L, 1, "", false, "VoxFlow test", 0, 0, 1_700_000_001_000L);
        assertTrue("Clearing an explicit title MUST be detected as a real unsaved edit",
                NoteEditorActivity.isDraftDifferentFromEntry(clearedTitle, explicit));

        JournalStore.NoteDraft sameExplicit = new JournalStore.NoteDraft(
                "d-same", 42L, 1, "Ручной заголовок", true, "VoxFlow test", 0, 0, 1_700_000_001_000L);
        assertFalse(NoteEditorActivity.isDraftDifferentFromEntry(sameExplicit, explicit));
    }
}
