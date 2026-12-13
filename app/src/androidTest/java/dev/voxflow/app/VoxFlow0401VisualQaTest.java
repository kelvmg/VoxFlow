package dev.voxflow.app;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.view.View;
import android.widget.ImageButton;

import androidx.appcompat.app.AppCompatDelegate;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;

/**
 * Comprehensive OVI-049 (VoxFlow 0.40.1) visual and behavioral verification suite
 * covering audit items 1-26 in light and dark themes, empty lists, open search,
 * live/paused recorder states, play-button dimming/restoration, and STOP_ON_HIDE fidelity.
 */
@RunWith(AndroidJUnit4.class)
public class VoxFlow0401VisualQaTest {

    private Context context;

    @Before
    public void setUp() {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @Test
    public void dictationStopOnHideSemanticsNotInverted() {
        boolean prevStop = MarkerPrefs.isEnabled(context, MarkerPrefs.STOP_ON_HIDE, false);
        try {
            MarkerPrefs.setEnabled(context, MarkerPrefs.STOP_ON_HIDE, false, false);
            assertFalse("marker absent means keep recording", MarkerPrefs.isEnabled(context, MarkerPrefs.STOP_ON_HIDE, false));
            MarkerPrefs.setEnabled(context, MarkerPrefs.STOP_ON_HIDE, false, true);
            assertTrue("marker present means stop on hide", MarkerPrefs.isEnabled(context, MarkerPrefs.STOP_ON_HIDE, false));
        } finally {
            MarkerPrefs.setEnabled(context, MarkerPrefs.STOP_ON_HIDE, false, prevStop);
        }
    }

    @Test
    public void captureOvi049FullVerificationGallery() throws Exception {
        int prevTheme = ThemePrefs.getMode(context);
        String prevModel = ModelStore.activeModel(context);
        String prevEndpoint = PostProcessingSettings.getEndpoint(context);
        String prevAiModel = PostProcessingSettings.getModel(context);
        boolean prevFaceToFace = DialogueSettings.isFaceToFace(context);
        boolean prevOfflineOnly = DialogueSettings.isOfflineOnly(context);
        SharedPreferences mirrorPrefs =
                context.getSharedPreferences("voxflow_markdown_mirror", Context.MODE_PRIVATE);
        String prevMirrorUri = mirrorPrefs.getString("tree_uri", null);
        String prevMirrorLabel = mirrorPrefs.getString("folder_label", null);

        JournalStore store = JournalStore.get(context);
        List<Long> createdIds = new ArrayList<>();
        List<File> tempFiles = new ArrayList<>();
        File stubModel = null;
        long synthSpeakerProfileId = -1L;

        try {
            mirrorPrefs.edit().remove("tree_uri").commit();
            File outDir = new File(context.getExternalFilesDir(null), "qa_0401_full");
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();

            // 1) Models screen BEFORE installing any model (Audit #21: no empty downloaded card)
            setThemeSync(AppCompatDelegate.MODE_NIGHT_NO);
            captureActivity(outDir, "21_models_empty_light", new Intent(context, ModelsActivity.class));
            setThemeSync(AppCompatDelegate.MODE_NIGHT_YES);
            captureActivity(outDir, "21_models_empty_dark", new Intent(context, ModelsActivity.class));

            // 2) Empty lists (Audit #7-9) + contextual Voice Bank entry when speaker profile exists
            setThemeSync(AppCompatDelegate.MODE_NIGHT_NO);
            captureActivity(outDir, "07_empty_recordings_light",
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS));
            captureActivity(outDir, "08_empty_notes_light",
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_NOTES));
            captureActivity(outDir, "09_empty_dialogues_light",
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_DIALOGUES));

