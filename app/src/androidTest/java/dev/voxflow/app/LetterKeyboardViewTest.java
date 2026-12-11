package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class LetterKeyboardViewTest {
    private final String testPrefs = "letter_keyboard_test_" + System.nanoTime();
    private final Context app = ApplicationProvider.getApplicationContext();
    private final Context context = new ContextThemeWrapper(app, R.style.AppTheme) {
        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            if ("letter_keyboard".equals(name)) return app.getSharedPreferences(testPrefs, mode);
            return super.getSharedPreferences(name, mode);
        }
    };
    private final Actions actions = new Actions();

    @After public void clearTestPreferences() {
        app.deleteSharedPreferences(testPrefs);
    }

    @Test
    public void typesLettersInBothLanguagesAndTimeInSymbols() throws Throwable {
        onMain(() -> {
            LetterKeyboardView keyboard = keyboardAt(320);
            label(keyboard, "и").performClick();
            label(keyboard, "е").performLongClick();
            click(keyboard, R.id.letter_shift);
            label(keyboard, "Е").performLongClick();
            click(keyboard, R.id.letter_shift);
            View nextTouchTarget = label(keyboard, "Я");
            nextTouchTarget.performClick();
            assertSame(nextTouchTarget, label(keyboard, "я"));
            nextTouchTarget.performClick();
            click(keyboard, R.id.letter_language);
            label(keyboard, "a").performClick();
            click(keyboard, R.id.letter_symbols);
            for (char c : "18:30".toCharArray()) label(keyboard, String.valueOf(c)).performClick();
            click(keyboard, R.id.letter_symbols);
            label(keyboard, "b").performClick();
            assertEquals("иёЁЯяa18:30b", actions.typed.toString());

            click(keyboard, R.id.letter_enter);
            click(keyboard, R.id.letter_delete);
            click(keyboard, R.id.letter_voice);
            assertEquals(1, actions.enters);
            assertEquals(1, actions.deletions);
            assertEquals(1, actions.voiceRequests);
        });
    }

    @Test
    public void largeLettersFitAndGlobeSwitchesBothWaysInUppercase() throws Throwable {
        onMain(() -> {
            for (int width : new int[] {320, 411, 720}) {
                LetterKeyboardView keyboard = keyboardAt(width);
                click(keyboard, R.id.letter_shift);
                measure(keyboard, width);
                TextView narrow = (TextView) label(keyboard, "Г");
                float maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 28,
                        context.getResources().getDisplayMetrics());
                if (context.getResources().getConfiguration().fontScale == 1f) {
                    assertEquals(maxPx, narrow.getTextSize(), 1f);
                }
                assertEquals(Typeface.NORMAL, narrow.getTypeface().getStyle());
                for (String text : new String[] {"Г", "Ш", "Щ", "Ж"}) {
                    TextView key = (TextView) label(keyboard, text);
                    assertTrue(text, key.getPaint().measureText(text) <= key.getWidth()
                            - key.getPaddingLeft() - key.getPaddingRight() + 1);
                }
                ImageButton globe = keyboard.findViewById(R.id.letter_language);
                assertNotNull(globe.getDrawable());
                assertEquals(context.getString(R.string.letter_to_en), globe.getContentDescription());
                globe.performClick();
                assertNotNull(label(keyboard, "W"));
                assertEquals(context.getString(R.string.letter_to_ru),
                        keyboard.findViewById(R.id.letter_language).getContentDescription());
                click(keyboard, R.id.letter_language);
                assertNotNull(label(keyboard, "Щ"));
            }
        });
    }

    @Test public void numberAndSymbolKeysUseLargeTextThatFits() throws Throwable {
        onMain(() -> {
            for (float scale : new float[]{1f, 1.5f}) {
                Configuration config = new Configuration(context.getResources().getConfiguration());
                config.fontScale = scale;
                Context themed = new ContextThemeWrapper(context.createConfigurationContext(config), R.style.AppTheme);
                LetterKeyboardView keyboard = new LetterKeyboardView(themed, actions);
                measure(keyboard, 320);
                click(keyboard, R.id.letter_symbols);
                for (int width : new int[]{320, 411, 720}) {
                    measure(keyboard, width);
                    float maxCharPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 28,
                            themed.getResources().getDisplayMetrics());
                    float maxNumPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 22,
                            themed.getResources().getDisplayMetrics());
                    if (scale == 1f) {
                        for (String text : new String[]{"0", "7"}) {
                            assertEquals(text, maxNumPx, ((TextView) label(keyboard, text)).getTextSize(), 1f);
                        }
                        for (String text : new String[]{"-", "."}) {
                            assertEquals(text, maxCharPx, ((TextView) label(keyboard, text)).getTextSize(), 1f);
                        }
                    }
                    for (String text : new String[]{"0", "7", "-", "_", "@", "₽", "%", "&", "«", "|", "^", "?", "."}) {
                        TextView key = (TextView) label(keyboard, text);
                        assertEquals(Typeface.NORMAL, key.getTypeface().getStyle());
                        assertTrue(text, key.getPaint().measureText(text) <= key.getWidth()
                                - key.getPaddingLeft() - key.getPaddingRight() + 1);
                        assertTrue(text, key.getPaint().descent() - key.getPaint().ascent() <= key.getHeight() + 1);
                    }
                }
            }
        });
    }

    @Test
    public void swipeMovesInBothDirectionsWithoutInsertingSpace() throws Throwable {
        onMain(() -> {
            LetterKeyboardView keyboard = keyboardAt(400);
            View space = label(keyboard, context.getString(R.string.ime_space));
            float middle = space.getWidth() / 2f;
            gesture(space, middle, middle, MotionEvent.ACTION_UP);
            assertEquals(" ", actions.typed.toString());
            assertEquals(0, actions.cursorDelta);

            gesture(space, middle, middle + dp(36), MotionEvent.ACTION_UP);
            int afterRight = actions.cursorDelta;
            assertTrue("drag right must advance the cursor", afterRight > 0);
            gesture(space, middle, middle - dp(36), MotionEvent.ACTION_UP);
            assertTrue("drag left must move the cursor back", actions.cursorDelta < afterRight);
            gesture(space, middle, middle, MotionEvent.ACTION_CANCEL);
            assertEquals(" ", actions.typed.toString());
        });
    }

    @Test
    public void foldingKeepsOneWaveAndRestoresTheWideLayoutPreference() throws Throwable {
        onMain(() -> {
            LetterKeyboardView keyboard = keyboardAt(320);
            String space = context.getString(R.string.ime_space);
            assertEquals(1, labels(keyboard, space).size());
            measure(keyboard, 720);
            List<View> spaces = labels(keyboard, space);
            assertEquals(2, spaces.size());
            Rect left = boundsIn(keyboard, spaces.get(0));
            Rect right = boundsIn(keyboard, spaces.get(1));
            assertTrue(left.right <= keyboard.getWidth() / 2);
            assertTrue(right.left >= keyboard.getWidth() / 2);
            Rect wave = boundsIn(keyboard, keyboard.findViewById(R.id.letter_voice));
            assertTrue(wave.right <= left.left);
            spaces.get(0).performClick();
            spaces.get(1).performClick();
            click(keyboard, R.id.letter_voice);
            assertEquals("  ", actions.typed.toString());
            assertEquals(1, actions.voiceRequests);

            click(keyboard, R.id.letter_layout);
            assertEquals(1, labels(keyboard, space).size());
            LetterKeyboardView recreated = keyboardAt(720);
            assertEquals(1, labels(recreated, space).size());
            click(recreated, R.id.letter_layout);
            assertEquals(2, labels(recreated, space).size());
            measure(recreated, 320);
            assertEquals(1, labels(recreated, space).size());
            measure(recreated, 720);
            assertEquals(2, labels(recreated, space).size());
        });
    }

    @Test public void spaceLabelFitsANarrowKeyboardWithLargeText() throws Throwable {
        onMain(() -> {
            Configuration config = new Configuration(context.getResources().getConfiguration());
            config.fontScale = 1.5f;
            config.setLocale(new java.util.Locale("ru"));
            Context themed = new ContextThemeWrapper(context.createConfigurationContext(config), R.style.AppTheme);
            LetterKeyboardView keyboard = new LetterKeyboardView(themed, actions);
            measure(keyboard, 320);
            TextView space = (TextView) label(keyboard, "Пробел");
            assertTrue(space.getPaint().measureText("Пробел") <= space.getWidth()
                    - space.getCompoundPaddingLeft() - space.getCompoundPaddingRight());
        });
    }

    @Test public void openingAndChoosingEmojiPreservesSymbolsAndKeyboardHeight() {
        try (ActivityScenario<HomeActivity> scenario = ActivityScenario.launch(HomeActivity.class)) {
            scenario.onActivity(activity -> {
                LetterKeyboardView keyboard = keyboardAt(320);
                activity.setContentView(keyboard);
                click(keyboard, R.id.letter_symbols);
                int normalHeight = keyboard.getHeight();
                click(keyboard, R.id.letter_emoji);
                measure(keyboard, 320);
                assertEquals(normalHeight, keyboard.getHeight());
                View chosen = label(keyboard, "🔥");
                chosen.performClick();
                chosen.performClick();
                label(keyboard, "1").performClick();
                assertEquals("🔥1", actions.typed.toString());
            });
        }
    }

    @Test public void sentenceCapitalizationDefaultsToProseAndRespectsFieldType() {
        int plain = InputType.TYPE_CLASS_TEXT;
        assertEquals(InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, RustInputMethodService.letterCapsFlags(plain));
        assertEquals(InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                RustInputMethodService.letterCapsFlags(plain | InputType.TYPE_TEXT_FLAG_CAP_WORDS));
        for (int type : new int[]{InputType.TYPE_CLASS_NUMBER, plain | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                plain | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, plain | InputType.TYPE_TEXT_VARIATION_URI}) {
            assertEquals(0, RustInputMethodService.letterCapsFlags(type));
        }
    }

    @Test public void topNumberRowGridAlignmentAlternatesAndStatusOverlayWork() throws Throwable {
        onMain(() -> {
            LetterKeyboardView keyboard = keyboardAt(411);
            assertEquals("#+=", ((TextView) keyboard.findViewById(R.id.letter_symbols)).getText().toString());
            for (String mark : new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "?"}) {
                label(keyboard, mark).performClick();
            }
            label(keyboard, "?").performLongClick();
            label(keyboard, ".").performClick();
            label(keyboard, ".").performLongClick();
            assertEquals("1234567890?!.,", actions.typed.toString());

            // Switching to #+= keeps ? in the top bar without duplicating ? or ! in the symbol rows.
            click(keyboard, R.id.letter_symbols);
            assertEquals(1, labels(keyboard, "?").size());
            assertTrue(labels(keyboard, "!").isEmpty());
            assertNotNull(label(keyboard, "-"));
            assertNotNull(label(keyboard, "_"));
            assertNotNull(label(keyboard, "|"));
            assertNotNull(label(keyboard, "^"));
            click(keyboard, R.id.letter_symbols);

            // 1B grid alignment: 1..0 + ? + Settings align 1:1 with й..ъ and share equal row height.
            Rect k1 = boundsIn(keyboard, label(keyboard, "1"));
            Rect k0 = boundsIn(keyboard, label(keyboard, "0"));
            Rect kQ = boundsIn(keyboard, label(keyboard, "?"));
            Rect kSet = boundsIn(keyboard, keyboard.findViewById(R.id.letter_settings));
            Rect r1 = boundsIn(keyboard, label(keyboard, "й"));
            Rect r10 = boundsIn(keyboard, label(keyboard, "з"));
            Rect r11 = boundsIn(keyboard, label(keyboard, "х"));
            Rect r12 = boundsIn(keyboard, label(keyboard, "ъ"));
            assertTrue("1 left matches й left", Math.abs(k1.left - r1.left) <= 1);
            assertTrue("0 right matches з right", Math.abs(k0.right - r10.right) <= 1);
            assertTrue("? left matches х left", Math.abs(kQ.left - r11.left) <= 1);
            assertTrue("settings right matches ъ right", Math.abs(kSet.right - r12.right) <= 1);
            assertTrue("number row height matches letter row height",
                    Math.abs(k1.height() - r1.height()) <= dp(2));

            click(keyboard, R.id.letter_settings);
            assertEquals(1, actions.settingsRequests);

            int[] actionClicks = {0};
            keyboard.setStatusOverlay(0xFF00AA00, "1 ✨", R.drawable.ic_sparkles, 0xFF00AA00,
                    "Обрабатываю текст…", R.drawable.ic_close, "Отмена", () -> actionClicks[0]++);
            assertTrue(labels(keyboard, "1").isEmpty());
            assertNotNull(label(keyboard, "Обрабатываю текст…"));
            click(keyboard, R.id.letter_status_action);
            assertEquals(1, actionClicks[0]);

            keyboard.clearStatusOverlay();
            assertNotNull(label(keyboard, "1"));
            assertTrue(labels(keyboard, "Обрабатываю текст…").isEmpty());
        });
    }

    @Test public void anchorsAlignPixelForPixelWithVoiceKeyboard() throws Throwable {
        onMain(() -> {
            for (int width : new int[]{320, 411}) {
                ViewGroup voice = (ViewGroup) LayoutInflater.from(context).inflate(R.layout.ime_layout, null);
                LetterKeyboardView letters = new LetterKeyboardView(context, actions);
                measure(voice, width);
                measure(letters, width);

                assertEquals("total height at " + width + "dp", voice.getHeight(), letters.getHeight());
                assertEquals("bottom bar at " + width + "dp",
                        boundsIn(voice, voice.findViewById(R.id.ime_bottom_bar)),
                        boundsIn(letters, letters.findViewById(R.id.letter_bottom_bar)));
                assertEquals("mode switch at " + width + "dp",
                        boundsIn(voice, voice.findViewById(R.id.ime_switch_keyboard)),
                        boundsIn(letters, letters.findViewById(R.id.letter_voice)));
                assertEquals("emoji toggle at " + width + "dp",
                        boundsIn(voice, voice.findViewById(R.id.ime_emoji_toggle)),
                        boundsIn(letters, letters.findViewById(R.id.letter_emoji)));
                assertEquals("enter key at " + width + "dp",
                        boundsIn(voice, voice.findViewById(R.id.ime_enter)),
                        boundsIn(letters, letters.findViewById(R.id.letter_enter)));
                Rect voiceSettings = boundsIn(voice, voice.findViewById(R.id.ime_settings));
                Rect letterSettings = boundsIn(letters, letters.findViewById(R.id.letter_settings));
                assertTrue("settings pinned top-right at " + width + "dp",
                        Math.abs(voiceSettings.right - letterSettings.right) <= dp(2));
                assertTrue("settings vertical center aligned at " + width + "dp",
                        Math.abs(voiceSettings.centerY() - letterSettings.centerY()) <= dp(2));
            }
        });
    }

    @Test public void letterKeysStayLighterThanActionKeysInBothThemesAndExposeHints() throws Throwable {
        onMain(() -> {
            for (int nightMode : new int[]{Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES}) {
                Configuration config = new Configuration(context.getResources().getConfiguration());
                config.uiMode = (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | nightMode;
                Context themed = new ContextThemeWrapper(context.createConfigurationContext(config), R.style.AppTheme);
                int letterFill = themed.getColor(R.color.ime_key_letter_fill);
                int actionFill = themed.getColor(R.color.ime_key_action_fill);
                int surface = themed.getColor(R.color.md_surface);
                double letterLum = androidx.core.graphics.ColorUtils.calculateLuminance(letterFill);
                double actionLum = androidx.core.graphics.ColorUtils.calculateLuminance(actionFill);
                double surfaceLum = androidx.core.graphics.ColorUtils.calculateLuminance(surface);
                assertTrue("letter keys must be brighter than action keys (nightMode=" + nightMode + ")",
                        letterLum > actionLum);
                assertTrue("letter keys must be brighter than keyboard tray (nightMode=" + nightMode + ")",
                        letterLum > surfaceLum);

                LetterKeyboardView keyboard = new LetterKeyboardView(themed, actions);
                measure(keyboard, 411);
                assertTrue("spacebar must carry trackpad chevron ripple layer",
                        label(keyboard, themed.getString(R.string.ime_space)).getBackground()
                                instanceof android.graphics.drawable.RippleDrawable);
                assertNotNull("e key must carry yo long-press hint",
                        label(keyboard, "е").getForeground());
                assertNotNull("period key must carry comma long-press hint",
                        label(keyboard, ".").getForeground());
                assertNotNull("question key must carry exclamation long-press hint",
                        label(keyboard, "?").getForeground());
            }
        });
    }

    private static Rect boundsIn(ViewGroup keyboard, View key) {
        Rect bounds = new Rect();
        key.getDrawingRect(bounds);
        keyboard.offsetDescendantRectToMyCoords(key, bounds);
        return bounds;
    }

    private static void onMain(Runnable assertions) throws Throwable {
        FutureTask<Void> task = new FutureTask<>(assertions, null);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(task);
        try {
            task.get();
        } catch (ExecutionException e) {
            throw e.getCause();
        }
    }

    private LetterKeyboardView keyboardAt(int widthDp) {
        LetterKeyboardView keyboard = new LetterKeyboardView(context, actions);
        measure(keyboard, widthDp);
        return keyboard;
    }

    private int dp(float value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    private void measure(View keyboard, int widthDp) {
        keyboard.measure(View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        keyboard.layout(0, 0, keyboard.getMeasuredWidth(), keyboard.getMeasuredHeight());
    }

    private static void click(View root, int id) {
        View key = root.findViewById(id);
        assertNotNull("key " + root.getResources().getResourceEntryName(id), key);
        assertTrue(key.performClick());
    }

    private static View label(View root, String text) {
        List<View> matches = labels(root, text);
        assertEquals(text, 1, matches.size());
        return matches.get(0);
    }

    private static List<View> labels(View root, String text) {
        List<View> matches = new ArrayList<>();
        if (root.getVisibility() != View.VISIBLE) return matches;
        if (root instanceof TextView && text.contentEquals(((TextView) root).getText())) matches.add(root);
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) matches.addAll(labels(group.getChildAt(i), text));
        }
        return matches;
    }

    private static void gesture(View key, float from, float to, int endAction) {
        long start = SystemClock.uptimeMillis();
        float y = key.getHeight() / 2f;
        sendTouch(key, start, start, MotionEvent.ACTION_DOWN, from, y);
        sendTouch(key, start, start + 20, MotionEvent.ACTION_MOVE, to, y);
        sendTouch(key, start, start + 40, endAction, to, y);
    }

    private static void sendTouch(View key, long start, long time, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(start, time, action, x, y, 0);
        try {
            key.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private static class Actions implements LetterKeyboardView.Listener {
        final StringBuilder typed = new StringBuilder();
        int enters;
        int deletions;
        int voiceRequests;
        int cursorDelta;
        int settingsRequests;

        @Override public void type(String text) { typed.append(text); }
        @Override public void backspace() { deletions++; }
        @Override public void enter() { enters++; }
        @Override public void voice() { voiceRequests++; }
        @Override public void moveCursor(int steps) { cursorDelta += steps; }
        @Override public void openSettings() { settingsRequests++; }
    }
}
