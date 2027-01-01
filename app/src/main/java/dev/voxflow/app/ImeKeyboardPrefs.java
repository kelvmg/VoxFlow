package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;

import androidx.annotation.Nullable;

/**
 * Preferences and pure-Java helpers for VoxFlow's A2 letter/numeric keyboard:
 * - 11-key vs 12-key Russian layout (hard sign on soft sign long-press)
 * - Double-space to ". " conversion with cursor/session/URL/password safety
 * - Floating key press preview
 * - One-handed mode (off / right / left)
 * - Context-aware input surface selection from {@link android.view.inputmethod.EditorInfo#inputType}
 */
final class ImeKeyboardPrefs {
    static final String PREFS_NAME = "letter_keyboard";
    static final String KEY_RU_COMPACT_11 = "ru_compact_11";
    static final String KEY_DOUBLE_SPACE_PERIOD = "double_space_period";
    static final String KEY_KEY_PREVIEW = "key_preview";
    static final String KEY_ONE_HANDED_MODE = "one_handed_mode";

    static final int ONE_HAND_OFF = 0;
    static final int ONE_HAND_RIGHT = 1;
    static final int ONE_HAND_LEFT = 2;

    static final int SURFACE_DEFAULT = 0;
    static final int SURFACE_LETTERS = 1;
    static final int SURFACE_NUMBER_NUMPAD = 2;
    static final int SURFACE_PHONE_NUMPAD = 3;

    private ImeKeyboardPrefs() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    static boolean isCompactRussian11(Context context) {
        return prefs(context).getBoolean(KEY_RU_COMPACT_11, true);
    }

    static void setCompactRussian11(Context context, boolean compact11) {
        prefs(context).edit().putBoolean(KEY_RU_COMPACT_11, compact11).apply();
    }

    static boolean isDoubleSpacePeriodEnabled(Context context) {
        return prefs(context).getBoolean(KEY_DOUBLE_SPACE_PERIOD, true);
    }

    static void setDoubleSpacePeriodEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_DOUBLE_SPACE_PERIOD, enabled).apply();
    }

    static boolean isKeyPreviewEnabled(Context context) {
        return prefs(context).getBoolean(KEY_KEY_PREVIEW, true);
    }

    static void setKeyPreviewEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_KEY_PREVIEW, enabled).apply();
    }

    static int getOneHandedMode(Context context) {
        int mode = prefs(context).getInt(KEY_ONE_HANDED_MODE, ONE_HAND_OFF);
        if (mode != ONE_HAND_LEFT && mode != ONE_HAND_RIGHT) {
            return ONE_HAND_OFF;
        }
        return mode;
    }

    static void setOneHandedMode(Context context, int mode) {
        int safe = (mode == ONE_HAND_LEFT || mode == ONE_HAND_RIGHT) ? mode : ONE_HAND_OFF;
        prefs(context).edit().putInt(KEY_ONE_HANDED_MODE, safe).apply();
    }

    /**
     * Determines the best keyboard surface for {@code inputType}:
     * - Phone fields -> 3x4 phone numpad
     * - Number/datetime fields -> 3x4 numeric numpad
     * - Password fields -> A2 letter keyboard directly (never voice panel)
     * - Everything else -> caller's current M2/A2 mode
     */
    static int resolveSurfaceForInputType(int inputType) {
        if (inputType == InputType.TYPE_NULL) {
            return SURFACE_DEFAULT;
        }
        int cls = inputType & InputType.TYPE_MASK_CLASS;
        if (cls == InputType.TYPE_CLASS_PHONE) {
            return SURFACE_PHONE_NUMPAD;
        }
        if (cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_DATETIME) {
            return SURFACE_NUMBER_NUMPAD;
        }
        if (EditorTarget.isPasswordInputType(inputType)) {
            return SURFACE_LETTERS;
        }
        return SURFACE_DEFAULT;
    }

    /**
     * Pure-Java detector for quick double-space -> ". " conversion.
     *
     * <p>Requires exact match of editor session, collapsed caret (no selection),
     * and the absolute cursor coordinate recorded immediately after the first space
     * so moving the caret or selecting text within 450 ms can never mutate another
     * spot in the document.
     */
    static final class DoubleSpacePeriodController {
        static final long DOUBLE_SPACE_WINDOW_MS = 450L;

        private long lastSpaceUptimeMs = -1L;
        private int expectedSession = -1;
        private int expectedCursorPos = -1;

        void reset() {
            lastSpaceUptimeMs = -1L;
            expectedSession = -1;
            expectedCursorPos = -1;
        }

        void onNonSpaceInput() {
            reset();
        }

        /**
         * Arms double-space detection immediately after committing a single space at
         * a collapsed caret. Call only when {@code commitText(" ", 1)} succeeded on a
         * non-password editor with known collapsed cursor position.
         */
        void armFirstSpace(long uptimeMs, int session, int cursorPosAfterSpace) {
            if (cursorPosAfterSpace < 1) {
                reset();
                return;
            }
            lastSpaceUptimeMs = uptimeMs;
            expectedSession = session;
            expectedCursorPos = cursorPosAfterSpace;
        }

        /**
         * Checks whether a space tap at {@code uptimeMs} should convert the single trailing
         * space into {@code ". "} instead of inserting a second space.
         *
         * <p>When returning {@code true}, the armed state is cleared. When returning {@code false},
         * the armed state is cleared so the caller should commit a plain space and then call
         * {@link #armFirstSpace(long, int, int)} if the caret was collapsed and the field allows it.
         */
        boolean shouldConvertSecondSpace(long uptimeMs,
                                         int session,
                                         @Nullable int[] currentSelection,
                                         @Nullable CharSequence textBeforeCursor,
                                         boolean enabled,
                                         boolean isPasswordField) {
            if (!enabled || isPasswordField) {
                reset();
                return false;
            }
            if (currentSelection == null || currentSelection.length < 2
                    || currentSelection[0] < 0 || currentSelection[0] != currentSelection[1]) {
                reset();
                return false;
            }
            boolean sameSpot = lastSpaceUptimeMs >= 0L
                    && session == expectedSession
                    && currentSelection[0] == expectedCursorPos
                    && uptimeMs >= lastSpaceUptimeMs
                    && (uptimeMs - lastSpaceUptimeMs) <= DOUBLE_SPACE_WINDOW_MS;
            if (sameSpot && canConvertTrailingSpace(textBeforeCursor)) {
                reset();
                return true;
            }
            reset();
            return false;
        }

        /**
         * Allows replacing trailing single space with {@code ". "} only when preceded by
         * a letter or digit and not a double space, punctuation, URL, domain, decimal, or email.
         */
        static boolean canConvertTrailingSpace(@Nullable CharSequence textBefore) {
            if (textBefore == null || textBefore.length() < 2) {
                return false;
            }
            int len = textBefore.length();
            if (textBefore.charAt(len - 1) != ' ') {
                return false;
            }
            char prev = textBefore.charAt(len - 2);
            if (!Character.isLetterOrDigit(prev)) {
                return false;
            }
            // Walk back to the start of the preceding token to reject URLs / domains / emails / decimals
            int tokenStart = len - 2;
            while (tokenStart > 0 && !Character.isWhitespace(textBefore.charAt(tokenStart - 1))) {
                tokenStart--;
            }
            String token = textBefore.subSequence(tokenStart, len - 1).toString();
            if (token.contains("://")
                    || token.contains("@")
                    || token.contains("/")
                    || token.contains(".")) {
                return false;
            }
            return true;
        }
    }
}
