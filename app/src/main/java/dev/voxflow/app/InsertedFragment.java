package dev.voxflow.app;

/**
 * Finds the fragment the keyboard inserted right before the cursor.
 *
 * <p>An editor may drop the separator space the keyboard added: some trim
 * trailing whitespace, some do not keep a leading space. The fragment itself
 * must still be intact, so only the spaces at its edges may be missing. Never
 * return a bare separator, otherwise a retry would delete a space the user
 * typed.
 */
final class InsertedFragment {

    private InsertedFragment() {
    }

    /**
     * @return the exact part of {@code text} that ends {@code before}, or null
     *     when the cursor is not right after that fragment.
     */
    static String matchBeforeCursor(CharSequence before, String text) {
        if (before == null || text == null || text.isEmpty()) return null;
        // A bare separator carries no inserted words: deleting it would eat a
        // space the user typed themselves.
        if (text.trim().isEmpty()) return null;
        String visible = before.toString();
        if (visible.isEmpty()) return null;
        if (visible.endsWith(text)) return text;
        String noTrailing = stripTrailingSpaces(text);
        if (!noTrailing.isEmpty() && visible.endsWith(noTrailing)) return noTrailing;
        String noLeading = stripLeadingSpaces(text);
        if (!noLeading.isEmpty() && visible.endsWith(noLeading)) return noLeading;
        String noEdges = stripLeadingSpaces(noTrailing);
        if (!noEdges.isEmpty() && visible.endsWith(noEdges)) return noEdges;
        return null;
    }

    private static String stripTrailingSpaces(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == ' ') end--;
        return value.substring(0, end);
    }

    private static String stripLeadingSpaces(String value) {
        int start = 0;
        while (start < value.length() && value.charAt(start) == ' ') start++;
        return value.substring(start);
    }
}
