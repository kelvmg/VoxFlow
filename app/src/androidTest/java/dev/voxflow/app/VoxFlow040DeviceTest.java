package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;

import androidx.appcompat.app.AppCompatDelegate;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.List;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.assertion.ViewAssertions.doesNotExist;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Instrumented Android tests verifying VoxFlow 0.40.0 persistence, migration,
 * soft-delete undo, draft recovery, conflict protection, and new screens.
 */
@RunWith(AndroidJUnit4.class)
public class VoxFlow040DeviceTest {
    private static final String TEST_DB = "voxflow_040_migration_test.db";
    private Context context;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        context.deleteDatabase(TEST_DB);
    }

    @After
    public void tearDown() {
        context.deleteDatabase(TEST_DB);
    }

    @Test
    public void migratesV2DatabaseToV3WithoutDataLossAndPreservesExplicitTitles() {
        // Seed a realistic v2 database matching VoxFlow 0.31.0 schema.
        SQLiteDatabase v2 = context.openOrCreateDatabase(TEST_DB, Context.MODE_PRIVATE, null);
        v2.execSQL("CREATE TABLE entries ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "kind TEXT NOT NULL, "
                + "title TEXT NOT NULL, "
                + "body TEXT NOT NULL, "
                + "summary TEXT NOT NULL DEFAULT '', "
                + "summary_template TEXT NOT NULL DEFAULT '', "
                + "audio_path TEXT, "
                + "audio_size_bytes INTEGER NOT NULL DEFAULT 0, "
                + "duration_ms INTEGER NOT NULL DEFAULT 0, "
                + "lang_a TEXT NOT NULL DEFAULT '', "
                + "lang_b TEXT NOT NULL DEFAULT '', "
                + "model_name TEXT NOT NULL DEFAULT '', "
                + "turn_count INTEGER NOT NULL DEFAULT 0, "
                + "turns_json TEXT NOT NULL DEFAULT '', "
                + "marks_json TEXT NOT NULL DEFAULT '', "
                + "speakers_json TEXT NOT NULL DEFAULT '', "
                + "created_at INTEGER NOT NULL, "
                + "updated_at INTEGER NOT NULL)");
        v2.execSQL("CREATE TABLE speaker_profiles ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "name TEXT NOT NULL, "
                + "embedding_json TEXT NOT NULL, "
                + "sample_count INTEGER NOT NULL DEFAULT 1, "
                + "updated_at INTEGER NOT NULL)");
        v2.execSQL("INSERT INTO entries (kind, title, body, created_at, updated_at) "
                + "VALUES ('note', 'Старая заметка 0.31', 'Аня, не переноси встречу на 15 мая.', 1700000000000, 1700000000000)");
        v2.setVersion(2);
        v2.close();

        JournalStore upgraded = new JournalStore(context, TEST_DB);
        try {
            List<JournalEntry> notes = upgraded.list(JournalEntry.KIND_NOTE, "");
            assertEquals(1, notes.size());
            JournalEntry migrated = notes.get(0);
            assertEquals("Старая заметка 0.31", migrated.title);
            assertEquals("Аня, не переноси встречу на 15 мая.", migrated.body);
            assertTrue("old titles must be preserved as explicit", migrated.hasExplicitTitle);
            assertEquals(1, migrated.revision);
            assertFalse(migrated.isDeleted());

            // Soft-delete hides entry from list/search, restore brings it back without data loss.
            assertTrue(upgraded.softDeleteEntry(migrated.id, System.currentTimeMillis() + 15_000L));
            assertEquals(0, upgraded.list(JournalEntry.KIND_NOTE, "").size());
            assertNull(upgraded.getById(migrated.id));
            assertNotNull(upgraded.getByIdIncludingDeleted(migrated.id));

            assertTrue(upgraded.restoreDeletedEntry(migrated.id));
            assertEquals(1, upgraded.list(JournalEntry.KIND_NOTE, "").size());

            // Revision-checked note update rejects stale revision.
            assertFalse(upgraded.updateNoteBodyIfRevisionMatches(migrated.id, null, true, "stale", 99));
            assertTrue(upgraded.updateNoteBodyIfRevisionMatches(migrated.id, null, true, "updated", 1));
            assertEquals(2, upgraded.getById(migrated.id).revision);

            // Drafts round-trip
            JournalStore.NoteDraft draft = new JournalStore.NoteDraft(
                    "draft-1", 0L, 0, "Черновик", true, "Текст черновика", 5, 5, 1700000001000L);
            assertTrue(upgraded.upsertDraft(draft));
            assertEquals(1, upgraded.listUnsavedNewDrafts().size());
            assertTrue(upgraded.deleteDraft("draft-1"));
            assertTrue(upgraded.listUnsavedNewDrafts().isEmpty());

            // Interrupted jobs marking on restart
            upgraded.upsertJob(new JournalStore.BackgroundJob(
                    "job-1", JournalStore.BackgroundJob.KIND_TRANSCRIBE, migrated.id, "",
                    1, "", JournalStore.BackgroundJob.STATUS_RUNNING, 1, 3, "", "",
                    1700000000000L, 1700000000000L));
            assertEquals(1, upgraded.markActiveJobsInterruptedBySystem());
            assertEquals(JournalStore.BackgroundJob.STATUS_INTERRUPTED,
                    upgraded.getJob("job-1").status);

            // SaveDialogueChecked refuses silent duplication when original is missing.
            DialogueTurn turn = new DialogueTurn(1, true, "ru-RU", "en-US", "Привет");
            JournalStore.SaveDialogueResult missing = upgraded.saveDialogueChecked(
                    9999L, "Исчезнувший диалог", "ru-RU", "en-US",
                    Collections.singletonList(turn), false);
            assertEquals(JournalStore.SaveDialogueStatus.MISSING_ORIGINAL, missing.status);
            assertEquals(0, upgraded.countByKind(JournalEntry.KIND_DIALOGUE));

            // Revision-checked transcription, summary & dialogue saves reject stale revisions.
            long recId = upgraded.insertRecording("Тест", "Исходный текст", null, 0L, 10_000L, "GigaAM v4", "");
            JournalEntry rec = upgraded.getById(recId);
            assertNotNull(rec);
            assertEquals(JournalStore.TranscriptionApplyResult.REVISION_CONFLICT,
                    upgraded.applyTranscriptionIfRevisionMatches(recId, rec.revision + 5, "Устаревшее", "GigaAM v4", ""));
            assertEquals(JournalStore.TranscriptionApplyResult.APPLIED,
                    upgraded.applyTranscriptionIfRevisionMatches(recId, rec.revision, "Обновлено", "GigaAM v4", "[]"));
            assertFalse(upgraded.updateSummaryWithTasksIfRevisionMatches(recId, rec.revision, "Итог", "Кратко", "[]"));
            JournalEntry recAfter = upgraded.getById(recId);
            assertNotNull(recAfter);
            assertTrue(upgraded.updateSummaryWithTasksIfRevisionMatches(recId, recAfter.revision, "Итог", "Кратко", "[]"));

            long dlg2 = upgraded.saveDialogue(0L, "Встреча 2", "ru-RU", "en-US", Collections.singletonList(turn));
            JournalEntry d2 = upgraded.getById(dlg2);
            assertNotNull(d2);
            assertEquals(JournalStore.SaveDialogueStatus.REVISION_CONFLICT,
                    upgraded.saveDialogueIfRevisionMatches(dlg2, d2.revision + 3, "Встреча 2", "ru-RU", "en-US",
                            Collections.singletonList(turn)).status);
            assertEquals(JournalStore.SaveDialogueStatus.UPDATED,
                    upgraded.saveDialogueIfRevisionMatches(dlg2, d2.revision, "Встреча 2", "ru-RU", "en-US",
                            Collections.singletonList(turn)).status);
        } finally {
            upgraded.close();
        }
    }

    @Test
    public void noteConflictViewDisallowsStaleReplaceAndPrepend() {
        try (ActivityScenario<NoteEditorActivity> scenario = ActivityScenario.launch(NoteEditorActivity.class)) {
            scenario.onActivity(activity -> {
                ((android.widget.EditText) activity.findViewById(R.id.input_note_body))
                        .setText("Обновлённый текст заметки сейчас.");
                activity.showAiResultDialog(
                        "Кратко",
                        "Сделай кратко",
                        "Исходный отправленный текст.",
                        1,
                        "Устаревший результат ИИ.");
            });
            onView(withText(R.string.note_conflict_title)).check(matches(isDisplayed()));
            onView(withText(R.string.note_conflict_sent_label)).check(matches(isDisplayed()));
            onView(withText(R.string.note_conflict_now_label)).check(matches(isDisplayed()));
            onView(withText(R.string.note_conflict_save_copy)).check(matches(isDisplayed()));
            onView(withText(R.string.note_ai_prepend)).check(doesNotExist());
            onView(withText(R.string.note_ai_replace)).check(doesNotExist());
        }
    }

    @Test
    public void helpDataTransferAndMarkdownMirrorScreensOpenCleanly() {
        try (ActivityScenario<HelpActivity> s1 = ActivityScenario.launch(HelpActivity.class)) {
            onView(withText(R.string.help_title)).check(matches(isDisplayed()));
        }
        try (ActivityScenario<WhatsNewActivity> s2 = ActivityScenario.launch(WhatsNewActivity.class)) {
            onView(withText(R.string.help_whats_new)).check(matches(isDisplayed()));
        }
        try (ActivityScenario<DataTransferActivity> s3 = ActivityScenario.launch(DataTransferActivity.class)) {
            onView(withText(R.string.data_transfer_title)).check(matches(isDisplayed()));
            onView(withText(R.string.data_transfer_reset_consents)).check(matches(isDisplayed()));
        }
        try (ActivityScenario<MarkdownMirrorActivity> s4 = ActivityScenario.launch(MarkdownMirrorActivity.class)) {
            onView(withId(R.id.txt_mirror_folder_name)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_mirror_primary)).check(matches(isDisplayed()));
        }
    }

    @Test
    public void captureVisualQaScreenshotsLightAndDark() throws Exception {
        int prevTheme = ThemePrefs.getMode(context);
        JournalStore store = JournalStore.get(context);
        long recId = store.insertRecording(
                "Синтетическая встреча 15 мая",
                "[00:04] **Анна:** Аня, не переноси встречу на 15 мая.\n\n[00:18] **Борис:** Договорились, оставляем 15 мая в 11:00.",
                null, 0L, 125_000L, "GigaAM v4", "");
        long noteId = store.insertNote(
                "План демо-встречи",
                true,
                "- [x] Проверить офлайн-распознавание\n- [ ] Согласовать дату 15 мая\n\nАня, не переноси встречу на 15 мая.");
        DialogueTurn t1 = new DialogueTurn(1, true, "ru-RU", "en-US", "Аня, не переноси встречу на 15 мая.");
        t1.translatedText = "Anya, do not move the meeting to May 15.";
        long dlgId = store.saveDialogue(0L, "Встреча · RU · EN", "ru-RU", "en-US", Collections.singletonList(t1));

        File outDir = new File(context.getExternalFilesDir(null), "qa_040");
        //noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();

        try {
            captureThemeSuite(outDir, "dark", AppCompatDelegate.MODE_NIGHT_YES, recId, noteId, dlgId);
            captureThemeSuite(outDir, "light", AppCompatDelegate.MODE_NIGHT_NO, recId, noteId, dlgId);
        } finally {
            if (recId > 0) store.deleteEntry(recId);
            if (noteId > 0) store.deleteEntry(noteId);
            if (dlgId > 0) store.deleteEntry(dlgId);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(
                    () -> ThemePrefs.setMode(context, prevTheme));
        }
    }

    private void captureThemeSuite(File outDir, String suffix, int nightMode,
                                   long recId, long noteId, long dlgId) throws Exception {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> ThemePrefs.setMode(context, nightMode));
        Thread.sleep(350);

        captureActivity(outDir, "home_recordings_" + suffix,
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS));
        captureActivity(outDir, "home_notes_" + suffix,
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_NOTES));
        captureActivity(outDir, "home_dialogues_" + suffix,
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_DIALOGUES));
        captureActivity(outDir, "home_settings_" + suffix,
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_SETTINGS));
        captureActivity(outDir, "recording_detail_" + suffix,
                new Intent(context, RecordingDetailActivity.class)
                        .putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, recId));
        captureActivity(outDir, "note_editor_" + suffix,
                new Intent(context, NoteEditorActivity.class)
                        .putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, noteId));
        captureActivity(outDir, "dialogue_detail_" + suffix,
                new Intent(context, DialogueDetailActivity.class)
                        .putExtra(DialogueDetailActivity.EXTRA_ENTRY_ID, dlgId));
        captureActivity(outDir, "processing_" + suffix, new Intent(context, ProcessingActivity.class));
        captureActivity(outDir, "markdown_mirror_" + suffix, new Intent(context, MarkdownMirrorActivity.class));
        captureActivity(outDir, "data_transfer_" + suffix, new Intent(context, DataTransferActivity.class));
        captureActivity(outDir, "help_" + suffix, new Intent(context, HelpActivity.class));
        captureActivity(outDir, "whats_new_" + suffix, new Intent(context, WhatsNewActivity.class));
    }

    private void captureActivity(File outDir, String name, Intent intent) throws Exception {
        try (ActivityScenario<?> scenario = ActivityScenario.launch(intent)) {
            Thread.sleep(500);
            Bitmap bmp = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
            assertNotNull("Screenshot failed for " + name, bmp);
            File target = new File(outDir, name + ".png");
            try (FileOutputStream fos = new FileOutputStream(target)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            bmp.recycle();
        }
    }
}
