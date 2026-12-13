package dev.voxflow.app;

import android.content.Context;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TranslationSettingsTest {
    @Test
    public void singleModeSelectorRequiresLanguageAndConsentBeforeEnablingTranslation() {
        Context app = ApplicationProvider.getApplicationContext();
        String prevEndpoint = PostProcessingSettings.getEndpoint(app);
        String prevModel = PostProcessingSettings.getModel(app);
        try {
            PostProcessingSettings.setEndpoint(app, "https://example.invalid/v1");
            PostProcessingSettings.setModel(app, "synthetic-model");
            PostProcessingSettings.revokeConsentsAndDisable(app);

            try (ActivityScenario<ProcessingActivity> screen = ActivityScenario.launch(ProcessingActivity.class)) {
                // Local mode collapses text settings behind toggle row.
                onView(withId(R.id.row_text_settings_toggle)).check(matches(isDisplayed()));
                onView(withId(R.id.group_text_settings)).check(matches(not(isDisplayed())));

                // Tapping Translate asks language first, then consent; cancelling keeps local mode.
                onView(withId(R.id.mode_card_translate)).perform(click());
                onView(withText(R.string.processing_choose_language_title)).check(matches(isDisplayed()));
                onView(withText(containsString("(ZH)"))).perform(click());
                onView(withText(R.string.processing_consent_translate_title)).check(matches(isDisplayed()));
                onView(withText(R.string.variant_cancel)).perform(click());
                assertFalse(PostProcessingSettings.isEnabled(app));
                assertFalse(TranslationSettings.available(app));

                // Confirming consent activates Translate in ZH and shows meaningful ZH example.
                onView(withId(R.id.mode_card_translate)).perform(click());
                onView(withText(containsString("(ZH)"))).perform(click());
                onView(withText(R.string.ime_consent_enable)).perform(click());
                assertTrue(PostProcessingSettings.isEnabled(app));
                assertTrue(TranslationSettings.available(app));
                assertEquals(TranslationSettings.CHINESE, TranslationSettings.selected(app));
                onView(withId(R.id.txt_sample_preview))
                        .check(matches(withText(R.string.processing_sample_translated_zh)));
                onView(withId(R.id.group_text_settings)).check(matches(isDisplayed()));

                // Switching to EN updates preview to English.
                onView(withId(R.id.seg_lang_en)).perform(click());
                assertEquals(TranslationSettings.ENGLISH, TranslationSettings.selected(app));
                onView(withId(R.id.txt_sample_preview))
                        .check(matches(withText(R.string.processing_sample_translated_en)));

                // Switching back to As is disables processing and translation and bumps epoch.
                long trEpoch = TranslationSettings.epoch(app);
                onView(withId(R.id.mode_card_raw)).perform(scrollTo(), click());
                assertFalse(PostProcessingSettings.isEnabled(app));
                assertFalse(TranslationSettings.available(app));
                assertTrue(TranslationSettings.epoch(app) > trEpoch);
            }
        } finally {
            PostProcessingSettings.revokeConsentsAndDisable(app);
            PostProcessingSettings.setEndpoint(app, prevEndpoint);
            PostProcessingSettings.setModel(app, prevModel);
        }
    }
}
