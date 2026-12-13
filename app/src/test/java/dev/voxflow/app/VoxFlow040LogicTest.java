package dev.voxflow.app;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM unit tests for VoxFlow 0.40.0 foundation logic:
 * RecordingTasks, DialoguePrompt context filtering & zero-context single retry,
 * JournalEntry non-duplicating snippets & mixed-language search indexing,
 * AudioImporter limits & extension inference, MicrophoneArbiter, and HelpArticles.
 */
public class VoxFlow040LogicTest {

    @Test
    public void recordingTasksParseValidateTimecodesAndPreserveCheckmarks() {
        String md = "## Задачи\n"
                + "- [ ] [01:30] Подготовить план встречи\n"
                + "- [x] [99:59] Неверный таймкод вне длительности\n"
                + "```\n- [ ] не задача внутри кода\n```\n"
                + "- [ ] Проверить смету";

        List<RecordingTasks.TaskItem> parsed = RecordingTasks.parseFromMarkdown(md, 180_000L, null);
        assertEquals(3, parsed.size());
        assertFalse(parsed.get(0).done);
        assertEquals(90_000L, parsed.get(0).timeMs);
        assertTrue(parsed.get(1).done);
        assertEquals(-1L, parsed.get(1).timeMs);
        assertEquals(-1L, parsed.get(2).timeMs);

        // Toggle first task and re-parse with updated markdown: prior checkmark must be preserved
        List<RecordingTasks.TaskItem> toggled = RecordingTasks.toggleById(parsed, parsed.get(0).id);
        assertTrue(toggled.get(0).done);

        List<RecordingTasks.TaskItem> reparsed = RecordingTasks.parseFromMarkdown(md, 180_000L, toggled);
        assertTrue("manual checkmark must survive summary re-parse", reparsed.get(0).done);

        // Round-trip JSON encoding
        String json = RecordingTasks.encode(toggled);
        List<RecordingTasks.TaskItem> decoded = RecordingTasks.decode(json);
        assertEquals(3, decoded.size());
        assertEquals(toggled.get(0).id, decoded.get(0).id);
        assertTrue(decoded.get(0).done);
    }

    @Test
    public void dialoguePromptExcludesUntranslatedAndLocalTurnsFromNetworkContext() {
        DialogueTurn localTurn = new DialogueTurn(1, true, "ru-RU", "en-US", "Локальная фраза");
        localTurn.localOnly = true;

        DialogueTurn failedTurn = new DialogueTurn(2, true, "ru-RU", "en-US", "Неудавшаяся фраза");
        failedTurn.translationError = "Нет сети";

        DialogueTurn okTurn = new DialogueTurn(3, true, "ru-RU", "en-US", "Аня, не переноси встречу на 15 мая");
        okTurn.translatedText = "Anya, do not move the meeting to May 15";

        DialogueTurn currentTurn = new DialogueTurn(4, false, "en-US", "ru-RU", "Okay, May 15 works");

        List<DialogueTurn> all = Arrays.asList(localTurn, failedTurn, okTurn, currentTurn);
        List<DialoguePrompt.ContextLine> ctx = DialoguePrompt.selectNetworkContext(all, 4, 1);
        assertEquals(1, ctx.size());
        assertEquals("Аня, не переноси встречу на 15 мая", ctx.get(0).original);

        // Raising context boundary above turn 3 excludes prior history completely
        List<DialoguePrompt.ContextLine> afterBoundary = DialoguePrompt.selectNetworkContext(all, 4, 4);
        assertTrue(afterBoundary.isEmpty());

        // Single-turn history retry strictly omits context even if context list is non-empty
        String zeroCtxTemplate = DialoguePrompt.buildTemplate("ru-RU", "en-US", ctx, "", false);
        assertFalse(zeroCtxTemplate.contains("Recent conversation context"));
        assertFalse(zeroCtxTemplate.contains("Аня"));
    }

    @Test
    public void journalEntrySnippetSkipsTitleDuplicateAndIndexesMixedDialogueLanguages() {
        assertEquals("", JournalEntry.buildSnippet("План на неделю", "План на неделю"));
        assertEquals("", JournalEntry.buildSnippet("План на неделю", "## План на неделю"));
        assertEquals("Обсудить бюджет",
                JournalEntry.buildSnippet("План на неделю", "План на неделю\nОбсудить бюджет"));

        DialogueTurn t1 = new DialogueTurn(1, true, "ru-RU", "en-US", "Привет");
        t1.translatedText = "Hello";
        DialogueTurn t2 = new DialogueTurn(2, false, "zh-CN", "ru-RU", "你好");
        t2.translatedText = "Здравствуйте";

        String searchText = JournalEntry.buildDialogueLanguageSearchText("ru-RU", "en-US", Arrays.asList(t1, t2));
        assertTrue(searchText.contains("китайский"));
        assertTrue(searchText.contains("chinese"));
        assertTrue(searchText.contains("английский"));
        assertTrue(searchText.contains("русский"));
    }

