package dev.voxflow.app;

import android.text.InputType;

/**
 * Context-aware word-boundary spacing for inserted dictations (both offline and
 * streaming, before and after post-processing).
 */
final class DictationSpacing {

    private DictationSpacing() {
    }

    /**
     * Returns {@code false} for structured no-space text fields (passwords, URIs,
     * email addresses) where automatic boundary spaces would corrupt the value.
     */
    static boolean supportsAutoSpacing(int inputType) {
        if ((inputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) {
            return true;
        }
        switch (inputType & InputType.TYPE_MASK_VARIATION) {
            case InputType.TYPE_TEXT_VARIATION_PASSWORD:
            case InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD:
            case InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD:
            case InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS:
            case InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS:
            case InputType.TYPE_TEXT_VARIATION_URI:
                return false;
            default:
                return true;
        }
    }

    /**
     * Formats {@code text} with a single leading and/or trailing space only where
     * surrounding characters require word separation.
     */
    static String format(CharSequence before, String text, CharSequence after, boolean autoSpace) {
        if (text == null || text.isEmpty()) return "";
        if (!autoSpace) return text;
        return leadingSpace(before, text) + text + trailingSpace(text, after);
    }

    static String leadingSpace(CharSequence before, CharSequence text) {
        if (before == null || before.length() == 0 || text == null || text.length() == 0) {
            return "";
        }
        char prev = before.charAt(before.length() - 1);
        char first = text.charAt(0);
        if (Character.isWhitespace(prev) || Character.isWhitespace(first)) {
            return "";
        }
        if (isOpeningOrPrefix(prev) || isClosingOrPunctuation(first)) {
            return "";
        }
        if (isCjk(prev) && isCjk(first)) {
            return "";
        }
        return " ";
    }

    static String trailingSpace(CharSequence text, CharSequence after) {
        if (text == null || text.length() == 0) {
            return "";
        }
        char last = text.charAt(text.length() - 1);
        if (Character.isWhitespace(last)) {
            return "";
        }
        if (after == null || after.length() == 0) {
            return isCjk(last) ? "" : " ";
        }
        char next = after.charAt(0);
        if (Character.isWhitespace(next) || isClosingOrQuote(next)) {
            return "";
        }
        if (isCjk(last) && isCjk(next)) {
            return "";
        }
        return " ";
    }

    private static boolean isOpeningOrPrefix(char ch) {
        switch (ch) {
            case '(':
            case '[':
            case '{':
            case '«':
            case '\u201C': // “
            case '\u2018': // ‘
            case '/':
            case '@':
            case '#':
                return true;
            default:
                return false;
        }
    }

    private static boolean isClosingOrPunctuation(char ch) {
        switch (ch) {
            case ',':
            case '.':
            case '!':
            case '?':
            case ':':
            case ';':
            case ')':
            case ']':
            case '}':
            case '»':
            case '\u201D': // ”
            case '\u2019': // ’
            case '\u2026': // …
                return true;
            default:
                return false;
        }
    }

    private static boolean isClosingOrQuote(char ch) {
        return isClosingOrPunctuation(ch) || ch == '"' || ch == '\'';
    }

    private static boolean isCjk(char ch) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(ch);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B
                || block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                || block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
                || block == Character.UnicodeBlock.HIRAGANA
                || block == Character.UnicodeBlock.KATAKANA
                || block == Character.UnicodeBlock.HANGUL_SYLLABLES;
    }
}
