package dev.voxflow.app;

import android.content.Context;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.*;

public class TranslationSettingsTest {
    @Test public void requiresProcessingAndStartsWithOriginalTextAfterReenabling() {
        Context app = ApplicationProvider.getApplicationContext();
        boolean processingBefore = PostProcessingSettings.isEnabled(app);
        boolean translationBefore = TranslationSettings.featureEnabled(app);
        String languageBefore = TranslationSettings.selected(app);
        try {
            PostProcessingSettings.setEnabled(app, false);
            TranslationSettings.setEnabled(app, false);
            try (ActivityScenario<ProcessingActivity> screen = ActivityScenario.launch(ProcessingActivity.class)) {
                onView(withId(R.id.switch_translation)).check(matches(not(isEnabled())));
                onView(withId(R.id.switch_processing)).perform(scrollTo(), click());
                onView(withId(R.id.switch_translation)).check(matches(not(isChecked())))
                        .perform(scrollTo(), click());
                assertTrue(TranslationSettings.available(app));
                assertEquals("", TranslationSettings.selected(app));
                TranslationSettings.select(app, "zh");
                screen.recreate();
                onView(withId(R.id.switch_translation)).check(matches(isChecked()));
                assertEquals("zh", TranslationSettings.selected(app));
                long epoch = TranslationSettings.epoch(app);
                onView(withId(R.id.switch_translation)).perform(scrollTo(), click());
                assertFalse(TranslationSettings.available(app));
                TranslationSettings.select(app, "en");
                assertTrue(TranslationSettings.epoch(app) > epoch);
                onView(withId(R.id.switch_translation)).perform(click());
                assertEquals("", TranslationSettings.selected(app));
            }
        } finally {
            PostProcessingSettings.setEnabled(app, true);
            TranslationSettings.setEnabled(app, translationBefore);
            if (translationBefore) TranslationSettings.select(app, languageBefore);
            PostProcessingSettings.setEnabled(app, processingBefore);
        }
    }
}
