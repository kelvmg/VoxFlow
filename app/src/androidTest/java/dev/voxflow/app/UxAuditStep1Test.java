package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;
import androidx.core.widget.NestedScrollView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.google.android.material.bottomsheet.BottomSheetDialog;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.List;

/**
 * Regression tests for UX/UI audit Step 1 fixes:
 * A-01, A-02, A-02b, A-04, A-08, A-15b, B-01, B-03, B-06, B-09, B-10.
 */
@RunWith(AndroidJUnit4.class)
public class UxAuditStep1Test {

    private Context context;

    @Before
    public void setUp() {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @Test
    public void homeSearchBackCallbackTracksSearchStateAndReEnables() {
        JournalStore store = JournalStore.get(context);
        long id = store.insertRecording(
                "Очень длинное название синтетической записи для проверки многоточия и поиска",
                "Текст записи", "", 0L, 10_000L, "GigaAM v4", "", "");
        try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS))) {
            final HomeActivity[] holder = new HomeActivity[1];
            sc.onActivity(act -> holder[0] = act);
            holder[0].awaitPendingTabLoadForTest();
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                // Predictive Back stays unblocked when search is closed.
                assertFalse("Back callback must be disabled when search is closed",
                        act.getOnBackPressedDispatcher().hasEnabledCallbacks());

                // A-15b: long recording title uses ellipsize=END.
                ViewGroup list = act.findViewById(R.id.list_recordings_container);
                TextView titleView = findTextViewContaining(list, "Очень длинное название");
                assertNotNull("Recording title view should be rendered", titleView);
                assertEquals(2, titleView.getMaxLines());
                assertEquals(TextUtils.TruncateAt.END, titleView.getEllipsize());

                // Open search -> Back callback becomes enabled.
                View searchBtn = act.findViewById(R.id.btn_root_search);
                assertNotNull(searchBtn);
                searchBtn.performClick();
                assertTrue("Back callback must be enabled while search is open",
                        act.getOnBackPressedDispatcher().hasEnabledCallbacks());

                // Press Back -> closes search and disables callback.
                act.getOnBackPressedDispatcher().onBackPressed();
                assertEquals(View.GONE, act.findViewById(R.id.root_header_search).getVisibility());
                assertFalse("Back callback must disable after search closes",
                        act.getOnBackPressedDispatcher().hasEnabledCallbacks());

                // Re-open search -> callback MUST re-enable (fixes A-01 regression).
                searchBtn.performClick();
                assertEquals(View.VISIBLE, act.findViewById(R.id.root_header_search).getVisibility());
                assertTrue("Back callback must re-enable on subsequent search open",
                        act.getOnBackPressedDispatcher().hasEnabledCallbacks());
            });
        } finally {
            if (id > 0) store.deleteEntry(id);
        }
    }

    @Test
    public void markdownToolbarPinsAaWithoutClippingAndHasTalkBackLabels() throws Exception {
        JournalStore store = JournalStore.get(context);
        long id = store.insertRecording(
                "Запись с резюме",
                "[00:04] **Анна:** Тест панели форматирования.",
                "", 0L, 15_000L, "GigaAM v4", "", "");
        store.updateSummaryWithTasks(id, "## Итоги\n- Пункт 1", "Итоги", "[]");
        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(
                new Intent(context, RecordingDetailActivity.class)
                        .putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, id))) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                View tabSummary = act.findViewById(R.id.tab_recording_summary);
                if (tabSummary != null) tabSummary.performClick();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                View editToggle = act.findViewById(R.id.btn_summary_mode_toggle);
                if (editToggle != null) editToggle.performClick();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            Thread.sleep(200);
            sc.onActivity(act -> {
                View toolbar = act.findViewById(R.id.summary_md_toolbar);
                assertNotNull(toolbar);
                assertEquals(View.VISIBLE, toolbar.getVisibility());

                View aaBtn = toolbar.findViewById(R.id.btn_md_formats_aa);
                assertNotNull(aaBtn);
                assertTrue("Aa button must fit inside toolbar without clipping: right="
                                + aaBtn.getRight() + " toolbarW=" + toolbar.getWidth(),
                        aaBtn.getRight() <= toolbar.getWidth());

                float density = act.getResources().getDisplayMetrics().density;
                int minPx = Math.round(47.5f * density);
                assertTrue("Aa height >= 48dp", aaBtn.getHeight() >= minPx);
                assertTrue("Aa width >= 48dp", aaBtn.getWidth() >= minPx);

                int[] ids = {R.id.btn_md_bold, R.id.btn_md_italic, R.id.btn_md_check,
                        R.id.btn_md_bullet, R.id.btn_md_formats_aa};
                for (int btnId : ids) {
                    View b = toolbar.findViewById(btnId);
                    assertNotNull(b);
                    CharSequence cd = b.getContentDescription();
                    assertTrue("Button must have non-empty contentDescription",
                            cd != null && cd.length() > 0);
                }
            });
        } finally {
            if (id > 0) store.deleteEntry(id);
        }
    }

    @Test
    public void contrastTokensMeetWcagAaInBothThemes() {
        verifyThemeContrasts(Configuration.UI_MODE_NIGHT_NO);
        verifyThemeContrasts(Configuration.UI_MODE_NIGHT_YES);
    }

    private void verifyThemeContrasts(int nightMask) {
        Configuration cfg = new Configuration(context.getResources().getConfiguration());
        cfg.uiMode = (cfg.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | nightMask;
        Context themed = context.createConfigurationContext(cfg);
        String tag = (nightMask == Configuration.UI_MODE_NIGHT_YES) ? "DARK" : "LIGHT";

        assertContrastAtLeast(tag + " error banner", themed,
                R.color.md_on_error_container, R.color.md_error_container, 4.5);
        assertContrastAtLeast(tag + " warn banner", themed,
                R.color.ime_recovery_ink, R.color.ime_recovery_fill, 4.5);
        assertContrastAtLeast(tag + " rec CTA", themed,
                R.color.rec_cta_fg, R.color.rec_cta_bg, 4.5);
        assertContrastAtLeast(tag + " rec pause CTA", themed,
                R.color.rec_pause_cta_fg, R.color.rec_pause_cta_bg, 4.5);
        assertContrastAtLeast(tag + " AI CTA", themed,
                R.color.ai_cta_fg, R.color.ai_cta_bg, 4.5);
        assertContrastAtLeast(tag + " pad loading arc start", themed,
                R.color.pad_loading_arc, R.color.pad_loading_start, 3.0);
        assertContrastAtLeast(tag + " pad loading arc end", themed,
                R.color.pad_loading_arc, R.color.pad_loading_end, 3.0);
        assertContrastAtLeast(tag + " speaker_color_2 on active turn", themed,
                R.color.speaker_color_2, R.color.turn_active_bg, 3.0);
    }

    private static void assertContrastAtLeast(String label, Context ctx,
                                              int fgRes, int bgRes, double minRatio) {
        int fg = ctx.getColor(fgRes);
        int bg = ctx.getColor(bgRes);
        double ratio = ColorUtils.calculateContrast(fg, bg);
        assertTrue(label + " contrast " + ratio + " < " + minRatio, ratio >= minRatio);
    }

    @Test
    public void imeTopBarKeepsToolsAndSettingsInside360dpWithLongError() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            ContextThemeWrapper themed = new ContextThemeWrapper(context, R.style.AppTheme);
            View imeRoot = LayoutInflater.from(themed).inflate(R.layout.ime_layout, null, false);
            float d = themed.getResources().getDisplayMetrics().density;
            int w360 = Math.round(360 * d);
            int hSpec = View.MeasureSpec.makeMeasureSpec(Math.round(300 * d), View.MeasureSpec.AT_MOST);

            View stateGroup = imeRoot.findViewById(R.id.ime_state_group);
            TextView statusText = imeRoot.findViewById(R.id.ime_status_text);
            stateGroup.setVisibility(View.VISIBLE);
            statusText.setText("Нет подключения к серверу обработки текста: проверьте адрес");

            imeRoot.measure(View.MeasureSpec.makeMeasureSpec(w360, View.MeasureSpec.EXACTLY), hSpec);
            imeRoot.layout(0, 0, imeRoot.getMeasuredWidth(), imeRoot.getMeasuredHeight());

            View tools = imeRoot.findViewById(R.id.ime_tools);
            View settings = imeRoot.findViewById(R.id.ime_settings);
            assertTrue("ime_tools must remain inside 360dp: right=" + tools.getRight() + " max=" + w360,
                    tools.getRight() <= w360);
            assertTrue("ime_settings must remain inside 360dp: right=" + settings.getRight() + " max=" + w360,
                    settings.getRight() <= w360);
            assertTrue("ime_settings must keep non-zero width", settings.getWidth() >= Math.round(38 * d));
        });
    }

    @Test
    public void quickStartSheetIsWrappedInNestedScrollView() {
        try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS))) {
            final HomeActivity[] holder = new HomeActivity[1];
            sc.onActivity(act -> holder[0] = act);
            holder[0].awaitPendingTabLoadForTest();
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                BottomSheetDialog dlg = QuickStartSheet.show(act, new QuickStartSheet.Callbacks() {
                    @Override public boolean isModelReady() { return false; }
                    @Override public String activeModelName() { return ""; }
                    @Override public boolean isKeyboardEnabled() { return false; }
                    @Override public boolean isKeyboardSelected() { return false; }
                    @Override public boolean hasMicPermission() { return false; }
                    @Override public void requestMicPermission() {}
                });
                try {
                    View decor = dlg.getWindow() == null ? null : dlg.getWindow().getDecorView();
                    assertNotNull("QuickStartSheet must contain NestedScrollView",
                            findFirstNestedScrollView(decor));
                } finally {
                    dlg.dismiss();
                }
            });
        }
    }

    @Test
    public void timelineSeekBarActionCancelRestoresStartPositionWithoutScrubStop() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            ContextThemeWrapper themed = new ContextThemeWrapper(context, R.style.AppTheme);
            TimelineSeekBarView timeline = new TimelineSeekBarView(themed);
            timeline.setDurationMs(100_000L);
            timeline.setProgressMs(25_000L);
            timeline.measure(
                    View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY));
            timeline.layout(0, 0, 1000, 100);

            final boolean[] stopCalled = {false};
            final long[] cancelPos = {-1L};
            timeline.setListener(new TimelineSeekBarView.Listener() {
                @Override public void onScrubStart() {}
                @Override public void onScrubProgress(long positionMs) {}
                @Override public void onScrubStop(long positionMs) { stopCalled[0] = true; }
                @Override public void onScrubCancel(long originalPositionMs) { cancelPos[0] = originalPositionMs; }
            });

            long now = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 250f, 50f, 0);
            MotionEvent move = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_MOVE, 800f, 50f, 0);
            MotionEvent cancel = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_CANCEL, 800f, 50f, 0);
            timeline.onTouchEvent(down);
            timeline.onTouchEvent(move);
            timeline.onTouchEvent(cancel);
            down.recycle();
            move.recycle();
            cancel.recycle();

            assertFalse("ACTION_CANCEL must NOT call onScrubStop", stopCalled[0]);
            assertEquals("ACTION_CANCEL must report original start position", 25_000L, cancelPos[0]);
            assertEquals("ACTION_CANCEL must restore timeline progressMs", 25_000L, timeline.getProgressMs());
        });
    }

    @Test
    public void dialogueCancelClearsTurnTranslatingAndBlocksRetryDuringActiveRecording() {
        try (ActivityScenario<DialogueActivity> sc = ActivityScenario.launch(DialogueActivity.class)) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                DialogueSession session = act.session();
                act.addSyntheticTurnForTest(true, "Привет", "");
                List<DialogueTurn> turns = session.getTurns();
                DialogueTurn turn = turns.get(turns.size() - 1);

                // In-memory gateway so the live Activity test exercises the real DialogueSession seam
                // without reflection or network I/O.
                java.util.concurrent.ScheduledExecutorService wd =
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
                try {
                    AiExecutionGateway.SettingsStore store = new AiExecutionGateway.SettingsStore() {
                        @Override public boolean isConfigured() { return true; }
                        @Override public String getEndpoint() { return "https://example.invalid/v1"; }
                        @Override public String getModel() { return "m"; }
                        @Override public String getDisplayHost() { return "example.invalid"; }
                        @Override public String getRecipientKey() { return "example.invalid|m"; }
                        @Override public String getApiKeyFor(String ep) { return ""; }
                        @Override public int getTimeoutMs() { return 15_000; }
                        @Override public ModelParams getModelParams(String ep, String m) { return new ModelParams(); }
                        @Override public String getDefaultPrompt() { return "${output}"; }
                        @Override public String getPromptForVariantIndex(int idx) { return "${output}"; }
                        @Override public String getGlossaryPrefix() { return ""; }
                        @Override public int getGlossaryCount() { return 0; }
                        @Override public boolean isRevocationUnsettled() { return false; }
                        @Override public long getGlobalRevocationEpoch() { return 1L; }
                        @Override public long getConsentEpoch() { return 1L; }
                        @Override public boolean isKeyboardProcessingEnabled() { return false; }
                        @Override public boolean isTranslationFeatureEnabled() { return false; }
                        @Override public long getTranslationEpoch() { return 1L; }
                        @Override public String getSelectedTranslationLanguage() { return ""; }
                        @Override public boolean hasScopeConsent(AiExecutionGateway.ConsentScope s, String r) { return true; }
                        @Override public boolean recordScopeConsent(AiExecutionGateway.ConsentScope s, String r) { return true; }
                    };
                    AiExecutionGateway gw = new AiExecutionGateway(
                            new AiExecutionGateway.Transport() {
                                @Override public OpenAiCompatibleClient.Result complete(
                                        String ep, String m, String k, String p, int t, ModelParams mp,
                                        boolean r, boolean o, OpenAiCompatibleClient.ConnectionSink sink) {
                                    return OpenAiCompatibleClient.Result.cancelled();
                                }
                                @Override public OpenAiCompatibleClient.Models listModels(
                                        String ep, String k, int t, OpenAiCompatibleClient.ConnectionSink sink) {
                                    return OpenAiCompatibleClient.Models.ok(java.util.Collections.emptyList());
                                }
                                @Override public void abortAsync(java.net.HttpURLConnection c) {}
                            },
                            store,
                            r -> {},
                            wd,
                            Runnable::run,
                            System::currentTimeMillis);
                    AiExecutionGateway.ConsentCheck check = gw.prepareConsent(
                            AiExecutionGateway.ConsentScope.DIALOGUE_LIVE, "${output}", 0, false);
                    PostProcessor.Config cfg = gw.authorizeExisting(check);
                    assertNotNull(cfg);
                    DialogueSession.TranslationListener noop = new DialogueSession.TranslationListener() {
                        @Override public void onStateChanged(boolean rerenderTurns) {}
                        @Override public void onTranslationSuccess(DialogueTurn t, boolean shouldAutoSpeak) {}
                        @Override public void onTranslationFailed(DialogueTurn t, String rawError, int timeoutMs) {}
                        @Override public void onConsentAborted() {}
                    };

                    // B-01: cancelActiveSession must clear turn.translating.
                    assertTrue(session.beginTranslation(turn, gw, cfg, noop));
                    assertTrue(turn.translating);
                    assertTrue(session.isTranslating());
                    act.cancelActiveSession();
                    assertFalse("cancelActiveSession must clear turn.translating", turn.translating);
                    assertFalse(session.isTranslating());

                    // B-03: retry during active recording must not start translation or mutate activeSideA.
                    assertTrue(session.beginRecording(false, false) > 0);
                    assertFalse(session.isActiveSideA());
                    assertFalse("Retry must be blocked while recording",
                            session.beginTranslation(turn, gw, cfg, noop));
                    assertFalse("activeSideA must not be overwritten while recording",
                            session.isActiveSideA());
                    assertFalse("translating must remain false while recording",
                            session.isTranslating());
                    act.cancelActiveSession();
                } finally {
                    wd.shutdownNow();
                }
            });
        }
    }

    private static TextView findTextViewContaining(View v, String needle) {
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.toString().contains(needle)) return (TextView) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                TextView found = findTextViewContaining(vg.getChildAt(i), needle);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static NestedScrollView findFirstNestedScrollView(View v) {
        if (v instanceof NestedScrollView) return (NestedScrollView) v;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                NestedScrollView found = findFirstNestedScrollView(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }
}
