package dev.voxflow.app;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.text.Editable;
import android.text.Selection;
import android.text.SpannableStringBuilder;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class TranslationPanelTest {
    @Test public void languagePickerStyleGridAndConsentSheetsKeep232dpHeight() {
        try (ActivityScenario<HomeActivity> scenario = ActivityScenario.launch(HomeActivity.class)) {
            scenario.onActivity(activity -> {
                boolean processing = PostProcessingSettings.isEnabled(activity);
                boolean translation = TranslationSettings.featureEnabled(activity);
                String selected = TranslationSettings.selected(activity);
                String savedUrl = PostProcessingSettings.getEndpoint(activity);
                String savedModel = PostProcessingSettings.getModel(activity);
                try {
                    PostProcessingSettings.setEndpoint(activity, "https://example.invalid/v1");
                    PostProcessingSettings.setModel(activity, "synthetic-model");
                    String recipient = PostProcessingSettings.recipientKey(activity);
                    PostProcessingSettings.recordProcessingConsent(activity, recipient);
                    PostProcessingSettings.recordTranslationConsent(activity, recipient);
                    PostProcessingSettings.setEnabled(activity, true);
                    TranslationSettings.setEnabled(activity, true);
                    for (float scale : new float[]{1f, 1.5f}) {
                        exerciseVoicePanels(activity, scale);
                    }
                } finally {
                    PostProcessingSettings.setEndpoint(activity, savedUrl);
                    PostProcessingSettings.setModel(activity, savedModel);
                    PostProcessingSettings.setEnabled(activity, true);
                    TranslationSettings.setEnabled(activity, translation);
                    if (translation) TranslationSettings.select(activity, selected);
                    PostProcessingSettings.setEnabled(activity, processing);
                }
            });
        }
    }

    private static void exerciseVoicePanels(HomeActivity activity, float fontScale) {
        PostProcessingSettings.setEnabled(activity, true);
        TranslationSettings.select(activity, "");
        Configuration config = new Configuration(activity.getResources().getConfiguration());
        config.fontScale = fontScale;
        Context themed = new ContextThemeWrapper(activity.createConfigurationContext(config), R.style.AppTheme);
        View root = LayoutInflater.from(themed).inflate(R.layout.ime_layout, null);
        activity.setContentView(root);
        View main = root.findViewById(R.id.ime_panel_main);
        View voiceRow = root.findViewById(R.id.ime_voice_row);
        View microphone = root.findViewById(R.id.ime_record_container);
        int[] stops = {0};
        microphone.setOnClickListener(v -> stops[0]++);

        final String[] requestedLang = {null};
        final View[] closedReturnFocus = {null};
        final TranslationPanelController[] languageRef = {null};
        TranslationPanelController language = new TranslationPanelController(root, main, () -> {},
                new TranslationPanelController.Listener() {
                    @Override public void onLanguageChosen(String langCode) {
                        requestedLang[0] = langCode;
                        TranslationSettings.select(activity, langCode);
                        if (languageRef[0] != null) languageRef[0].close();
                    }
                    @Override public void onClosed(View returnFocusTo) {
                        closedReturnFocus[0] = returnFocusTo;
                    }
                });
        languageRef[0] = language;

        View trigger = root.findViewById(R.id.translation_trigger);
        View translationPanel = root.findViewById(R.id.ime_panel_translation);
        View backButton = root.findViewById(R.id.translation_back);
        TextView code = root.findViewById(R.id.translation_code);
        LinearLayout items = root.findViewById(R.id.translation_items);

        int expectedHeight = themed.getResources().getDimensionPixelSize(R.dimen.ime_panel_height);
        int normalHeight = measureAtWidth(root, 320);
        assertEquals(expectedHeight, normalHeight);

        // Trigger stays visible even when translation is off.
        assertEquals(View.VISIBLE, trigger.getVisibility());
        trigger.performClick();
        assertEquals(normalHeight, measureAtWidth(root, 320));
        assertEquals(View.INVISIBLE, main.getVisibility());
        assertEquals(View.VISIBLE, translationPanel.getVisibility());
        assertEquals(3, items.getChildCount());
        assertTrue(items.getChildAt(0).isSelected());

        // Back button closes panel and passes return-focus target.
        backButton.performClick();
        assertEquals(View.GONE, translationPanel.getVisibility());
        assertEquals(View.VISIBLE, main.getVisibility());
        assertSame(trigger, closedReturnFocus[0]);

        // Selecting a language invokes consent-aware listener and updates badge.
        trigger.performClick();
        items.getChildAt(2).performClick(); // ZH
        assertEquals(TranslationSettings.CHINESE, requestedLang[0]);
        language.update(null);
        assertEquals("ZH", code.getText().toString());
        assertEquals(View.GONE, translationPanel.getVisibility());
        assertEquals(View.VISIBLE, main.getVisibility());

        // Capture locks trigger to the frozen language.
        trigger.performClick();
        language.update(TranslationSettings.CHINESE);
        assertEquals(normalHeight, measureAtWidth(root, 320));
        assertEquals(View.GONE, translationPanel.getVisibility());
        assertEquals(View.VISIBLE, main.getVisibility());
        assertFalse(trigger.isEnabled());
        assertFalse(trigger.isClickable());
        microphone.performClick();
        assertEquals(1, stops[0]);
        language.update(null);
        assertTrue(trigger.isEnabled());

        // StylePanelController: 2x2 on phone, 4x1 on wide, preserves user names from VariantStore.
        final int[] edits = {0};
        final View[] styleClosedFocus = {null};
        StylePanelController styles = new StylePanelController(themed, root, main,
                new StylePanelController.Listener() {
                    @Override public void onStyleChosen(int index) {
                        VariantStore.setSelected(themed, index);
                    }
                    @Override public void onEditRequested() { edits[0]++; }
                    @Override public void onClosed(View returnFocusTo) { styleClosedFocus[0] = returnFocusTo; }
                });
        View styleTrigger = root.findViewById(R.id.ime_status_group);
        styles.open(styleTrigger);
        assertEquals(normalHeight, measureAtWidth(root, 320));
        View tile1 = root.findViewById(R.id.ime_variant_1);
        assertNotNull(tile1);
        assertTrue(tile1.getHeight() > 0);
        assertTrue("tile contentDescription includes full variant name",
                tile1.getContentDescription().toString().contains(VariantStore.getName(themed, 0)));
        root.findViewById(R.id.ime_style_edit).performClick();
        assertEquals(1, edits[0]);
        styles.close();
        assertSame(styleTrigger, styleClosedFocus[0]);
        assertEquals(normalHeight, measureAtWidth(root, 320));

        // ImeSheetController: consent sheet shows sanitized host & model, keeps 232dp height.
        final int[] consentConfirmed = {0};
        android.widget.FrameLayout sheetContainer = root.findViewById(R.id.ime_dynamic_sheet);
        ImeSheetController sheets = new ImeSheetController(themed, sheetContainer, main, new ImeSheetController.Host() {
            @Override public void onSheetClosed(View returnFocusTarget) {}
            @Override public void onSelectLocalOnly() {}
            @Override public void onRequestServerProcessing() {}
            @Override public void onOpenStylesFromSettings() {}
            @Override public void onOpenTranslationFromSettings() {}
            @Override public void onOpenNetFromSettings() {}
            @Override public void onOpenAppHome() {}
            @Override public void onOpenModels() {}
            @Override public void onRequestMicPermission() {}
            @Override public void onOpenServerConfig() {}
            @Override public void onConsentConfirmed(ImeSheetController.ConsentMode mode,
                                                     String expectedRecipient, int styleIndex, String lang) {
                consentConfirmed[0]++;
            }
            @Override public void onSwitchToLetters() {}
            @Override public void onStartNewRecording() {}
            @Override public void onKeepExistingText() {}
            @Override public void onRetryCurrentFailure() {}
            @Override public void onCancelDeferredCommit() {}
        });
        sheets.showConsentSheet(styleTrigger, ImeSheetController.ConsentMode.PROCESSING_AND_TRANSLATION,
                0, TranslationSettings.ENGLISH);
        assertEquals(normalHeight, measureAtWidth(root, 320));
        assertTrue(sheets.isOpen());
        assertTrue("consent sheet shows sanitized host", containsText(sheetContainer, "example.invalid"));
        assertTrue("consent sheet shows model", containsText(sheetContainer, "synthetic-model"));
        sheets.close();
        assertFalse(sheets.isOpen());

        // Emoji opens inside the middle slot, keeping pure icon spacebar and 244dp height.
        voiceRow.setVisibility(View.GONE);
        LinearLayout palette = root.findViewById(R.id.ime_emoji_row);
        EmojiPalette.populate(palette, emoji -> {});
        palette.setVisibility(View.VISIBLE);
        assertEquals(normalHeight, measureAtWidth(root, 320));
        assertEquals(View.VISIBLE, root.findViewById(R.id.ime_status_row).getVisibility());
        assertFalse("voice spacebar must not be a TextView label",
                root.findViewById(R.id.ime_space) instanceof TextView);
        assertEquals(1 + EmojiPalette.ROWS_PER_PAGE, palette.getChildCount());
        Rect bounds = new Rect();
        LinearLayout tabBar = (LinearLayout) palette.getChildAt(0);
        assertEquals(5, tabBar.getChildCount());
        for (int j = 0; j < tabBar.getChildCount(); j++) {
            View tab = tabBar.getChildAt(j);
            assertTrue(tab.getLocalVisibleRect(bounds));
            assertEquals(new Rect(0, 0, tab.getWidth(), tab.getHeight()), bounds);
        }
        for (int i = 1; i < palette.getChildCount(); i++) {
            LinearLayout row = (LinearLayout) palette.getChildAt(i);
            assertEquals(EmojiPalette.COLS, row.getChildCount());
            for (int j = 0; j < row.getChildCount(); j++) {
                View key = row.getChildAt(j);
                assertTrue(key.getLocalVisibleRect(bounds));
                assertEquals(new Rect(0, 0, key.getWidth(), key.getHeight()), bounds);
            }
        }
    }

    @Test public void keyboardWaveGrowsWithLevelAndRecordPadUsesOutlineIcons() {
        try (ActivityScenario<HomeActivity> scenario = ActivityScenario.launch(HomeActivity.class)) {
            scenario.onActivity(activity -> {
                WaveformView wave = new WaveformView(activity);
                float density = activity.getResources().getDisplayMetrics().density;
                wave.useKeyboardBars();
                wave.layout(0, 0, Math.round(220 * density), Math.round(64 * density));
                Bitmap bitmap = Bitmap.createBitmap(wave.getWidth(), wave.getHeight(), Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bitmap);
                int centerX = wave.getWidth() / 2;
                int centerY = wave.getHeight() / 2;
                int peakY = centerY - Math.round(20 * density);

                wave.setWaveState(WaveformView.WaveState.IDLE);
                wave.draw(canvas);
                assertTrue("IDLE center bar must draw",
                        hasOpaquePixelNear(bitmap, centerX, centerY, Math.round(4 * density)));
                assertFalse("IDLE must not draw tall peaks",
                        hasOpaquePixelNear(bitmap, centerX, peakY, Math.round(4 * density)));

                wave.setWaveState(WaveformView.WaveState.RECORDING);
                for (int i = 0; i < 64; i++) wave.setLevel(1f);
                bitmap.eraseColor(Color.TRANSPARENT);
                wave.draw(canvas);
                assertTrue("RECORDING must lift center bars past peakY",
                        hasOpaquePixelNear(bitmap, centerX, peakY, Math.round(4 * density)));

                for (WaveformView.WaveState state : WaveformView.WaveState.values()) {
                    wave.setWaveState(state);
                    bitmap.eraseColor(Color.TRANSPARENT);
                    wave.draw(canvas);
                    assertTrue(state.name() + " must render center bar",
                            hasOpaquePixelNear(bitmap, centerX, centerY, Math.round(4 * density)));
                }

                // RecordPadView uses new outline icons (vf_record, vf_stop, vf_bars, vf_spark, vf_translate).
                RecordPadView pad = new RecordPadView(activity);
                ImageView iconView = new ImageView(activity);
                pad.addView(iconView);
                int padW = Math.round(88 * density);
                int padH = Math.round(104 * density);
                pad.layout(0, 0, padW, padH);
                Bitmap padBitmap = Bitmap.createBitmap(padW, padH, Bitmap.Config.ARGB_8888);
                Canvas padCanvas = new Canvas(padBitmap);

                pad.setPadState(WaveformView.WaveState.IDLE, true, iconView);
                assertEquals(R.drawable.vf_record, pad.getCurrentIconRes());
                assertFalse(pad.isShowingProgressArc());
                pad.draw(padCanvas);
                assertTrue("IDLE pad must be solid-filled", Color.alpha(padBitmap.getPixel(padW / 2, padH / 2)) > 240);

                pad.setPadState(WaveformView.WaveState.RECORDING, true, iconView);
                assertEquals(R.drawable.vf_stop, pad.getCurrentIconRes());
                assertFalse(pad.isShowingProgressArc());

                pad.setPadState(WaveformView.WaveState.TRANSCRIBING, true, iconView);
                assertEquals(R.drawable.vf_bars, pad.getCurrentIconRes());
                assertTrue(pad.isShowingProgressArc());

                pad.setTranslating(false);
                pad.setPadState(WaveformView.WaveState.POST_PROCESSING, true, iconView);
                assertEquals(R.drawable.vf_spark, pad.getCurrentIconRes());
                assertTrue(pad.isShowingProgressArc());

                pad.setTranslating(true);
                pad.setPadState(WaveformView.WaveState.POST_PROCESSING, true, iconView);
                assertEquals(R.drawable.vf_translate, pad.getCurrentIconRes());
                assertTrue(pad.isShowingProgressArc());
            });
        }
    }

    @Test public void dictationRangeGuardReplacesMiddleAndHandlesLengthChangeWithoutPreDeleting() {
        Context app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        Editable editable = new SpannableStringBuilder("Начало  конец");
        Selection.setSelection(editable, "Начало ".length());
        TestEditorConnection ic = new TestEditorConnection(app, editable);

        // Insert raw fragment in the middle of existing text.
        assertTrue(ic.commitText("сырой текст", 1));
        assertEquals("Начало сырой текст конец", editable.toString());
        DictationRangeGuard guard = DictationRangeGuard.captureAfterCommit(7, ic, "сырой текст", false);
        assertNotNull(guard);
        assertTrue(guard.verify(ic));

        // Step 1: styling changes length (longer) and preserves both left and right text.
        DictationRangeGuard styledGuard = guard.replaceSafely(ic, "Оформленная длинная фраза.", false);
        assertNotNull(styledGuard);
        assertEquals("Начало Оформленная длинная фраза. конец", editable.toString());

        // Step 2: translation retry replaces the NEW styled length cleanly (shorter).
        DictationRangeGuard translatedGuard = styledGuard.replaceSafely(ic, "Styled.", false);
        assertNotNull(translatedGuard);
        assertEquals("Начало Styled. конец", editable.toString());

        // Editor rejecting commitText leaves old text intact (never pre-deleted!).
        ic.rejectCommit = true;
        assertNull(translatedGuard.replaceSafely(ic, "Should not erase", false));
        assertEquals("Начало Styled. конец", editable.toString());
        ic.rejectCommit = false;

        // Cursor moved manually (even without onUpdateSelection) blocks replacement.
        Selection.setSelection(editable, 2);
        assertFalse(translatedGuard.verify(ic));
        assertNull(translatedGuard.replaceSafely(ic, "Overwrite attempt", false));
        assertEquals("Начало Styled. конец", editable.toString());
    }

    private static final class TestEditorConnection extends BaseInputConnection {
        private final Editable editable;
        boolean rejectCommit;

        TestEditorConnection(Context ctx, Editable editable) {
            super(new View(ctx), true);
            this.editable = editable;
        }

        @Override public Editable getEditable() { return editable; }

        @Override public boolean commitText(CharSequence text, int newCursorPosition) {
            if (rejectCommit) return false;
            return super.commitText(text, newCursorPosition);
        }

        @Override public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
            ExtractedText et = new ExtractedText();
            et.text = editable.toString();
            et.startOffset = 0;
            et.selectionStart = Selection.getSelectionStart(editable);
            et.selectionEnd = Selection.getSelectionEnd(editable);
            return et;
        }
    }

    private static boolean containsText(View view, String needle) {
        if (view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof TextView) {
            CharSequence t = ((TextView) view).getText();
            if (t != null && t.toString().contains(needle)) return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsText(g.getChildAt(i), needle)) return true;
            }
        }
        return false;
    }

    private static boolean hasOpaquePixelNear(Bitmap bitmap, int cx, int y, int radius) {
        int left = Math.max(0, cx - radius);
        int right = Math.min(bitmap.getWidth() - 1, cx + radius);
        for (int x = left; x <= right; x++) {
            if (Color.alpha(bitmap.getPixel(x, y)) > 20) return true;
        }
        return false;
    }

    private static int measureAtWidth(View root, int widthDp) {
        int width = Math.round(widthDp * root.getResources().getDisplayMetrics().density);
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        root.layout(0, 0, width, root.getMeasuredHeight());
        return root.getHeight();
    }
}
