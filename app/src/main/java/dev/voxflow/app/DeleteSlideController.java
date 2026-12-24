package dev.voxflow.app;

/**
 * Pure-Java gesture and word-boundary helper for sliding left from the Backspace key
 * in {@link LetterKeyboardView} to select and delete whole words (inspired by Hex/Gboard).
 *
 * <p>Behavior:
 * <ul>
 *   <li>Tap or hold without dragging: normal single-character / repeat delete.</li>
 *   <li>Drag left past {@code startPx}: selects 1 word, then +1 word every {@code stepPx}.</li>
 *   <li>Drag back right: shrinks selection down to 0 words (cancel without deleting).</li>
 *   <li>Release with {@code words > 0}: deletes the selected range atomically.</li>
 * </ul>
 */
final class DeleteSlideController {
    private final float startPx;
    private final float stepPx;
    private final float cancelPx;
    private final float stillSlopPx;

    private float originX;
    private float farthestLeft;
    private float maxMoved;
    private int currentWords;

    DeleteSlideController(float startPx, float stepPx, float cancelPx, float stillSlopPx) {
        this.startPx = Math.max(1f, startPx);
        this.stepPx = Math.max(1f, stepPx);
        this.cancelPx = Math.max(1f, cancelPx);
        this.stillSlopPx = Math.max(1f, stillSlopPx);
    }

    void onDown(float rawX) {
        originX = rawX;
        farthestLeft = 0f;
        maxMoved = 0f;
        currentWords = 0;
    }

    /** Updates gesture state on MOVE and returns the number of whole words requested (0 = none/cancelled). */
    int onMove(float rawX) {
        float leftDistance = originX - rawX;
        if (leftDistance > farthestLeft) farthestLeft = leftDistance;
        float absMove = Math.abs(leftDistance);
        if (absMove > maxMoved) maxMoved = absMove;
        if (leftDistance < startPx) {
            currentWords = 0;
        } else {
            currentWords = ((int) ((leftDistance - startPx) / stepPx)) + 1;
        }
        return currentWords;
    }

    int currentWords() {
        return currentWords;
    }

    /** True while the finger has stayed still enough for normal hold-to-repeat backspace. */
    boolean isStill() {
        return maxMoved < stillSlopPx;
    }

    /** True when lifting with 0 words should still count as a single tap on backspace. */
    boolean isTap() {
        return farthestLeft < cancelPx;
    }

    /**
     * Computes the start index inside {@code textBeforeCursor} to select {@code wordCount}
     * whole words backward from the end of {@code textBeforeCursor}.
     *
     * <p>Trailing spaces/punctuation immediately before the cursor are absorbed with the word
     * preceding them (same feel as Option-Delete / Gboard delete slide).
     */
    static int selectStartForWords(String textBeforeCursor, int wordCount) {
        if (textBeforeCursor == null || textBeforeCursor.isEmpty() || wordCount <= 0) {
            return textBeforeCursor == null ? 0 : textBeforeCursor.length();
        }
        int pos = textBeforeCursor.length();
        for (int w = 0; w < wordCount && pos > 0; w++) {
            // Skip whitespace before the word (stop at newline boundary if it's the only thing left)
            while (pos > 0 && Character.isWhitespace(textBeforeCursor.charAt(pos - 1))) {
                char ch = textBeforeCursor.charAt(pos - 1);
                pos--;
                if (ch == '\n') {
                    // Treat a newline as a clean stopping boundary after consuming it
                    if (w == 0 && pos == textBeforeCursor.length() - 1) {
                        return pos;
                    }
                    break;
                }
            }
            if (pos <= 0) break;
            // Skip trailing punctuation attached to the word (e.g., "11:00," -> consumes ",")
            while (pos > 0 && !isWordChar(textBeforeCursor, pos - 1)
                    && !Character.isWhitespace(textBeforeCursor.charAt(pos - 1))) {
                pos--;
            }
            // Consume the word body itself (letters, digits, internal apostrophes/hyphens/colons)
            while (pos > 0 && isWordChar(textBeforeCursor, pos - 1)) {
                pos--;
            }
        }
        return Math.max(0, pos);
    }

    private static boolean isWordChar(String s, int idx) {
        char c = s.charAt(idx);
        if (Character.isLetterOrDigit(c) || c == '_' || Character.getType(c) == Character.NON_SPACING_MARK) {
            return true;
        }
        if ((c == '\'' || c == '\u2019' || c == '-' || c == ':')
                && idx > 0 && idx + 1 < s.length()
                && Character.isLetterOrDigit(s.charAt(idx - 1))
                && Character.isLetterOrDigit(s.charAt(idx + 1))) {
            return true;
        }
        return false;
    }
}
