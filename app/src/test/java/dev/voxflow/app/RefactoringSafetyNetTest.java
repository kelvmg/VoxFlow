package dev.voxflow.app;

import android.text.InputType;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Phase 3 characterization tests (Safety Net) written against the unmodified
 * production code prior to Batches 3, 4, and 6a refactoring.
 *
 * <p>Captures exact observable contracts for:
 * <ul>
 *   <li>{@link JournalStore} value types, pending-recovery serialization, and job state flags</li>
 *   <li>{@link RecordingDetailActivity} selective-export sanitization helpers</li>
 *   <li>{@link DeleteSlideController} and {@link EditorTarget} contracts relied upon by IME controllers</li>
 * </ul>
 */
public class RefactoringSafetyNetTest {

    @Test
    public void journalStorePendingRecordingSanitizesFileNameClampsNumbersAndRoundTripsJson() {
        JournalStore.PendingRecording item = new JournalStore.PendingRecording(
                "../../nested/rec_123.m4a",
                "  Запись встречи  ",
                -50L,
                -10L,
                "  GigaAM v4  ",
                "[{\"timeMs\":1000}]",
                "[0.1,0.5]");
        assertEquals("rec_123.m4a", item.audioFileName);
        assertEquals("Запись встречи", item.title);
        assertEquals(0L, item.audioSizeBytes);
        assertEquals(0L, item.durationMs);
        assertEquals("GigaAM v4", item.modelName);

        JournalStore.PendingRecording emptyFile = new JournalStore.PendingRecording(
                null, "ignored", 10L, 20L, "m", "", "");
        assertEquals("", emptyFile.audioFileName);

        String json = JournalStore.encodePendingRecordings(Arrays.asList(item, emptyFile, null));
        List<JournalStore.PendingRecording> decoded = JournalStore.decodePendingRecordings(json);
        assertEquals(1, decoded.size());
        assertEquals("rec_123.m4a", decoded.get(0).audioFileName);
        assertEquals("Запись встречи", decoded.get(0).title);
        assertEquals("GigaAM v4", decoded.get(0).modelName);
        assertEquals("[{\"timeMs\":1000}]", decoded.get(0).marksJson);
        assertEquals("[0.1,0.5]", decoded.get(0).peaksJson);

        assertTrue(JournalStore.decodePendingRecordings(null).isEmpty());
        assertTrue(JournalStore.decodePendingRecordings("   ").isEmpty());
        assertTrue(JournalStore.decodePendingRecordings("{broken json").isEmpty());
        assertEquals("[]", JournalStore.encodePendingRecordings(Collections.emptyList()));
    }

