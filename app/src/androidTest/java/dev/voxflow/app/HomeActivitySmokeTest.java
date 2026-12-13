package dev.voxflow.app;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.pressBack;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.doesNotExist;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;

import android.app.Activity;
import android.content.Intent;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Device smoke tests for the VoxFlow 0.40.0 4-tab home shell and processing screen.
 */
@RunWith(AndroidJUnit4.class)
public class HomeActivitySmokeTest {

    private Activity activity;

    @Before
    public void launchActivity() {
        activity = start(HomeActivity.class);
    }

    @After
    public void finishActivity() {
        if (activity != null) {
            activity.finish();
            activity = null;
        }
    }

    private static Activity start(Class<? extends Activity> activityClass) {
        Intent intent = new Intent(ApplicationProvider.getApplicationContext(), activityClass);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity started = InstrumentationRegistry.getInstrumentation().startActivitySync(intent);
        if (started == null) {
            throw new AssertionError(activityClass.getSimpleName() + " did not start");
        }
        return started;
    }

    @Test
    public void showsFourTabsAndSettingsRows() {
        // Default tab is Recordings
        onView(withId(R.id.nav_tab_recordings)).check(matches(isDisplayed()));
        onView(withId(R.id.nav_tab_notes)).check(matches(isDisplayed()));
        onView(withId(R.id.nav_tab_dialogues)).check(matches(isDisplayed()));
        onView(withId(R.id.nav_tab_settings)).check(matches(isDisplayed()));
        onView(withId(R.id.btn_tab_record)).check(matches(isDisplayed()));
        onView(withId(R.id.btn_tab_import_audio)).check(matches(isDisplayed()));

        // Notes tab
        onView(withId(R.id.nav_tab_notes)).perform(click());
        onView(withId(R.id.btn_tab_new_note)).check(matches(isDisplayed()));

        // Dialogues tab
        onView(withId(R.id.nav_tab_dialogues)).perform(click());
        onView(withId(R.id.btn_tab_new_dialogue)).check(matches(isDisplayed()));

        // Settings tab
        onView(withId(R.id.nav_tab_settings)).perform(click());
        onView(withId(R.id.row_keyboard)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_model)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_recording)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_processing)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_ai_server)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_markdown_mirror)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_theme)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_help)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_data_transfer)).perform(scrollTo()).check(matches(isDisplayed()));
    }

    @Test
    public void processingScreenShowsItsControls() {
        Activity processing = start(ProcessingActivity.class);
        try {
            onView(withId(R.id.mode_card_raw)).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withId(R.id.mode_card_style)).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withId(R.id.mode_card_translate)).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withId(R.id.switch_processing)).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withId(R.id.row_variants)).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withId(R.id.row_common_rules)).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withId(R.id.btn_glossary)).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withId(R.id.input_endpoint)).check(doesNotExist());
            onView(withId(R.id.row_connection)).perform(scrollTo(), click());
            onView(withId(R.id.input_endpoint)).perform(scrollTo()).check(matches(isDisplayed()));
            onView(withId(R.id.switch_processing)).check(doesNotExist());
            pressBack();
            onView(withId(R.id.row_connection)).perform(scrollTo()).check(matches(isDisplayed()));
        } finally {
            processing.finish();
        }
    }
}
