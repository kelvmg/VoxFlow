package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.text.Editable;
import android.text.InputFilter;
import android.text.Selection;
import android.text.SpannableStringBuilder;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class StreamingCompositionTest {

    @Test
    public void partialsReplaceEachOtherAndCommitOnce() {
        TestConnection editor = new TestConnection("Начало");
        StreamingComposition composition = new StreamingComposition(editor);
        assertTrue(composition.update("первая"));
        assertTrue(composition.update("первая фраза"));
        assertEquals("Начало первая фраза", editor.getEditable().toString());

        assertTrue(editor.commitText(composition.prepare("первая фраза. "), 1));
        assertEquals("Начало первая фраза. ", editor.getEditable().toString());
    }

    @Test
    public void delayedReadbackConfirmsWithoutInsertingTheDraftTwice() {
        TestConnection editor = new TestConnection("");
        StreamingComposition composition = new StreamingComposition(editor);
        editor.staleRead = true;
        assertTrue(composition.update("первая"));
        assertTrue(composition.awaitingEditor());
        assertFalse(composition.confirmDraft(false));
        editor.staleRead = false;
        assertTrue(composition.confirmDraft(false));
        assertFalse(composition.awaitingEditor());
        assertTrue(composition.update("первая фраза"));
        assertTrue(editor.commitText(composition.prepare("первая фраза "), 1));
        assertEquals("первая фраза ", editor.getEditable().toString());
        assertEquals(2, editor.draftWrites);
    }

    @Test
    public void cancellingAPendingDraftPreservesIdenticalTextUnderAMovedCursor() {
        TestConnection editor = new TestConnection("да ");
        StreamingComposition composition = new StreamingComposition(editor);
        editor.staleRead = true;
        assertTrue(composition.update("да"));
        editor.staleRead = false;
        Selection.setSelection(editor.getEditable(), 2);
        assertFalse(composition.confirmDraft(true));
        composition.restore();
        assertEquals("да да", editor.getEditable().toString());
    }

    @Test
    public void cancelRestoresTheTextReplacedByComposition() {
        TestConnection editor = new TestConnection("Старый текст");
        Selection.setSelection(editor.getEditable(), 0, "Старый".length());
        StreamingComposition composition = new StreamingComposition(editor);

        assertTrue(composition.update("Новый"));
        assertEquals("Новый текст", editor.getEditable().toString());
        composition.restore();
        assertEquals("Старый текст", editor.getEditable().toString());
    }

    @Test
    public void aLengthFilterDoesNotTurnCompositionIntoPermanentText() {
        TestConnection editor = new TestConnection("Начало");
        Editable text = editor.getEditable();
        text.setFilters(new InputFilter[] { new InputFilter.LengthFilter(12) });
        StreamingComposition composition = new StreamingComposition(editor);

        assertTrue(composition.update("синтетическая фраза"));
        assertTrue(composition.confirmDraft(true));
        assertEquals("Начало синте", text.toString());
        assertFalse(composition.selectionMoved(6, 6, 12, 12,
                BaseInputConnection.getComposingSpanStart(text),
                BaseInputConnection.getComposingSpanEnd(text)));
        assertTrue(composition.update("синтетическая фраза, продолжение"));
        assertTrue(composition.confirmDraft(true));
        assertEquals("Начало синте", text.toString());

        composition.restore();
        assertEquals("Начало", text.toString());
    }

    @Test
    public void cancelImmediatelyRestoresAFilteredDraft() {
        TestConnection editor = new TestConnection("До");
        editor.getEditable().setFilters(new InputFilter[] { new InputFilter.LengthFilter(5) });
        StreamingComposition composition = new StreamingComposition(editor);
        assertTrue(composition.update("синтетическая"));
        assertTrue(composition.awaitingEditor());
        composition.restore();
        assertEquals("До", editor.getEditable().toString());
    }

    @Test
    public void cursorInsidePendingDraftIsNotMistakenForALengthFilter() {
        TestConnection editor = new TestConnection("До");
        editor.getEditable().setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
        StreamingComposition composition = new StreamingComposition(editor);
        assertTrue(composition.update("синтетическая"));
        Selection.setSelection(editor.getEditable(), 5);
        assertTrue(composition.selectionMoved(8, 8, 5, 5, -1, -1));
        assertFalse(composition.confirmDraft(true));
        composition.restore();
        assertEquals("До синте", editor.getEditable().toString());
    }

    @Test
    public void restartingEditorReclaimsOnlyTheOriginalDraftRange() {
        TestConnection old = new TestConnection("");
        StreamingComposition composition = new StreamingComposition(old);
        old.staleRead = true;
        assertTrue(composition.update("первая"));
        assertFalse(composition.reconnect(new TestConnection("чужая")));
        TestConnection replacement = new TestConnection("Первая");
        assertTrue(composition.reconnect(replacement));
        assertTrue(composition.awaitingEditor());
        assertTrue(composition.confirmDraft(false));
        assertTrue(composition.update("первая фраза"));
        assertEquals("первая фраза", replacement.getEditable().toString());
        assertEquals("первая", old.getEditable().toString());
    }

    @Test
    public void processedTextReplacesTheOriginalRangeOnce() {
        TestConnection editor = new TestConnection("До после");
        Selection.setSelection(editor.getEditable(), "До".length());
        StreamingComposition.CommittedText fragment = commitStreaming(editor);
        assertEquals("До семь встреч. после", editor.getEditable().toString());

        assertEquals(" 7 встреч.", fragment.replace(editor, "7 встреч."));
        assertEquals("До 7 встреч. после", editor.getEditable().toString());
        assertNull(fragment.replace(editor, "другой ответ"));
    }

    @Test
    public void midSentenceStreamingAvoidsExtraSpaceBeforeCommaAndInsideQuotes() {
        TestConnection commaEditor = new TestConnection("Привет, мир");
        Selection.setSelection(commaEditor.getEditable(), "Привет".length());
        StreamingComposition commaComp = new StreamingComposition(commaEditor);
        assertTrue(commaComp.update("всем"));
        String committed = commaComp.prepareFinal("всем");
        assertTrue(commaEditor.commitText(committed, 1));
        assertEquals("Привет всем, мир", commaEditor.getEditable().toString());

        TestConnection quoteEditor = new TestConnection("Открой «»");
        Selection.setSelection(quoteEditor.getEditable(), "Открой «".length());
        StreamingComposition quoteComp = new StreamingComposition(quoteEditor);
        assertTrue(quoteComp.update("словарь"));
        String quoteCommitted = quoteComp.prepareFinal("словарь");
        assertTrue(quoteEditor.commitText(quoteCommitted, 1));
        StreamingComposition.CommittedText tracked = quoteComp.trackCommit(quoteCommitted);
        assertNotNull(tracked);
        assertEquals("Открой «словарь»", quoteEditor.getEditable().toString());
        assertEquals("Словарь", tracked.replace(quoteEditor, "Словарь"));
        assertEquals("Открой «Словарь»", quoteEditor.getEditable().toString());
    }

    @Test
    public void movedCursorAndChangedTextDoNotGetReplaced() {
        TestConnection editor = new TestConnection(" семь встреч. ");
        StreamingComposition.CommittedText fragment = commitStreaming(editor);
        Editable text = editor.getEditable();

        Selection.setSelection(text, " семь встреч. ".length());
        assertNull(fragment.replace(editor, "другой ответ"));
        assertEquals(" семь встреч. семь встреч. ", text.toString());

        Selection.setSelection(text, text.length());
        text.replace(text.length() - "встреч. ".length(), text.length(), "звонков ");
        assertNull(fragment.replace(editor, "другой ответ"));
        assertEquals(" семь встреч. семь звонков ", text.toString());
        assertNull(fragment.replace(new TestConnection(text.toString()), "другой ответ"));
    }

    @Test
    public void editorWithoutSelectionSnapshotStillStreamsAndDetectsRealCursorMove() {
        TestConnection editor = new TestConnection("Начало");
        editor.hideSelectionSnapshot = true;
        StreamingComposition composition = new StreamingComposition(editor);

        assertTrue(composition.update("первая"));
        assertFalse(composition.selectionMoved(6, 6, 13, 13, -1, -1));
        assertTrue(composition.update("первая фраза"));
        assertFalse(composition.selectionMoved(13, 13, 19, 19, -1, -1));
        assertTrue(composition.selectionMoved(19, 19, 3, 3, -1, -1));
    }

    @Test
    public void editorDroppingComposingSpanWithoutSelectionSnapshotDoesNotDuplicateDraft() {
        TestConnection editor = new TestConnection("До");
        editor.hideSelectionSnapshot = true;
        StreamingComposition composition = new StreamingComposition(editor);

        assertTrue(composition.update("раз"));
        assertTrue(editor.finishComposingText());
        assertFalse(composition.selectionMoved(2, 2, 6, 6, -1, -1));
        assertTrue(composition.update("раз два"));
        assertEquals("До раз два", editor.getEditable().toString());
    }

    @Test
    public void editorDroppingComposingSpanRepeatedlyWithoutSelectionSnapshotDoesNotDuplicateDraft() {
        TestConnection editor = new TestConnection("До");
        editor.hideSelectionSnapshot = true;
        StreamingComposition composition = new StreamingComposition(editor);

        assertTrue(composition.update("раз"));
        assertTrue(editor.finishComposingText());
        assertFalse(composition.selectionMoved(2, 2, 6, 6, -1, -1));

        assertTrue(composition.update("раз два"));
        assertTrue(editor.finishComposingText());
        assertFalse(composition.selectionMoved(6, 6, 10, 10, -1, -1));

        assertTrue(composition.update("раз два три"));
        assertEquals("До раз два три", editor.getEditable().toString());
    }

    @Test
    public void delayedReadbackAfterRepeatedSpanLossRestoresComposingRegion() {
        TestConnection editor = new TestConnection("До");
        editor.hideSelectionSnapshot = true;
        StreamingComposition composition = new StreamingComposition(editor);

        assertTrue(composition.update("раз"));
        assertTrue(editor.finishComposingText());
        assertFalse(composition.selectionMoved(2, 2, 6, 6, -1, -1));

        editor.staleReadAfterNextWrite = true;
        assertTrue(composition.update("раз два"));
        assertTrue(composition.awaitingEditor());
        assertTrue(editor.finishComposingText());
        assertFalse(composition.selectionMoved(6, 6, 10, 10, -1, -1));

        editor.staleRead = false;
        assertTrue(composition.confirmDraft(false));
        assertTrue(composition.update("раз два три"));
        assertEquals("До раз два три", editor.getEditable().toString());
    }

    @Test
    public void delayedReadbackWithRejectedComposingRegionDoesNotConfirm() {
        TestConnection editor = new TestConnection("До");
        editor.hideSelectionSnapshot = true;
        StreamingComposition composition = new StreamingComposition(editor);

        assertTrue(composition.update("раз"));
        assertTrue(editor.finishComposingText());
        assertFalse(composition.selectionMoved(2, 2, 6, 6, -1, -1));

        editor.staleReadAfterNextWrite = true;
        assertTrue(composition.update("раз два"));
        assertTrue(composition.awaitingEditor());
        assertTrue(editor.finishComposingText());
        assertFalse(composition.selectionMoved(6, 6, 10, 10, -1, -1));

        editor.rejectComposingRegion = true;
        editor.staleRead = false;
        assertFalse(composition.confirmDraft(false));
        assertFalse(composition.confirmDraft(true));
        assertTrue(composition.awaitingEditor());
    }

    @Test
    public void editorRejectingComposingRegionCancelsInsteadOfDuplicating() {
        TestConnection editor = new TestConnection("До");
        editor.hideSelectionSnapshot = true;
        editor.rejectComposingRegion = true;
        StreamingComposition composition = new StreamingComposition(editor);

        assertTrue(composition.update("раз"));
        assertTrue(editor.finishComposingText());
        assertTrue(composition.selectionMoved(2, 2, 6, 6, -1, -1));
    }

    @Test
    public void replaceKeepsTheOriginalWhenTheEditorRejectsCommit() {
        TestConnection editor = new TestConnection("");
        StreamingComposition.CommittedText fragment = commitStreaming(editor);
        Editable text = editor.getEditable();
        Selection.setSelection(text, 0, text.length());
        editor.rejectCommit = true;

        assertNull(fragment.replace(editor, "другой ответ"));
        assertEquals("семь встреч. ", text.toString());
        assertEquals(0, Selection.getSelectionStart(text));
        assertEquals(text.length(), Selection.getSelectionEnd(text));
    }

    private static StreamingComposition.CommittedText commitStreaming(TestConnection editor) {
        StreamingComposition composition = new StreamingComposition(editor);
        assertTrue(composition.update("семь встреч"));
        String original = composition.prepareFinal("семь встреч.");
        assertTrue(editor.commitText(original, 1));
        StreamingComposition.CommittedText fragment = composition.trackCommit(original);
        assertNotNull(fragment);
        return fragment;
    }

    static final class TestConnection extends BaseInputConnection {
        private final Editable text;
        private boolean rejectCommit;
        private boolean rejectComposingRegion;
        private boolean staleRead;
        private boolean staleReadAfterNextWrite;
        private boolean hideSelectionSnapshot;
        private int draftWrites;

        @Override
        public boolean setComposingRegion(int start, int end) {
            return !rejectComposingRegion && super.setComposingRegion(start, end);
        }

        @Override
        public android.view.inputmethod.SurroundingText getSurroundingText(int beforeLength, int afterLength, int flags) {
            return hideSelectionSnapshot ? null : super.getSurroundingText(beforeLength, afterLength, flags);
        }

        @Override
        public CharSequence getTextBeforeCursor(int length, int flags) {
            return staleRead ? "" : super.getTextBeforeCursor(length, flags);
        }

        @Override
        public boolean setComposingText(CharSequence value, int position) {
            draftWrites++;
            boolean ok = super.setComposingText(value, position);
            if (ok && staleReadAfterNextWrite) {
                staleReadAfterNextWrite = false;
                staleRead = true;
            }
            return ok;
        }

        TestConnection(String initial) {
            super(new View(InstrumentationRegistry.getInstrumentation().getTargetContext()), true);
            text = new SpannableStringBuilder(initial);
            Selection.setSelection(text, text.length());
        }

        @Override
        public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
            if (hideSelectionSnapshot) return null;
            ExtractedText snapshot = new ExtractedText();
            snapshot.selectionStart = Selection.getSelectionStart(text);
            snapshot.selectionEnd = Selection.getSelectionEnd(text);
            return snapshot;
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            return !rejectCommit && super.commitText(text, newCursorPosition);
        }

        @Override
        public Editable getEditable() {
            return text;
        }
    }
}
