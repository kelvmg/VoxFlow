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
import static androidx.test.espresso.assertion.ViewAssertions.doesNotExist;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.containsString;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class RecorderAndDetailTest {
    private Context context;
    private final List<Long> createdSharedIds = new ArrayList<>();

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
            onView(withText(containsString("Ключевое решение"))).check(matches(isDisplayed()));
            onView(withId(R.id.txt_recording_transcript_preview))
                    .check(matches(withText(containsString("Приняли ключевое решение"))));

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

            // Share dialog includes Audio file (.m4a) option while audio exists
            onView(withId(R.id.btn_recording_share)).perform(click());
            onView(withText(containsString(".m4a"))).check(matches(isDisplayed()));
            pressBack();

            onView(withId(R.id.btn_delete_audio_only)).perform(click());
            onView(withText(R.string.journal_delete)).perform(click());

            onView(withId(R.id.txt_audio_removed_banner)).check(matches(isDisplayed()));
            onView(withId(R.id.txt_recording_transcript_preview))
                    .check(matches(withText(containsString("Приняли ключевое решение"))));

            // Once audio is deleted, share dialog omits the .m4a option
            onView(withId(R.id.btn_recording_share)).perform(click());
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
        assertTrue(store.updateSummary(id, "## Итоги\n- [ ] Отгрузка 18 декабря\n- [x] Проверить инвойс", "Итоги встречи"));

        Intent intent = new Intent(context, RecordingDetailActivity.class);
        intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, id);
        try (ActivityScenario<RecordingDetailActivity> scenario = ActivityScenario.launch(intent)) {
            onView(withId(R.id.pane_recording_summary)).check(matches(isDisplayed()));
            onView(withId(R.id.txt_recording_summary_preview))
                    .check(matches(isDisplayed()))
                    .check(matches(withText(containsString("Отгрузка 18 декабря"))));
            onView(withId(R.id.txt_summary_template_meta))
                    .check(matches(withText(containsString("Итоги встречи"))));

            // Toggle to raw Markdown editing and back to preview
            onView(withId(R.id.btn_summary_mode_toggle)).perform(click());
            onView(withId(R.id.input_recording_summary))
                    .check(matches(isDisplayed()))
                    .check(matches(withText(containsString("- [ ] Отгрузка 18 декабря"))));
            onView(withId(R.id.btn_summary_mode_toggle)).perform(click());
            onView(withId(R.id.txt_recording_summary_preview)).check(matches(isDisplayed()));

            onView(withId(R.id.tab_recording_transcript)).perform(click());
            onView(withId(R.id.txt_recording_transcript_preview))
                    .check(matches(isDisplayed()))
                    .check(matches(withText(containsString("Обсудили отгрузку"))));
        }
    }
}
