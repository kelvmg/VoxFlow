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
import android.view.inputmethod.EditorInfo;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class LetterKeyboardViewTest {
    private final String testPrefs = "letter_keyboard_test_" + System.nanoTime();
    private final String testEmojiPrefs = "voxflow_emoji_test_" + System.nanoTime();
    private final Context app = ApplicationProvider.getApplicationContext();
    private final Context context = new ContextThemeWrapper(app, R.style.AppTheme) {
        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            if ("letter_keyboard".equals(name)) return app.getSharedPreferences(testPrefs, mode);
            if (EmojiPalette.PREFS_NAME.equals(name)) return app.getSharedPreferences(testEmojiPrefs, mode);
            return super.getSharedPreferences(name, mode);
        }
    };
    private final Actions actions = new Actions();

    @After public void clearTestPreferences() {
        app.deleteSharedPreferences(testPrefs);
        app.deleteSharedPreferences(testEmojiPrefs);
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
    public void capsLockPersistsAcrossEmojiLanguageSymbolsAndResetsOnLeavePanel() {
        try (ActivityScenario<HomeActivity> scenario = ActivityScenario.launch(HomeActivity.class)) {
            scenario.onActivity(activity -> {
                LetterKeyboardView keyboard = keyboardAt(390);
                activity.setContentView(keyboard);
                click(keyboard, R.id.letter_shift);
                click(keyboard, R.id.letter_shift);

                ImageButton shift = keyboard.findViewById(R.id.letter_shift);
                assertNotNull(shift);
                assertTrue("Double-tapping Shift must activate Caps Lock", shift.isSelected());
                assertEquals(context.getString(R.string.letter_caps_lock), shift.getContentDescription());

                label(keyboard, "А").performClick();
                label(keyboard, "Б").performClick();
                assertEquals("АБ", actions.typed.toString());
                assertTrue("Caps Lock must remain active after typing letters",
                        keyboard.findViewById(R.id.letter_shift).isSelected());

                // Open emoji palette and select an emoji: palette closes, Caps Lock persists
                click(keyboard, R.id.letter_emoji);
                measure(keyboard, 390);
                assertTrue(keyboard.isEmojiOpen());
                View firstEmoji = label(keyboard, "👍");
                firstEmoji.performClick();
                assertFalse(keyboard.isEmojiOpen());
                assertTrue("Picking an emoji must not reset Caps Lock",
                        keyboard.findViewById(R.id.letter_shift).isSelected());
                label(keyboard, "В").performClick();

                // Switching language RU -> EN preserves Caps Lock
                click(keyboard, R.id.letter_language);
                assertTrue("Switching language must preserve Caps Lock",
                        keyboard.findViewById(R.id.letter_shift).isSelected());
                label(keyboard, "W").performClick();

                // Switching to #+= symbols (which includes comma) and back preserves Caps Lock
                click(keyboard, R.id.letter_symbols);
                label(keyboard, ",").performClick();
                click(keyboard, R.id.letter_symbols);
                assertTrue("Returning from symbols must preserve Caps Lock",
                        keyboard.findViewById(R.id.letter_shift).isSelected());
                assertEquals("АБ👍ВW,", actions.typed.toString());

                // Leaving the panel resets Caps Lock
                keyboard.leavePanel();
                ImageButton shiftAfterLeave = keyboard.findViewById(R.id.letter_shift);
                assertFalse("leavePanel must reset Caps Lock", shiftAfterLeave.isSelected());
                assertEquals(context.getString(R.string.letter_upper), shiftAfterLeave.getContentDescription());
                assertNotNull(label(keyboard, "w"));
            });
        }
    }

    @Test
    public void uniformLettersFitAcrossIntermediateWidthsAndGlobeSwitchesBothWays() throws Throwable {
        onMain(() -> {
            for (int width : new int[] {320, 321, 340, 359, 360, 375, 390, 600, 680}) {
                LetterKeyboardView keyboard = keyboardAt(width);
                click(keyboard, R.id.letter_shift);
                measure(keyboard, width);
                TextView first = (TextView) label(keyboard, "Г");
                float maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 26,
                        context.getResources().getDisplayMetrics());
                if (context.getResources().getConfiguration().fontScale == 1f) {
                    assertTrue("letter size capped at 26sp at " + width + "dp",
                            first.getTextSize() <= maxPx + 1f);
                }
                assertEquals(Typeface.NORMAL, first.getTypeface().getStyle());
                for (String text : new String[] {"Г", "Ш", "Щ", "Ж", "Ю", "Ф"}) {
                    TextView key = (TextView) label(keyboard, text);
                    assertEquals("uniform row size at " + width + "dp for " + text,
                            first.getTextSize(), key.getTextSize(), 0.5f);
                    assertTrue(text + " fits at " + width + "dp",
                            key.getPaint().measureText(text) <= key.getWidth()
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

    @Test public void numberAndSymbolKeysFitAtNormalAndLargeFontScales() throws Throwable {
        onMain(() -> {
            for (float scale : new float[]{1f, 1.5f}) {
                Configuration config = new Configuration(context.getResources().getConfiguration());
                config.fontScale = scale;
                Context themed = new ContextThemeWrapper(context.createConfigurationContext(config), R.style.AppTheme);
                LetterKeyboardView keyboard = new LetterKeyboardView(themed, actions);
                measure(keyboard, 320);
                click(keyboard, R.id.letter_symbols);
                for (int width : new int[]{320, 390, 680}) {
                    measure(keyboard, width);
                    for (String text : new String[]{"0", "7", "-", "_", "@", "₽", "%", "&", "«", "|", "^", "?", "."}) {
                        TextView key = (TextView) label(keyboard, text);
                        assertEquals(Typeface.NORMAL, key.getTypeface().getStyle());
                        assertTrue(text + " width fits at " + width + "dp scale=" + scale,
                                key.getPaint().measureText(text) <= key.getWidth()
                                        - key.getPaddingLeft() - key.getPaddingRight() + 2);
                        assertTrue(text + " height fits at " + width + "dp scale=" + scale,
                                key.getPaint().descent() - key.getPaint().ascent() <= key.getHeight() + 2);
                    }
                }
            }
        });
    }

    @Test
    public void pureIconSpacebarSwipesBothWaysWithoutInsertingTextLabel() throws Throwable {
        onMain(() -> {
            LetterKeyboardView keyboard = keyboardAt(390);
            List<View> spaces = byDescription(keyboard, context.getString(R.string.letter_space_hint));
            assertEquals(1, spaces.size());
            View space = spaces.get(0);
            assertFalse("spacebar must not display text label", space instanceof TextView);
            assertTrue("spacebar carries ripple trackpad layer",
                    space.getBackground() instanceof android.graphics.drawable.RippleDrawable);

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
    public void wideSplitDividesDigitsAfterFiveAndPersistsPreference() throws Throwable {
        onMain(() -> {
            LetterKeyboardView keyboard = keyboardAt(320);
            String spaceDesc = context.getString(R.string.letter_space_hint);
            assertEquals(1, byDescription(keyboard, spaceDesc).size());

            measure(keyboard, 680);
            List<View> spaces = byDescription(keyboard, spaceDesc);
            assertEquals(2, spaces.size());
            Rect leftSpace = boundsIn(keyboard, spaces.get(0));
            Rect rightSpace = boundsIn(keyboard, spaces.get(1));
            int half = keyboard.getWidth() / 2;
            assertTrue(leftSpace.right <= half);
            assertTrue(rightSpace.left >= half);
            assertTrue("common 64dp split gap", rightSpace.left - leftSpace.right >= dp(60));

            // Digits split evenly after 5: 1..5 on left, 6..0 [split] [#+=] on right.
            Rect d5 = boundsIn(keyboard, label(keyboard, "5"));
            Rect d6 = boundsIn(keyboard, label(keyboard, "6"));
            Rect d0 = boundsIn(keyboard, label(keyboard, "0"));
            Rect symKey = boundsIn(keyboard, keyboard.findViewById(R.id.letter_symbols));
            assertTrue("5 stays in left half", d5.right <= half);
            assertTrue("6 starts in right half", d6.left >= half);
            assertTrue("digit split gap matches ~64dp", d6.left - d5.right >= dp(60));
            assertTrue("0 stays right of 6", d0.left > d6.right);
            assertTrue("#+= stays right of 0", symKey.left > d0.right);

            spaces.get(0).performClick();
            spaces.get(1).performClick();
            click(keyboard, R.id.letter_voice);
            assertEquals("  ", actions.typed.toString());
            assertEquals(1, actions.voiceRequests);

            click(keyboard, R.id.letter_layout);
            assertEquals(1, byDescription(keyboard, spaceDesc).size());
            LetterKeyboardView recreated = keyboardAt(680);
            assertEquals(1, byDescription(recreated, spaceDesc).size());
            click(recreated, R.id.letter_layout);
            assertEquals(2, byDescription(recreated, spaceDesc).size());
            measure(recreated, 320);
            assertEquals(1, byDescription(recreated, spaceDesc).size());
            measure(recreated, 680);
            assertEquals(2, byDescription(recreated, spaceDesc).size());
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

    @Test public void topDigitsAlternatesAndThreeStateVoiceKeyWithoutCoveringDigits() throws Throwable {
        onMain(() -> {
            LetterKeyboardView keyboard = keyboardAt(390);
            assertEquals("#+=", ((TextView) keyboard.findViewById(R.id.letter_symbols)).getText().toString());
            for (String mark : new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "0"}) {
                label(keyboard, mark).performClick();
            }
            label(keyboard, "ь").performLongClick();
            label(keyboard, ".").performClick();
            label(keyboard, ".").performLongClick();
            assertEquals("1234567890ъ.,", actions.typed.toString());

            // Switching to #+= exposes ?, !, comma, and other symbols cleanly.
            click(keyboard, R.id.letter_symbols);
            assertEquals(1, labels(keyboard, "?").size());
            assertEquals(1, labels(keyboard, "!").size());
            assertNotNull(label(keyboard, "-"));
            assertNotNull(label(keyboard, "|"));
            click(keyboard, R.id.letter_symbols);

            // Long press on Rhythm opens settings in normal mode.
            View voiceKey = keyboard.findViewById(R.id.letter_voice);
            assertTrue(voiceKey.performLongClick());
            assertEquals(1, actions.settingsRequests);

            // Processing mode: digits stay visible (never covered!), tap cancels, long-press disabled.
            keyboard.setVoiceKeyMode(LetterKeyboardView.MODE_PROCESSING);
            assertEquals(LetterKeyboardView.MODE_PROCESSING, keyboard.getVoiceKeyMode());
            assertNotNull(label(keyboard, "1"));
            assertNotNull(label(keyboard, "0"));
            voiceKey.performClick();
            assertEquals(1, actions.processingCancels);
            assertEquals(0, actions.voiceRequests);
            voiceKey.performLongClick();
            assertEquals(1, actions.settingsRequests);

            // Recovery mode: amber warning keeps digits visible, tap opens recovery sheet.
            keyboard.setVoiceKeyMode(LetterKeyboardView.MODE_RECOVERY);
            assertEquals(LetterKeyboardView.MODE_RECOVERY, keyboard.getVoiceKeyMode());
            assertNotNull(label(keyboard, "1"));
            voiceKey.performClick();
            assertEquals(1, actions.recoveryTaps);
            voiceKey.performLongClick();
            assertEquals(1, actions.settingsRequests);

            // Deferred mode switch when finger is pressed on key.
            long t = SystemClock.uptimeMillis();
            sendTouch(voiceKey, t, t, MotionEvent.ACTION_DOWN, voiceKey.getWidth() / 2f, voiceKey.getHeight() / 2f);
            keyboard.setVoiceKeyMode(LetterKeyboardView.MODE_NORMAL);
            assertEquals("mode switch must defer while key is pressed",
                    LetterKeyboardView.MODE_RECOVERY, keyboard.getVoiceKeyMode());
            sendTouch(voiceKey, t, t + 20, MotionEvent.ACTION_CANCEL, voiceKey.getWidth() / 2f, voiceKey.getHeight() / 2f);
            assertEquals("deferred mode applies on release",
                    LetterKeyboardView.MODE_NORMAL, keyboard.getVoiceKeyMode());

            // Dynamic Enter icons follow EditorInfo.
            keyboard.setEnterImeOptions(EditorInfo.IME_ACTION_SEARCH);
            assertEquals(context.getString(R.string.ime_enter_search),
                    keyboard.findViewById(R.id.letter_enter).getContentDescription());
            keyboard.setEnterImeOptions(EditorInfo.IME_ACTION_SEND);
            assertEquals(context.getString(R.string.ime_enter_send),
                    keyboard.findViewById(R.id.letter_enter).getContentDescription());
            keyboard.setEnterImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_ENTER_ACTION);
            assertEquals(context.getString(R.string.ime_enter),
                    keyboard.findViewById(R.id.letter_enter).getContentDescription());
        });
    }

    @Test public void anchorsAndFixedEmojiCenterAlignPixelForPixelWithVoiceKeyboard() throws Throwable {
        onMain(() -> {
            for (int width : new int[]{320, 390, 411}) {
                ViewGroup voice = (ViewGroup) LayoutInflater.from(context).inflate(R.layout.ime_layout, null);
                LetterKeyboardView letters = new LetterKeyboardView(context, actions);
                measure(voice, width);
                measure(letters, width);

                assertEquals("total height 244dp at " + width + "dp", voice.getHeight(), letters.getHeight());
                assertEquals("bottom bar at " + width + "dp",
                        boundsIn(voice, voice.findViewById(R.id.ime_bottom_bar)),
                        boundsIn(letters, letters.findViewById(R.id.letter_bottom_bar)));
                assertEquals("mode switch at " + width + "dp",
                        boundsIn(voice, voice.findViewById(R.id.ime_switch_keyboard)),
                        boundsIn(letters, letters.findViewById(R.id.letter_voice)));
                Rect voiceEmoji = boundsIn(voice, voice.findViewById(R.id.ime_emoji_toggle));
                Rect letterEmoji = boundsIn(letters, letters.findViewById(R.id.letter_emoji));
                assertEquals("emoji toggle identical at " + width + "dp", voiceEmoji, letterEmoji);
                assertTrue("emoji center X near 73dp at " + width + "dp",
                        Math.abs(voiceEmoji.centerX() - dp(73)) <= dp(1));
                assertTrue("emoji center Y from bottom near 28dp at " + width + "dp",
                        Math.abs((voice.getHeight() - voiceEmoji.centerY()) - dp(28)) <= dp(1));
                assertEquals("enter key at " + width + "dp",
                        boundsIn(voice, voice.findViewById(R.id.ime_enter)),
                        boundsIn(letters, letters.findViewById(R.id.letter_enter)));
            }
        });
    }

    @Test public void imePaletteKeepsLetterKeysBrighterThanActionAndPanelInBothThemes() throws Throwable {
        onMain(() -> {
            for (int nightMode : new int[]{Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES}) {
                Configuration config = new Configuration(context.getResources().getConfiguration());
                config.uiMode = (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | nightMode;
                Context themed = new ContextThemeWrapper(context.createConfigurationContext(config), R.style.AppTheme);
                int letterFill = themed.getColor(R.color.ime_key_letter_fill);
                int actionFill = themed.getColor(R.color.ime_key_action_fill);
                int panelBg = themed.getColor(R.color.ime_panel_bg);
                double letterLum = androidx.core.graphics.ColorUtils.calculateLuminance(letterFill);
                double actionLum = androidx.core.graphics.ColorUtils.calculateLuminance(actionFill);
                double panelLum = androidx.core.graphics.ColorUtils.calculateLuminance(panelBg);
                assertTrue("letter keys brighter than action keys (nightMode=" + nightMode + ")",
                        letterLum > actionLum);
                assertTrue("letter keys brighter than keyboard panel (nightMode=" + nightMode + ")",
                        letterLum > panelLum);

                LetterKeyboardView keyboard = new LetterKeyboardView(themed, actions);
                measure(keyboard, 390);
                assertNotNull("e key carries yo hint", label(keyboard, "е").getForeground());
                assertNotNull("soft sign key carries hard sign hint", label(keyboard, "ь").getForeground());
                assertNotNull("period key carries comma hint", label(keyboard, ".").getForeground());

                // Verify key glyph pixels actually render inside the key bounds (guards against
                // TextView horizontal-scrolling offset regressions).
                View wideKey = label(keyboard, "щ");
                android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                        wideKey.getWidth(), wideKey.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
                wideKey.draw(canvas);
                int inkColor = themed.getColor(R.color.ime_text);
                int inkPixels = 0;
                for (int y = 0; y < bmp.getHeight(); y++) {
                    for (int x = 0; x < bmp.getWidth(); x++) {
                        int px = bmp.getPixel(x, y);
                        int dist = Math.abs(android.graphics.Color.red(px) - android.graphics.Color.red(inkColor))
                                + Math.abs(android.graphics.Color.green(px) - android.graphics.Color.green(inkColor))
                                + Math.abs(android.graphics.Color.blue(px) - android.graphics.Color.blue(inkColor));
                        if (dist < 80) inkPixels++;
                    }
                }
                assertTrue("letter glyph pixels must render visibly (nightMode=" + nightMode + ")", inkPixels > 20);

                // Symbols layer exposes standalone '?', '!', '<', '>' keys
                label(keyboard, "#+=").performClick();
                measure(keyboard, 390);
                assertNotNull("symbols layer has question key", label(keyboard, "?"));
                assertNotNull("symbols layer has exclamation key", label(keyboard, "!"));
                assertNotNull("symbols layer has less-than key", label(keyboard, "<"));
                assertNotNull("symbols layer has greater-than key", label(keyboard, ">"));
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

    private static List<View> byDescription(View root, String desc) {
        List<View> matches = new ArrayList<>();
        if (root.getVisibility() != View.VISIBLE) return matches;
        CharSequence cd = root.getContentDescription();
        if (cd != null && desc.contentEquals(cd)) matches.add(root);
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) matches.addAll(byDescription(group.getChildAt(i), desc));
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
        int processingCancels;
        int recoveryTaps;

        @Override public void type(String text) { typed.append(text); }
        @Override public void backspace() { deletions++; }
        @Override public void enter() { enters++; }
        @Override public void voice() { voiceRequests++; }
        @Override public void moveCursor(int steps) { cursorDelta += steps; }
        @Override public void openSettings() { settingsRequests++; }
        @Override public void cancelProcessing() { processingCancels++; }
        @Override public void openRecovery() { recoveryTaps++; }
    }
}
