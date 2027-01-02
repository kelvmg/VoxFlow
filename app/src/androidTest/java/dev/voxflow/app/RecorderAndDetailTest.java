package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.core.content.FileProvider;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.pressBack;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.doesNotExist;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.hasDescendant;
import static androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class RecorderAndDetailTest {
    private Context context;
    private final List<Long> createdSharedIds = new ArrayList<>();
    private final List<Long> createdProfileIds = new ArrayList<>();

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
    }

    @After
    public void tearDown() {
        JournalStore store = JournalStore.get(context);
        for (long id : createdSharedIds) {
            store.deleteEntry(id);
        }
        createdSharedIds.clear();
        for (long pid : createdProfileIds) {
            store.deleteSpeakerProfile(pid);
        }
        createdProfileIds.clear();
    }

    @Test
    public void recorderMarksRoundtripAndDeleteAudioKeepsTranscript() throws Exception {
        JournalStore store = JournalStore.get(context);
        File dummyAudio = new File(store.recordingsDir(), "test_rec_" + System.nanoTime() + ".m4a");
        try (FileOutputStream out = new FileOutputStream(dummyAudio)) {
            out.write(new byte[2048]);
        }
        assertTrue(dummyAudio.exists());

        List<RecorderMark> marks = Arrays.asList(
                new RecorderMark(4_000L, "Вступление"),
                new RecorderMark(252_000L, "Итоговый бюджет"));
        String marksJson = RecorderMark.encodeList(marks);
        List<RecorderMark> decoded = RecorderMark.decodeList(marksJson);
        assertEquals(2, decoded.size());
        assertEquals(252_000L, decoded.get(1).timeMs);
        assertEquals("Итоговый бюджет", decoded.get(1).label);

        long id = store.insertRecording(
                "Созвон тест",
                "[00:00] Обсудили план релиза.\n\n[00:24] Зафиксировали сроки.",
                dummyAudio.getName(),
                dummyAudio.length(),
                65_000L,
                "GigaAM v4",
                marksJson);
        createdSharedIds.add(id);

        JournalEntry loaded = store.getById(id);
        assertNotNull(loaded);
        assertTrue(loaded.isRecording());
        assertTrue(loaded.hasAudio());
        assertEquals(2048L, loaded.audioSizeBytes);
        assertTrue(store.totalAudioBytes() >= 2048L);

        assertTrue(store.deleteAudioOnly(id));
        assertFalse("Audio file must be removed from disk", dummyAudio.exists());

        JournalEntry after = store.getById(id);
        assertNotNull(after);
        assertFalse(after.hasAudio());
        assertEquals(0L, after.audioSizeBytes);
        assertTrue(after.body.contains("Зафиксировали сроки."));
        assertEquals(2, RecorderMark.decodeList(after.marksJson).size());
    }

    @Test
    public void recorderActivityLaunchesAndDisplaysIdleStudioControls() {
        try (ActivityScenario<RecorderActivity> scenario = ActivityScenario.launch(RecorderActivity.class)) {
            onView(withId(R.id.txt_recorder_timer)).check(matches(withText("00:00")));
            onView(withId(R.id.recorder_waveform)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_recorder_start)).check(matches(isDisplayed()));
        }
    }

    @Test
    public void recordingDetailShowsMarksAndDeletesAudioOnlyThroughUi() throws Exception {
        JournalStore store = JournalStore.get(context);
        File dummyAudio = new File(store.recordingsDir(), "test_ui_rec_" + System.nanoTime() + ".m4a");
        try (FileOutputStream out = new FileOutputStream(dummyAudio)) {
            out.write(new byte[4096]);
        }
        String marksJson = RecorderMark.encodeList(
                Arrays.asList(new RecorderMark(125_000L, "Ключевое решение")));
        long id = store.insertRecording(
                "Рабочая встреча",
                "[00:00] Первая часть встречи.\n\n[02:05] Приняли ключевое решение.",
                dummyAudio.getName(),
                dummyAudio.length(),
                180_000L,
                "GigaAM v4",
                marksJson);
        createdSharedIds.add(id);

        Intent intent = new Intent(context, RecordingDetailActivity.class);
        intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, id);
        try (ActivityScenario<RecordingDetailActivity> scenario = ActivityScenario.launch(intent)) {
            onView(withId(R.id.txt_recording_title)).check(matches(withText("Рабочая встреча")));
            onView(withId(R.id.card_recording_player)).check(matches(isDisplayed()));
            onView(withId(R.id.timeline_recording)).check(matches(isDisplayed()));
            onView(withText(containsString("Ключевое решение"))).check(matches(isDisplayed()));
            onView(withId(R.id.transcript_turns_container))
                    .check(matches(isDisplayed()))
                    .check(matches(hasDescendant(withText(containsString("Приняли ключевое решение")))));

            // Verify FileProvider exposes the recording file with a clean .m4a display name
            JournalEntry current = store.getById(id);
            assertNotNull(current);
            Uri audioUri = FileProvider.getUriForFile(
                    context,
                    context.getPackageName() + ".fileprovider",
                    dummyAudio,
                    JournalMarkdownFormatter.buildAudioFileName(current));
            assertNotNull(audioUri);
            assertTrue(audioUri.toString().contains(".m4a"));

            // Export dialog from overflow menu includes Audio file (.m4a) option while audio exists
            onView(withId(R.id.btn_recording_more)).perform(click());
            onView(withText(R.string.recording_export_title)).perform(click());
            onView(withText(containsString(".m4a"))).check(matches(isDisplayed()));
            pressBack();

            // Audit #13: destructive "Delete audio" is moved out of transcript body into overflow menu.
            onView(withId(R.id.btn_recording_more)).perform(click());
            onView(withText(R.string.recording_detail_delete_audio)).perform(click());
            onView(withText(R.string.journal_delete)).perform(click());

            onView(withId(R.id.txt_audio_removed_banner)).check(matches(isDisplayed()));
            onView(withId(R.id.transcript_turns_container))
                    .check(matches(hasDescendant(withText(containsString("Приняли ключевое решение")))));

            // Once audio is deleted, export dialog omits the .m4a option
            onView(withId(R.id.btn_recording_more)).perform(click());
            onView(withText(R.string.recording_export_title)).perform(click());
            onView(withText(containsString(".m4a"))).check(doesNotExist());
            pressBack();
        }
        assertFalse(dummyAudio.exists());
    }

    @Test
    public void recordingDetailOpensOnAiSummaryTabWhenSummaryExistsAndSwitchesCleanly() {
        JournalStore store = JournalStore.get(context);
        long id = store.insertRecording(
                "Совещание с конспектом",
                "[00:00] Обсудили отгрузку 18 декабря.",
                null, 0L, 120_000L, "GigaAM v4", "");
        createdSharedIds.add(id);
        assertTrue(store.updateSummary(id, "## Итоги\n- [ ] [00:15] Отгрузка 18 декабря\n- [x] Проверить инвойс", "Итоги встречи"));

        Intent intent = new Intent(context, RecordingDetailActivity.class);
        intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, id);
        try (ActivityScenario<RecordingDetailActivity> scenario = ActivityScenario.launch(intent)) {
            onView(withId(R.id.pane_recording_summary)).check(matches(isDisplayed()));
            onView(withId(R.id.txt_recording_summary_preview))
                    .check(matches(isDisplayed()))
                    .check(matches(withText(containsString("Отгрузка 18 декабря"))));
            onView(withId(R.id.txt_summary_template_meta))
                    .check(matches(withText(containsString("Итоги встречи"))));

            // Verify clickable [00:15] timestamp marker span is attached in AI Summary preview
            scenario.onActivity(activity -> {
                android.widget.TextView preview = activity.findViewById(R.id.txt_recording_summary_preview);
                android.text.Spanned spanned = (android.text.Spanned) preview.getText();
                VoxFlowMarkdown.TimestampMarkerSpan[] spans = spanned.getSpans(
                        0, spanned.length(), VoxFlowMarkdown.TimestampMarkerSpan.class);
                assertEquals(1, spans.length);
                assertEquals(15_000L, spans[0].timeMs);
            });

            // Toggle to raw Markdown editing and back to preview
            onView(withId(R.id.btn_summary_mode_toggle)).perform(click());
            onView(withId(R.id.input_recording_summary))
                    .check(matches(isDisplayed()))
                    .check(matches(withText(containsString("- [ ] [00:15] Отгрузка 18 декабря"))));
            onView(withId(R.id.btn_summary_mode_toggle)).perform(click());
            onView(withId(R.id.txt_recording_summary_preview)).check(matches(isDisplayed()));

            onView(withId(R.id.tab_recording_transcript)).perform(click());
            onView(withId(R.id.transcript_turns_container))
                    .check(matches(isDisplayed()))
                    .check(matches(hasDescendant(withText(containsString("Обсудили отгрузку")))));
        }
    }

    @Test
    public void speakerVoiceDatabaseAndChipRenameUpdateTranscriptAndProfiles() {
        JournalStore store = JournalStore.get(context);
        float[] embAnna = SpeakerMatcher.l2Normalize(new float[]{0f, 1f, 0f, 0f});
        long annaId = store.upsertSpeakerProfile(-1L, "Анна Тест", embAnna);
        assertTrue(annaId > 0);
        createdProfileIds.add(annaId);

        // Upserting the same name merges the centroid and bumps sampleCount to 2
        long mergedId = store.upsertSpeakerProfile(-1L, "Анна Тест",
                SpeakerMatcher.l2Normalize(new float[]{0.1f, 0.99f, 0f, 0f}));
        assertEquals(annaId, mergedId);
        assertEquals(2, store.getSpeakerProfileById(annaId).sampleCount);

        SpeakerMatcher.RecordingSpeaker spk0 = new SpeakerMatcher.RecordingSpeaker(
                0, "Спикер 1", SpeakerMatcher.l2Normalize(new float[]{1f, 0f, 0f, 0f}));
        SpeakerMatcher.RecordingSpeaker spk1 = new SpeakerMatcher.RecordingSpeaker(
                1, "Спикер 2", SpeakerMatcher.l2Normalize(new float[]{0f, 0.52f, 0.85f, 0f}));
        spk1.matchedProfileId = annaId;
        spk1.suggestedName = "Анна Тест";
        spk1.matchConfidence = 0.52f;

        String speakersJson = SpeakerMatcher.encodeRecordingSpeakers(Arrays.asList(spk0, spk1));
        long recId = store.insertRecording(
                "Встреча со спикерами",
                "[00:00] **Спикер 1:** Начнём обсуждение.\n\n[00:12] **Спикер 2:** Согласна с планом.",
                null, 0L, 40_000L, "GigaAM v4", "");
        createdSharedIds.add(recId);
        assertTrue(store.updateRecordingSpeakers(recId, speakersJson));

        Intent intent = new Intent(context, RecordingDetailActivity.class);
        intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, recId);
        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(intent)) {
            onView(withId(R.id.recording_speakers_scroll)).check(matches(isDisplayed()));
            // Tap speaker 2 chip showing suggestion badge -> tap suggestion chip -> Save
            onView(allOf(isDescendantOfA(withId(R.id.recording_speakers_chips)),
                    withText(containsString("Анна Тест")))).perform(click());
            String sugLabel = context.getString(R.string.diar_suggest_chip, "Анна Тест", 52);
            onView(withText(sugLabel)).perform(click());
            onView(withText(R.string.note_save)).perform(click());

            onView(withId(R.id.transcript_turns_container))
                    .check(matches(hasDescendant(withText(containsString("Анна Тест")))));
        }

        // Voice profile sampleCount increased to 3 after confirmation, while actual recording count is 1.
        assertEquals(3, store.getSpeakerProfileById(annaId).sampleCount);
        java.util.Map<Long, Integer> recCounts =
                store.countRecordingsBySpeakerProfile(store.listSpeakerProfiles());
        assertEquals(Integer.valueOf(1), recCounts.get(annaId));
        JournalEntry updated = store.getById(recId);
        assertNotNull(updated);
        assertTrue(updated.body.contains("**Анна Тест:** Согласна с планом."));
    }

    @Test
    public void perTurnSpeakerReassignmentAndDockControlsWorkCleanly() throws Exception {
        JournalStore store = JournalStore.get(context);
        File dummyAudio = new File(store.recordingsDir(), "test_dock_rec_" + System.nanoTime() + ".m4a");
        try (FileOutputStream out = new FileOutputStream(dummyAudio)) {
            out.write(new byte[4096]);
        }

        SpeakerMatcher.RecordingSpeaker s0 = new SpeakerMatcher.RecordingSpeaker(0, "Алексей", new float[0]);
        s0.confirmed = true;
        SpeakerMatcher.RecordingSpeaker s1 = new SpeakerMatcher.RecordingSpeaker(1, "Мария", new float[0]);
        s1.confirmed = true;
        SpeakerMatcher.RecordingSpeaker s2 = new SpeakerMatcher.RecordingSpeaker(2, "Игорь", new float[0]);
        s2.confirmed = true;

        String body = "[00:08] **Алексей:** Давайте сверим статус.\n\n"
                + "[02:19] **Мария:** По серверу прогнали нагрузку.\n\n"
                + "[04:45] **Мария:** Эта реплика Марии останется.";

        long recId = store.insertRecording(
                "План запуска модуля Q3",
                body,
                dummyAudio.getName(),
                dummyAudio.length(),
                520_000L,
                "GigaAM v3",
                "[]");
        createdSharedIds.add(recId);
        assertTrue(store.updateRecordingSpeakers(recId, SpeakerMatcher.encodeRecordingSpeakers(Arrays.asList(s0, s1, s2))));

        // Reset saved speed to 1x before launch
        context.getSharedPreferences("voxflow_recording_player", Context.MODE_PRIVATE)
                .edit().clear().commit();

        Intent intent = new Intent(context, RecordingDetailActivity.class);
        intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, recId);
        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(intent)) {
            // Verify bottom dock controls and speed cycling
            onView(withId(R.id.btn_player_speed)).check(matches(withText("1×")));
            onView(withId(R.id.btn_player_speed)).perform(click());
            onView(withId(R.id.btn_player_speed)).check(matches(withText("1.25×")));
            onView(withId(R.id.btn_player_forward)).perform(click());
            onView(withId(R.id.txt_player_time)).check(matches(withText(containsString("00:10"))));
            onView(withId(R.id.btn_player_rewind)).perform(click());
            onView(withId(R.id.txt_player_time)).check(matches(withText(containsString("00:00"))));

            // Tap speaker badge on the second turn (02:19) to reassign ONLY that turn to Игорь
            sc.onActivity(activity -> {
                androidx.recyclerview.widget.RecyclerView container =
                        activity.findViewById(R.id.transcript_turns_container);
                assertNotNull(container.getAdapter());
                assertEquals(3, container.getAdapter().getItemCount());
                androidx.recyclerview.widget.RecyclerView.ViewHolder vh =
                        container.findViewHolderForAdapterPosition(1);
                assertNotNull(vh);
                vh.itemView.findViewById(R.id.btn_turn_speaker).performClick();
            });

            onView(withId(R.id.txt_reassign_title)).check(matches(withText(containsString("02:19"))));
            onView(allOf(isDescendantOfA(withId(R.id.reassign_recording_speakers)),
                    withText("Игорь"))).perform(click());
        }

        JournalEntry updated = store.getById(recId);
        assertNotNull(updated);
        assertTrue(updated.body.contains("[00:08] **Алексей:** Давайте сверим статус."));
        assertTrue(updated.body.contains("[02:19] **Игорь:** По серверу прогнали нагрузку."));
        assertTrue("Later turn by Мария must remain unchanged",
                updated.body.contains("[04:45] **Мария:** Эта реплика Марии останется."));
    }

    @Test
    public void inlineNewSpeakerCreationAndUnrecognizedSpeakerAllTurnsRenameWork() {
        JournalStore store = JournalStore.get(context);
        SpeakerMatcher.RecordingSpeaker s0 = new SpeakerMatcher.RecordingSpeaker(
                0, "Алексей", SpeakerMatcher.l2Normalize(new float[]{1f, 0f, 0f, 0f}));
        s0.confirmed = true;
        SpeakerMatcher.RecordingSpeaker s1 = new SpeakerMatcher.RecordingSpeaker(
                1, "Спикер 2", SpeakerMatcher.l2Normalize(new float[]{0f, 1f, 0f, 0f}));
        // Unconfirmed unrecognized speaker with voiceprint embedding

        String body = "[00:05] **Алексей:** Начнём созвон.\n\n"
                + "[00:25] **Спикер 2:** Первая реплика неизвестного.\n\n"
                + "[00:50] **Спикер 2:** Вторая реплика неизвестного.\n\n"
                + "[01:20] **Алексей:** Вставка нового участника.";

        long recId = store.insertRecording(
                "Проверка нового спикера",
                body,
                null, 0L, 120_000L, "GigaAM v3", "[]");
        createdSharedIds.add(recId);
        assertTrue(store.updateRecordingSpeakers(recId,
                SpeakerMatcher.encodeRecordingSpeakers(Arrays.asList(s0, s1))));

        Intent intent = new Intent(context, RecordingDetailActivity.class);
        intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, recId);
        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(intent)) {
            // 1) Tap unrecognized "Спикер 2" on turn 1 -> scope defaults to All ("Все «Спикер 2» (2)") + remember voice
            sc.onActivity(activity -> {
                androidx.recyclerview.widget.RecyclerView container =
                        activity.findViewById(R.id.transcript_turns_container);
                androidx.recyclerview.widget.RecyclerView.ViewHolder vh =
                        container.findViewHolderForAdapterPosition(1);
                assertNotNull(vh);
                vh.itemView.findViewById(R.id.btn_turn_speaker).performClick();
            });
            onView(withId(R.id.input_reassign_name)).perform(replaceText("Олег Тест"));
            onView(withId(R.id.btn_reassign_apply)).perform(click());

            // 2) Tap confirmed "Алексей" on turn 3 -> scope defaults to single turn ("Только 01:20") -> create brand-new "Дарья Тест"
            sc.onActivity(activity -> {
                androidx.recyclerview.widget.RecyclerView container =
                        activity.findViewById(R.id.transcript_turns_container);
                androidx.recyclerview.widget.RecyclerView.ViewHolder vh =
                        container.findViewHolderForAdapterPosition(3);
                assertNotNull(vh);
                vh.itemView.findViewById(R.id.btn_turn_speaker).performClick();
            });
            onView(withId(R.id.input_reassign_name)).perform(replaceText("Дарья Тест"));
            onView(withId(R.id.btn_reassign_apply)).perform(click());
        }

        JournalEntry updated = store.getById(recId);
        assertNotNull(updated);
        assertTrue("Turn 0 must stay Алексей", updated.body.contains("[00:05] **Алексей:** Начнём созвон."));
        assertTrue("Turn 1 must become Олег Тест", updated.body.contains("[00:25] **Олег Тест:** Первая реплика неизвестного."));
        assertTrue("Turn 2 must also become Олег Тест", updated.body.contains("[00:50] **Олег Тест:** Вторая реплика неизвестного."));
        assertTrue("Turn 3 must become brand-new Дарья Тест", updated.body.contains("[01:20] **Дарья Тест:** Вставка нового участника."));

        // Олег Тест's voiceprint from Спикер 2 must be saved in Voice Database!
        boolean foundOlegProfile = false;
        for (SpeakerMatcher.SpeakerProfile p : store.listSpeakerProfiles()) {
            if ("Олег Тест".equals(p.name)) {
                foundOlegProfile = true;
                createdProfileIds.add(p.id);
                assertEquals(4, p.embedding.length);
            }
        }
        assertTrue("Unrecognized speaker's voiceprint must be saved when remember checkbox is checked", foundOlegProfile);
    }

    @Test
    public void oneTapResetUnlinksWrongAutoMatchedSpeakerFromTranscriptAndVoiceDbCount() {
        JournalStore store = JournalStore.get(context);
        long alexId = store.upsertSpeakerProfile(
                -1L, "Алексей Автотест", SpeakerMatcher.l2Normalize(new float[]{1f, 0f, 0f, 0f}));
        createdProfileIds.add(alexId);

        SpeakerMatcher.RecordingSpeaker spk0 = new SpeakerMatcher.RecordingSpeaker(
                0, "Алексей Автотест", SpeakerMatcher.l2Normalize(new float[]{0.8f, 0.6f, 0f, 0f}));
        spk0.matchedProfileId = alexId;
        spk0.suggestedName = "Алексей Автотест";
        spk0.matchConfidence = 0.78f;
        spk0.autoMatched = true;
        spk0.confirmed = false;

        String body = "[00:00] **Алексей Автотест:** Первая ошибочная фраза.\n\n"
                + "[00:15] **Алексей Автотест:** Вторая ошибочная фраза.";
        long recId = store.insertRecording(
                "Проверка сброса автоспикера", body, null, 0L, 40_000L, "GigaAM v3", "[]");
        createdSharedIds.add(recId);
        assertTrue(store.updateRecordingSpeakers(recId,
                SpeakerMatcher.encodeRecordingSpeakers(Arrays.asList(spk0))));

        // Before reset: auto-matched recording is counted under Алексей Автотест
        assertEquals(Integer.valueOf(1),
                store.countRecordingsBySpeakerProfile(store.listSpeakerProfiles()).get(alexId));

        Intent intent = new Intent(context, RecordingDetailActivity.class);
        intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, recId);
        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(intent)) {
            // Tap speaker badge on turn 0 -> unconfirmed auto-match defaults to scopeAll -> tap one-tap Reset button
            sc.onActivity(activity -> {
                androidx.recyclerview.widget.RecyclerView container =
                        activity.findViewById(R.id.transcript_turns_container);
                androidx.recyclerview.widget.RecyclerView.ViewHolder vh =
                        container.findViewHolderForAdapterPosition(0);
                assertNotNull(vh);
                vh.itemView.findViewById(R.id.btn_turn_speaker).performClick();
            });
            onView(withId(R.id.btn_reassign_reset)).check(matches(isDisplayed())).perform(click());
        }

        JournalEntry updated = store.getById(recId);
        assertNotNull(updated);
        assertFalse("Wrong auto-matched name must be removed from transcript",
                updated.body.contains("Алексей Автотест"));
        String expectedGeneric = context.getString(R.string.diar_speaker_default) + " 1";
        assertTrue(updated.body.contains("**" + expectedGeneric + ":** Первая ошибочная фраза."));
        assertTrue(updated.body.contains("**" + expectedGeneric + ":** Вторая ошибочная фраза."));
        assertEquals("After reset, recording must no longer count under Алексей Автотест",
                Integer.valueOf(0),
                store.countRecordingsBySpeakerProfile(store.listSpeakerProfiles()).get(alexId));
    }

    @Test
    public void nativeOnnxDiarizationSeparatesTwoRealVoicesWhenPresent() throws Exception {
        File seg = new File("/data/local/tmp/diar_test/pyannote-seg-fp32.onnx");
        if (!seg.isFile()) {
            seg = new File("/data/local/tmp/diar_test/pyannote-seg-int8.onnx");
        }
        File emb = new File("/data/local/tmp/diar_test/campplus.onnx");
        File wav = new File("/data/local/tmp/diar_test/two_speakers_aba.wav");
        if (!seg.isFile() || !emb.isFile() || !wav.isFile()) {
            return; // Only runs when test fixtures are pushed to the emulator
        }
        String runtimePath = StreamingSettings.runtimePath(context);
        assertNotNull("libonnxruntime.so must be packaged in app", runtimePath);

        float[] pcm = AudioTranscriber.decodeTo16kMono(wav);
        assertTrue("Decoded WAV must be non-empty", pcm.length > 16_000 * 5);

        String raw = AudioTranscriber.diarizeNative(
                pcm, seg.getAbsolutePath(), emb.getAbsolutePath(), runtimePath, 0);
        assertNotNull(raw);
        assertTrue("Expected OK: prefix, got: " + raw, raw.startsWith("OK:"));

        SpeakerMatcher.NativeDiarization res = SpeakerMatcher.parseNativeDiarization(raw.substring(3));
        assertEquals("Should detect exactly 2 speakers in A-B-A recording", 2, res.speakers.size());
        assertEquals("CAM++ embedding dim must be 192", 192, res.speakers.get(0).embedding.length);
        assertEquals("CAM++ embedding dim must be 192", 192, res.speakers.get(1).embedding.length);
        assertTrue("Expected at least 3 segments for A-B-A", res.segments.size() >= 3);
        int firstSpk = res.segments.get(0).speakerIndex;
        int lastSpk = res.segments.get(res.segments.size() - 1).speakerIndex;
        assertEquals("First and last turn (spk1_a and spk1_b) must share the same speaker", firstSpk, lastSpk);
        boolean sawOther = false;
        for (SpeakerMatcher.DiarSegment s : res.segments) {
            if (s.speakerIndex != firstSpk) {
                sawOther = true;
                break;
            }
        }
        assertTrue("Middle turn (spk2_a) must be assigned to a different speaker", sawOther);

        // Verify fast single-slice decoding + standalone CAM++ embedding extraction
        float[] slice = AudioTranscriber.decodeSliceTo16kMono(wav, 500L, 3_500L);
        assertTrue("3-second slice should contain ~48k samples, got " + slice.length, slice.length >= 24_000);
        String singleRaw = AudioTranscriber.extractSpeakerEmbeddingNative(
                slice, emb.getAbsolutePath(), runtimePath);
        assertNotNull(singleRaw);
        assertTrue("Expected OK: from single-segment CAM++, got: " + singleRaw, singleRaw.startsWith("OK:"));
        float[] singleEmb = SpeakerMatcher.decodeEmbedding(singleRaw.substring(3));
        assertEquals("Single-segment CAM++ embedding dim must be 192", 192, singleEmb.length);
    }
}