    @Test
    public void audioImporterLimitsAndExtensionsAreEnforced() {
        assertFalse(AudioImporter.isOverTranscribeLimit(15L * 60L * 1000L, 100L * 1024L * 1024L));
        assertTrue(AudioImporter.isOverTranscribeLimit(15L * 60L * 1000L + 1L, 1024L));
        assertTrue(AudioImporter.isOverTranscribeLimit(60_000L, 100L * 1024L * 1024L + 1L));

        assertEquals(".mp3", AudioImporter.inferExtension("interview.MP3", null));
        assertEquals(".opus", AudioImporter.inferExtension("voice.opus", "audio/ogg"));
        assertEquals(".ogg", AudioImporter.inferExtension("voice.ogg", null));
        assertEquals(".flac", AudioImporter.inferExtension("studio.flac", null));
        assertEquals(".wav", AudioImporter.inferExtension("unknown", "audio/x-wav"));
        assertEquals("meeting_notes", AudioImporter.stripExtension("meeting_notes.m4a"));
    }

    @Test
    public void journalMarkdownFormatterIncludesRecordingTasksAndPreservesAudioExtension() {
        List<RecordingTasks.TaskItem> tasks = Collections.singletonList(
                new RecordingTasks.TaskItem("abc", "Отправить протокол", true, -1L));
        JournalEntry rec = new JournalEntry(
                7L, JournalEntry.KIND_RECORDING, "Созвон", "Текст", "Кратко", "Итоги",
                "imp_123.mp3", 1024L, 60_000L, "", "", "GigaAM v4",
                0, "", "", "", 1700000000000L, 1700000000000L,
                1, true, 0L, 0L, RecordingTasks.encode(tasks), "");

        String md = JournalMarkdownFormatter.formatEntry(rec);
        assertTrue(md.contains("## Задачи"));
        assertTrue(md.contains("- [x] Отправить протокол"));
        assertTrue(JournalMarkdownFormatter.buildAudioFileName(rec).endsWith(".mp3"));
    }

