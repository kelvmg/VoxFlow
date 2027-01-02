package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.doesNotExist;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class JournalStoreAndUiTest {
    private Context context;
    private String isolatedDbName;
    private JournalStore isolatedStore;
    private final List<Long> sharedCreatedIds = new ArrayList<>();

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        isolatedDbName = "voxflow_journal_test_" + System.nanoTime() + ".db";
        isolatedStore = new JournalStore(context, isolatedDbName);
    }

    @After
    public void tearDown() {
        if (isolatedStore != null) {
            isolatedStore.close();
            context.deleteDatabase(isolatedDbName);
        }
        JournalStore shared = JournalStore.get(context);
        for (long id : sharedCreatedIds) {
            shared.deleteEntry(id);
        }
        sharedCreatedIds.clear();
    }

    @Test
    public void storeCrudSearchFilterAndTurnRoundtripWork() {
        long noteId = isolatedStore.insertNote("Заметка по маршруту", "Купить билет на поезд до Пекина");
        assertTrue(noteId > 0);
        assertEquals(1, isolatedStore.countAll());
        assertEquals(1, isolatedStore.countByKind(JournalEntry.KIND_NOTE));

        DialogueTurn t1 = new DialogueTurn(1, true, "ru-RU", "zh-CN", "Где выход к поезду?");
        t1.translatedText = "火车出口在哪里？";
        DialogueTurn t2 = new DialogueTurn(2, false, "zh-CN", "ru-RU", "直走左转。");
        t2.translatedText = "Прямо и налево.";

        long dlgId = isolatedStore.saveDialogue(-1L, "Вокзал", "ru-RU", "zh-CN", Arrays.asList(t1, t2));
        assertTrue(dlgId > 0);
        assertEquals(2, isolatedStore.countAll());
        assertEquals(1, isolatedStore.countByKind(JournalEntry.KIND_DIALOGUE));

        // Saving again with existingId updates in place without creating a duplicate.
        DialogueTurn t3 = new DialogueTurn(3, true, "ru-RU", "zh-CN", "Спасибо!");
        t3.translatedText = "谢谢！";
        long updatedId = isolatedStore.saveDialogue(dlgId, "Вокзал", "ru-RU", "zh-CN", Arrays.asList(t1, t2, t3));
        assertEquals(dlgId, updatedId);
        assertEquals(2, isolatedStore.countAll());

        JournalEntry loadedDlg = isolatedStore.getById(dlgId);
        assertNotNull(loadedDlg);
        assertEquals(3, loadedDlg.turnCount);
        List<DialogueTurn> decoded = loadedDlg.parseTurns();
        assertEquals(3, decoded.size());
        assertEquals("火车出口在哪里？", decoded.get(0).translatedText);
        assertEquals("Спасибо!", decoded.get(2).originalText);

        // Case-insensitive Cyrillic and CJK search
        assertEquals(1, isolatedStore.list("", "пекина").size());
        assertEquals(1, isolatedStore.list("", "火车出口").size());
        assertEquals(1, isolatedStore.list(JournalEntry.KIND_NOTE, "").size());
        assertEquals(1, isolatedStore.list(JournalEntry.KIND_DIALOGUE, "").size());

        // Rename & update note
        assertTrue(isolatedStore.updateNote(noteId, "Новый маршрут", "Обновлённый текст"));
        assertEquals("Новый маршрут", isolatedStore.getById(noteId).title);

        // Delete
        assertTrue(isolatedStore.deleteEntry(noteId));
        assertNull(isolatedStore.getById(noteId));
        assertFalse(isolatedStore.deleteEntry(noteId));
        assertEquals(1, isolatedStore.countAll());
    }

    @Test
    public void dialogueSaveAndContinueRoundtripThroughDetailActivity() {
        JournalStore shared = JournalStore.get(context);
        int before = shared.countAll();

        final long[] savedIdHolder = {-1L};
        try (ActivityScenario<DialogueActivity> scenario = ActivityScenario.launch(DialogueActivity.class)) {
            scenario.onActivity(activity -> activity.addSyntheticTurnForTest(
                    true, "Добрый день, нужен столик на двоих.", "您好，我们需要一张两人桌。"));

            onView(withId(R.id.btn_dialogue_save)).perform(click());

            List<JournalEntry> all = shared.list(JournalEntry.KIND_DIALOGUE, "столик на двоих");
            assertEquals(1, all.size());
            savedIdHolder[0] = all.get(0).id;
            sharedCreatedIds.add(savedIdHolder[0]);
            assertEquals(before + 1, shared.countAll());

            // Add another turn and save again -> updates same entry instead of duplicating.
            scenario.onActivity(activity -> activity.addSyntheticTurnForTest(
                    false, "请跟我来。", "Пройдёмте за мной."));
            onView(withId(R.id.btn_dialogue_save)).perform(click());
            assertEquals(before + 1, shared.countAll());
            assertEquals(2, shared.getById(savedIdHolder[0]).turnCount);
        }

        // Open saved dialogue in DialogueDetailActivity and verify both turns render.
        Intent detailIntent = new Intent(context, DialogueDetailActivity.class);
        detailIntent.putExtra(DialogueDetailActivity.EXTRA_ENTRY_ID, savedIdHolder[0]);
        try (ActivityScenario<DialogueDetailActivity> detail = ActivityScenario.launch(detailIntent)) {
            onView(withText(containsString("нужен столик на двоих"))).check(matches(isDisplayed()));
            onView(withText(containsString("Пройдёмте за мной"))).check(matches(isDisplayed()));
        }

        // Resume saved dialogue in DialogueActivity via EXTRA_ENTRY_ID.
        Intent resumeIntent = new Intent(context, DialogueActivity.class);
        resumeIntent.putExtra(DialogueActivity.EXTRA_ENTRY_ID, savedIdHolder[0]);
        try (ActivityScenario<DialogueActivity> resumed = ActivityScenario.launch(resumeIntent)) {
            onView(allOf(isDescendantOfA(withId(R.id.dialogue_turns_container)),
                    withText(containsString("нужен столик на двоих")))).check(matches(isDisplayed()));
            onView(allOf(isDescendantOfA(withId(R.id.dialogue_latest_stage)),
                    withText(containsString("Пройдёмте за мной")))).check(matches(isDisplayed()));
        }
    }

    @Test
    public void journalFiltersAndNoteCreationWorkEndToEnd() {
        JournalStore shared = JournalStore.get(context);
        try (ActivityScenario<NoteEditorActivity> editor = ActivityScenario.launch(NoteEditorActivity.class)) {
            onView(withId(R.id.input_note_title)).perform(replaceText("Тестовая идея 25"));
            onView(withId(R.id.input_note_body)).perform(replaceText("Проверить фильтр заметок в журнале."));
            onView(withId(R.id.btn_note_save)).perform(click());
        }

        List<JournalEntry> notes = shared.list(JournalEntry.KIND_NOTE, "Тестовая идея 25");
        assertEquals(1, notes.size());
        sharedCreatedIds.add(notes.get(0).id);

        try (ActivityScenario<JournalActivity> journal = ActivityScenario.launch(JournalActivity.class)) {
            onView(withText("Тестовая идея 25")).check(matches(isDisplayed()));
            onView(withId(R.id.chip_filter_dialogues)).perform(scrollTo(), click());
            onView(withId(R.id.chip_filter_notes)).perform(scrollTo(), click());
            onView(withText("Тестовая идея 25")).check(matches(isDisplayed()));
            onView(withId(R.id.input_journal_search)).perform(replaceText("фильтр заметок"));
            onView(withText("Тестовая идея 25")).check(matches(isDisplayed()));
        }
    }

    @Test
    public void journalModeSplitsRecordingsNotesAndDialogues() {
        JournalStore shared = JournalStore.get(context);
        long recId = shared.insertRecording(
                "Синтетическая запись 261",
                "Расшифровка тестовой записи.",
                "",
                0L,
                64_000L,
                "GigaAM v3",
                "[]");
        long noteId = shared.insertNote("Синтетическая заметка 261", "Тело заметки для проверки раздела.");
        DialogueTurn turn = new DialogueTurn(1, true, "ru-RU", "zh-CN", "Проверка истории 261");
        turn.translatedText = "历史记录测试";
        long dlgId = shared.saveDialogue(-1L, "Синтетический диалог 261", "ru-RU", "zh-CN", Arrays.asList(turn));
        sharedCreatedIds.add(recId);
        sharedCreatedIds.add(noteId);
        sharedCreatedIds.add(dlgId);

        Intent recIntent = new Intent(context, JournalActivity.class);
        recIntent.putExtra(JournalActivity.EXTRA_MODE, JournalEntry.KIND_RECORDING);
        try (ActivityScenario<JournalActivity> sc = ActivityScenario.launch(recIntent)) {
            onView(withId(R.id.txt_journal_title)).check(matches(withText(R.string.journal_title_recordings)));
            onView(withId(R.id.journal_filter_scroll)).check(matches(not(isDisplayed())));
            onView(withId(R.id.btn_journal_record)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_journal_new_note)).check(matches(not(isDisplayed())));
            onView(withText("Синтетическая запись 261")).check(matches(isDisplayed()));
            onView(withText("Синтетическая заметка 261")).check(doesNotExist());
            onView(withText("Синтетический диалог 261")).check(doesNotExist());
        }

        Intent noteIntent = new Intent(context, JournalActivity.class);
        noteIntent.putExtra(JournalActivity.EXTRA_MODE, JournalEntry.KIND_NOTE);
        try (ActivityScenario<JournalActivity> sc = ActivityScenario.launch(noteIntent)) {
            onView(withId(R.id.txt_journal_title)).check(matches(withText(R.string.journal_title_notes)));
            onView(withId(R.id.journal_filter_scroll)).check(matches(not(isDisplayed())));
            onView(withId(R.id.btn_journal_new_note)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_journal_record)).check(matches(not(isDisplayed())));
            onView(withText("Синтетическая заметка 261")).check(matches(isDisplayed()));
            onView(withText("Синтетическая запись 261")).check(doesNotExist());
            onView(withText("Синтетический диалог 261")).check(doesNotExist());
        }

        Intent dlgIntent = new Intent(context, JournalActivity.class);
        dlgIntent.putExtra(JournalActivity.EXTRA_MODE, JournalEntry.KIND_DIALOGUE);
        try (ActivityScenario<JournalActivity> sc = ActivityScenario.launch(dlgIntent)) {
            onView(withId(R.id.txt_journal_title)).check(matches(withText(R.string.journal_title_dialogues)));
            onView(withId(R.id.journal_filter_scroll)).check(matches(not(isDisplayed())));
            onView(withId(R.id.btn_journal_start_dialogue)).check(matches(isDisplayed()));
            onView(withText("Синтетический диалог 261")).check(matches(isDisplayed()));
            onView(withText("Синтетическая запись 261")).check(doesNotExist());
            onView(withText("Синтетическая заметка 261")).check(doesNotExist());
        }

        try (ActivityScenario<DialogueActivity> dlg = ActivityScenario.launch(DialogueActivity.class)) {
            onView(withId(R.id.btn_dialogue_more)).perform(click());
            onView(withText(R.string.dialogue_history_cd)).check(matches(isDisplayed()));
        }
    }

    @Test
    public void existingNoteOpensInMarkdownPreviewAndSwitchesToEditWithToolbar() {
        JournalStore shared = JournalStore.get(context);
        long noteId = shared.insertNote(
                "Маркдаун заметка 27",
                "## План\n\n- [ ] Первая задача\n- [x] Вторая задача\n\n**Важный** текст.");
        sharedCreatedIds.add(noteId);

        Intent intent = new Intent(context, NoteEditorActivity.class);
        intent.putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, noteId);
        try (ActivityScenario<NoteEditorActivity> sc = ActivityScenario.launch(intent)) {
            // Existing note opens in rendered Markdown preview by default
            onView(withId(R.id.note_preview_container)).check(matches(isDisplayed()));
            onView(withId(R.id.note_edit_container)).check(matches(not(isDisplayed())));
            onView(withId(R.id.txt_note_body_preview))
                    .check(matches(withText(containsString("Первая задача"))));

            // Switch to edit mode via the single bottom Edit button and verify Markdown toolbar is shown
            onView(withId(R.id.btn_note_save)).perform(click());
            onView(withId(R.id.note_edit_container)).check(matches(isDisplayed()));
            onView(withId(R.id.note_md_toolbar)).check(matches(isDisplayed()));
            onView(withId(R.id.input_note_body))
                    .check(matches(withText(containsString("- [ ] Первая задача"))));

            // Save returns to rendered Markdown preview
            onView(withId(R.id.btn_note_save)).perform(click());
            onView(withId(R.id.note_preview_container)).check(matches(isDisplayed()));
        }
    }
}