            float[] unitEmb = new float[192];
            unitEmb[0] = 1.0f;
            synthSpeakerProfileId = store.upsertSpeakerProfile(0L, "Анна Смирнова", unitEmb);
            try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS))) {
                Thread.sleep(350);
                onView(withId(R.id.btn_empty_rec_voices)).check(matches(isDisplayed()));
                saveShot(outDir, "07b_empty_recordings_voicebank_light");
            }
            if (synthSpeakerProfileId > 0) {
                store.deleteSpeakerProfile(synthSpeakerProfileId);
                synthSpeakerProfileId = -1L;
            }

            // 3) Recorder BEFORE start with NO model installed (Audit #10: compact audio-only pill)
            captureActivity(outDir, "10_recorder_no_model_light", new Intent(context, RecorderActivity.class));
            setThemeSync(AppCompatDelegate.MODE_NIGHT_YES);
            captureActivity(outDir, "10_recorder_no_model_dark", new Intent(context, RecorderActivity.class));

            // 4) Install stub local model so QuickStart is completed & models/recorder/dialogue show ready state
            File modelsDir = ModelStore.modelsDir(context);
            //noinspection ResultOfMethodCallIgnored
            modelsDir.mkdirs();
            String stubModelName = StreamingSettings.runtimePath(context) != null
                    ? ModelCatalog.ORDINARY_GIGAAM_V4 : "gigaam-v4.gguf";
            stubModel = new File(modelsDir, stubModelName);
            if (!stubModel.exists()) {
                try (FileOutputStream fos = new FileOutputStream(stubModel)) {
                    fos.write(new byte[1024]);
                }
            } else {
                stubModel = null;
            }
            ModelStore.setActiveModel(context, stubModelName);
            PostProcessingSettings.setEndpoint(context, "https://demo.example/v1");
            PostProcessingSettings.setModel(context, "synthetic-model");

            // Create rich synthetic audio files + entries
            File audioDir = new File(context.getFilesDir(), "recordings");
            //noinspection ResultOfMethodCallIgnored
            audioDir.mkdirs();
            File audio1 = new File(audioDir, "rec_0401_qa_1.m4a");
            File audio2 = new File(audioDir, "rec_0401_qa_2.m4a");
            for (File f : Arrays.asList(audio1, audio2)) {
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    fos.write(new byte[4096]);
                }
                tempFiles.add(f);
            }
            float[] synthPeaks = new float[56];
            for (int i = 0; i < synthPeaks.length; i++) {
                double v = 0.28 + 0.62 * Math.abs(Math.sin(i * 0.42)) * (0.65 + 0.35 * Math.cos(i * 0.17));
                synthPeaks[i] = (float) Math.min(1.0, Math.max(0.12, v));
            }
            String peaksJson = JournalEntry.encodePeaks(synthPeaks);

            List<RecorderMark> marks = Arrays.asList(
                    new RecorderMark(4_000L, "Дата запуска"),
                    new RecorderMark(18_000L, "Решение"));
            long r1 = store.insertRecording(
                    "Запуск сайта",
                    "[00:04] **Анна:** Показ готовим к пятнице на 11:00.\n\n[00:18] **Борис:** Договорились, проверим макеты в четверг.",
                    audio1.getName(), audio1.length(), 138_000L, "GigaAM v4",
                    RecorderMark.encodeList(marks), peaksJson);
            String r1Summary = "## Итоги\n- Показ сайта назначен на пятницу в **11:00**.\n- Макеты проверим в четверг утром.\n\n## Задачи\n- [x] [00:04] Подтвердить время показа\n- [ ] [00:18] Проверить макеты в четверг";
            List<RecordingTasks.TaskItem> r1Tasks = RecordingTasks.parseFromMarkdown(r1Summary, 138_000L, null);
            store.updateSummaryWithTasks(r1, r1Summary, "Итоги встречи", RecordingTasks.encode(r1Tasks));
            createdIds.add(r1);
            setUpdatedAt(r1, timestampDaysAgo(0, 10, 24));

            long r2 = store.insertRecording("План на неделю", "",
                    audio2.getName(), audio2.length(), 68_000L, "", "", "");
            createdIds.add(r2);
            setUpdatedAt(r2, timestampDaysAgo(1, 17, 20));

            long r3 = store.insertRecording("Встреча с командой",
                    "Обсудили план работ и распределили задачи.", "", 0L, 0L, "GigaAM v4", "", "");
            createdIds.add(r3);
            setUpdatedAt(r3, timestampDaysAgo(1, 12, 8));

            long n1 = store.insertNote("План демо-встречи", true,
                    "## Подготовка\n- [x] Проверить офлайн-распознавание\n- [ ] Согласовать дату 15 мая\n\nПоказ в пятницу в 11:00.\n\n## Итоги и шаги\n### Проверка\nПодготовить краткий отчёт.");
            createdIds.add(n1);
            setUpdatedAt(n1, timestampDaysAgo(0, 10, 24));

            long n2 = store.insertNote("Перед поездкой", true,
                    "- [x] Паспорт\n- [x] Билеты\n- [x] Зарядка\n- [ ] Адаптер\n- [ ] Наушники\n- [ ] Аптечка\n- [ ] Страховка");
            createdIds.add(n2);
            setUpdatedAt(n2, timestampDaysAgo(0, 9, 15));

            long n3 = store.insertNote("Забрать заказ до 19:00", true, "");
            createdIds.add(n3);
            setUpdatedAt(n3, timestampDaysAgo(0, 8, 40));

            DialogueTurn dt1 = new DialogueTurn(1, true, "ru-RU", "en-US", "Где находится платформа 4?");
            dt1.translatedText = "Where is platform 4?";
            DialogueTurn dt2 = new DialogueTurn(2, false, "en-US", "ru-RU", "Straight ahead and to the left.");
            dt2.translatedText = "Прямо и налево.";
            long d1 = store.saveDialogue(0L, "На вокзале", "ru-RU", "en-US", Arrays.asList(dt1, dt2));
            createdIds.add(d1);
            setUpdatedAt(d1, timestampDaysAgo(0, 10, 24));

            DialogueTurn dt3 = new DialogueTurn(1, true, "ru-RU", "en-US", "Во сколько встреча?");
            dt3.translatedText = "What time is the meeting?";
            long d2 = store.saveDialogue(0L, "Диалог RU \u21C4 EN", "ru-RU", "en-US", Arrays.asList(dt3));
            createdIds.add(d2);
            setUpdatedAt(d2, timestampDaysAgo(1, 14, 5));

            // 5) Capture all screens in both Light and Dark themes
            captureInnerSuite(outDir, "dark", AppCompatDelegate.MODE_NIGHT_YES, r1, n1, d1);
            captureInnerSuite(outDir, "light", AppCompatDelegate.MODE_NIGHT_NO, r1, n1, d1);

            // 6) Active recording & pause from list + Play dimming & restoration after cancel (Designer note #1)
            setThemeSync(AppCompatDelegate.MODE_NIGHT_YES);
            InstrumentationRegistry.getInstrumentation().getUiAutomation()
                    .grantRuntimePermission(context.getPackageName(), android.Manifest.permission.RECORD_AUDIO);
            try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS))) {
                Thread.sleep(350);
                // Launch RecorderService while app is in foreground to satisfy Android 16 FGS microphone rules.
                RecorderService.startNewRecording(context, "GigaAM v4");
                Thread.sleep(900);
                saveShot(outDir, "11_home_live_recording_dark");
                sc.onActivity(act -> {
                    View list = act.findViewById(R.id.list_recordings_container);
                    ImageButton firstPlay = findFirstImageButton(list);
                    if (firstPlay != null) {
                        assertFalse("Play must be disabled during active recording", firstPlay.isEnabled());
                        assertTrue("Play must be dimmed", firstPlay.getAlpha() < 0.6f);
                    }
                });
            }
            captureActivity(outDir, "11_recorder_live_dark", new Intent(context, RecorderActivity.class));

            RecorderService.togglePause(context);
            Thread.sleep(450);
            captureActivity(outDir, "12_recorder_paused_dark", new Intent(context, RecorderActivity.class));
            try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS))) {
                Thread.sleep(400);
                saveShot(outDir, "12_home_paused_recording_dark");
                RecorderService.cancelRecording(context);
                Thread.sleep(600);
                sc.onActivity(act -> {
                    View list = act.findViewById(R.id.list_recordings_container);
                    ImageButton firstPlay = findFirstImageButton(list);
                    if (firstPlay != null) {
                        assertTrue("Play must be re-enabled after recording stops", firstPlay.isEnabled());
                        assertEquals(1.0f, firstPlay.getAlpha(), 0.05f);
                    }
                });
                saveShot(outDir, "12b_home_play_restored_dark");
            }

            // Step 7 is verified separately by captureDictationPermissionBanner() so revoking
            // RECORD_AUDIO never kills the target instrumentation process mid-gallery.
        } finally {
            try { RecorderService.cancelRecording(context); } catch (RuntimeException ignored) {}
            if (synthSpeakerProfileId > 0) {
                try { store.deleteSpeakerProfile(synthSpeakerProfileId); } catch (RuntimeException ignored) {}
            }
            for (long id : createdIds) {
                if (id > 0) {
                    try { store.deleteEntry(id); } catch (RuntimeException ignored) {}
                }
            }
            for (File f : tempFiles) {
                try { if (f.exists()) f.delete(); } catch (RuntimeException ignored) {}
            }
            if (stubModel != null) {
                try { if (stubModel.exists()) stubModel.delete(); } catch (RuntimeException ignored) {}
            }
            try { ModelStore.setActiveModel(context, prevModel); } catch (RuntimeException ignored) {}
            try {
                SharedPreferences.Editor me = mirrorPrefs.edit();
                if (prevMirrorUri == null) me.remove("tree_uri"); else me.putString("tree_uri", prevMirrorUri);
                if (prevMirrorLabel == null) me.remove("folder_label"); else me.putString("folder_label", prevMirrorLabel);
                me.commit();
            } catch (RuntimeException ignored) {}
            try {
                PostProcessingSettings.revokeConsentsAndDisable(context);
                PostProcessingSettings.setEndpoint(context, prevEndpoint);
                PostProcessingSettings.setModel(context, prevAiModel);
            } catch (RuntimeException ignored) {}
            try {
                DialogueSettings.setFaceToFace(context, prevFaceToFace);
                DialogueSettings.setOfflineOnly(context, prevOfflineOnly);
            } catch (RuntimeException ignored) {}
            try { setThemeSync(prevTheme); } catch (RuntimeException ignored) {}
        }
    }

    private void captureInnerSuite(File outDir, String theme, int nightMode,
                                   long recId, long noteId, long dlgId) throws Exception {
        setThemeSync(nightMode);

        // Root 4 tabs + open in-header search (Audit #1-6, 24)
        for (int tab = 0; tab < 4; tab++) {
            captureActivity(outDir, "0" + (tab + 1) + "_root_tab" + tab + "_" + theme,
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, tab));
        }
        try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS))) {
            Thread.sleep(350);
            onView(withId(R.id.btn_root_search)).perform(click());
            Thread.sleep(200);
            onView(withId(R.id.input_root_search)).perform(replaceText("Запуск"));
            Thread.sleep(300);
            saveShot(outDir, "05_home_search_open_" + theme);
        }

        // Recorder before start with model (Audit #10)
        captureActivity(outDir, "10_recorder_ready_" + theme, new Intent(context, RecorderActivity.class));

        // Recording Detail: Text / Summary / Tasks (Audit #13-15)
        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(
                new Intent(context, RecordingDetailActivity.class).putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, recId))) {
            Thread.sleep(450);
            onView(withId(R.id.tab_recording_transcript)).perform(click());
            Thread.sleep(300);
            saveShot(outDir, "13_recording_text_" + theme);
            onView(withId(R.id.tab_recording_summary)).perform(click());
            Thread.sleep(300);
            saveShot(outDir, "14_recording_summary_" + theme);
            onView(withId(R.id.tab_recording_tasks)).perform(click());
            Thread.sleep(300);
            saveShot(outDir, "15_recording_tasks_" + theme);
        }

        // Note Reading & Editing (Audit #16-17)
        try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(
                new Intent(context, NoteEditorActivity.class).putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, noteId))) {
            Thread.sleep(450);
            saveShot(outDir, "16_note_read_" + theme);
            onView(withId(R.id.btn_note_save)).perform(click());
            Thread.sleep(350);
            saveShot(outDir, "17_note_edit_" + theme);
        }

        // Dialogue Live & Face-to-Face (Audit #18-19)
        DialogueSettings.setFaceToFace(context, false);
        DialogueSettings.setOfflineOnly(context, false);
        captureActivity(outDir, "18_dialogue_live_" + theme,
                new Intent(context, DialogueActivity.class).putExtra(DialogueActivity.EXTRA_ENTRY_ID, dlgId));
        DialogueSettings.setFaceToFace(context, true);
        captureActivity(outDir, "19_dialogue_face_" + theme,
                new Intent(context, DialogueActivity.class).putExtra(DialogueActivity.EXTRA_ENTRY_ID, dlgId));
        DialogueSettings.setFaceToFace(context, false);

        // Dictation Variant C (Audit #20)
        captureActivity(outDir, "20_dictation_" + theme, new Intent(context, RecordingSettingsActivity.class));

        // Models with installed model (Audit #21)
        captureActivity(outDir, "21_models_installed_" + theme, new Intent(context, ModelsActivity.class));

        // Processing with standalone bottom button (Audit #22)
        captureActivity(outDir, "22_processing_" + theme, new Intent(context, ProcessingActivity.class));

        // Help with grouped sections & meaningful icons (Audit #23)
        captureActivity(outDir, "23_help_" + theme, new Intent(context, HelpActivity.class));
    }

    @Test
    public void dictationMicPermissionBannerMatchesPermissionState() throws Exception {
        int prevTheme = ThemePrefs.getMode(context);
        try {
            setThemeSync(AppCompatDelegate.MODE_NIGHT_YES);
            boolean hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            File outDir = new File(context.getExternalFilesDir(null), "qa_0401_round2");
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
            String tag = viewportTag();
            try (ActivityScenario<RecordingSettingsActivity> sc = ActivityScenario.launch(
                    new Intent(context, RecordingSettingsActivity.class))) {
                Thread.sleep(400);
                sc.onActivity(act -> {
                    View banner = act.findViewById(R.id.banner_mic_permission);
                    assertEquals(hasMic ? View.GONE : View.VISIBLE, banner.getVisibility());
                    // Verify neither choice row label is squeezed on narrow 320dp/150% layouts.
                    float density = act.getResources().getDisplayMetrics().density;
                    View rowHide = act.findViewById(R.id.row_record_background);
                    View valHide = act.findViewById(R.id.txt_on_hide_value);
                    assertTrue("Hide value width must be generous (>=160dp)",
                            valHide.getWidth() >= Math.round(160 * density));
                    assertTrue("Hide row height must stay compact (<220dp)",
                            rowHide.getHeight() < Math.round(220 * density));
                });
                saveShot(outDir, "dictation_" + (hasMic ? "granted_" : "no_mic_") + tag);
            }
        } finally {
            setThemeSync(prevTheme);
        }
    }

    @Test
    public void captureRound2ChangedScreensForCurrentViewport() throws Exception {
        int prevTheme = ThemePrefs.getMode(context);
        String prevModel = ModelStore.activeModel(context);
        String prevEndpoint = PostProcessingSettings.getEndpoint(context);
        String prevAiModel = PostProcessingSettings.getModel(context);
        boolean prevFaceToFace = DialogueSettings.isFaceToFace(context);
        boolean prevOfflineOnly = DialogueSettings.isOfflineOnly(context);

        JournalStore store = JournalStore.get(context);
        List<Long> createdIds = new ArrayList<>();
        List<File> tempFiles = new ArrayList<>();
        File stubModel = null;
        String tag = viewportTag();

        try {
            File outDir = new File(context.getExternalFilesDir(null), "qa_0401_round2");
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();

            setThemeSync(AppCompatDelegate.MODE_NIGHT_YES);

            // 1) Settings tab (value on 2nd line, full-width titles)
            captureActivity(outDir, "settings_" + tag,
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_SETTINGS));

            // 2) Processing & translation (growing header, 3 full modes without ellipsis, bottom pinned test button)
            PostProcessingSettings.setEndpoint(context, "");
            PostProcessingSettings.setModel(context, "");
            try (ActivityScenario<ProcessingActivity> sc = ActivityScenario.launch(ProcessingActivity.class)) {
                Thread.sleep(400);
                sc.onActivity(act -> {
                    int[] labelIds = { R.id.txt_mode_raw, R.id.txt_mode_style, R.id.txt_mode_translate };
                    for (int id : labelIds) {
                        android.widget.TextView tv = act.findViewById(id);
                        assertTrue("Mode label must be laid out with width > 0", tv.getWidth() > 0 && tv.getHeight() > 0);
                        if (tv.getLayout() != null) {
                            int lines = tv.getLayout().getLineCount();
                            assertTrue("Mode label must have at least 1 line", lines >= 1);
                            assertEquals("Mode label must not ellipsize", 0, tv.getLayout().getEllipsisCount(lines - 1));
                        }
                    }
                });
                saveShot(outDir, "processing_" + tag);
            }

            // 3) Recorder BEFORE start with NO model (2-line Audio-only row, "Готов к записи")
            captureActivity(outDir, "recorder_idle_nomodel_" + tag, new Intent(context, RecorderActivity.class));

            // 4) Install multilingual stub model so models/recorder/dialogue show ready state for RU + ZH + EN
            File modelsDir = ModelStore.modelsDir(context);
            //noinspection ResultOfMethodCallIgnored
            modelsDir.mkdirs();
            String stubModelName = "whisper-small-Q8_0.gguf";
            stubModel = new File(modelsDir, stubModelName);
            if (!stubModel.exists()) {
                try (FileOutputStream fos = new FileOutputStream(stubModel)) {
                    fos.write(new byte[1024]);
                }
            } else {
                stubModel = null;
            }
            ModelStore.setActiveModel(context, stubModelName);
            PostProcessingSettings.setEndpoint(context, "https://demo.example/v1");
            PostProcessingSettings.setModel(context, "synthetic-model");

            // 5) Recorder active with 1h+ duration, mark, lime save button + paused state
            try (ActivityScenario<RecorderActivity> sc = ActivityScenario.launch(RecorderActivity.class)) {
                Thread.sleep(350);
                sc.onActivity(act -> {
                    invokeRecorderRender(act, true, false, 3_738_000L); // 01:02:18
                    invokeRecorderMarks(act, java.util.Collections.singletonList(
                            new RecorderMark(125_000L, "Ключевое решение")));
                });
                Thread.sleep(250);
                saveShot(outDir, "recorder_live_mark_hours_" + tag);

                sc.onActivity(act -> invokeRecorderRender(act, true, true, 3_738_000L));
                Thread.sleep(250);
                saveShot(outDir, "recorder_paused_hours_" + tag);
            }

            // 6) Recording detail: Text (no tap hint), Summary ("Обновить итоги" compact), Tasks ("Готово 1 из 2")
            File audioDir = new File(context.getFilesDir(), "recordings");
            //noinspection ResultOfMethodCallIgnored
            audioDir.mkdirs();
            File audio1 = new File(audioDir, "rec_r2_qa_1.m4a");
            try (FileOutputStream fos = new FileOutputStream(audio1)) {
                fos.write(new byte[4096]);
            }
            tempFiles.add(audio1);
            List<RecorderMark> marks = Arrays.asList(
                    new RecorderMark(4_000L, "Дата запуска"),
                    new RecorderMark(18_000L, "Решение"));
            long r1 = store.insertRecording(
                    "Запуск сайта",
                    "[00:04] **Анна:** Показ готовим к пятнице на 11:00.\n\n[00:18] **Борис:** Договорились, проверим макеты в четверг.",
                    audio1.getName(), audio1.length(), 138_000L, "GigaAM v4",
                    RecorderMark.encodeList(marks), "");
            String r1Summary = "## Итоги\n- Показ сайта назначен на пятницу в **11:00**.\n- Макеты проверим в четверг утром.\n\n## Задачи\n- [x] [00:04] Подтвердить время показа\n- [ ] [00:18] Проверить макеты в четверг";
            List<RecordingTasks.TaskItem> r1Tasks = RecordingTasks.parseFromMarkdown(r1Summary, 138_000L, null);
            store.updateSummaryWithTasks(r1, r1Summary, "Итоги встречи", RecordingTasks.encode(r1Tasks));
            createdIds.add(r1);

            try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(
                    new Intent(context, RecordingDetailActivity.class).putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, r1))) {
                Thread.sleep(400);
                saveShot(outDir, "recording_summary_" + tag);
                onView(withId(R.id.tab_recording_tasks)).perform(click());
                Thread.sleep(250);
                saveShot(outDir, "recording_tasks_" + tag);
                onView(withId(R.id.tab_recording_transcript)).perform(click());
                Thread.sleep(250);
                saveShot(outDir, "recording_text_" + tag);
            }

            // 7) New note editor: no clipped header, neutral hint, every visible toolbar target >= 48dp
            try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(
                    new Intent(context, NoteEditorActivity.class))) {
                Thread.sleep(500);
                sc.onActivity(act -> {
                    float density = act.getResources().getDisplayMetrics().density;
                    int minPx = Math.round(47.5f * density);
                    int[] ids = { R.id.btn_md_undo, R.id.btn_md_redo, R.id.btn_md_bold,
                            R.id.btn_md_italic, R.id.btn_md_check, R.id.btn_md_bullet, R.id.btn_md_formats_aa };
                    for (int id : ids) {
                        View b = act.findViewById(id);
                        if (b != null && b.getVisibility() == View.VISIBLE) {
                            assertTrue("Toolbar button width must be >= 48dp for id=" + id + " got " + b.getWidth(),
                                    b.getWidth() >= minPx);
                            assertTrue("Toolbar button height must be >= 48dp for id=" + id + " got " + b.getHeight(),
                                    b.getHeight() >= minPx);
                        }
                    }
                });
                saveShot(outDir, "note_new_edit_" + tag);
            }

            // 8) Dialogue Live: compact previous turns above + dedicated large Latest Turn Hero block
            DialogueTurn dt1 = new DialogueTurn(1, true, "ru-RU", "zh-CN", "Вам до вокзала?");
            dt1.translatedText = "您要去火车站吗？";
            DialogueTurn dt2 = new DialogueTurn(2, false, "zh-CN", "ru-RU", "Да. Нужна пересадка?");
            dt2.translatedText = "对，需要换车吗？";
            DialogueTurn dt3 = new DialogueTurn(3, false, "zh-CN", "ru-RU", "不用，坐三站就到了。");
            dt3.translatedText = "Нет, всего три остановки.";
            long d1 = store.saveDialogue(0L, "На вокзале", "ru-RU", "zh-CN", Arrays.asList(dt1, dt2, dt3));
            createdIds.add(d1);

            DialogueSettings.setFaceToFace(context, false);
            DialogueSettings.setOfflineOnly(context, false);
            captureActivity(outDir, "dialogue_live_" + tag,
                    new Intent(context, DialogueActivity.class).putExtra(DialogueActivity.EXTRA_ENTRY_ID, d1));
        } finally {
            for (long id : createdIds) {
                if (id > 0) {
                    try { store.deleteEntry(id); } catch (RuntimeException ignored) {}
                }
            }
            for (File f : tempFiles) {
                try { if (f.exists()) f.delete(); } catch (RuntimeException ignored) {}
            }
            if (stubModel != null) {
                try { if (stubModel.exists()) stubModel.delete(); } catch (RuntimeException ignored) {}
            }
            try { ModelStore.setActiveModel(context, prevModel); } catch (RuntimeException ignored) {}
            try {
                PostProcessingSettings.revokeConsentsAndDisable(context);
                PostProcessingSettings.setEndpoint(context, prevEndpoint);
                PostProcessingSettings.setModel(context, prevAiModel);
            } catch (RuntimeException ignored) {}
            try {
                DialogueSettings.setFaceToFace(context, prevFaceToFace);
                DialogueSettings.setOfflineOnly(context, prevOfflineOnly);
            } catch (RuntimeException ignored) {}
            try { setThemeSync(prevTheme); } catch (RuntimeException ignored) {}
        }
    }

    @Test
    public void captureRound3TargetedFixesForCurrentViewport() throws Exception {
        int prevTheme = ThemePrefs.getMode(context);
        String prevEndpoint = PostProcessingSettings.getEndpoint(context);
        String prevAiModel = PostProcessingSettings.getModel(context);
        JournalStore store = JournalStore.get(context);
        long recId = -1L;
        File tempAudio = null;
        String tag = viewportTag();

        try {
            File outDir = new File(context.getExternalFilesDir(null), "qa_0401_round3");
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
            setThemeSync(AppCompatDelegate.MODE_NIGHT_YES);

            // 1) Settings scrolled to Appearance (Theme) -> single-line full labels >= 48dp each
            try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(
                    new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_SETTINGS))) {
                Thread.sleep(350);
                sc.onActivity(act -> {
                    android.widget.ScrollView sv = act.findViewById(R.id.tab_page_settings);
                    if (sv != null) sv.fullScroll(View.FOCUS_DOWN);
                });
                Thread.sleep(300);
                sc.onActivity(act -> {
                    float d = act.getResources().getDisplayMetrics().density;
                    int minPx = Math.round(47.5f * d);
                    int[] segIds = { R.id.seg_theme_system, R.id.seg_theme_light, R.id.seg_theme_dark };
                    for (int id : segIds) {
                        android.widget.TextView tv = act.findViewById(id);
                        assertTrue("Theme option height must be >= 48dp", tv.getHeight() >= minPx);
                        if (tv.getLayout() != null) {
                            assertEquals("Theme label must fit on 1 line without trailing letter wrap: " + tv.getText(),
                                    1, tv.getLayout().getLineCount());
                            assertEquals("Theme label must not ellipsize", 0, tv.getLayout().getEllipsisCount(0));
                        }
                    }
                });
                saveShot(outDir, "settings_theme_" + tag);
            }

            // 2) New Note Editor -> short "Заголовок" / "Title" hint with full accessible description
            try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(
                    new Intent(context, NoteEditorActivity.class))) {
                Thread.sleep(350);
                androidx.test.espresso.Espresso.closeSoftKeyboard();
                Thread.sleep(200);
                sc.onActivity(act -> {
                    android.widget.ScrollView sv = act.findViewById(R.id.note_content_scroll);
                    if (sv != null) sv.scrollTo(0, 0);
                    android.widget.EditText titleInput = act.findViewById(R.id.input_note_title);
                    assertEquals(act.getString(R.string.note_title_hint), String.valueOf(titleInput.getHint()));
                    assertEquals(act.getString(R.string.note_title_cd), String.valueOf(titleInput.getContentDescription()));
                    if (titleInput.getLayout() != null) {
                        assertEquals("Title hint must fit on 1 line", 1, titleInput.getLayout().getLineCount());
                    }
                });
                Thread.sleep(150);
                saveShot(outDir, "note_new_title_" + tag);
            }

            // 3) Recording Summary -> template meta not crushed, summary visible above player, menu has Update summary
            PostProcessingSettings.setEndpoint(context, "https://demo.example/v1");
            PostProcessingSettings.setModel(context, "synthetic-model");
            File audioDir = new File(context.getFilesDir(), "recordings");
            //noinspection ResultOfMethodCallIgnored
            audioDir.mkdirs();
            tempAudio = new File(audioDir, "rec_r3_qa_1.m4a");
            try (FileOutputStream fos = new FileOutputStream(tempAudio)) {
                fos.write(new byte[4096]);
            }
            List<RecorderMark> marks = Arrays.asList(
                    new RecorderMark(4_000L, "Дата запуска"),
                    new RecorderMark(18_000L, "Решение"));
            recId = store.insertRecording(
                    "Запуск сайта",
                    "[00:04] **Анна:** Показ готовим к пятнице на 11:00.\n\n[00:18] **Борис:** Договорились, проверим макеты в четверг.",
                    tempAudio.getName(), tempAudio.length(), 138_000L, "GigaAM v4",
                    RecorderMark.encodeList(marks), "");
            String summary = "## Итоги\n- Показ сайта назначен на пятницу в **11:00**.\n- Макеты проверим в четверг утром.\n\n## Задачи\n- [x] [00:04] Подтвердить время показа\n- [ ] [00:18] Проверить макеты в четверг";
            List<RecordingTasks.TaskItem> tasks = RecordingTasks.parseFromMarkdown(summary, 138_000L, null);
            store.updateSummaryWithTasks(recId, summary, "Итоги встречи", RecordingTasks.encode(tasks));

            try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(
                    new Intent(context, RecordingDetailActivity.class).putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, recId))) {
                Thread.sleep(450);
                sc.onActivity(act -> {
                    float d = act.getResources().getDisplayMetrics().density;
                    android.widget.TextView meta = act.findViewById(R.id.txt_summary_template_meta);
                    android.widget.TextView preview = act.findViewById(R.id.txt_recording_summary_preview);
                    View player = act.findViewById(R.id.card_recording_player);
                    assertTrue("Template meta width must be >= 140dp, got " + meta.getWidth(),
                            meta.getWidth() >= Math.round(140 * d));
                    assertTrue("Template meta height must stay compact (< 96dp), got " + meta.getHeight(),
                            meta.getHeight() < Math.round(96 * d));
                    int[] prevLoc = new int[2];
                    int[] playerLoc = new int[2];
                    preview.getLocationOnScreen(prevLoc);
                    player.getLocationOnScreen(playerLoc);
                    assertTrue("Summary preview must start well above player dock",
                            prevLoc[1] + Math.round(80 * d) < playerLoc[1]);
                });
                saveShot(outDir, "recording_summary_" + tag);

                // Verify Update summary is accessible in overflow menu on all viewports
                onView(withId(R.id.btn_recording_more)).perform(click());
                Thread.sleep(250);
                onView(androidx.test.espresso.matcher.ViewMatchers.withText(R.string.ai_btn_regenerate))
                        .check(matches(isDisplayed()));
            }
        } finally {
            if (recId > 0) {
                try { store.deleteEntry(recId); } catch (RuntimeException ignored) {}
            }
            if (tempAudio != null) {
                try { if (tempAudio.exists()) tempAudio.delete(); } catch (RuntimeException ignored) {}
            }
            try {
                PostProcessingSettings.revokeConsentsAndDisable(context);
                PostProcessingSettings.setEndpoint(context, prevEndpoint);
                PostProcessingSettings.setModel(context, prevAiModel);
            } catch (RuntimeException ignored) {}
            try { setThemeSync(prevTheme); } catch (RuntimeException ignored) {}
        }
    }

    @Test
    public void noteWithoutTitleSavesAndReopensCleanlyWithoutFalseDraftOrDuplicateHeading() throws Exception {
        int prevTheme = ThemePrefs.getMode(context);
        JournalStore store = JournalStore.get(context);
        List<Long> createdIds = new ArrayList<>();
        String tag = viewportTag();

        try {
            File outDir = new File(context.getExternalFilesDir(null), "qa_0401_round4");
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
            setThemeSync(AppCompatDelegate.MODE_NIGHT_NO);

            // 1) Create new note WITHOUT explicit title, type "VoxFlow test", tap Save
            final long[] savedId = { -1L };
            try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(
                    new Intent(context, NoteEditorActivity.class))) {
                Thread.sleep(300);
                onView(withId(R.id.input_note_body)).perform(replaceText("VoxFlow test"));
                androidx.test.espresso.Espresso.closeSoftKeyboard();
                Thread.sleep(150);
                onView(withId(R.id.btn_note_save)).perform(click());
                Thread.sleep(350);

                // In reading mode: previewTitleView MUST be GONE (no duplicate "VoxFlow test"), body visible ONCE.
                sc.onActivity(act -> {
                    View previewContainer = act.findViewById(R.id.note_preview_container);
                    View editContainer = act.findViewById(R.id.note_edit_container);
                    View titlePreview = act.findViewById(R.id.txt_note_title_preview);
                    android.widget.TextView bodyPreview = act.findViewById(R.id.txt_note_body_preview);
                    assertEquals(View.VISIBLE, previewContainer.getVisibility());
                    assertEquals(View.GONE, editContainer.getVisibility());
                    assertEquals("Auto-derived title must not repeat body in reading mode",
                            View.GONE, titlePreview.getVisibility());
                    assertEquals("VoxFlow test", bodyPreview.getText().toString().trim());
                });
                saveShot(outDir, "note_saved_no_title_" + tag);
            }

            List<JournalEntry> notes = store.list(JournalEntry.KIND_NOTE, "VoxFlow test");
            assertEquals("Exactly one synthetic note saved", 1, notes.size());
            JournalEntry saved = notes.get(0);
            savedId[0] = saved.id;
            createdIds.add(saved.id);
            assertFalse("hasExplicitTitle must be false", saved.hasExplicitTitle);
            assertEquals("Derived list title must still be computed for list display", "VoxFlow test", saved.title);
            assertEquals(1, saved.revision);
            assertEquals("No draft should remain after saving without edits", null, store.getDraftByEntryId(saved.id));

            // 2) Reopen #1 and Reopen #2 without edits -> MUST open in reading mode, no draft, revision stays 1!
            for (int attempt = 1; attempt <= 2; attempt++) {
                try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(
                        new Intent(context, NoteEditorActivity.class).putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, saved.id))) {
                    Thread.sleep(350);
                    sc.onActivity(act -> {
                        assertEquals("Reopen must stay in reading mode",
                                View.VISIBLE, act.findViewById(R.id.note_preview_container).getVisibility());
                        assertEquals(View.GONE, act.findViewById(R.id.note_edit_container).getVisibility());
                        assertEquals(View.GONE, act.findViewById(R.id.txt_note_title_preview).getVisibility());
                    });
                    if (attempt == 1) {
                        saveShot(outDir, "note_reopened_reading_" + tag);
                    }
                }
                JournalEntry after = store.getById(saved.id);
                assertEquals("Revision must stay 1 on reopen #" + attempt, 1, after.revision);
                assertEquals("No draft created on reopen #" + attempt, null, store.getDraftByEntryId(saved.id));
            }

            // 3) Legacy false draft sitting in SQLite -> reopen deletes it and stays in reading mode!
            store.upsertDraft(new JournalStore.NoteDraft(
                    "legacy-false-draft", saved.id, 1, "", false, "VoxFlow test", 0, 0, System.currentTimeMillis()));
            try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(
                    new Intent(context, NoteEditorActivity.class).putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, saved.id))) {
                Thread.sleep(350);
                sc.onActivity(act -> {
                    assertEquals("Legacy false draft must be ignored and open in reading mode",
                            View.VISIBLE, act.findViewById(R.id.note_preview_container).getVisibility());
                    assertEquals(View.GONE, act.findViewById(R.id.note_edit_container).getVisibility());
                });
            }
            assertEquals("Legacy false draft must be cleaned up", null, store.getDraftByEntryId(saved.id));
            assertEquals(1, store.getById(saved.id).revision);

            // 4) Real unsaved body draft -> reopen MUST restore editor with draft text!
            store.upsertDraft(new JournalStore.NoteDraft(
                    "real-body-draft", saved.id, 1, "", false, "VoxFlow test: правка", 0, 0, System.currentTimeMillis()));
            try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(
                    new Intent(context, NoteEditorActivity.class).putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, saved.id))) {
                Thread.sleep(350);
                sc.onActivity(act -> {
                    assertEquals("Real unsaved draft must open in edit mode",
                            View.VISIBLE, act.findViewById(R.id.note_edit_container).getVisibility());
                    android.widget.EditText bodyInput = act.findViewById(R.id.input_note_body);
                    assertEquals("VoxFlow test: правка", bodyInput.getText().toString());
                });
            }
            store.deleteDraft("real-body-draft");

            // 5) Explicit manual title: save -> shown in reading -> clear explicit title -> saved cleanly without duplicate!
            long explicitId = store.insertNote("Ручной заголовок", true, "Основной текст заметки");
            createdIds.add(explicitId);
            try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(
                    new Intent(context, NoteEditorActivity.class).putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, explicitId))) {
                Thread.sleep(350);
                sc.onActivity(act -> {
                    android.widget.TextView titlePreview = act.findViewById(R.id.txt_note_title_preview);
                    assertEquals(View.VISIBLE, titlePreview.getVisibility());
                    assertEquals("Ручной заголовок", titlePreview.getText().toString());
                });
                saveShot(outDir, "note_explicit_title_reading_" + tag);

                // Enter edit mode, clear explicit title, save -> must persist hasExplicitTitle=false!
                onView(withId(R.id.btn_note_save)).perform(click());
                Thread.sleep(200);
                androidx.test.espresso.Espresso.closeSoftKeyboard();
                Thread.sleep(150);
                sc.onActivity(act -> {
                    android.widget.ScrollView sv = act.findViewById(R.id.note_content_scroll);
                    if (sv != null) sv.scrollTo(0, 0);
                });
                Thread.sleep(100);
                onView(withId(R.id.input_note_title)).perform(replaceText(""));
                androidx.test.espresso.Espresso.closeSoftKeyboard();
                Thread.sleep(150);
                onView(withId(R.id.btn_note_save)).perform(click());
                Thread.sleep(350);
                sc.onActivity(act -> {
                    assertEquals(View.VISIBLE, act.findViewById(R.id.note_preview_container).getVisibility());
                    assertEquals(View.GONE, act.findViewById(R.id.txt_note_title_preview).getVisibility());
                });
                saveShot(outDir, "note_cleared_title_reading_" + tag);
            }
            JournalEntry cleared = store.getById(explicitId);
            assertFalse("Clearing manual title must persist hasExplicitTitle=false", cleared.hasExplicitTitle);
            assertEquals("List title falls back to derived body line", "Основной текст заметки", cleared.title);
            assertEquals(2, cleared.revision);
            assertEquals(null, store.getDraftByEntryId(explicitId));
        } finally {
            for (long id : createdIds) {
                if (id > 0) {
                    try { store.deleteEntry(id); } catch (RuntimeException ignored) {}
                }
            }
            try { setThemeSync(prevTheme); } catch (RuntimeException ignored) {}
        }
    }

    private String viewportTag() {
        android.content.res.Configuration cfg = context.getResources().getConfiguration();
        String lang = cfg.getLocales().isEmpty() ? "ru" : cfg.getLocales().get(0).getLanguage();
        int scalePct = Math.round(cfg.fontScale * 100f);
        return cfg.screenWidthDp + "dp_" + scalePct + "_" + lang;
    }

    private void invokeRecorderRender(RecorderActivity a, boolean active, boolean paused, long elapsedMs) {
        try {
            java.lang.reflect.Method m = RecorderActivity.class.getDeclaredMethod(
                    "renderState", boolean.class, boolean.class, long.class);
            m.setAccessible(true);
            m.invoke(a, active, paused, elapsedMs);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void invokeRecorderMarks(RecorderActivity a, List<RecorderMark> marks) {
        try {
            java.lang.reflect.Method m = RecorderActivity.class.getDeclaredMethod("renderMarks", List.class);
            m.setAccessible(true);
            m.invoke(a, marks);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void setThemeSync(int mode) throws InterruptedException {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> ThemePrefs.setMode(context, mode));
        Thread.sleep(300);
    }

    private void captureActivity(File outDir, String name, Intent intent) throws Exception {
        try (ActivityScenario<?> sc = ActivityScenario.launch(intent)) {
            Thread.sleep(450);
            saveShot(outDir, name);
        }
    }

    private void saveShot(File outDir, String name) throws Exception {
        Bitmap bmp = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
        assertTrue("screenshot captured for " + name, bmp != null);
        File out = new File(outDir, name + ".png");
        try (FileOutputStream fos = new FileOutputStream(out)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 92, fos);
        }
        bmp.recycle();
    }

    private ImageButton findFirstImageButton(View v) {
        if (v instanceof ImageButton) return (ImageButton) v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                ImageButton found = findFirstImageButton(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private long timestampDaysAgo(int daysAgo, int hour, int minute) {
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_YEAR, -daysAgo);
        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, minute);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    private void setUpdatedAt(long entryId, long ts) {
        SQLiteDatabase db = context.openOrCreateDatabase("voxflow_journal.db", Context.MODE_PRIVATE, null);
        try {
            ContentValues cv = new ContentValues();
            cv.put("created_at", ts);
            cv.put("updated_at", ts);
            db.update("entries", cv, "id = ?", new String[]{String.valueOf(entryId)});
        } finally {
            db.close();
        }
    }
}
