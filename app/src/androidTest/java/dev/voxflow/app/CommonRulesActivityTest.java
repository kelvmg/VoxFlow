package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.pressBack;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.*;

public class CommonRulesActivityTest {
    private final Context context = ApplicationProvider.getApplicationContext();
    private final SharedPreferences prefs = context.getSharedPreferences("processing_variants", 0);
    private String previous;

    @Before public void setUp() {
        previous = prefs.getString("common_rules", null);
        VariantStore.saveCommonRules(context, "Keep the demo names.");
    }

    @After public void tearDown() {
        prefs.edit().putString("common_rules", previous).commit();
    }

    @Test public void restoresIntoDraftAndCommitsOnlyOnSave() {
        try (ActivityScenario<CommonRulesActivity> screen = ActivityScenario.launch(CommonRulesActivity.class)) {
            onView(withId(R.id.rules_input)).check(matches(withText("Keep the demo names.")));
            onView(withId(R.id.btn_save)).check(matches(not(isEnabled())));
            onView(withId(R.id.btn_restore_instruction)).perform(click());
            onView(withId(R.id.btn_restore_instruction)).check(matches(not(isEnabled())));
            screen.recreate();
            onView(withId(R.id.rules_input)).check(matches(withText(R.string.variant_rules)));
            onView(withId(R.id.btn_save)).check(matches(isEnabled()));
            assertEquals("Keep the demo names.", VariantStore.commonRules(context));
            onView(withId(R.id.btn_save)).perform(click());
            assertFalse(prefs.contains("common_rules"));
            onView(withText(R.string.rules_saved)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_save)).check(matches(not(isEnabled())));
        }
    }

    @Test public void opensFromProcessingAndProtectsUnsavedChanges() {
        try (ActivityScenario<ProcessingActivity> screen = ActivityScenario.launch(ProcessingActivity.class)) {
            if (!PostProcessingSettings.isEnabled(context)) {
                onView(withId(R.id.row_text_settings_toggle)).perform(scrollTo(), click());
            }
            onView(withId(R.id.row_common_rules)).perform(scrollTo(), click());
            onView(withId(R.id.rules_input)).perform(replaceText("Keep sample units."), closeSoftKeyboard());
            onView(withId(R.id.btn_back)).perform(click());
            onView(withId(android.R.id.button2)).perform(click());
            onView(withId(R.id.btn_save)).perform(click());
            assertEquals("Keep sample units.", VariantStore.commonRules(context));
            onView(withId(R.id.btn_restore_instruction)).perform(click());
            pressBack();
            onView(withId(android.R.id.button1)).perform(click());
            onView(withId(R.id.row_common_rules)).perform(scrollTo(), click());
            onView(withId(R.id.rules_input)).check(matches(withText("Keep sample units.")));
        }
    }
}
