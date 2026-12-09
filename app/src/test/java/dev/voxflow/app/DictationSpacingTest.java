package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.text.InputType;

import org.junit.Test;

public class DictationSpacingTest {

    @Test
    public void emptyOrStartOfLineInsertsTrailingSpaceOnly() {
        assertEquals("Привет ", DictationSpacing.format("", "Привет", "", true));
        assertEquals("Привет ", DictationSpacing.format("Первая строка\n", "Привет", "", true));
        assertEquals("Привет ", DictationSpacing.format("Уже есть пробел ", "Привет", "", true));
    }

    @Test
    public void wordBeforeCursorGetsSingleLeadingSpace() {
        assertEquals(" мир ", DictationSpacing.format("Привет", "мир", "", true));
        assertEquals(" мир ", DictationSpacing.format("Привет,", "мир", "", true));
    }

    @Test
    public void midSentenceBeforeExistingSpaceAvoidsDoubleSpace() {
        assertEquals(" дорогой", DictationSpacing.format("Привет", "дорогой", " мир", true));
        assertEquals("семь встреч.", DictationSpacing.format("До ", "семь встреч.", " после", true));
    }

    @Test
    public void midSentenceAfterSpaceBeforeWordAddsTrailingSpaceOnly() {
        assertEquals("дорогой ", DictationSpacing.format("Привет ", "дорогой", "мир", true));
    }

    @Test
    public void insertingBeforePunctuationOrClosingBracketOmitsTrailingSpace() {
        assertEquals(" всем", DictationSpacing.format("Привет", "всем", ", мир", true));
        assertEquals(" всем", DictationSpacing.format("Привет", "всем", ". Дальше", true));
        assertEquals(" тут", DictationSpacing.format("(слово", "тут", ")", true));
    }

    @Test
    public void insertingInsideOpeningQuotesOrParensOmitsInnerSpaces() {
        assertEquals("Словарь", DictationSpacing.format("Открой «", "Словарь", "»", true));
        assertEquals("настройки", DictationSpacing.format("(", "настройки", ")", true));
        assertEquals("voxflow", DictationSpacing.format("@", "voxflow", " ", true));
        assertEquals("ai", DictationSpacing.format("#", "ai", ",", true));
    }

    @Test
    public void leadingPunctuationInDictationNeverGetsLeadingSpace() {
        assertEquals(", спасибо ", DictationSpacing.format("Привет", ", спасибо", "", true));
    }

    @Test
    public void cjkTextAvoidsAsciiSpacesBetweenCharactersAndAtEnd() {
        assertEquals("你好世界", DictationSpacing.format("我说", "你好世界", "", true));
        assertEquals("世界", DictationSpacing.format("你好", "世界", "朋友", true));
        // Mixed Latin/Cyrillic + CJK still separates non-CJK word boundary cleanly
        assertEquals(" 你好", DictationSpacing.format("Слово", "你好", "", true));
    }

    @Test
    public void structuredFieldsDisableAutoSpacing() {
        assertFalse(DictationSpacing.supportsAutoSpacing(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI));
        assertFalse(DictationSpacing.supportsAutoSpacing(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS));
        assertFalse(DictationSpacing.supportsAutoSpacing(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
        assertTrue(DictationSpacing.supportsAutoSpacing(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL));
        assertEquals("voxflow", DictationSpacing.format("https://", "voxflow", ".dev", false));
    }
}
