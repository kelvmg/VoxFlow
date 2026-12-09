package dev.voxflow.app;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;

import org.junit.Test;

import static org.junit.Assert.*;

public class TranslationPanelTest {
    @Test public void languageIsSelectableOnlyBetweenDictationsInKeyboard() {
        try (ActivityScenario<HomeActivity> scenario = ActivityScenario.launch(HomeActivity.class)) {
            scenario.onActivity(activity -> {
                boolean processing = PostProcessingSettings.isEnabled(activity);
                boolean translation = TranslationSettings.featureEnabled(activity);
                String selected = TranslationSettings.selected(activity);
                try {
                    PostProcessingSettings.setEnabled(activity, true);
                    TranslationSettings.setEnabled(activity, true);
                    for (float scale : new float[]{1f, 2f}) {
                        exercisePicker(activity, scale);
                    }
                } finally {
                    PostProcessingSettings.setEnabled(activity, true);
                    TranslationSettings.setEnabled(activity, translation);
                    if (translation) TranslationSettings.select(activity, selected);
                    PostProcessingSettings.setEnabled(activity, processing);
                }
            });
        }
    }

    private static void exercisePicker(HomeActivity activity, float fontScale) {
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
        TranslationPanelController language = new TranslationPanelController(root, main, () -> {});
        View trigger = root.findViewById(R.id.translation_trigger);
        View translationPanel = root.findViewById(R.id.ime_panel_translation);
        View backButton = root.findViewById(R.id.translation_back);
        View arrow = root.findViewById(R.id.translation_arrow);
        TextView code = root.findViewById(R.id.translation_code);
        TextView badge = root.findViewById(R.id.translation_status_badge);
        LinearLayout items = root.findViewById(R.id.translation_items);
        TextView chip = root.findViewById(R.id.ime_style_chip);
        chip.setText(VariantStore.shortLabel(themed, 0));
        View state = root.findViewById(R.id.ime_state_group);
        state.setVisibility(View.VISIBLE);
        ((TextView) root.findViewById(R.id.ime_status_text)).setText("00:12");
        root.findViewById(R.id.ime_status_chevron).setVisibility(View.GONE);
        root.findViewById(R.id.ime_action).setVisibility(View.VISIBLE);

        int expectedHeight = themed.getResources().getDimensionPixelSize(R.dimen.ime_panel_height);
        int normalHeight = measureAt320dp(root);
        assertEquals(expectedHeight, normalHeight);

        // Opening T3 translation panel replaces main panel while keeping 224dp total height.
        trigger.performClick();
        assertEquals(normalHeight, measureAt320dp(root));
        assertEquals(View.INVISIBLE, main.getVisibility());
        assertEquals(View.VISIBLE, translationPanel.getVisibility());
        assertEquals(3, items.getChildCount());
        assertTrue(items.getChildAt(0).isSelected());
        assertEquals(View.VISIBLE, items.getChildAt(0).findViewById(R.id.translation_off_icon).getVisibility());
        assertEquals(View.GONE, items.getChildAt(0).findViewById(R.id.translation_flag).getVisibility());
        for (int i = 1; i <= 2; i++) {
            ImageView flag = items.getChildAt(i).findViewById(R.id.translation_flag);
            assertEquals(View.VISIBLE, flag.getVisibility());
            assertNotNull(flag.getDrawable());
            assertEquals(View.GONE, items.getChildAt(i).findViewById(R.id.translation_off_icon).getVisibility());
        }
        assertEquals(themed.getString(R.string.translation_badge_off), badge.getText().toString());

        // Back arrow closes T3 panel without changing selection.
        backButton.performClick();
        assertEquals(View.GONE, translationPanel.getVisibility());
        assertEquals(View.VISIBLE, main.getVisibility());
        assertEquals(TranslationSettings.ORIGINAL, TranslationSettings.selected(activity));

        // Selecting Chinese updates header code and closes panel.
        trigger.performClick();
        items.getChildAt(1).performClick();
        assertEquals(TranslationSettings.CHINESE, TranslationSettings.selected(activity));
        assertEquals("ZH", code.getText().toString());
        assertEquals(View.GONE, translationPanel.getVisibility());
        assertEquals(View.VISIBLE, main.getVisibility());

        // Capture can begin while the picker is open. Only the language of that session is shown.
        trigger.performClick();
        language.update(TranslationSettings.CHINESE);
        assertEquals(normalHeight, measureAt320dp(root));
        assertEquals(View.GONE, translationPanel.getVisibility());
        assertEquals(View.VISIBLE, main.getVisibility());
        assertEquals(View.VISIBLE, trigger.getVisibility());
        assertEquals(View.GONE, arrow.getVisibility());
        assertFalse(trigger.isEnabled());
        assertFalse(trigger.isClickable());
        String currentLanguage = activity.getString(R.string.translation_chinese);
        assertTrue(trigger.getContentDescription().toString().contains(currentLanguage));

        trigger.performClick();
        items.getChildAt(2).performClick();
        assertEquals(View.GONE, translationPanel.getVisibility());
        assertEquals(TranslationSettings.CHINESE, TranslationSettings.selected(activity));
        // A selection made elsewhere is for the next dictation.
        TranslationSettings.select(activity, TranslationSettings.ENGLISH);
        assertEquals("ZH", code.getText().toString());
        assertTrue(trigger.getContentDescription().toString().contains(currentLanguage));
        Rect bounds = new Rect();
        String dimensions = "keyboard, fontScale=" + fontScale;
        assertTrue(dimensions, microphone.getLocalVisibleRect(bounds));
        assertEquals(dimensions, new Rect(0, 0, microphone.getWidth(), microphone.getHeight()), bounds);
        microphone.performClick();
        assertEquals(1, stops[0]);

        language.update(null);
        assertTrue(trigger.isEnabled());
        assertTrue(trigger.isClickable());
        assertEquals(View.VISIBLE, arrow.getVisibility());
        assertEquals("EN", code.getText().toString());
        assertEquals("EN", badge.getText().toString());
        trigger.performClick();
        items.getChildAt(0).performClick();
        language.update(TranslationSettings.ORIGINAL);
        assertFalse(trigger.isEnabled());
        assertEquals(View.GONE, code.getVisibility());
        assertTrue(trigger.getContentDescription().toString().contains(activity.getString(R.string.translation_none)));
        language.update(null);
        trigger.performClick();
        PostProcessingSettings.setEnabled(activity, false);
        assertEquals(View.GONE, translationPanel.getVisibility());
        assertEquals(View.GONE, trigger.getVisibility());
        assertEquals(normalHeight, measureAt320dp(root));

        StylePanelController styles = new StylePanelController(themed, root, main, new StylePanelController.Listener() {
            @Override public void onClosed() {}
            @Override public void onProcessingChanged() {}
            @Override public void onEditRequested() {}
        });
        styles.open();
        assertEquals(normalHeight, measureAt320dp(root));
        assertTrue(root.findViewById(R.id.ime_variant_1).getHeight() > 0);
        assertEquals(VariantStore.getName(themed, 0),
                ((TextView) root.findViewById(R.id.ime_variant_1_name)).getText().toString());
        styles.close();
        assertEquals(normalHeight, measureAt320dp(root));
        assertEquals(View.VISIBLE, root.findViewById(R.id.ime_voice_capsule).getVisibility());

        // Emoji opens inside the 138dp middle slot, keeping the top bar and 224dp total height intact.
        voiceRow.setVisibility(View.GONE);
        LinearLayout palette = root.findViewById(R.id.ime_emoji_row);
        EmojiPalette.populate(palette, emoji -> {});
        palette.setVisibility(View.VISIBLE);
        assertEquals(normalHeight, measureAt320dp(root));
        assertEquals(View.VISIBLE, root.findViewById(R.id.ime_status_row).getVisibility());
        assertEquals(activity.getString(R.string.ime_space),
                ((TextView) root.findViewById(R.id.ime_space)).getText().toString());
        assertEquals(2, palette.getChildCount());
        for (int i = 0; i < palette.getChildCount(); i++) {
            LinearLayout row = (LinearLayout) palette.getChildAt(i);
            assertEquals(6, row.getChildCount());
            for (int j = 0; j < row.getChildCount(); j++) {
                View key = row.getChildAt(j);
                assertTrue(key.getLocalVisibleRect(bounds));
                assertEquals(new Rect(0, 0, key.getWidth(), key.getHeight()), bounds);
            }
        }
    }

