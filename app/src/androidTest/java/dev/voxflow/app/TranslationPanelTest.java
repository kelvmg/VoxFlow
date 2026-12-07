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
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;

import org.junit.Test;

import static org.junit.Assert.*;

public class TranslationPanelTest {
    @Test public void languageIsSelectableOnlyBetweenDictationsInBothPanels() {
        try (ActivityScenario<HomeActivity> scenario = ActivityScenario.launch(HomeActivity.class)) {
            scenario.onActivity(activity -> {
                boolean processing = PostProcessingSettings.isEnabled(activity);
                boolean translation = TranslationSettings.featureEnabled(activity);
                String selected = TranslationSettings.selected(activity);
                try {
                    PostProcessingSettings.setEnabled(activity, true);
                    TranslationSettings.setEnabled(activity, true);
                    for (float scale : new float[]{1f, 2f}) {
                        exercisePicker(activity, scale, true);
                        exercisePicker(activity, scale, false);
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

    private static void exercisePicker(HomeActivity activity, float fontScale, boolean keyboard) {
        PostProcessingSettings.setEnabled(activity, true);
        TranslationSettings.select(activity, "");
        Configuration config = new Configuration(activity.getResources().getConfiguration());
        config.fontScale = fontScale;
        Context themed = new ContextThemeWrapper(activity.createConfigurationContext(config), R.style.AppTheme);
        View root = LayoutInflater.from(themed).inflate(
                keyboard ? R.layout.ime_layout : R.layout.recognize_activity, null);
        activity.setContentView(root);
        View panel = keyboard ? root : root.findViewById(R.id.panel);
        View main = root.findViewById(keyboard ? R.id.ime_panel_main : R.id.panel_main);
        View wave = root.findViewById(keyboard ? R.id.ime_waveform : R.id.waveform);
        View microphone = root.findViewById(keyboard ? R.id.ime_record_container : R.id.record_container);
        int[] stops = {0};
        microphone.setOnClickListener(v -> stops[0]++);
        TranslationPanelController language = new TranslationPanelController(panel, wave, microphone, () -> {});
        View trigger = root.findViewById(R.id.translation_trigger);
        View choices = root.findViewById(R.id.translation_choices);
        View arrow = root.findViewById(R.id.translation_arrow);
        TextView code = root.findViewById(R.id.translation_code);
        LinearLayout items = root.findViewById(R.id.translation_items);
        TextView chip = root.findViewById(keyboard ? R.id.ime_style_chip : R.id.txt_chip);
        chip.setText(VariantStore.shortLabel(themed, 0));
        View state = root.findViewById(keyboard ? R.id.ime_state_group : R.id.state_group);
        state.setVisibility(View.VISIBLE);
        ((TextView) root.findViewById(keyboard ? R.id.ime_status_text : R.id.txt_status)).setText("00:12");
        // The keyboard locks style during a capture; the external window keeps its chevron.
        if (keyboard) root.findViewById(R.id.ime_status_chevron).setVisibility(View.GONE);
        root.findViewById(keyboard ? R.id.ime_action : R.id.btn_close).setVisibility(View.VISIBLE);
        int normalHeight = measureAt320dp(root, panel);
        trigger.performClick();
        assertEquals(normalHeight, measureAt320dp(root, panel));
        assertEquals(View.GONE, microphone.getVisibility());
        assertEquals(View.GONE, wave.getVisibility());
        assertEquals(View.VISIBLE, choices.getVisibility());
        assertEquals(3, items.getChildCount());
        assertTrue(items.getChildAt(0).isSelected());
        items.getChildAt(1).performClick();
        assertEquals(TranslationSettings.CHINESE, TranslationSettings.selected(activity));
        assertEquals("ZH", code.getText().toString());
        assertEquals(View.GONE, choices.getVisibility());

        // Capture can begin while the picker is open. Only the language of that session is shown.
        trigger.performClick();
        language.update(TranslationSettings.CHINESE);
        assertEquals(normalHeight, measureAt320dp(root, panel));
        assertEquals(View.GONE, choices.getVisibility());
        assertEquals(View.VISIBLE, microphone.getVisibility());
        assertEquals(View.VISIBLE, wave.getVisibility());
        assertEquals(View.VISIBLE, trigger.getVisibility());
        assertEquals(View.GONE, arrow.getVisibility());
        assertFalse(trigger.isEnabled());
        assertFalse(trigger.isClickable());
        String currentLanguage = activity.getString(R.string.translation_chinese);
        assertTrue(trigger.getContentDescription().toString().contains(currentLanguage));

        trigger.performClick();
        items.getChildAt(2).performClick();
        assertEquals(View.GONE, choices.getVisibility());
        assertEquals(TranslationSettings.CHINESE, TranslationSettings.selected(activity));
        // A selection made by the other panel is for the next dictation.
        TranslationSettings.select(activity, TranslationSettings.ENGLISH);
        assertEquals("ZH", code.getText().toString());
        assertTrue(trigger.getContentDescription().toString().contains(currentLanguage));
        Rect bounds = new Rect();
        String dimensions = (keyboard ? "keyboard" : "external panel") + ", fontScale=" + fontScale;
        assertTrue(dimensions, microphone.getLocalVisibleRect(bounds));
        assertEquals(dimensions, new Rect(0, 0, microphone.getWidth(), microphone.getHeight()), bounds);
        microphone.performClick();
        assertEquals(1, stops[0]);

        language.update(null);
        assertTrue(trigger.isEnabled());
        assertTrue(trigger.isClickable());
        assertEquals(View.VISIBLE, arrow.getVisibility());
        assertEquals("EN", code.getText().toString());
        trigger.performClick();
        items.getChildAt(0).performClick();
        language.update(TranslationSettings.ORIGINAL);
        assertFalse(trigger.isEnabled());
        assertEquals(View.GONE, code.getVisibility());
        assertTrue(trigger.getContentDescription().toString().contains(activity.getString(R.string.translation_none)));
        language.update(null);
        trigger.performClick();
        PostProcessingSettings.setEnabled(activity, false);
        assertEquals(View.GONE, choices.getVisibility());
        assertEquals(View.GONE, trigger.getVisibility());
        assertEquals(normalHeight, measureAt320dp(root, panel));

        StylePanelController styles = new StylePanelController(themed, panel, main, new StylePanelController.Listener() {
            @Override public void onClosed() {}
            @Override public void onProcessingChanged() {}
            @Override public void onEditRequested() {}
        });
        styles.open();
        assertEquals(normalHeight, measureAt320dp(root, panel));
        assertTrue(root.findViewById(R.id.ime_variant_1).getHeight() > 0);
        styles.close();
        assertEquals(normalHeight, measureAt320dp(root, panel));
        if (keyboard) {
            main.setVisibility(View.INVISIBLE);
            LinearLayout palette = root.findViewById(R.id.ime_emoji_row);
            EmojiPalette.populate(palette, emoji -> {});
            palette.setVisibility(View.VISIBLE);
            assertEquals(normalHeight, measureAt320dp(root, panel));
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
    }

    @Test public void keyboardWaveGrowsWithLevelAndResetsToDots() {
        try (ActivityScenario<HomeActivity> scenario = ActivityScenario.launch(HomeActivity.class)) {
            scenario.onActivity(activity -> {
                WaveformView wave = new WaveformView(activity);
                float density = activity.getResources().getDisplayMetrics().density;
                wave.useKeyboardBars();
                wave.setBarColor(Color.RED);
                wave.layout(0, 0, Math.round(180 * density), Math.round(60 * density));
                Bitmap bitmap = Bitmap.createBitmap(wave.getWidth(), wave.getHeight(), Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bitmap);
                int center = wave.getHeight() / 2;
                int x = Math.round(2 * density);
                int peak = center - Math.round(25 * density);
                wave.draw(canvas);
                assertEquals(Color.RED, bitmap.getPixel(x, center));
                assertEquals(Color.TRANSPARENT, bitmap.getPixel(x, peak));
                for (int i = 0; i < 64; i++) wave.setLevel(1f);
                wave.draw(canvas);
                assertEquals(Color.RED, bitmap.getPixel(x, peak));
                wave.reset();
                bitmap.eraseColor(Color.TRANSPARENT);
                wave.draw(canvas);
                assertEquals(Color.TRANSPARENT, bitmap.getPixel(x, peak));
                assertEquals(Color.RED, bitmap.getPixel(x, center));
            });
        }
    }

    private static int measureAt320dp(View root, View panel) {
        int width = Math.round(320 * root.getResources().getDisplayMetrics().density);
        // The external sheet is aligned to the bottom of a transparent full-screen parent.
        // Lay out that parent too: a sheet-only layout leaves its clipping ancestor at 0x0.
        int heightSpec = root == panel
                ? View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                : View.MeasureSpec.makeMeasureSpec(((View) root.getParent()).getHeight(), View.MeasureSpec.EXACTLY);
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), heightSpec);
        root.layout(0, 0, width, root.getMeasuredHeight());
        return panel.getHeight();
    }
}
