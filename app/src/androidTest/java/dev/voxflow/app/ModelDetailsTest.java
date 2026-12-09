package dev.voxflow.app;

import androidx.test.core.app.ActivityScenario;
import org.junit.Test;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.pressBack;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.doesNotExist;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.*;

public class ModelDetailsTest {
    @Test public void explainsBothModesAndRestoresOpenedModel() {
        try (ActivityScenario<ModelsActivity> screen = ActivityScenario.launch(ModelsActivity.class)) {
            onView(withText("GigaAM v4 CTC")).perform(scrollTo(), click());
            onView(withId(R.id.detail_mode)).check(matches(withText(R.string.model_detail_ordinary)));
            onView(withId(R.id.detail_meta)).check(matches(isDisplayed()));
            pressBack();
            onView(withText("GigaAM v4 RNN-T")).perform(scrollTo(), click());
            screen.recreate();
            onView(withId(R.id.detail_name)).check(matches(withText("GigaAM v4 RNN-T")));
            onView(withId(R.id.detail_mode)).check(matches(withText(R.string.model_detail_streaming)));
            onView(withId(R.id.detail_action)).check(matches(isDisplayed()));
            onView(withId(R.id.detail_close)).perform(click());
            onView(withId(R.id.models_scroll)).check(matches(isDisplayed()));
            onView(withText("Qwen3-ASR 0.6B")).perform(scrollTo(), click());
            onView(withId(R.id.detail_name)).check(matches(withText("Qwen3-ASR 0.6B")));
            onView(withId(R.id.detail_mode)).check(matches(withText(R.string.model_detail_ordinary)));
            onView(withId(R.id.detail_close)).perform(click());
        }
    }

    @Test public void languageFilterChipsFilterCatalogAndSurviveRecreation() {
        try (ActivityScenario<ModelsActivity> screen = ActivityScenario.launch(ModelsActivity.class)) {
            onView(withId(R.id.chip_filter_asia)).perform(scrollTo(), click());
            onView(withText("SenseVoice Small")).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withText("Qwen3-ASR 0.6B")).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withText("Parakeet TDT 110M")).check(doesNotExist());

            screen.recreate();
            onView(withText("SenseVoice Small")).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withText("Parakeet TDT 110M")).check(doesNotExist());

            onView(withId(R.id.chip_filter_all)).perform(scrollTo(), click());
            onView(withText("Parakeet TDT 110M")).perform(scrollTo()).check(matches(isDisplayed()));
        }
    }
}
