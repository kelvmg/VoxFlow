package dev.voxflow.app;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GlossaryActivityTest {
    private final Context context = ApplicationProvider.getApplicationContext();
    private final SharedPreferences prefs = context.getSharedPreferences("processing_variants", 0);
    private String previous;

    @Before public void preserveGlossary() {
        previous = prefs.getString("term_dictionary", null);
    }

    @After public void restoreGlossary() {
        prefs.edit().putString("term_dictionary", previous).commit();
        VariantStore.syncNativeGlossary(context);
    }

    @Test public void editsFilteredLegacyEntryWithoutReorderingOtherTerms() {
        String old = "Zeta\nVoxFlow\n\nAlpha";
        VariantStore.saveGlossary(context, old);
        try (ActivityScenario<ProcessingActivity> screen = ActivityScenario.launch(ProcessingActivity.class)) {
            if (!PostProcessingSettings.isEnabled(context)) {
                onView(withId(R.id.row_text_settings_toggle)).perform(scrollTo(), click());
            }
            onView(withId(R.id.btn_glossary)).perform(scrollTo(), click());
            onView(withId(R.id.glossary_query)).perform(replaceText("vOx"), closeSoftKeyboard());
            onView(withText("VoxFlow")).perform(click());
            onView(withId(R.id.glossary_term)).perform(replaceText("alpha"), closeSoftKeyboard());
            onView(withId(R.id.btn_save)).perform(click());
            onView(withText(R.string.glossary_duplicate)).check(matches(isDisplayed()));
            assertEquals(old, VariantStore.getGlossary(context));
            onView(withId(R.id.glossary_term)).perform(replaceText("VoxFlow Demo"), closeSoftKeyboard());
            onView(withId(R.id.btn_save)).perform(click());
            onView(withId(R.id.glossary_query)).check(matches(withText("VoxFlow Demo")));
            assertEquals("Zeta\nVoxFlow Demo\n\nAlpha", VariantStore.getGlossary(context));
            assertTrue(VariantStore.glossaryPrefix(context).contains("VoxFlow Demo"));
        }
    }

    @Test public void addsFromSearchAndKeepsAnExplicitlyEmptyDictionaryAfterDeletion() {
        VariantStore.saveGlossary(context, "");
        try (ActivityScenario<GlossaryActivity> screen = ActivityScenario.launch(GlossaryActivity.class)) {
            onView(withText(R.string.glossary_empty)).check(matches(isDisplayed()));
            onView(withId(R.id.glossary_query)).perform(replaceText("DemoTerm"), closeSoftKeyboard());
            screen.recreate();
            onView(withText(R.string.glossary_no_matches)).check(matches(isDisplayed()));
            onView(withId(R.id.glossary_add)).perform(click());
            onView(withId(R.id.glossary_term)).check(matches(withText("DemoTerm")));
            onView(withId(R.id.btn_save)).perform(click());
            onView(withId(R.id.glossary_list)).check(matches(isDisplayed()));
            onView(withId(R.id.glossary_query)).perform(replaceText(""), closeSoftKeyboard());
            onView(withText("DemoTerm")).perform(click());
            onView(withId(R.id.glossary_delete)).perform(click());
            onView(withId(android.R.id.button2)).perform(click());
            assertEquals("DemoTerm", VariantStore.getGlossary(context));
            onView(withId(R.id.glossary_delete)).perform(click());
            onView(withId(android.R.id.button1)).perform(click());
            onView(withText(R.string.glossary_empty)).check(matches(isDisplayed()));
            assertEquals("", VariantStore.glossaryPrefix(context));
        }
    }
}
