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
            onView(withId(R.id.btn_mirror_primary)).check(matches(isDisplayed()));
        }
    }

    @Test
    public void captureVisualQaScreenshotsLightAndDark() throws Exception {
        int prevTheme = ThemePrefs.getMode(context);
        String prevEndpoint = PostProcessingSettings.getEndpoint(context);
        String prevModel = PostProcessingSettings.getModel(context);
        boolean prevProcessing = PostProcessingSettings.isEnabled(context);
        boolean prevTranslation = TranslationSettings.featureEnabled(context);
        String prevTranslationLang = TranslationSettings.selected(context);
        android.content.SharedPreferences ppPrefs = PostProcessingSettings.prefs(context);
        String prevProcConsent = ppPrefs.getString("consented_processing_recipient", null);
        String prevTransConsent = ppPrefs.getString("consented_translation_recipient", null);
        String prevDialogueConsent = ppPrefs.getString("consented_dialogue_recipient", null);
        String prevNoteAiConsent = ppPrefs.getString("note_ai_confirmed_target_v2", null);
        String prevRecAiConsent = ppPrefs.getString("recording_ai_confirmed_target", null);
        boolean prevFaceToFace = DialogueSettings.isFaceToFace(context);

        android.content.SharedPreferences mirrorPrefs =
                context.getSharedPreferences("voxflow_markdown_mirror", Context.MODE_PRIVATE);
        String prevMirrorUri = mirrorPrefs.getString("tree_uri", null);
        String prevMirrorLabel = mirrorPrefs.getString("folder_label", null);
        String prevMirrorErr = mirrorPrefs.getString("last_error", null);
        long prevMirrorSyncAt = mirrorPrefs.getLong("last_sync_at", 0L);
        boolean prevMirrorHasSyncAt = mirrorPrefs.contains("last_sync_at");
        boolean prevMirrorLost = mirrorPrefs.getBoolean("access_lost", false);

        JournalStore store = JournalStore.get(context);
        long recId = -1L;
        long noteId = -1L;
        long dlgId = -1L;
        File synthAudio = null;

        Throwable bodyFailure = null;
        try {
            // Temporarily detach mirror URI in SharedPreferences ONLY (without releasing SAF permission!)
            // inside try/finally so even an exception during setup always restores user mirror prefs.
            mirrorPrefs.edit().remove("tree_uri").commit();

            // Create a real synthetic non-empty audio file on disk so RecordingDetailActivity shows sticky player + delete-audio + .m4a export!
            File audioDir = new File(context.getFilesDir(), "recordings");
            //noinspection ResultOfMethodCallIgnored
            audioDir.mkdirs();
            synthAudio = new File(audioDir, "rec_qa_synth_040.m4a");
            try (FileOutputStream fos = new FileOutputStream(synthAudio)) {
                byte[] stub = new byte[4096];
                fos.write(stub);
            }

            List<RecorderMark> marks = java.util.Arrays.asList(
                    new RecorderMark(4_000L, "Дата встречи"),
                    new RecorderMark(18_000L, "Решение"));
            recId = store.insertRecording(
                    "Синтетическая встреча 15 мая",
                    "[00:04] **Анна:** Аня, не переноси встречу на 15 мая.\n\n[00:18] **Борис:** Договорились, оставляем 15 мая в 11:00.",
                    synthAudio.getAbsolutePath(), synthAudio.length(), 125_000L, "GigaAM v4",
                    RecorderMark.encodeList(marks));
            String synthSummary = "## Итоги\n- Встреча остаётся на **15 мая** в 11:00.\n\n## Задачи\n- [x] [00:04] Подтвердить дату 15 мая\n- [ ] [00:18] Отправить повестку команде";
            List<RecordingTasks.TaskItem> synthTasks = RecordingTasks.parseFromMarkdown(synthSummary, 125_000L, null);
            store.updateSummaryWithTasks(recId, synthSummary, "Итоги встречи", RecordingTasks.encode(synthTasks));

            noteId = store.insertNote(
                    "План демо-встречи",
                    true,
                    "## Подготовка\n- [x] Проверить офлайн-распознавание\n- [ ] Согласовать дату 15 мая\n\nАня, не переноси встречу на 15 мая.\n\n## Итоги и шаги\n### Проверка 15 мая\nПодготовить краткий отчёт по тестам.");

            DialogueTurn t1 = new DialogueTurn(1, true, "ru-RU", "en-US", "Аня, не переноси встречу на 15 мая.");
            t1.translatedText = "Anya, do not move the meeting to May 15.";
            DialogueTurn t2 = new DialogueTurn(2, false, "en-US", "zh-CN", "Confirmed, May 15 at 11:00 works.");
            t2.translatedText = "确认，5月15日11点可以。";
            dlgId = store.saveDialogue(0L, "Встреча по релизу", "ru-RU", "en-US", java.util.Arrays.asList(t1, t2));

            File outDir = new File(context.getExternalFilesDir(null), "qa_040_c2");
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();

            PostProcessingSettings.setEndpoint(context, "https://example.invalid/v1");
            PostProcessingSettings.setModel(context, "synthetic-model");
            PostProcessingSettings.revokeConsentsAndDisable(context);

            captureThemeSuite(outDir, "dark", AppCompatDelegate.MODE_NIGHT_YES, recId, noteId, dlgId);
            captureThemeSuite(outDir, "light", AppCompatDelegate.MODE_NIGHT_NO, recId, noteId, dlgId);
        } catch (Throwable t) {
            bodyFailure = t;
            throw t;
        } finally {
            StringBuilder cleanupProblems = new StringBuilder();
            long[] createdIds = { recId, noteId, dlgId };
            for (long id : createdIds) {
                if (id <= 0) continue;
                try {
                    if (!store.deleteEntry(id)) {
                        cleanupProblems.append("deleteEntry(").append(id).append(") returned false; ");
                    }
                } catch (RuntimeException e) {
                    cleanupProblems.append("deleteEntry(").append(id).append("): ").append(e).append("; ");
                }
            }
            if (synthAudio != null) {
                try {
                    if (synthAudio.exists() && !synthAudio.delete()) {
                        cleanupProblems.append("synthAudio.delete() returned false; ");
                    }
                } catch (RuntimeException e) {
                    cleanupProblems.append("synthAudio cleanup: ").append(e).append("; ");
                }
            }
            try {
                android.content.SharedPreferences.Editor me = mirrorPrefs.edit();
                if (prevMirrorUri == null) me.remove("tree_uri"); else me.putString("tree_uri", prevMirrorUri);
                if (prevMirrorLabel == null) me.remove("folder_label"); else me.putString("folder_label", prevMirrorLabel);
                if (prevMirrorErr == null) me.remove("last_error"); else me.putString("last_error", prevMirrorErr);
                if (prevMirrorHasSyncAt) me.putLong("last_sync_at", prevMirrorSyncAt); else me.remove("last_sync_at");
                if (!me.putBoolean("access_lost", prevMirrorLost).commit()) {
                    cleanupProblems.append("mirrorPrefs.commit() returned false; ");
                }
            } catch (RuntimeException e) {
                cleanupProblems.append("mirrorPrefs restore: ").append(e).append("; ");
            }
            try {
                PostProcessingSettings.RevocationReport revokeReport =
                        PostProcessingSettings.revokeConsentsAndDisable(context);
                if (!revokeReport.persisted) {
                    cleanupProblems.append("revokeConsentsAndDisable().persisted=false; ");
                }
                if (!PostProcessingSettings.setEndpoint(context, prevEndpoint)) {
                    cleanupProblems.append("setEndpoint(prevEndpoint) returned false; ");
                }
                PostProcessingSettings.setModel(context, prevModel);
                if (!prevEndpoint.equals(PostProcessingSettings.getEndpoint(context))) {
                    cleanupProblems.append("endpoint restore mismatch; ");
                }
                if (!prevModel.equals(PostProcessingSettings.getModel(context))) {
                    cleanupProblems.append("model restore mismatch; ");
                }
                // Restore saved recipient consents independently of whether processing/translation were active.
                if (prevProcConsent != null && !prevProcConsent.isEmpty()) {
                    PostProcessingSettings.recordProcessingConsent(context, prevProcConsent);
                    if (!prevProcConsent.equals(ppPrefs.getString("consented_processing_recipient", null))) {
                        cleanupProblems.append("processing consent restore mismatch; ");
                    }
                }
                if (prevTransConsent != null && !prevTransConsent.isEmpty()) {
                    PostProcessingSettings.recordTranslationConsent(context, prevTransConsent);
                    if (!prevTransConsent.equals(ppPrefs.getString("consented_translation_recipient", null))) {
                        cleanupProblems.append("translation consent restore mismatch; ");
                    }
                }
                if (prevDialogueConsent != null && !prevDialogueConsent.isEmpty()) {
                    PostProcessingSettings.recordDialogueConsent(context, prevDialogueConsent);
                    if (!prevDialogueConsent.equals(ppPrefs.getString("consented_dialogue_recipient", null))) {
                        cleanupProblems.append("dialogue consent restore mismatch; ");
                    }
                }
                if (prevNoteAiConsent != null && !prevNoteAiConsent.isEmpty()) {
                    PostProcessingSettings.confirmNoteAiDestinationFor(context, prevNoteAiConsent);
                    if (!prevNoteAiConsent.equals(ppPrefs.getString("note_ai_confirmed_target_v2", null))) {
                        cleanupProblems.append("note AI consent restore mismatch; ");
                    }
                }
                if (prevRecAiConsent != null && !prevRecAiConsent.isEmpty()) {
                    PostProcessingSettings.confirmRecordingAiDestinationFor(context, prevRecAiConsent);
                    if (!prevRecAiConsent.equals(ppPrefs.getString("recording_ai_confirmed_target", null))) {
                        cleanupProblems.append("recording AI consent restore mismatch; ");
                    }
                }
                if (prevProcessing) {
                    PostProcessingSettings.setEnabled(context, true);
                    if (!PostProcessingSettings.isEnabled(context)) {
                        cleanupProblems.append("processing enabled restore mismatch; ");
                    }
                    if (prevTranslation) {
                        TranslationSettings.setEnabled(context, true);
                        if (!TranslationSettings.featureEnabled(context)) {
                            cleanupProblems.append("translation enabled restore mismatch; ");
                        }
                        if (!prevTranslationLang.isEmpty()) {
                            TranslationSettings.select(context, prevTranslationLang);
                            if (!prevTranslationLang.equals(TranslationSettings.selected(context))) {
                                cleanupProblems.append("translation language restore mismatch; ");
                            }
                        }
                    }
                }
            } catch (RuntimeException e) {
                cleanupProblems.append("post-processing/translation restore: ").append(e).append("; ");
            }
            try {
                DialogueSettings.setFaceToFace(context, prevFaceToFace);
                if (DialogueSettings.isFaceToFace(context) != prevFaceToFace) {
                    cleanupProblems.append("faceToFace restore mismatch; ");
                }
            } catch (RuntimeException e) {
                cleanupProblems.append("dialogue restore: ").append(e).append("; ");
            }
            try {
                InstrumentationRegistry.getInstrumentation().runOnMainSync(
                        () -> ThemePrefs.setMode(context, prevTheme));
                if (ThemePrefs.getMode(context) != prevTheme) {
                    cleanupProblems.append("theme restore mismatch; ");
                }
            } catch (RuntimeException e) {
                cleanupProblems.append("theme restore: ").append(e).append("; ");
            }
            if (cleanupProblems.length() > 0) {
                AssertionError cleanupError = new AssertionError(
                        "Synthetic QA cleanup incomplete: " + cleanupProblems);
                if (bodyFailure != null) {
                    bodyFailure.addSuppressed(cleanupError);
                } else {
                    throw cleanupError;
                }
            }
        }
    }

    private void captureThemeSuite(File outDir, String suffix, int nightMode,
                                   long recId, long noteId, long dlgId) throws Exception {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> ThemePrefs.setMode(context, nightMode));
        Thread.sleep(350);

        // 1. Home 4 tabs
        captureActivity(outDir, "home_recordings_" + suffix,
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS));
        captureActivity(outDir, "home_notes_" + suffix,
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_NOTES));
        captureActivity(outDir, "home_dialogues_" + suffix,
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_DIALOGUES));
        captureActivity(outDir, "home_settings_" + suffix,
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_SETTINGS));

        // 2. Processing: Raw, Style, Translate (ZH), and Consent dialog
        PostProcessingSettings.revokeConsentsAndDisable(context);
        captureActivity(outDir, "processing_raw_" + suffix, new Intent(context, ProcessingActivity.class));

        try (ActivityScenario<ProcessingActivity> sc = ActivityScenario.launch(ProcessingActivity.class)) {
            Thread.sleep(350);
            sc.onActivity(a -> a.findViewById(R.id.mode_card_style).performClick());
            Thread.sleep(350);
            snap(outDir, "processing_consent_" + suffix);
        }

        String recipient = PostProcessingSettings.recipientKey(context);
        PostProcessingSettings.enableProcessingMode(context, recipient);
        captureActivity(outDir, "processing_style_" + suffix, new Intent(context, ProcessingActivity.class));

        PostProcessingSettings.enableTranslationMode(context, recipient, TranslationSettings.CHINESE);
        captureActivity(outDir, "processing_translate_zh_" + suffix, new Intent(context, ProcessingActivity.class));
        PostProcessingSettings.revokeConsentsAndDisable(context);

        // 3. Recording Detail: Text (with audio), Summary, Tasks, Search nav, Selective Export, Progress+Cancel
        Intent recIntent = new Intent(context, RecordingDetailActivity.class)
                .putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, recId);
        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(recIntent)) {
            Thread.sleep(450);
            snap(outDir, "recording_detail_summary_" + suffix);

            sc.onActivity(a -> a.findViewById(R.id.tab_recording_transcript).performClick());
            Thread.sleep(350);
            snap(outDir, "recording_detail_text_" + suffix);

            sc.onActivity(a -> a.findViewById(R.id.tab_recording_tasks).performClick());
            Thread.sleep(350);
            snap(outDir, "recording_detail_tasks_" + suffix);

            sc.onActivity(a -> {
                a.findViewById(R.id.btn_recording_search).performClick();
                ((android.widget.EditText) a.findViewById(R.id.input_recording_search)).setText("15 мая");
            });
            Thread.sleep(350);
            snap(outDir, "recording_detail_search_" + suffix);

            sc.onActivity(a -> {
                a.findViewById(R.id.btn_recording_search).performClick();
                android.view.View progressCard = a.findViewById(R.id.card_transcribe_progress);
                progressCard.setVisibility(android.view.View.VISIBLE);
                ((android.widget.TextView) a.findViewById(R.id.txt_transcribe_status))
                        .setText(a.getString(R.string.transcribe_notif_progress, 48));
                ((WaveformView) a.findViewById(R.id.transcribe_waveform))
                        .setWaveState(WaveformView.WaveState.TRANSCRIBING);
            });
            Thread.sleep(350);
            snap(outDir, "recording_detail_progress_" + suffix);

            sc.onActivity(a -> {
                a.findViewById(R.id.card_transcribe_progress).setVisibility(android.view.View.GONE);
                try {
                    java.lang.reflect.Method m = RecordingDetailActivity.class.getDeclaredMethod("showSelectiveExportDialog");
                    m.setAccessible(true);
                    m.invoke(a);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Thread.sleep(400);
            snap(outDir, "recording_detail_export_" + suffix);
        }

        // 4. Note Editor: Reading with H2 + Outline, Search with Prev/Next, Edit + Markdown toolbar, AI Picker, Conflict
        Intent noteIntent = new Intent(context, NoteEditorActivity.class)
                .putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, noteId);
        try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(noteIntent)) {
            Thread.sleep(450);
            snap(outDir, "note_editor_h2_" + suffix);

            sc.onActivity(a -> {
                a.findViewById(R.id.btn_note_search).performClick();
                ((android.widget.EditText) a.findViewById(R.id.input_note_search)).setText("15 мая");
            });
            Thread.sleep(350);
            snap(outDir, "note_editor_search_" + suffix);

            sc.onActivity(a -> {
                a.findViewById(R.id.btn_note_search).performClick();
                a.findViewById(R.id.btn_note_save).performClick();
            });
            Thread.sleep(350);
            snap(outDir, "note_editor_edit_" + suffix);

            sc.onActivity(a -> a.findViewById(R.id.btn_note_ai).performClick());
            Thread.sleep(400);
            snap(outDir, "note_editor_ai_picker_" + suffix);
        }
        try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(noteIntent)) {
            Thread.sleep(350);
            sc.onActivity(a -> {
                ((android.widget.EditText) a.findViewById(R.id.input_note_body))
                        .setText("## Подготовка\nАня, переносим встречу на 16 мая (новая ручная правка).");
                a.showAiResultDialog("Кратко", "Сделай кратко",
                        "## Подготовка\nАня, не переноси встречу на 15 мая.", 1,
                        "Итог: встреча 15 мая.");
            });
            Thread.sleep(400);
            snap(outDir, "note_editor_conflict_" + suffix);
        }
        // Clean up any auto-saved draft from the conflict preview so light-theme search sees original H2 text!
        JournalStore.NoteDraft staleDraft = JournalStore.get(context).getDraftByEntryId(noteId);
        if (staleDraft != null) {
            JournalStore.get(context).deleteDraft(staleDraft.draftUuid);
        }

        // 5. Dialogues: Detail, Live Dialogue, Face-to-Face both sides
        captureActivity(outDir, "dialogue_detail_" + suffix,
                new Intent(context, DialogueDetailActivity.class)
                        .putExtra(DialogueDetailActivity.EXTRA_ENTRY_ID, dlgId));
        DialogueSettings.setFaceToFace(context, false);
        captureActivity(outDir, "dialogue_live_" + suffix,
                new Intent(context, DialogueActivity.class)
                        .putExtra(DialogueActivity.EXTRA_ENTRY_ID, dlgId));
        DialogueSettings.setFaceToFace(context, true);
        captureActivity(outDir, "dialogue_face_to_face_" + suffix,
                new Intent(context, DialogueActivity.class)
                        .putExtra(DialogueActivity.EXTRA_ENTRY_ID, dlgId));
        DialogueSettings.setFaceToFace(context, false);

        // 6. Recorder: Ready, Recording, Paused
        try (ActivityScenario<RecorderActivity> sc = ActivityScenario.launch(RecorderActivity.class)) {
            Thread.sleep(400);
            snap(outDir, "recorder_ready_" + suffix);
            sc.onActivity(a -> invokeRenderState(a, true, false, 78_000L));
            Thread.sleep(350);
            snap(outDir, "recorder_recording_" + suffix);
            sc.onActivity(a -> invokeRenderState(a, true, true, 102_000L));
            Thread.sleep(350);
            snap(outDir, "recorder_paused_" + suffix);
        }

        // 7. Keyboard (Letters, Voice wave Recording, Voice wave AI, Consent sheet, Error sheet)
        captureKeyboardStates(outDir, suffix);

        // 8. Models, Dictation/Recording settings, Connection, Data Transfer, Markdown Copies (off / access lost / partial error), Help, What's New
        captureActivity(outDir, "models_" + suffix, new Intent(context, ModelsActivity.class));
        captureActivity(outDir, "recording_settings_" + suffix, new Intent(context, RecordingSettingsActivity.class));
        captureActivity(outDir, "connection_" + suffix, new Intent(context, ConnectionActivity.class));

        PostProcessingSettings.setEndpoint(context, "");
        PostProcessingSettings.setModel(context, "");
        captureActivity(outDir, "data_transfer_" + suffix, new Intent(context, DataTransferActivity.class));
        PostProcessingSettings.setEndpoint(context, "https://example.invalid/v1");
        PostProcessingSettings.setModel(context, "synthetic-model");

        try (ActivityScenario<MarkdownMirrorActivity> sc = ActivityScenario.launch(MarkdownMirrorActivity.class)) {
            Thread.sleep(300);
            sc.onActivity(a -> a.renderState(false, false, "", ""));
            Thread.sleep(250);
            snap(outDir, "markdown_mirror_off_" + suffix);

            sc.onActivity(a -> a.renderState(true, true, "Documents/VoxFlow", ""));
            Thread.sleep(250);
            snap(outDir, "markdown_mirror_access_lost_" + suffix);

            sc.onActivity(a -> a.renderState(true, false, "Documents/VoxFlow",
                    a.getString(R.string.mirror_partial_failure, 3, 1)));
            Thread.sleep(250);
            snap(outDir, "markdown_mirror_partial_err_" + suffix);
        }

        captureActivity(outDir, "help_" + suffix, new Intent(context, HelpActivity.class));
        captureActivity(outDir, "whats_new_" + suffix, new Intent(context, WhatsNewActivity.class));
    }

    private void invokeRenderState(RecorderActivity a, boolean active, boolean paused, long elapsedMs) {
        try {
            java.lang.reflect.Method m = RecorderActivity.class.getDeclaredMethod(
                    "renderState", boolean.class, boolean.class, long.class);
            m.setAccessible(true);
            m.invoke(a, active, paused, elapsedMs);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void captureKeyboardStates(File outDir, String suffix) throws Exception {
        try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(HomeActivity.class)) {
            Thread.sleep(350);
            final android.view.View[] rootRef = {null};
            final ImeSheetController[] sheetRef = {null};
            final LetterKeyboardView[] lettersRef = {null};
            sc.onActivity(activity -> {
                android.widget.LinearLayout host = new android.widget.LinearLayout(activity);
                host.setOrientation(android.widget.LinearLayout.VERTICAL);
                host.setGravity(android.view.Gravity.BOTTOM);
                android.view.View ime = activity.getLayoutInflater().inflate(R.layout.ime_layout, host, false);
                host.addView(ime);
                LetterKeyboardView letters = new LetterKeyboardView(activity, new LetterKeyboardView.Listener() {
                    @Override public void type(String text) {}
                    @Override public void backspace() {}
                    @Override public void enter() {}
                    @Override public void voice() {}
                    @Override public void moveCursor(int steps) {}
                });
                letters.setVisibility(android.view.View.GONE);
                ((android.widget.LinearLayout) ime).addView(letters,
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        activity.getResources().getDimensionPixelSize(R.dimen.ime_panel_height));
                activity.setContentView(host);
                rootRef[0] = ime;
                lettersRef[0] = letters;
                android.view.View mainPanel = ime.findViewById(R.id.ime_panel_main);
                android.widget.FrameLayout sheetBox = ime.findViewById(R.id.ime_dynamic_sheet);
                sheetRef[0] = new ImeSheetController(activity, sheetBox, mainPanel, new ImeSheetController.Host() {
                    @Override public void onSheetClosed(android.view.View target) {}
                    @Override public void onSelectLocalOnly() {}
                    @Override public void onRequestServerProcessing() {}
                    @Override public void onOpenStylesFromSettings() {}
                    @Override public void onOpenTranslationFromSettings() {}
                    @Override public void onOpenNetFromSettings() {}
                    @Override public void onOpenAppHome() {}
                    @Override public void onOpenModels() {}
                    @Override public void onRequestMicPermission() {}
                    @Override public void onOpenServerConfig() {}
                    @Override public void onConsentConfirmed(ImeSheetController.ConsentMode m, String r, int s, String l) {}
                    @Override public void onSwitchToLetters() {}
                    @Override public void onStartNewRecording() {}
                    @Override public void onKeepExistingText() {}
                    @Override public void onRetryCurrentFailure() {}
                    @Override public void onCancelDeferredCommit() {}
                });
                WaveformView wf = ime.findViewById(R.id.ime_waveform);
                wf.setWaveState(WaveformView.WaveState.RECORDING);
                RecordPadView pad = ime.findViewById(R.id.ime_record_container);
                android.widget.ImageView recIcon = ime.findViewById(R.id.ime_mic_icon);
                if (pad != null) pad.setPadState(WaveformView.WaveState.RECORDING, true, recIcon);
                for (int k = 0; k < 12; k++) {
                    wf.setLevel(0.45f + 0.45f * ((k % 3) / 2f));
                }
            });
            Thread.sleep(120);
            sc.onActivity(activity -> {
                WaveformView wf = rootRef[0].findViewById(R.id.ime_waveform);
                wf.setLevel(0.88f);
            });
            Thread.sleep(60);
            snap(outDir, "keyboard_voice_wave_recording_" + suffix);

            sc.onActivity(activity -> {
                WaveformView wf = rootRef[0].findViewById(R.id.ime_waveform);
                wf.setWaveState(WaveformView.WaveState.TRANSCRIBING);
                RecordPadView pad = rootRef[0].findViewById(R.id.ime_record_container);
                android.widget.ImageView recIcon = rootRef[0].findViewById(R.id.ime_mic_icon);
                if (pad != null) pad.setPadState(WaveformView.WaveState.TRANSCRIBING, true, recIcon);
            });
            Thread.sleep(350);
            snap(outDir, "keyboard_voice_wave_transcribing_" + suffix);

            sc.onActivity(activity -> {
                WaveformView wf = rootRef[0].findViewById(R.id.ime_waveform);
                wf.setWaveState(WaveformView.WaveState.POST_PROCESSING);
                RecordPadView pad = rootRef[0].findViewById(R.id.ime_record_container);
                android.widget.ImageView recIcon = rootRef[0].findViewById(R.id.ime_mic_icon);
                if (pad != null) pad.setPadState(WaveformView.WaveState.POST_PROCESSING, true, recIcon);
            });
            Thread.sleep(350);
            snap(outDir, "keyboard_voice_wave_ai_" + suffix);

            sc.onActivity(activity -> {
                rootRef[0].findViewById(R.id.ime_panel_main).setVisibility(android.view.View.GONE);
                lettersRef[0].setVisibility(android.view.View.VISIBLE);
            });
            Thread.sleep(350);
            snap(outDir, "keyboard_letters_" + suffix);

            sc.onActivity(activity -> {
                lettersRef[0].setVisibility(android.view.View.GONE);
                rootRef[0].findViewById(R.id.ime_panel_main).setVisibility(android.view.View.VISIBLE);
                sheetRef[0].showConsentSheet(null,
                        ImeSheetController.ConsentMode.PROCESSING_AND_TRANSLATION, -1, TranslationSettings.ENGLISH);
            });
            Thread.sleep(350);
            snap(outDir, "keyboard_consent_" + suffix);

            sc.onActivity(activity -> {
                sheetRef[0].closeSilently();
                sheetRef[0].showIssueSheet(ImeSheetController.SheetKind.ERROR, null,
                        activity.getString(R.string.ime_failed));
            });
            Thread.sleep(350);
            snap(outDir, "keyboard_error_" + suffix);
        }
    }

    private void captureActivity(File outDir, String name, Intent intent) throws Exception {
        try (ActivityScenario<?> scenario = ActivityScenario.launch(intent)) {
            Thread.sleep(500);
            snap(outDir, name);
        }
    }

    private void snap(File outDir, String name) throws Exception {
        Bitmap bmp = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull("Screenshot failed for " + name, bmp);
        File target = new File(outDir, name + ".png");
        try (FileOutputStream fos = new FileOutputStream(target)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
        }
        bmp.recycle();
    }

    @Test
    public void captureEmptyRecordingsViewportCheck() throws Exception {
        String tag = InstrumentationRegistry.getArguments().getString("qa_tag", "empty_320dp");
        int prevTheme = ThemePrefs.getMode(context);
        File outDir = new File(context.getExternalFilesDir(null), "qa_040_c2");
        //noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                    ThemePrefs.setMode(context, AppCompatDelegate.MODE_NIGHT_NO));
            Thread.sleep(350);
            captureActivity(outDir, tag,
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS));
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                    ThemePrefs.setMode(context, prevTheme));
        }
    }
}