    @Test public void keyboardWaveGrowsWithLevelAndResetsToDots() {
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

                // IDLE: calm circular dots at the centerline, empty above.
                wave.setWaveState(WaveformView.WaveState.IDLE);
                assertEquals(WaveformView.WaveState.IDLE, wave.getWaveState());
                wave.draw(canvas);
                assertTrue("IDLE center bar must draw",
                        hasOpaquePixelNear(bitmap, centerX, centerY, Math.round(4 * density)));
                assertFalse("IDLE must not draw tall peaks",
                        hasOpaquePixelNear(bitmap, centerX, peakY, Math.round(4 * density)));

                // RECORDING: loud RMS lifts central mirrored bars above peakY.
                wave.setWaveState(WaveformView.WaveState.RECORDING);
                for (int i = 0; i < 64; i++) wave.setLevel(1f);
                bitmap.eraseColor(Color.TRANSPARENT);
                wave.draw(canvas);
                assertTrue("RECORDING must lift center bars past peakY",
                        hasOpaquePixelNear(bitmap, centerX, peakY, Math.round(4 * density)));

                // All five states render cleanly without crashing or allocating shaders per bar.
                for (WaveformView.WaveState state : WaveformView.WaveState.values()) {
                    wave.setWaveState(state);
                    bitmap.eraseColor(Color.TRANSPARENT);
                    wave.draw(canvas);
                    assertTrue(state.name() + " must render center bar",
                            hasOpaquePixelNear(bitmap, centerX, centerY, Math.round(4 * density)));
                }

                // Reset back to IDLE dots clears tall peaks.
                wave.setWaveState(WaveformView.WaveState.IDLE);
                wave.reset();
                bitmap.eraseColor(Color.TRANSPARENT);
                wave.draw(canvas);
                assertFalse("Reset IDLE must clear tall peaks",
                        hasOpaquePixelNear(bitmap, centerX, peakY, Math.round(4 * density)));
                assertTrue("Reset IDLE keeps center dots",
                        hasOpaquePixelNear(bitmap, centerX, centerY, Math.round(4 * density)));

                // RecordPadView stays solid-filled across all states and syncs icons + perimeter arc.
                RecordPadView pad = new RecordPadView(activity);
                ImageView iconView = new ImageView(activity);
                pad.addView(iconView);
                int padW = Math.round(84 * density);
                int padH = Math.round(112 * density);
                pad.layout(0, 0, padW, padH);
                Bitmap padBitmap = Bitmap.createBitmap(padW, padH, Bitmap.Config.ARGB_8888);
                Canvas padCanvas = new Canvas(padBitmap);

                pad.setPadState(WaveformView.WaveState.IDLE, true, iconView);
                assertEquals(R.drawable.ic_mic, pad.getCurrentIconRes());
                assertFalse(pad.isShowingProgressArc());
                pad.draw(padCanvas);
                assertTrue("IDLE pad must be solid-filled", Color.alpha(padBitmap.getPixel(padW / 2, padH / 2)) > 240);

                pad.setPadState(WaveformView.WaveState.IDLE, false, iconView);
                assertEquals(R.drawable.ic_mic_off, pad.getCurrentIconRes());
                assertFalse(pad.isShowingProgressArc());

                pad.setPadState(WaveformView.WaveState.RECORDING, true, iconView);
                assertEquals(R.drawable.ic_stop, pad.getCurrentIconRes());
                assertFalse(pad.isShowingProgressArc());

                pad.setPadState(WaveformView.WaveState.TRANSCRIBING, true, iconView);
                assertEquals(R.drawable.ic_waveform, pad.getCurrentIconRes());
                assertTrue(pad.isShowingProgressArc());
                padBitmap.eraseColor(Color.TRANSPARENT);
                pad.draw(padCanvas);
                assertTrue("TRANSCRIBING pad must stay solid-filled", Color.alpha(padBitmap.getPixel(padW / 2, padH / 2)) > 240);

                pad.setPadState(WaveformView.WaveState.POST_PROCESSING, true, iconView);
                assertEquals(R.drawable.ic_sparkles, pad.getCurrentIconRes());
                assertTrue(pad.isShowingProgressArc());
                padBitmap.eraseColor(Color.TRANSPARENT);
                pad.draw(padCanvas);
                assertTrue("POST_PROCESSING pad must stay solid-filled", Color.alpha(padBitmap.getPixel(padW / 2, padH / 2)) > 240);
            });
        }
    }

    private static boolean hasOpaquePixelNear(Bitmap bitmap, int cx, int y, int radius) {
        int left = Math.max(0, cx - radius);
        int right = Math.min(bitmap.getWidth() - 1, cx + radius);
        for (int x = left; x <= right; x++) {
            if (Color.alpha(bitmap.getPixel(x, y)) > 20) return true;
        }
        return false;
    }

    private static int measureAt320dp(View root) {
        int width = Math.round(320 * root.getResources().getDisplayMetrics().density);
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        root.layout(0, 0, width, root.getMeasuredHeight());
        return root.getHeight();
    }
}
