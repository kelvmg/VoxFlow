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
    private float originY;
    private float farthestLeft;
    private float maxMoved;
    private int currentWords;
    private boolean horizontalEngaged;
    private boolean cancelled;

    DeleteSlideController(float startPx, float stepPx, float cancelPx, float stillSlopPx) {
        this.startPx = Math.max(1f, startPx);
        this.stepPx = Math.max(1f, stepPx);
        this.cancelPx = Math.max(1f, cancelPx);
        this.stillSlopPx = Math.max(1f, stillSlopPx);
    }

    void onDown(float rawX) {
        onDown(rawX, 0f);
    }

    void onDown(float rawX, float rawY) {
        originX = rawX;
        originY = rawY;
        farthestLeft = 0f;
        maxMoved = 0f;
        currentWords = 0;
        horizontalEngaged = false;
        cancelled = false;
    }

    /** Updates gesture state on MOVE (X-only overload kept for existing callers/tests). */
    int onMove(float rawX) {
        return onMove(rawX, originY);
    }

    /**
     * Updates gesture state on MOVE and returns the number of whole words requested
     * (0 = none/cancelled). Cancels cleanly when vertical movement dominates before
     * horizontal word-selection engages, even if both axes cross {@code startPx}
     * in the same MOVE event.
     */
    int onMove(float rawX, float rawY) {
        float leftDistance = originX - rawX;
        float dy = Math.abs(rawY - originY);
        float totalMove = (float) Math.hypot(leftDistance, dy);
        if (totalMove > maxMoved) maxMoved = totalMove;

        if (!cancelled && !horizontalEngaged && dy > startPx && dy > Math.abs(leftDistance)) {
            cancelled = true;
        }
        if (cancelled) {
            currentWords = 0;
            return 0;
        }
        if (leftDistance > farthestLeft) farthestLeft = leftDistance;
        if (leftDistance < startPx) {
            currentWords = 0;
        } else {
            horizontalEngaged = true;
            currentWords = ((int) ((leftDistance - startPx) / stepPx)) + 1;
        }
        return currentWords;
    }

    boolean isCancelled() {
        return cancelled;
    }

    int currentWords() {
        return currentWords;
    }

    /** True while the finger has stayed still enough for normal hold-to-repeat backspace. */
    boolean isStill() {
        return !cancelled && maxMoved < stillSlopPx;
    }

    /** True when lifting with 0 words should still count as a single tap on backspace. */
    boolean isTap() {
        return !cancelled && farthestLeft < cancelPx && maxMoved < cancelPx;
    }

    /**
     * Computes an absolute collapsed cursor offset from an editor's window offset
     * and selection bounds. Returns {@code -1} when coordinates are unavailable or
     * when a non-empty selection already exists.
     */
    static int computeAbsoluteCollapsedCursor(int startOffset, int selStart, int selEnd) {
        if (startOffset < 0 || selStart < 0 || selEnd < 0 || selStart != selEnd) {
            return -1;
        }
        return startOffset + selEnd;
    }

    /**
     * Verifies both the exact absolute selection coordinates AND the selected text
     * before committing a DeleteSlide deletion (prevents deleting an earlier identical
     * word occurrence if the editor shifted the selection between MOVE and UP).
     */
    static boolean verifySelectionRangeMatch(int expectedStart, int expectedEnd,
                                             String expectedText, int[] liveAbsSelection,
                                             CharSequence liveSelectedText) {
        if (expectedStart < 0 || expectedEnd <= expectedStart
                || expectedText == null || expectedText.isEmpty()
                || liveAbsSelection == null || liveAbsSelection.length < 2
                || liveSelectedText == null) {
            return false;
        }
        int liveStart = Math.min(liveAbsSelection[0], liveAbsSelection[1]);
        int liveEnd = Math.max(liveAbsSelection[0], liveAbsSelection[1]);
        return liveStart == expectedStart
                && liveEnd == expectedEnd
                && expectedText.contentEquals(liveSelectedText);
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