    @Test
    public void journalStoreBackgroundJobActiveInterruptedAndSaveDialogueResultContracts() {
        JournalStore.BackgroundJob queued = new JournalStore.BackgroundJob(
                "j1", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_QUEUED, 0, 1, "", "", 10L, 20L);
        JournalStore.BackgroundJob diarizing = new JournalStore.BackgroundJob(
                "j2", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_DIARIZING, 0, 1, "", "", 10L, 20L);
        JournalStore.BackgroundJob running = new JournalStore.BackgroundJob(
                "j3", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_RUNNING, 1, 2, "", "", 10L, 20L);
        JournalStore.BackgroundJob interrupted = new JournalStore.BackgroundJob(
                "j4", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_INTERRUPTED, 1, 2, "", "", 10L, 20L);
        JournalStore.BackgroundJob completed = new JournalStore.BackgroundJob(
                "j5", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_COMPLETED, 2, 2, "", "", 10L, 20L);
        JournalStore.BackgroundJob failed = new JournalStore.BackgroundJob(
                "j6", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_FAILED, 1, 2, "err", "", 10L, 20L);
        JournalStore.BackgroundJob cancelled = new JournalStore.BackgroundJob(
                "j7", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 2, "", "", 10L, 20L);

        assertTrue(queued.isActive());
        assertTrue(diarizing.isActive());
        assertTrue(running.isActive());
        assertFalse(interrupted.isActive());
        assertTrue(interrupted.isInterrupted());
        assertFalse(completed.isActive());
        assertFalse(failed.isActive());
        assertFalse(cancelled.isActive());

        assertTrue(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.SAVED, 5L).isOk());
        assertTrue(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.UPDATED, 5L).isOk());
        assertFalse(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.MISSING_ORIGINAL, -1L).isOk());
        assertFalse(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.REVISION_CONFLICT, -1L).isOk());
        assertFalse(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.WRITE_FAILED, -1L).isOk());
    }

    @Test
    public void recordingDetailStripChecklistPreservesFencesAndDropsEmptyTasksHeadings() {
        String input = "## Итоги\n"
                + "Договорились о релизе.\n\n"
                + "```markdown\n"
                + "- [ ] Не удалять чекбокс внутри блока кода\n"
                + "## Задачи\n"
                + "```\n\n"
                + "## Задачи\n"
                + "- [ ] Подготовить отчёт\n"
                + "- [x] Проверить тесты\n";
        String stripped = RecordingDetailActivity.stripChecklistFromSummary(input);
        assertTrue(stripped.contains("Договорились о релизе."));
        assertTrue(stripped.contains("- [ ] Не удалять чекбокс внутри блока кода"));
        assertFalse(stripped.contains("Подготовить отчёт"));
        assertFalse(stripped.contains("Проверить тесты"));
        // The trailing empty "## Задачи" heading outside the code fence must be removed
        assertFalse(stripped.endsWith("## Задачи"));

        // Non-empty Tasks heading (with non-checkbox prose) must be preserved
        String mixed = "## Tasks\nОбщий комментарий\n- [ ] Сделать X\n";
        String strippedMixed = RecordingDetailActivity.stripChecklistFromSummary(mixed);
        assertTrue(strippedMixed.contains("## Tasks"));
        assertTrue(strippedMixed.contains("Общий комментарий"));
        assertFalse(strippedMixed.contains("Сделать X"));

        assertEquals("", RecordingDetailActivity.stripChecklistFromSummary(null));
        assertEquals("", RecordingDetailActivity.stripChecklistFromSummary("   "));
    }

    @Test
    public void recordingDetailStripMarksAndSpeakersPreservesBoldEmphasisAndProseColons() {
        String transcript = "[00:05] **Анна:** Привет, начнём встречу.\n"
                + "[01:12:30] **Борис**: Сумма: 500 рублей.\n"
                + "[00:18] Виктор: Проверь https://example.org сегодня.\n"
                + "**Не** переносить дедлайн.\n"
                + "Итог: оставляем план как есть.";
        String stripped = RecordingDetailActivity.stripMarksAndSpeakers(transcript);
        String[] lines = stripped.split("\n");
        assertEquals(5, lines.length);
        assertEquals("Привет, начнём встречу.", lines[0]);
        assertEquals("Сумма: 500 рублей.", lines[1]);
        assertEquals("Проверь https://example.org сегодня.", lines[2]);
        assertEquals("**Не** переносить дедлайн.", lines[3]);
        assertEquals("Итог: оставляем план как есть.", lines[4]);

        assertEquals("", RecordingDetailActivity.stripMarksAndSpeakers(null));
    }

    @Test
    public void deleteSlideAndPasswordInputTypeContractsForImeControllers() {
        DeleteSlideController ctrl = new DeleteSlideController(20f, 28f, 14f, 10f);
        ctrl.onDown(300f, 500f);
        assertTrue(ctrl.isStill());
        assertTrue(ctrl.isTap());

        // Small jitter stays tap and 0 words
        assertEquals(0, ctrl.onMove(295f, 502f));
        assertTrue(ctrl.isTap());

        // Dragging left selects words monotonically; dragging back right cancels to 0
        int w1 = ctrl.onMove(270f, 500f);
        assertTrue("Dragging left past slop must select at least 1 word", w1 >= 1);
        assertFalse(ctrl.isStill());
        int w2 = ctrl.onMove(210f, 500f);
        assertTrue("Dragging further left must select more words", w2 > w1);
        assertEquals(0, ctrl.onMove(300f, 500f));

        // Password bitmask characterization
        assertTrue(EditorTarget.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
        assertTrue(EditorTarget.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        assertTrue(EditorTarget.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD));
        assertTrue(EditorTarget.isPasswordInputType(
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD));
        assertFalse(EditorTarget.isPasswordInputType(InputType.TYPE_CLASS_TEXT));
        assertFalse(EditorTarget.isPasswordInputType(InputType.TYPE_CLASS_NUMBER));
    }
}
