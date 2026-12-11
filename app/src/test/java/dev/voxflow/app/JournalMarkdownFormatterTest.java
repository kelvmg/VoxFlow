package dev.voxflow.app;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class JournalMarkdownFormatterTest {

    @Test
    public void formatsNoteWithYamlFrontmatter() {
        long ts = 1765440000000L;
        JournalEntry note = new JournalEntry(
                12L, JournalEntry.KIND_NOTE, "План \"на день\"",
                "## Задачи\n\n- [ ] Купить билет\n- [x] Проверить модель",
                "", "", null, 0L, 0L, "", "", "", 0, "", "", ts, ts);

        String md = JournalMarkdownFormatter.formatEntry(note);
        assertTrue(md.startsWith("---\n"));
        assertTrue(md.contains("id: 12\n"));
        assertTrue(md.contains("type: note\n"));
        assertTrue(md.contains("title: \"План \\\"на день\\\"\"\n"));
        assertTrue(md.contains("source: VoxFlow\n---\n\n"));
        assertTrue(md.contains("# План \"на день\"\n\n"));
        assertTrue(md.contains("- [ ] Купить билет\n- [x] Проверить модель"));
    }

    @Test
    public void formatsRecordingWithSummaryMarksAndTranscript() {
        String marksJson = RecorderMark.encodeList(Arrays.asList(
                new RecorderMark(18_000L, "Решение по UI")));
        JournalEntry rec = new JournalEntry(
                7L, JournalEntry.KIND_RECORDING, "Встреча по релизу",
                "[00:00] Обсудили план.",
                "- [ ] Выпустить v0.27",
                "Итоги встречи",
                "rec_7.m4a", 1024L, 125_000L, "", "", "GigaAM v3",
                0, "", marksJson, 1765440000000L, 1765440000000L);

        String md = JournalMarkdownFormatter.formatEntry(rec);
        assertTrue(md.contains("type: recording\n"));
        assertTrue(md.contains("duration: \"02:05\"\n"));
        assertTrue(md.contains("model: \"GigaAM v3\"\n"));
        assertTrue(md.contains("audio: \"rec_7.m4a\"\n"));
        assertTrue(md.contains("## Конспект ИИ\n\n- [ ] Выпустить v0.27\n"));
        assertTrue(md.contains("## Метки\n\n- [00:18] Решение по UI\n"));
        assertTrue(md.contains("## Расшифровка\n\n[00:00] Обсудили план.\n"));
    }

    @Test
    public void formatsDialogueWithLanguagePairAndQuotes() {
        DialogueTurn t1 = new DialogueTurn(1, true, "ru-RU", "zh-CN", "Где выход?");
        t1.translatedText = "出口在哪里？";
        DialogueTurn t2 = new DialogueTurn(2, false, "zh-CN", "ru-RU", "直走。");
        t2.translatedText = "Прямо.";

        JournalEntry dlg = new JournalEntry(
                9L, JournalEntry.KIND_DIALOGUE, "Вокзал",
                "", "", "", null, 0L, 0L, "ru-RU", "zh-CN", "",
                2, JournalEntry.encodeTurns(Arrays.asList(t1, t2)), "",
                1765440000000L, 1765440000000L);

        String md = JournalMarkdownFormatter.formatEntry(dlg);
        assertTrue(md.contains("type: dialogue\n"));
        assertTrue(md.contains("languages: [\"ru-RU\", \"zh-CN\"]\n"));
        assertTrue(md.contains("turns: 2\n"));
        assertTrue(md.contains("**RU -> ZH:** Где выход?\n> 出口在哪里？"));
        assertTrue(md.contains("**ZH -> RU:** 直走。\n> Прямо."));
    }

    @Test
    public void buildsSafeUniqueFilenamesAndSubfolders() {
        JournalEntry entry = new JournalEntry(
                42L, JournalEntry.KIND_NOTE, "Отчёт: 12/2026 * <финал>?",
                "", "", "", null, 0L, 0L, "", "", "", 0, "", "",
                1765440000000L, 1765440000000L);
        String name = JournalMarkdownFormatter.buildFileName(entry);
        assertTrue(name.matches("\\d{4}-\\d{2}-\\d{2}_.+_42\\.md"));
        String audioName = JournalMarkdownFormatter.buildAudioFileName(entry);
        assertTrue(audioName.matches("\\d{4}-\\d{2}-\\d{2}_.+_42\\.m4a"));
        assertFalse(name.contains("/"));
        assertFalse(name.contains(":"));
        assertFalse(name.contains("*"));
        assertFalse(name.contains("?"));
        assertEquals("Notes", JournalMarkdownFormatter.subfolderForKind(JournalEntry.KIND_NOTE));
        assertEquals("Recordings", JournalMarkdownFormatter.subfolderForKind(JournalEntry.KIND_RECORDING));
        assertEquals("Dialogues", JournalMarkdownFormatter.subfolderForKind(JournalEntry.KIND_DIALOGUE));
    }

    @Test
    public void stripsMarkdownSyntaxForCleanCardPreviews() {
        String raw = "## Итоги\n- [ ] Проверить **релиз** и [доки](https://example.com)\n- [x] Готово `v0.27`";
        String preview = JournalMarkdownFormatter.stripForPreview(raw);
        assertFalse(preview.contains("##"));
        assertFalse(preview.contains("**"));
        assertFalse(preview.contains("https://"));
        assertFalse(preview.contains("`"));
        assertTrue(preview.contains("Итоги"));
        assertTrue(preview.contains("\u2610 Проверить релиз и доки"));
        assertTrue(preview.contains("\u2611 Готово v0.27"));
    }

    @Test
    public void togglesOnlyTargetTaskCheckboxAndSkipsCodeFences() {
        String md = "# Список\n"
                + "```\n"
                + "- [ ] Внутри кода не трогать\n"
                + "```\n"
                + "- [ ] Первая задача\n"
                + "* [x] Вторая задача\n"
                + "+ [ ] Третья задача";

        String after0 = JournalMarkdownFormatter.toggleTaskCheckbox(md, 0);
        assertTrue(after0.contains("- [ ] Внутри кода не трогать"));
        assertTrue(after0.contains("- [x] Первая задача"));
        assertTrue(after0.contains("* [x] Вторая задача"));

        String after1 = JournalMarkdownFormatter.toggleTaskCheckbox(after0, 1);
        assertTrue(after1.contains("* [ ] Вторая задача"));
        assertTrue(after1.contains("+ [ ] Третья задача"));

        // Out of bounds leaves text unchanged
        assertEquals(after1, JournalMarkdownFormatter.toggleTaskCheckbox(after1, 5));
    }

    @Test
    public void toolbarFormattingWrapsUnwrapsAndTogglesLinePrefixes() {
        // Bold wrap & unwrap
        JournalMarkdownFormatter.EditResult r1 = JournalMarkdownFormatter.applyFormatEdit(
                "Привет мир", 7, 10, JournalMarkdownFormatter.FormatAction.BOLD);
        assertEquals("Привет **мир**", r1.text);
        assertEquals(9, r1.selectionStart);
        assertEquals(12, r1.selectionEnd);

        JournalMarkdownFormatter.EditResult r2 = JournalMarkdownFormatter.applyFormatEdit(
                r1.text, r1.selectionStart, r1.selectionEnd, JournalMarkdownFormatter.FormatAction.BOLD);
        assertEquals("Привет мир", r2.text);

        // H2 line prefix toggle
        JournalMarkdownFormatter.EditResult h = JournalMarkdownFormatter.applyFormatEdit(
                "Заголовок", 3, 3, JournalMarkdownFormatter.FormatAction.H2);
        assertEquals("## Заголовок", h.text);
        JournalMarkdownFormatter.EditResult hOff = JournalMarkdownFormatter.applyFormatEdit(
                h.text, 5, 5, JournalMarkdownFormatter.FormatAction.H2);
        assertEquals("Заголовок", hOff.text);

        // Checklist & multiline code fence
        JournalMarkdownFormatter.EditResult chk = JournalMarkdownFormatter.applyFormatEdit(
                "Шаг один", 0, 0, JournalMarkdownFormatter.FormatAction.CHECKLIST);
        assertEquals("- [ ] Шаг один", chk.text);

        JournalMarkdownFormatter.EditResult code = JournalMarkdownFormatter.applyFormatEdit(
                "a\nb", 0, 3, JournalMarkdownFormatter.FormatAction.CODE);
        assertEquals("```\na\nb\n```", code.text);
    }
}
