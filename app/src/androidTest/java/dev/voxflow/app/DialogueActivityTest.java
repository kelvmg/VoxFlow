package dev.voxflow.app;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.isSelected;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class DialogueActivityTest {

    @Before
    public void resetDialoguePrefs() {
        Context ctx = ApplicationProvider.getApplicationContext();
        DialogueSettings.setLangA(ctx, DialogueSettings.DEFAULT_LANG_A);
        DialogueSettings.setLangB(ctx, DialogueSettings.DEFAULT_LANG_B);
        DialogueSettings.setPreferredModelA(ctx, DialogueSettings.MODEL_AUTO);
        DialogueSettings.setPreferredModelB(ctx, DialogueSettings.MODEL_AUTO);
        DialogueSettings.setFaceToFace(ctx, false);
        DialogueSettings.setAutoSpeak(ctx, false);
    }

    @Test
    public void togglesFaceToFaceOpensFullscreenAndModelsSheetAndSurvivesRecreation() {
        Context ctx = ApplicationProvider.getApplicationContext();
        try (ActivityScenario<DialogueActivity> scenario = ActivityScenario.launch(DialogueActivity.class)) {
            onView(withId(R.id.pad_side_a)).check(matches(isDisplayed()));
            onView(withId(R.id.pad_side_b)).check(matches(isDisplayed()));
            onView(withId(R.id.label_side_a)).check(matches(withText("Русский")));
            onView(withId(R.id.sublabel_side_a)).check(matches(isDisplayed()));
            onView(withId(R.id.label_side_b)).check(matches(withText("中文")));
            onView(withId(R.id.sublabel_side_b)).check(matches(withText("Китайский")));
            // Empty ready state is shown only when no setup warning is blocking.
            scenario.onActivity(activity -> {
                boolean hasWarning = activity.findViewById(R.id.dialogue_warning_card).getVisibility() == android.view.View.VISIBLE;
                boolean showsEmpty = activity.findViewById(R.id.dialogue_empty_state).getVisibility() == android.view.View.VISIBLE;
                assertTrue("Either setup warning or ready empty state must be shown, never both",
                        hasWarning != showsEmpty);
            });

            // Quick control strip auto-speak toggle starts off ("On tap" / "По кнопке") and toggles cleanly.
            onView(withId(R.id.chip_dialogue_auto_speak))
                    .check(matches(isDisplayed()))
                    .check(matches(not(isSelected())))
                    .perform(click())
                    .check(matches(isSelected()));
            assertTrue(DialogueSettings.isAutoSpeak(ctx));
            onView(withId(R.id.txt_dialogue_auto_speak))
                    .check(matches(withText(R.string.dialogue_speak_mode_auto)));

            // Populate synthetic bilingual turns (no mic or network required).
            scenario.onActivity(activity -> {
                activity.addSyntheticTurnForTest(true,
                        "Без кинзы, пожалуйста!", "请不要放香菜，谢谢！");
                activity.addSyntheticTurnForTest(false,
                        "好的，没问题。", "Хорошо, без проблем.");
            });

            onView(allOf(withId(R.id.turn_translated), withText("请不要放香菜，谢谢！")))
                    .check(matches(isDisplayed()));
            onView(allOf(withId(R.id.turn_translated), withText("Хорошо, без проблем.")))
                    .check(matches(isDisplayed()));

            // Tap bubble -> opens fullscreen high-contrast card with TTS speak & 180-degree flip.
            onView(allOf(withId(R.id.turn_translated), withText("请不要放香菜，谢谢！")))
                    .perform(click());
            onView(withId(R.id.fullscreen_translated)).check(matches(withText("请不要放香菜，谢谢！")));
            onView(withId(R.id.btn_fullscreen_speak)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_fullscreen_flip)).perform(click());
            onView(withId(R.id.btn_fullscreen_close)).perform(click());

            // Switch to 180-degree Face-to-Face mode and verify both sides display translations + synced TTS toggle.
            onView(withId(R.id.btn_face_to_face)).perform(click());
            onView(withId(R.id.dialogue_split_root)).check(matches(isDisplayed()));
            onView(withId(R.id.split_text_b_primary)).check(matches(withText("请不要放香菜，谢谢！")));
            onView(withId(R.id.split_text_a_primary)).check(matches(withText("Хорошо, без проблем.")));
            onView(withId(R.id.split_btn_speak_b)).check(matches(isDisplayed()));
            onView(withId(R.id.split_btn_speak_a)).check(matches(isDisplayed()));
            onView(withId(R.id.split_chip_auto_speak))
                    .check(matches(isDisplayed()))
                    .check(matches(isSelected()))
                    .perform(click())
                    .check(matches(not(isSelected())));
            assertFalse(DialogueSettings.isAutoSpeak(ctx));

            // Survives activity recreation (e.g. rotation) without losing turns or mode.
            scenario.recreate();
            onView(withId(R.id.dialogue_split_root)).check(matches(isDisplayed()));
            onView(withId(R.id.split_text_a_primary)).check(matches(withText("Хорошо, без проблем.")));

            // Exit back to chat feed and open the unified Dialogue Models BottomSheet from the quick strip chip.
            onView(withId(R.id.btn_exit_split)).perform(click());
            onView(withId(R.id.dialogue_chat_root)).check(matches(isDisplayed()));
            onView(withId(R.id.chip_dialogue_auto_speak)).check(matches(not(isSelected())));
            onView(withId(R.id.btn_dialogue_models)).perform(click());
            onView(withId(R.id.tab_dialogue_side_a)).check(matches(isDisplayed()));
            onView(withId(R.id.tab_dialogue_side_b))
                    .check(matches(isDisplayed()))
                    .check(matches(withText(containsString("ZH"))))
                    .perform(click());
            onView(withId(R.id.sheet_lang_chips)).check(matches(isDisplayed()));
            onView(withId(R.id.sheet_models_list)).check(matches(isDisplayed()));
            onView(withId(R.id.txt_sheet_models_heading)).check(matches(withText(containsString("中文"))));
            onView(withText("SenseVoice Small")).check(matches(isDisplayed()));
            onView(withId(R.id.switch_dialogue_auto_speak)).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click());
            assertTrue(DialogueSettings.isAutoSpeak(ctx));
        }
    }

    @Test
    public void modelsActivityHonorsCatalogFilterExtra() {
        Context ctx = ApplicationProvider.getApplicationContext();
        Intent intent = new Intent(ctx, ModelsActivity.class);
        intent.putExtra(ModelsActivity.EXTRA_FILTER, ModelCatalog.FILTER_ASIA);
        try (ActivityScenario<ModelsActivity> scenario = ActivityScenario.launch(intent)) {
            onView(withId(R.id.chip_filter_asia)).check(matches(isSelected()));
        }
    }

    @Test
    public void clearButtonEmptiesInMemorySession() {
        try (ActivityScenario<DialogueActivity> scenario = ActivityScenario.launch(DialogueActivity.class)) {
            scenario.onActivity(activity ->
                    activity.addSyntheticTurnForTest(true, "Привет", "你好"));
            onView(allOf(withId(R.id.turn_translated), withText("你好")))
                    .check(matches(isDisplayed()));
            onView(withId(R.id.btn_dialogue_clear)).perform(click());
            scenario.onActivity(activity -> {
                android.view.ViewGroup container = activity.findViewById(R.id.dialogue_turns_container);
                assertEquals(0, container.getChildCount());
            });
            assertEquals(DialogueSettings.DEFAULT_LANG_A,
                    DialogueSettings.getLangA(ApplicationProvider.getApplicationContext()));
        }
    }
}
