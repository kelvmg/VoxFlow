package dev.voxflow.app;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class JournalEntryTest {

    @Test
    public void deriveNoteTitleUsesExplicitOrFirstNonEmptyLine() {
        assertEquals("Встреча", JournalEntry.deriveNoteTitle("  Встреча  ", "Текст", "Без названия"));
        assertEquals("Первая строка", JournalEntry.deriveNoteTitle("", "\n  Первая строка \nВторая", "Без названия"));
        assertEquals("Без названия", JournalEntry.deriveNoteTitle("", "   \n ", "Без названия"));

        String longLine = "Очень длинная первая строка заметки, которая превышает лимит символов в заголовке списка";
        String derived = JournalEntry.deriveNoteTitle("", longLine, "Без названия");
        assertTrue(derived.endsWith("..."));
        assertTrue(derived.length() <= 64);
    }

    @Test
    public void buildSnippetSkipsRepeatedTitleAndCollapsesWhitespace() {
        assertEquals("Вторая строка с деталями",
                JournalEntry.buildSnippet("План на неделю", "План на неделю\n\nВторая   строка\tс деталями"));
        assertEquals("Просто текст", JournalEntry.buildSnippet("Другой заголовок", "  Просто   текст  "));
    }

    @Test
    public void formatDialogueAndPreviewHandleSyntheticTurns() {
        DialogueTurn t1 = new DialogueTurn(1, true, "ru-RU", "zh-CN", "Сколько стоит билет?");
        t1.translatedText = "票多少钱？";
        DialogueTurn t2 = new DialogueTurn(2, false, "zh-CN", "ru-RU", "五十元。");
        t2.translatedText = "Пятьдесят юаней.";

        String formatted = JournalEntry.formatDialoguePlainText("Поездка", Arrays.asList(t1, t2));
        assertTrue(formatted.startsWith("Поездка\n\n[RU] Сколько стоит билет?\n[ZH] 票多少钱？"));
        assertTrue(formatted.contains("[ZH] 五十元。\n[RU] Пятьдесят юаней."));

        assertEquals("五十元。 · Пятьдесят юаней.", JournalEntry.buildDialoguePreview(Arrays.asList(t1, t2)));
        assertEquals("", JournalEntry.buildDialoguePreview(Collections.emptyList()));
    }

    @Test
    public void matchesSearchIsCaseInsensitiveForCyrillicAndCjk() {
        JournalEntry entry = new JournalEntry(
                1L, JournalEntry.KIND_DIALOGUE, "Диалог RU ⇄ ZH",
                "[RU] Добрый день\n[ZH] 你好", "", "",
                null, 0L, 0L, "ru", "zh", "", 1, "", "", 100L, 100L);
        assertTrue(JournalStore.matchesSearch(entry, "добрый"));
        assertTrue(JournalStore.matchesSearch(entry, "диалог"));
        assertTrue(JournalStore.matchesSearch(entry, "你好"));
        assertFalse(JournalStore.matchesSearch(entry, "аэропорт"));
    }

    @Test
    public void countWordsHandlesEmptyAndMultilineText() {
        assertEquals(0, JournalActivity.countWords(""));
        assertEquals(0, JournalActivity.countWords("   \n\t "));
        assertEquals(4, JournalActivity.countWords("Раз два\nтри   четыре"));
    }
}