    @Test
    public void microphoneArbiterPreventsConcurrentCaptureAndReleasesCleanly() {
        MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.KEYBOARD);
        MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.DIALOGUE_MIC);
        MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.RECORDER);
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);

        assertTrue(MicrophoneArbiter.tryAcquireMic(MicrophoneArbiter.Owner.KEYBOARD));
        assertTrue(MicrophoneArbiter.isInteractiveDictationActive());
        assertFalse(MicrophoneArbiter.tryAcquireMic(MicrophoneArbiter.Owner.DIALOGUE_MIC));
        assertFalse(MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER));
        assertFalse(MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS));
        assertTrue(MicrophoneArbiter.isPlaybackBlockedByRecorder());
        assertEquals(MicrophoneArbiter.Conflict.KEYBOARD_ACTIVE,
                MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.DIALOGUE_MIC));

        MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.KEYBOARD);
        assertFalse(MicrophoneArbiter.isInteractiveDictationActive());
        assertEquals(MicrophoneArbiter.Conflict.NONE,
                MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.DIALOGUE_MIC));

        // Active playback also excludes mic acquisition until released
        assertTrue(MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER));
        assertFalse(MicrophoneArbiter.tryAcquireMic(MicrophoneArbiter.Owner.RECORDER));
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
        assertTrue(MicrophoneArbiter.tryAcquireMic(MicrophoneArbiter.Owner.RECORDER));
        MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.RECORDER);
    }

    @Test
    public void recorderPreferredModelResolutionAndImportedFileCheck() {
        DialogueSettings.InstalledModel m1 = new DialogueSettings.InstalledModel(
                "streaming", "GigaAM v4", "ru", true, "/tmp/gigaam");
        DialogueSettings.InstalledModel m2 = new DialogueSettings.InstalledModel(
                "sensevoice", "SenseVoice Small", "zh", false, "/tmp/sensevoice.gguf");
        List<DialogueSettings.InstalledModel> list = Arrays.asList(m1, m2);

        assertEquals("sensevoice",
                RecorderService.resolvePreferredRecorderModel(list, "sensevoice", "").key);
        assertEquals("sensevoice",
                RecorderService.resolvePreferredRecorderModel(list, "", "SenseVoice Small").key);
        assertEquals("streaming",
                RecorderService.resolvePreferredRecorderModel(list, "", "").key);

        assertTrue(AudioImporter.isImportedFile(new java.io.File("/tmp/imp_170000.mp3")));
        assertFalse(AudioImporter.isImportedFile(new java.io.File("/tmp/rec_170000.m4a")));
    }

    @Test
    public void noteOutlineHelperSplitsH2IgnoresFencesAndAutoExpandsOnSearch() {
        String md = "Вступление\n"
                + "## Решения\n"
                + "Аня, не переноси встречу на 15 мая.\n"
                + "```\n## Не заголовок внутри кода\n```\n"
                + "## Задачи\n"
                + "- [ ] Проверить сборку\n"
                + "### Детали\n"
                + "Текст деталей";

        NoteOutlineHelper.Document doc = NoteOutlineHelper.parse(md);
        assertTrue(doc.hasH2Sections);
        assertEquals(3, doc.sections.size()); // preamble + Решения + Задачи
        assertEquals(3, doc.headings.size()); // Решения (2), Задачи (2), Детали (3)
        assertEquals("Решения", doc.headings.get(0).title);
        assertEquals("Задачи", doc.headings.get(1).title);
        assertEquals("Детали", doc.headings.get(2).title);

        java.util.Set<Integer> collapsed = new java.util.HashSet<>(Arrays.asList(1, 2));
        assertTrue(NoteOutlineHelper.isCollapsed(doc.sections.get(1), collapsed, ""));
        // Search query inside collapsed section 1 auto-expands section 1 while keeping section 2 collapsed!
        assertFalse(NoteOutlineHelper.isCollapsed(doc.sections.get(1), collapsed, "15 мая"));
        assertTrue(NoteOutlineHelper.isCollapsed(doc.sections.get(2), collapsed, "15 мая"));
        assertEquals(1, NoteOutlineHelper.countMatches(md, "15 мая"));

        // Replacing section body preserves H2 headings and other sections
        String updated = NoteOutlineHelper.replaceSectionBody(doc, 2, "- [x] Проверить сборку\n### Детали\nТекст деталей");
        assertTrue(updated.contains("## Задачи\n- [x] Проверить сборку"));
        assertTrue(updated.contains("## Решения\nАня, не переноси встречу на 15 мая."));

        // Numbered headings and ATX closing hashes retain exact visible title text
        NoteOutlineHelper.Document atxDoc = NoteOutlineHelper.parse(
                "## 1. План ##\nТекст раздела\n### 2. Детали ###\n### План ###");
        assertEquals(3, atxDoc.headings.size());
        assertEquals("1. План", atxDoc.headings.get(0).visibleTitle);
        assertEquals("2. Детали", atxDoc.headings.get(1).visibleTitle);
        assertEquals("План", atxDoc.headings.get(2).visibleTitle);

        // Leading/trailing whitespace on H2 raw line is preserved verbatim when updating a section (r6-f1)
        NoteOutlineHelper.Document paddedDoc = NoteOutlineHelper.parse(
                "  ## 1. План ##  \n- [ ] Задача\nТекст");
        String paddedUpdated = NoteOutlineHelper.replaceSectionBody(paddedDoc, 0, "- [x] Задача\nТекст");
        assertTrue(paddedUpdated.startsWith("  ## 1. План ##  \n- [x] Задача"));

        // Notes list snippet keeps prose clean and never glues checklist items into paragraphs
        String mixedNote = "# Релиз\n\n- [x] Проверить тесты\n- [ ] Согласовать выпуск\n\nАня подтвердила дату 15 мая.";
        String snippet = JournalEntry.buildSnippet("Релиз", mixedNote);
        assertEquals("Аня подтвердила дату 15 мая.", snippet);
        assertFalse(snippet.contains("\u2610"));
        assertFalse(snippet.contains("\u2611"));

        String tasksOnlyNote = "- [x] Первая задача\n- [ ] Вторая задача";
        String tasksSnippet = JournalEntry.buildSnippet("Чек-лист", tasksOnlyNote);
        assertTrue(tasksSnippet.contains("\n"));

        // Selective export helpers strip bold/plain speakers, preserve emphasis & prose colons,
        // preserve fenced code blocks, and deduplicate tasks/timecodes (r8-f4, r8-f5, r8-f7)
        assertEquals("Текст 1\nТекст 2\n**Не** переносить встречу\nСумма: 500 рублей",
                RecordingDetailActivity.stripMarksAndSpeakers(
                        "[00:04] **Анна:** Текст 1\n[00:18] Борис: Текст 2\n**Не** переносить встречу\nСумма: 500 рублей"));
        String summaryWithTasks = "## Итоги\n- Встреча 15 мая.\n~~~md\n```\n- [ ] Пример внутри кода\n~~~\n\n## Задачи\n- [x] [00:04] Подтвердить дату\n- [ ] Сверить отчёт [00:18]";
        String strippedSummary = RecordingDetailActivity.stripChecklistFromSummary(summaryWithTasks);
        assertTrue(strippedSummary.contains("Встреча 15 мая."));
        assertTrue(strippedSummary.contains("- [ ] Пример внутри кода"));
        assertFalse(strippedSummary.contains("Подтвердить дату"));
        assertFalse(strippedSummary.contains("## Задачи"));

        List<RecordingTasks.TaskItem> parsedExportTasks =
                RecordingTasks.parseFromMarkdown(summaryWithTasks, 120_000L, null);
        assertEquals(2, parsedExportTasks.size());
        String tasksWithMarks = RecordingDetailActivity.formatTasksAsMarkdown(parsedExportTasks, true);
        assertEquals("- [x] [00:04] Подтвердить дату\n- [ ] [00:18] Сверить отчёт", tasksWithMarks);
        String tasksWithoutMarks = RecordingDetailActivity.formatTasksAsMarkdown(parsedExportTasks, false);
        assertEquals("- [x] Подтвердить дату\n- [ ] Сверить отчёт", tasksWithoutMarks);

        // Timecode-only task neither duplicates nor leaks timecode (r9-f4)
        List<RecordingTasks.TaskItem> tcOnly = RecordingTasks.parseFromMarkdown("- [ ] [00:18]", 120_000L, null);
        assertEquals("- [ ] [00:18]", RecordingDetailActivity.formatTasksAsMarkdown(tcOnly, true));
        assertEquals("- [ ]", RecordingDetailActivity.formatTasksAsMarkdown(tcOnly, false));

        // Auto-generated dialogue title detection matches exact generator order & languages only (r9-f6)
        assertTrue(JournalEntry.isAutoDialogueTitle("Диалог RU \u21C4 EN", "ru-RU", "en-US"));
        assertTrue(JournalEntry.isAutoDialogueTitle("Dialogue RU \u21C4 EN", "ru-RU", "en-US"));
        assertFalse(JournalEntry.isAutoDialogueTitle("Диалог EN \u21C4 RU", "ru-RU", "en-US"));
        assertFalse(JournalEntry.isAutoDialogueTitle("Диалог RU-EN", "ru-RU", "en-US"));
        assertFalse(JournalEntry.isAutoDialogueTitle("Диалог RU \u21C4 EN", "ru-RU", "zh-CN"));
        assertFalse(JournalEntry.isAutoDialogueTitle("Встреча по релизу", "ru-RU", "en-US"));

        // Audio MIME & extension helpers handle imported formats including .3gp (r8-f13)
        assertEquals(".mp3", VoxFlowMarkdown.audioExtensionFor("meeting.mp3"));
        assertEquals("audio/mpeg", VoxFlowMarkdown.audioMimeTypeFor("meeting.mp3"));
        assertEquals("audio/wav", VoxFlowMarkdown.audioMimeTypeFor("meeting.wav"));
        assertEquals("audio/3gpp", VoxFlowMarkdown.audioMimeTypeFor("voice.3gp"));

        // Visible text search matches across bold, underscore italic, and preserves inline code literals
        String formatted = "**важная** встреча и _срочная_ правка `a*b` 15 мая";
        assertEquals(1, NoteOutlineHelper.countMatches(formatted, "важная встреча"));
        assertEquals(1, NoteOutlineHelper.countMatches(formatted, "срочная правка"));
        assertEquals(1, NoteOutlineHelper.countMatches(formatted, "a*b"));
        assertEquals(0, NoteOutlineHelper.countMatches(formatted, "**"));

        // Task checkmark sync keeps summary Markdown and RecordingTasks in lockstep
        String summaryMd = "## Задачи\n- [ ] Отправить отчёт\n- [x] Подписать акт";
        List<RecordingTasks.TaskItem> items = RecordingTasks.parseFromMarkdown(summaryMd, 60_000L, null);
        List<RecordingTasks.TaskItem> toggled = RecordingTasks.toggleById(items, items.get(0).id);
        String syncedMd = RecordingTasks.syncCheckmarksIntoMarkdown(summaryMd, toggled);
        assertTrue(syncedMd.contains("- [x] Отправить отчёт"));
        assertTrue(syncedMd.contains("- [x] Подписать акт"));
    }

    @Test
    public void helpArticlesAreAvailableOfflineInRussianAndEnglish() {
        assertEquals(9, HelpArticles.all().size());
        assertFalse(HelpArticles.search("звонк", true).isEmpty());
        assertFalse(HelpArticles.search("Markdown", false).isEmpty());
        assertNotNull(HelpArticles.findById("privacy"));
        assertEquals(3, HelpArticles.whatsNew040().size());
        assertTrue(HelpArticles.isRussian(new Locale("ru", "RU")));
        assertFalse(HelpArticles.isRussian(Locale.US));
    }
}
