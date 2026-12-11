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
 * Device smoke tests for the home and processing screens.
 *
 * <p>They only read the screens: no network, no settings changes, no dictation.
 * The point is to catch layout and lifecycle breakage on a real device, not to
 * replace manual speech checks.
 *
 * <p>{@code ActivityScenario} is not used on purpose: {@link HomeActivity} is
 * declared {@code singleTask}, and the bootstrap activity that
 * ActivityScenario starts would stay above it, leaving no resumed activity for
 * Espresso.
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
    public void showsTopLevelRows() {
        onView(withId(R.id.card_home_hero)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.btn_home_hero_action)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_recorder)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.btn_home_quick_record)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_journal)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.btn_home_quick_note)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_dialogue)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.btn_home_dialogue_history)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_keyboard)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_model)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_processing)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_markdown_mirror)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_recording)).perform(scrollTo()).check(matches(isDisplayed()));
        onView(withId(R.id.row_theme)).perform(scrollTo()).check(matches(isDisplayed()));
    }

    @Test
    public void processingScreenShowsItsControls() {
        Activity processing = start(ProcessingActivity.class);
        try {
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
