package dev.voxflow.app;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.isEnabled;
import static androidx.test.espresso.matcher.ViewMatchers.withContentDescription;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import androidx.appcompat.app.AppCompatDelegate;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.HashMap;
import java.util.Map;

/**
 * Instrumentation tests covering Wave 1 and Wave 2 settings flows added in v0.20.0.
 */
@RunWith(AndroidJUnit4.class)
public class Wave1And2SettingsTest {

    private final Context context = ApplicationProvider.getApplicationContext();
    private Map<String, ?> backupVariants;
    private Map<String, ?> backupPostProcessing;
    private int backupThemeMode;
    private boolean backupHaptics;

    @Before
    public void savePreferences() {
        backupVariants = new HashMap<>(context.getSharedPreferences("processing_variants", 0).getAll());
        backupPostProcessing = new HashMap<>(context.getSharedPreferences("post_processing", 0).getAll());
        backupThemeMode = ThemePrefs.getMode(context);
        Haptics.refresh(context);
        backupHaptics = Haptics.isEnabled(context);
    }

    @After
    public void restorePreferences() {
        restoreMap(context.getSharedPreferences("processing_variants", 0), backupVariants);
        VariantStore.syncNativeGlossary(context);
        restoreMap(context.getSharedPreferences("post_processing", 0), backupPostProcessing);
        Haptics.setEnabled(context, backupHaptics);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> ThemePrefs.setMode(context, backupThemeMode));
    }

    private static void restoreMap(SharedPreferences prefs, Map<String, ?> snapshot) {
        SharedPreferences.Editor editor = prefs.edit().clear();
        for (Map.Entry<String, ?> e : snapshot.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Boolean) editor.putBoolean(e.getKey(), (Boolean) v);
            else if (v instanceof Integer) editor.putInt(e.getKey(), (Integer) v);
            else if (v instanceof Long) editor.putLong(e.getKey(), (Long) v);
            else if (v instanceof Float) editor.putFloat(e.getKey(), (Float) v);
            else if (v instanceof String) editor.putString(e.getKey(), (String) v);
        }
        editor.commit();
    }

    @Test
    public void homeInlineThemeSegmentsPersistMode() {
        Intent intent = new Intent(context, HomeActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity home = InstrumentationRegistry.getInstrumentation().startActivitySync(intent);
        try {
            onView(withId(R.id.nav_tab_settings)).perform(click());
            onView(withId(R.id.seg_theme_dark)).perform(scrollTo(), click());
            assertEquals(AppCompatDelegate.MODE_NIGHT_YES, ThemePrefs.getMode(context));

            onView(withId(R.id.seg_theme_light)).perform(scrollTo(), click());
            assertEquals(AppCompatDelegate.MODE_NIGHT_NO, ThemePrefs.getMode(context));

            onView(withId(R.id.seg_theme_system)).perform(scrollTo(), click());
            assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, ThemePrefs.getMode(context));
        } finally {
            if (home != null) home.finish();
        }
    }

    @Test
    public void recordingSettingsHapticsTogglePersists() {
        Haptics.setEnabled(context, true);
        try (ActivityScenario<RecordingSettingsActivity> ignored =
                     ActivityScenario.launch(RecordingSettingsActivity.class)) {
            onView(withId(R.id.row_haptics)).perform(scrollTo(), click());
            assertFalse(Haptics.isEnabled(context));

            onView(withId(R.id.row_haptics)).perform(scrollTo(), click());
            assertTrue(Haptics.isEnabled(context));
        }
    }

    @Test
    public void glossaryBulkPacksAndPasteDeduplicateAndMerge() {
        VariantStore.saveGlossary(context, "VoxFlow");
        try (ActivityScenario<GlossaryActivity> ignored = ActivityScenario.launch(GlossaryActivity.class)) {
            // 1. Add an offline starter pack
            onView(withId(R.id.btn_glossary_bulk)).perform(click());
            String packTitle = context.getString(GlossaryPacks.PACKS[0].titleRes);
            onView(withText(containsString(packTitle))).perform(click());
            onView(withId(R.id.btn_add_packs)).perform(click());

            String afterPack = VariantStore.getGlossary(context);
            assertTrue(afterPack.contains("VoxFlow"));
            assertTrue(afterPack.contains(GlossaryPacks.PACKS[0].terms[0]));

            // 2. Paste list with duplicates and bullets
            onView(withId(R.id.btn_glossary_bulk)).perform(click());
            onView(withId(R.id.tab_paste)).perform(click());
            onView(withId(R.id.input_paste_terms)).perform(
                    replaceText("- voxflow\n• SyntheticTermAlpha, SyntheticTermBeta; synthetictermalpha"),
                    closeSoftKeyboard());
            onView(withId(R.id.btn_add_pasted)).perform(click());

            String merged = VariantStore.getGlossary(context);
            assertTrue(merged.contains("SyntheticTermAlpha"));
            assertTrue(merged.contains("SyntheticTermBeta"));

            java.io.File nativeFile = new java.io.File(
                    context.getFilesDir(), VariantStore.NATIVE_GLOSSARY_FILE);
            assertTrue(nativeFile.isFile());
            try {
                String disk = new String(java.nio.file.Files.readAllBytes(nativeFile.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(disk.contains("SyntheticTermAlpha"));
                assertTrue(disk.contains(GlossaryPacks.PACKS[0].terms[0]));
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }

            VariantStore.saveGlossary(context, "");
            assertFalse(nativeFile.exists());
        }
    }

    @Test
    public void commonRulesBuilderSyncsWithRawTextAndPersists() {
        context.getSharedPreferences("processing_variants", 0).edit().remove("common_rules").commit();
        try (ActivityScenario<CommonRulesActivity> ignored = ActivityScenario.launch(CommonRulesActivity.class)) {
            // Factory defaults open in Builder mode
            onView(withId(R.id.rules_builder_pane)).check(matches(isDisplayed()));
            onView(withId(R.id.row_opt_no_period)).perform(scrollTo(), click());
            onView(withId(R.id.row_opt_emoji)).perform(scrollTo(), click());
            onView(withId(R.id.btn_save)).check(matches(isEnabled()));

            // Switch to Raw tab (fixed header above ScrollView) and verify generated text has no em-dash
            onView(withId(R.id.tab_rules_raw)).perform(click());
            onView(withId(R.id.rules_raw_pane)).check(matches(isDisplayed()));
            onView(withId(R.id.btn_save)).perform(click());

            String saved = VariantStore.commonRules(context);
            assertFalse(saved.contains("\u2014"));
            assertFalse(saved.equals(context.getString(R.string.variant_rules)));
        }
    }

    @Test
    public void variantsRadioSelectsAndStyleTemplateShowsCustomBadge() {
        context.getSharedPreferences("processing_variants", 0).edit().clear().commit();
        VariantStore.setSelected(context, 0);
        try (ActivityScenario<VariantsActivity> ignored = ActivityScenario.launch(VariantsActivity.class)) {
            // Radio button on style 2 selects style 2 without leaving VariantsActivity
            String secondName = VariantStore.getName(context, 1);
            onView(withContentDescription(secondName)).perform(click());
            assertEquals(1, VariantStore.getSelected(context));
            onView(withId(R.id.variants_list)).check(matches(isDisplayed()));

            // Tapping the row text opens VariantEditActivity -> apply first offline template -> Save
            onView(withText(secondName)).perform(click());
            onView(withId(R.id.btn_style_templates)).perform(scrollTo(), click());
            StyleTemplates.Template tpl = StyleTemplates.ALL[0];
            onView(withText(tpl.nameRes)).perform(click());
            onView(withId(R.id.input_name)).check(matches(withText(tpl.nameRes)));
            onView(withId(R.id.btn_save)).perform(click());

            // Back on VariantsActivity: custom badge is visible on the edited row only
            assertTrue(VariantStore.isStyleCustomized(context, 1));
            assertEquals(context.getString(tpl.nameRes), VariantStore.getName(context, 1));
            onView(allOf(withText(R.string.variants_custom_badge), isDisplayed()))
                    .check(matches(isDisplayed()));
        }
    }

    @Test
    public void connectionAllowsProviderAndManualModelSelectionWhenProcessingDisabled() {
        PostProcessingSettings.setEnabled(context, false);
        PostProcessingSettings.setEndpoint(context, "https://api.example.org/v1");
        PostProcessingSettings.setModel(context, "initial-model");

        try (ActivityScenario<ConnectionActivity> ignored = ActivityScenario.launch(ConnectionActivity.class)) {
            // Connection test button must remain enabled even when background processing is OFF
            onView(withId(R.id.btn_test)).perform(scrollTo()).check(matches(isEnabled()));

            // Pick a preset provider via ProviderPickerSheet ("OpenRouter")
            String[] providers = context.getResources().getStringArray(R.array.processing_providers);
            onView(withId(R.id.row_provider)).perform(scrollTo(), click());
            onView(withText(providers[2])).perform(click());
            assertTrue(PostProcessingSettings.getEndpoint(context).contains("openrouter.ai"));

            // Enter a custom model ID manually via ModelPickerSheet
            onView(withId(R.id.row_model)).perform(scrollTo(), click());
            onView(withId(R.id.input_model_search)).perform(
                    replaceText("custom-llm-v2"), closeSoftKeyboard());
            onView(withId(R.id.btn_use_model_id)).perform(click());
            onView(withId(R.id.text_model_value)).check(matches(withText("custom-llm-v2")));
            assertEquals("custom-llm-v2", PostProcessingSettings.getModel(context));
        }
    }
}
