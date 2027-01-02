package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Instrumentation verification for UX/UI Audit Stage 3 fixes:
 * A-10 (two-way onConfigurationChanged in Home/Recorder/Processing + sw600dp 640dp max width),
 * B-07 (Dialogue split mode avoids duplicate original text and exposes error + Retry),
 * B-08 (Dialogue split scroll resets to top when a new turn arrives),
 * A-12 (Connection & VariantEdit forms imeOptions + importantForAutofill=no),
 * A-13 (minimum 12sp typography floor).
 */
@RunWith(AndroidJUnit4.class)
public class UxAuditStep3Test {

    private Context context;

    @Before
    public void setUp() {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @Test
    public void homeRecorderAndProcessingAdaptTwoWayAcrossConfigChanges() {
        // 1) HomeActivity two-way compact <-> normal + wide sw600dp centering
        try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_SETTINGS))) {
            final HomeActivity[] holder = new HomeActivity[1];
            sc.onActivity(a -> holder[0] = a);
            holder[0].awaitPendingTabLoadForTest();
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            sc.onActivity(act -> {
                float d = act.getResources().getDisplayMetrics().density;
                LinearLayout recActions = act.findViewById(R.id.rec_bottom_actions);
                LinearLayout themeRow = act.findViewById(R.id.row_theme);
                View pageSettings = act.findViewById(R.id.tab_page_settings);

                Configuration narrow = new Configuration(act.getResources().getConfiguration());
                narrow.screenWidthDp = 320;
                narrow.fontScale = 1.4f;
                act.applyCompactResponsiveAdjustments(narrow);
                assertEquals(LinearLayout.VERTICAL, recActions.getOrientation());
                assertEquals(LinearLayout.VERTICAL, themeRow.getOrientation());
                assertEquals(Math.round(12 * d), pageSettings.getPaddingLeft());

                Configuration normal = new Configuration(act.getResources().getConfiguration());
                normal.screenWidthDp = 411;
                normal.fontScale = 1.0f;
                act.applyCompactResponsiveAdjustments(normal);
                assertEquals("rec_bottom_actions must restore to HORIZONTAL",
                        LinearLayout.HORIZONTAL, recActions.getOrientation());
                assertEquals("row_theme must restore to HORIZONTAL",
                        LinearLayout.HORIZONTAL, themeRow.getOrientation());
                assertEquals(Math.round(16 * d), pageSettings.getPaddingLeft());

                Configuration wide = new Configuration(act.getResources().getConfiguration());
                wide.screenWidthDp = 840;
                wide.fontScale = 1.0f;
                act.applyCompactResponsiveAdjustments(wide);
                int expectedWidePad = Math.round(((840 - 640) / 2f) * d);
                assertTrue("Wide 840dp settings padding should center 640dp column; was "
                                + pageSettings.getPaddingLeft() + " expected ~" + expectedWidePad,
                        Math.abs(pageSettings.getPaddingLeft() - expectedWidePad) <= 2);
            });
        }

        // 2) RecorderActivity two-way secondary buttons stacking
        try (ActivityScenario<RecorderActivity> sc = ActivityScenario.launch(RecorderActivity.class)) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                LinearLayout row = act.findViewById(R.id.recorder_secondary_buttons);
                assertNotNull(row);

                Configuration narrow = new Configuration(act.getResources().getConfiguration());
                narrow.screenWidthDp = 320;
                narrow.fontScale = 1.4f;
                act.applyResponsiveSecondaryButtons(narrow);
                assertEquals(LinearLayout.VERTICAL, row.getOrientation());

                Configuration normal = new Configuration(act.getResources().getConfiguration());
                normal.screenWidthDp = 411;
                normal.fontScale = 1.0f;
                act.applyResponsiveSecondaryButtons(normal);
                assertEquals("recorder_secondary_buttons must restore to HORIZONTAL",
                        LinearLayout.HORIZONTAL, row.getOrientation());
            });
        }

        // 3) ProcessingActivity two-way mode cards + wide sw600dp padding
        try (ActivityScenario<ProcessingActivity> sc = ActivityScenario.launch(ProcessingActivity.class)) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                float d = act.getResources().getDisplayMetrics().density;
                LinearLayout cards = act.findViewById(R.id.mode_cards_container);
                View scrollChild = LayoutWidthHelper.findFirstScrollContent(act.findViewById(android.R.id.content));
                assertNotNull(cards);
                assertNotNull(scrollChild);

                Configuration narrow = new Configuration(act.getResources().getConfiguration());
                narrow.screenWidthDp = 320;
                narrow.fontScale = 1.3f;
                act.applyResponsiveModeLayout(narrow);
                assertEquals(LinearLayout.VERTICAL, cards.getOrientation());

                Configuration wide = new Configuration(act.getResources().getConfiguration());
                wide.screenWidthDp = 840;
                wide.fontScale = 1.0f;
                act.applyResponsiveModeLayout(wide);
                assertEquals(LinearLayout.HORIZONTAL, cards.getOrientation());
                int expectedWidePad = Math.round(((840 - 640) / 2f) * d);
                assertTrue(Math.abs(scrollChild.getPaddingLeft() - expectedWidePad) <= 2);
            });
        }
    }

    @Test
    public void dialogueSplitModeAvoidsDuplicateOriginalShowsErrorRetryAndResetsScroll() {
        try (ActivityScenario<DialogueActivity> sc = ActivityScenario.launch(DialogueActivity.class)) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                act.findViewById(R.id.btn_face_to_face).performClick();

                // B-07 case 1: untranslated offline turn -> no duplicate text in secondary
                act.addSyntheticUntranslatedTurnForTest(true, "Только распознавание без сети", null);
                TextView primaryB = act.findViewById(R.id.split_text_b_primary);
                TextView secondaryB = act.findViewById(R.id.split_text_b_secondary);
                View retryB = act.findViewById(R.id.split_btn_retry_b);
                assertEquals("Только распознавание без сети", primaryB.getText().toString());
                assertEquals("Secondary must stay GONE when untranslated without error",
                        View.GONE, secondaryB.getVisibility());
                assertEquals(View.GONE, retryB.getVisibility());

                // B-07 case 2: translation error -> original in primary, error in secondary, Retry visible
                StringBuilder longPhrase = new StringBuilder("Длинная фраза с ошибкой. ");
                for (int i = 0; i < 20; i++) {
                    longPhrase.append("Повторяющийся синтетический текст для прокрутки ").append(i).append(". ");
                }
                act.addSyntheticUntranslatedTurnForTest(false, longPhrase.toString().trim(), "Timeout");
                TextView primaryA = act.findViewById(R.id.split_text_a_primary);
                TextView secondaryA = act.findViewById(R.id.split_text_a_secondary);
                View retryA = act.findViewById(R.id.split_btn_retry_a);
                assertTrue(primaryA.getText().toString().startsWith("Длинная фраза с ошибкой."));
                assertEquals(View.VISIBLE, secondaryA.getVisibility());
                assertTrue("Secondary must show translation error",
                        secondaryA.getText().toString().contains("Timeout"));
                assertEquals("Retry button must be visible on split translation error",
                        View.VISIBLE, retryA.getVisibility());

                // B-08: scrolling down then receiving a new turn resets split scroll to y = 0
                ScrollView scrollA = act.findViewById(R.id.split_scroll_a);
                scrollA.scrollTo(0, 120);
                act.addSyntheticTurnForTest(false, "Новая короткая фраза", "New short phrase");
                assertEquals("split_scroll_a must reset to top on new turn", 0, scrollA.getScrollY());
            });
        }
    }

    @Test
    public void connectionAndVariantFormsSetImeOptionsAndDisableAutofillNoise() {
        try (ActivityScenario<ConnectionActivity> sc = ActivityScenario.launch(ConnectionActivity.class)) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                EditText endpoint = act.findViewById(R.id.input_endpoint);
                EditText key = act.findViewById(R.id.input_key);
                EditText maxTokens = act.findViewById(R.id.input_max_tokens);
                assertEquals(EditorInfo.IME_ACTION_NEXT, endpoint.getImeOptions() & EditorInfo.IME_MASK_ACTION);
                assertEquals(EditorInfo.IME_ACTION_DONE, key.getImeOptions() & EditorInfo.IME_MASK_ACTION);
                assertEquals(EditorInfo.IME_ACTION_DONE, maxTokens.getImeOptions() & EditorInfo.IME_MASK_ACTION);
                assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, endpoint.getImportantForAutofill());
                assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, key.getImportantForAutofill());
                assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, maxTokens.getImportantForAutofill());
            });
        }

        try (ActivityScenario<VariantEditActivity> sc = ActivityScenario.launch(
                new Intent(context, VariantEditActivity.class).putExtra(VariantEditActivity.EXTRA_INDEX, 0))) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                EditText name = act.findViewById(R.id.input_name);
                EditText prompt = act.findViewById(R.id.input_prompt);
                assertEquals(EditorInfo.IME_ACTION_NEXT, name.getImeOptions() & EditorInfo.IME_MASK_ACTION);
                assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, name.getImportantForAutofill());
                assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, prompt.getImportantForAutofill());
            });
        }
    }

    @Test
    public void sw600dpResourceDefines640dpMaxContentWidth() {
        Configuration phoneCfg = new Configuration(context.getResources().getConfiguration());
        phoneCfg.smallestScreenWidthDp = 360;
        phoneCfg.screenWidthDp = 360;
        Context phoneCtx = context.createConfigurationContext(phoneCfg);
        assertEquals(0, phoneCtx.getResources().getDimensionPixelSize(R.dimen.content_max_width));

        Configuration tabletCfg = new Configuration(context.getResources().getConfiguration());
        tabletCfg.smallestScreenWidthDp = 600;
        tabletCfg.screenWidthDp = 840;
        Context tabletCtx = context.createConfigurationContext(tabletCfg);
        float d = tabletCtx.getResources().getDisplayMetrics().density;
        assertEquals(Math.round(640 * d),
                tabletCtx.getResources().getDimensionPixelSize(R.dimen.content_max_width));
    }

    @Test
    public void dockTypographyMeets12spMinimumFloor() {
        JournalStore store = JournalStore.get(context);
        long id = store.insertRecording(
                "Проверка типографики 12sp",
                "[00:00] **Анна:** Тестовая реплика.",
                null, 0L, 30_000L, "GigaAM v4", "[]");
        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(
                new Intent(context, RecordingDetailActivity.class)
                        .putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, id))) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                float scaledDensity = act.getResources().getDisplayMetrics().scaledDensity;
                TextView dockLabel = act.findViewById(R.id.txt_dock_speaker_label);
                TextView playerTime = act.findViewById(R.id.txt_player_time);
                assertTrue("txt_dock_speaker_label must be >= 12sp",
                        dockLabel.getTextSize() / scaledDensity >= 11.9f);
                assertTrue("txt_player_time must be >= 12sp",
                        playerTime.getTextSize() / scaledDensity >= 11.9f);
            });
        } finally {
            if (id > 0) store.deleteEntry(id);
        }
    }
}
