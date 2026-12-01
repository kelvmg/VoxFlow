package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
        assertEquals("Начало синте", text.toString());
        assertFalse(composition.selectionMoved(6, 6, 12, 12,
                BaseInputConnection.getComposingSpanStart(text),
                BaseInputConnection.getComposingSpanEnd(text)));
        assertTrue(composition.update("синтетическая фраза, продолжение"));
        assertEquals("Начало синте", text.toString());

        composition.restore();
        assertEquals("Начало", text.toString());
    }

    private static final class TestConnection extends BaseInputConnection {
        private final Editable text;

        TestConnection(String initial) {
            super(new View(InstrumentationRegistry.getInstrumentation().getTargetContext()), true);
            text = new SpannableStringBuilder(initial);
            Selection.setSelection(text, text.length());
        }

        @Override
        public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
            ExtractedText snapshot = new ExtractedText();
            snapshot.selectionStart = Selection.getSelectionStart(text);
            snapshot.selectionEnd = Selection.getSelectionEnd(text);
            return snapshot;
        }

        @Override
        public Editable getEditable() {
            return text;
        }
    }
}
