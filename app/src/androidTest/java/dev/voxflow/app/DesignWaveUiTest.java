package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;
import android.view.View;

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
import java.util.ArrayList;
import java.util.List;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Instrumented UI & integration tests for the P0-P2 design wave:
 * Variant A Home 48dp targets, Dialogue readiness & offline mode,
 * Note AI first-server consent & comparison sheet, Recorder Audio-only card,
 * and async global search with timestamp-only play pill.
 */
@RunWith(AndroidJUnit4.class)
public class DesignWaveUiTest {
    private Context context;
    private final List<Long> createdIds = new ArrayList<>();
    private File tempAudio;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
    }

    @After
    public void tearDown() {
        JournalStore store = JournalStore.get(context);
        for (long id : createdIds) {
            store.deleteEntry(id);
        }
        createdIds.clear();
        if (tempAudio != null && tempAudio.exists()) {
            tempAudio.delete();
        }
        DialogueSettings.setOfflineOnly(context, false);
        PostProcessingSettings.clearNoteAiConfirmation(context);
    }

    @Test
    public void homeFourTabNavHas48dpTargetsAndSearchField() {
        long synthId = JournalStore.get(context).insertRecording(
                "Синтетическая запись для поиска",
                "Проверка раскрываемого поиска в шапке",
                "", 0L, 12_000L, "GigaAM v4", "");
        createdIds.add(synthId);
        try (ActivityScenario<HomeActivity> scenario = ActivityScenario.launch(HomeActivity.class)) {
            final HomeActivity[] homeHolder = new HomeActivity[1];
            scenario.onActivity(a -> homeHolder[0] = a);
            homeHolder[0].awaitPendingTabLoadForTest();
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            onView(withId(R.id.root_header_logo)).check(matches(isDisplayed()));
            onView(withId(R.id.root_header_title)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_root_search)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_root_search)).perform(
                    androidx.test.espresso.action.ViewActions.click());
            onView(withId(R.id.input_root_search)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_root_search_back)).perform(
                    androidx.test.espresso.action.ViewActions.click());
            onView(withId(R.id.root_header_logo)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_tab_record)).check(matches(isDisplayed()));
            onView(withId(R.id.nav_tab_recordings)).check(matches(isDisplayed()));
            onView(withId(R.id.nav_tab_notes)).check(matches(isDisplayed()));
            onView(withId(R.id.nav_tab_dialogues)).check(matches(isDisplayed()));
            onView(withId(R.id.nav_tab_settings)).check(matches(isDisplayed()));

            scenario.onActivity(activity -> {
                int minPx = Math.round(48f * activity.getResources().getDisplayMetrics().density) - 1;
                View rec = activity.findViewById(R.id.btn_tab_record);
                View tab0 = activity.findViewById(R.id.nav_tab_recordings);
                View tab1 = activity.findViewById(R.id.nav_tab_notes);
                View tab2 = activity.findViewById(R.id.nav_tab_dialogues);
                View tab3 = activity.findViewById(R.id.nav_tab_settings);
                assertTrue("record btn height >= 48dp", rec.getHeight() >= minPx);
                assertTrue("tab0 height >= 48dp", tab0.getHeight() >= minPx);
                assertTrue("tab1 height >= 48dp", tab1.getHeight() >= minPx);
                assertTrue("tab2 height >= 48dp", tab2.getHeight() >= minPx);
                assertTrue("tab3 height >= 48dp", tab3.getHeight() >= minPx);
            });
        }
    }

    @Test
    public void dialogueDoesNotShowReadyEmptyStateAlongsideWarning() {
        DialogueSettings.setOfflineOnly(context, false);
        try (ActivityScenario<DialogueActivity> scenario = ActivityScenario.launch(DialogueActivity.class)) {
            scenario.onActivity(activity -> {
                View warning = activity.findViewById(R.id.dialogue_warning_card);
                View empty = activity.findViewById(R.id.dialogue_empty_state);
                if (warning.getVisibility() == View.VISIBLE) {
                    assertTrue("empty state must stay hidden while warning is visible",
                            empty.getVisibility() != View.VISIBLE);
                }
            });
        }
    }

    @Test
    public void noteAiFirstSendConsentTracksExactHostAndModelAndShowsComparisonSheet() {
        String origEndpoint = PostProcessingSettings.getEndpoint(context);
        String origModel = PostProcessingSettings.getModel(context);
        try {
            PostProcessingSettings.setEndpoint(context, "https://api.example.org/v1");
            PostProcessingSettings.setModel(context, "model-alpha");
            PostProcessingSettings.clearNoteAiConfirmation(context);

            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(context));
            PostProcessingSettings.confirmNoteAiDestination(context);
            assertTrue(PostProcessingSettings.isNoteAiDestinationConfirmed(context));

            // Changing model must reset confirmation
            PostProcessingSettings.setModel(context, "model-beta");
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(context));

            // Changing host must also reset confirmation
            PostProcessingSettings.confirmNoteAiDestination(context);
            assertTrue(PostProcessingSettings.isNoteAiDestinationConfirmed(context));
            PostProcessingSettings.setEndpoint(context, "https://other.example.org/v1");
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(context));

            // Comparison sheet renders sent text + AI suggestion cleanly when unchanged
            try (ActivityScenario<NoteEditorActivity> scenario = ActivityScenario.launch(NoteEditorActivity.class)) {
                scenario.onActivity(activity -> {
                    ((android.widget.EditText) activity.findViewById(R.id.input_note_body))
                            .setText("Не покупай билеты до пятницы.");
                    activity.showAiResultDialog(
                            "Задачи",
                            "Не покупай билеты до пятницы.",
                            "1. Не покупать билеты до пятницы.");
                });
                onView(withText(containsString("Не покупай билеты до пятницы."))).check(matches(isDisplayed()));
                onView(withText(R.string.note_ai_prepend)).check(matches(isDisplayed()));
            }
        } finally {
            PostProcessingSettings.setEndpoint(context, origEndpoint);
            PostProcessingSettings.setModel(context, origModel);
            PostProcessingSettings.clearNoteAiConfirmation(context);
        }
    }

    @Test
    public void globalSearchShowsPlayMatchPillOnlyForTurnTimestampMatches() throws Exception {
        tempAudio = new File(context.getCacheDir(), "synthetic_search_test.m4a");
        try (FileOutputStream fos = new FileOutputStream(tempAudio)) {
            fos.write(new byte[]{0, 1, 2, 3});
        }
        JournalStore store = JournalStore.get(context);
        long recId = store.insertRecording(
                "План поездки тест",
                "[00:08] **Анна:** Сверим даты.\n\n[02:19] **Марина:** Не покупай уникальныебилеты до пятницы.",
                tempAudio.getName(),
                tempAudio.length(),
                180_000L,
                "GigaAM v4",
                "");
        assertTrue(recId > 0);
        createdIds.add(recId);
        store.updateSummary(recId, "Обсудили уникальныйотель и заезд.", "Итоги");

        Intent intent = new Intent(context, JournalActivity.class);
        intent.putExtra(JournalActivity.EXTRA_MODE, "");
        intent.putExtra(JournalActivity.EXTRA_FOCUS_SEARCH, true);
        try (ActivityScenario<JournalActivity> scenario = ActivityScenario.launch(intent)) {
            // 1. Search word inside timestamped transcript turn -> play pill with 02:19 is shown
            onView(withId(R.id.input_journal_search)).perform(replaceText("уникальныебилеты"));
            Thread.sleep(350);
            onView(withId(R.id.btn_entry_play_match)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_entry_play_match)).check(matches(withText(containsString("02:19"))));

            // 2. Search word ONLY inside AI summary -> play pill MUST be hidden (no fake timestamp)
            onView(withId(R.id.input_journal_search)).perform(replaceText("уникальныйотель"));
            Thread.sleep(350);
            onView(withId(R.id.btn_entry_play_match)).check(matches(not(isDisplayed())));
        }
    }
}
