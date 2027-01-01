package dev.voxflow.app;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.Space;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * VoxFlow A2 letter keyboard aligned to the shared 232 dp IME shell.
 * Keeps the emoji anchor fixed at (73 dp, 28 dp from bottom), places #+= at the
 * end of the digit row, splits digits 1..6 | 7..0 ? [split] [#+=] on wide screens,
 * and shows post-processing cancel / recovery on the bottom-left key without covering digits.
 */
public final class LetterKeyboardView extends LinearLayout {
    public interface Listener {
        void type(String text);
        void backspace();
        void enter();
        void voice();
        void moveCursor(int steps);
        default void openSettings() {}
        default void cancelProcessing() {}
        default void openRecovery() {}
        default void onOverlayStateChanged() {}
        default void deleteSlideSelect(int wordCount) {}
        default void deleteSlideCommit(int wordCount) {}
        default void deleteSlideCancel() {}
        default boolean switchSystemKeyboard() { return false; }
        default void openTools() {}
    }

    static final int MODE_NORMAL = 0;
    static final int MODE_PROCESSING = 1;
    static final int MODE_RECOVERY = 2;

    /**
     * Pure-Java three-state Shift / Caps Lock state machine:
     * {@link #OFF} -> {@link #ONCE} -> {@link #LOCKED} on fast double-tap,
     * with auto-capitalization preserving active Caps Lock until {@link #reset()}.
     */
    static final class ShiftState {
        static final int OFF = 0;
        static final int ONCE = 1;
        static final int LOCKED = 2;
        static final long DOUBLE_TAP_WINDOW_MS = 350L;

        private int mode = OFF;
        private long lastShiftTapMs = -1L;

        int mode() {
            return mode;
        }

        boolean isUppercase() {
            return mode != OFF;
        }

        boolean isLocked() {
            return mode == LOCKED;
        }

        int onShiftTap(long uptimeMs) {
            if (mode == LOCKED) {
                mode = OFF;
                lastShiftTapMs = -1L;
                return mode;
            }
            if (lastShiftTapMs >= 0L && uptimeMs >= lastShiftTapMs
                    && (uptimeMs - lastShiftTapMs) <= DOUBLE_TAP_WINDOW_MS) {
                mode = LOCKED;
                lastShiftTapMs = -1L;
                return mode;
            }
            mode = (mode == OFF) ? ONCE : OFF;
            lastShiftTapMs = uptimeMs;
            return mode;
        }

        int onCharacterTyped() {
            lastShiftTapMs = -1L;
            if (mode == ONCE) {
                mode = OFF;
            }
            return mode;
        }

        int setAutoUppercase(boolean uppercase) {
            if (mode == LOCKED) {
                return mode;
            }
            lastShiftTapMs = -1L;
            mode = uppercase ? ONCE : OFF;
            return mode;
        }

        int reset() {
            mode = OFF;
            lastShiftTapMs = -1L;
            return mode;
        }
    }

    static final String[] RUSSIAN_11 = {"йцукенгшщзх", "фывапролджэ", "ячсмитьбю"};
    static final String[] RUSSIAN_12 = {"йцукенгшщзхъ", "фывапролджэ", "ячсмитьбю"};
    private static final String[] ENGLISH = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    static final String[] SYMBOLS = {"-_«»/:;'\"()?", "@#₽$%&*+=|^!", ",№€[]{}~\\<>"};
    static final String[] TOP_NUMBERS = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "0"};
    static final String[] SPLIT_DIGITS_LEFT = {"1", "2", "3", "4", "5"};
    static final String[] SPLIT_DIGITS_RIGHT = {"6", "7", "8", "9", "0"};
    static final String[] PUNCTUATION_POPUP_ITEMS = {",", "?", "!", ":", ";", "«»"};
    private static final String WIDE_GLYPHS = "ЩШЮЖЫФWMWщшюжыф";

    private static final int FILL = LayoutParams.MATCH_PARENT;
    private static final float LETTER_CAP_SP = 26f;
    private static final float SYMBOL_NORMAL_SP = 24f;
    private static final float SYMBOL_COMPACT_SP = 21f;
    private static final float NUMBER_NORMAL_SP = 23f;
    private static final float NUMBER_COMPACT_SP = 19f;
    private static final float KEY_RADIUS_DP = 9f;
    private static final float BOTTOM_KEY_RADIUS_DP = 11f;
    private static final int SPLIT_GAP_DP = 64;
    private static final long DELETE_REPEAT_MS = 50L;

    private final Listener listener;
    private final SharedPreferences prefs;
    private final int panelBg;
    private final int keyFill;
    private final int actionFill;
    private final int accentFill;
    private final int accentOutline;
    private final int ink;
    private final int secondaryInk;
    private final int accentInk;
    private final int selectedColor;
    private final int selectedBg;
    private final int pressedColor;
    private final int recoveryFill;
    private final int recoveryInk;
    private final int aiStart;
    private final int aiEnd;
    private final int aiArc;
    private final int aiIcon;

    private int measuredWidthDp = 390;
    private boolean wide;
    private boolean preferSplit;
    private boolean english;
    private boolean compactRussian11;
    private boolean keyPreviewEnabled;
    private boolean passwordMode;
    private boolean noPersonalizedLearning;
    private int oneHandedMode;
    private final ShiftState shiftState = new ShiftState();
    private boolean symbols;
    private boolean emojiOpen;
    private int enterImeOptions = 0;

    private int voiceKeyMode = MODE_NORMAL;
    private int deferredVoiceKeyMode = -1;
    private boolean voiceKeyPressed;
    private ModeActionKey voiceKeyView;
    private ImageButton enterKeyView;
    private PopupWindow keyPreviewPopup;
    private TextView keyPreviewText;
    private PopupWindow punctPopup;
    private Runnable activePunctLongPress;
    private final List<Button> letterKeys = new ArrayList<>();
    private final List<Button> digitKeys = new ArrayList<>();
    private final List<SpaceSwipeController> spaceControllers = new ArrayList<>();
    private final List<View> spaceViews = new ArrayList<>();
    private final Paint labelMeasure = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Handler repeatHandler = new Handler(Looper.getMainLooper());
    private Runnable activeDeleteRepeat;

    public LetterKeyboardView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        prefs = context.getSharedPreferences("letter_keyboard", Context.MODE_PRIVATE);
        preferSplit = prefs.getBoolean("split", true);
        english = prefs.getBoolean("english", false);
        compactRussian11 = ImeKeyboardPrefs.isCompactRussian11(context);
        keyPreviewEnabled = ImeKeyboardPrefs.isKeyPreviewEnabled(context);
        oneHandedMode = ImeKeyboardPrefs.getOneHandedMode(context);

        panelBg = context.getColor(R.color.ime_panel_bg);
        keyFill = context.getColor(R.color.ime_key_letter_fill);
        actionFill = context.getColor(R.color.ime_key_action_fill);
        accentFill = context.getColor(R.color.ime_accent);
        accentOutline = context.getColor(R.color.ime_accent_outline);
        ink = context.getColor(R.color.ime_text);
        secondaryInk = context.getColor(R.color.ime_text_secondary);
        accentInk = context.getColor(R.color.ime_on_accent);
        selectedColor = context.getColor(R.color.ime_selected);
        selectedBg = context.getColor(R.color.ime_selected_bg);
        pressedColor = context.getColor(R.color.ime_pressed);
        recoveryFill = context.getColor(R.color.ime_recovery_fill);
        recoveryInk = context.getColor(R.color.ime_recovery_ink);
        aiStart = context.getColor(R.color.pad_ai_start);
        aiEnd = context.getColor(R.color.pad_ai_end);
        aiArc = context.getColor(R.color.pad_ai_arc);
        aiIcon = context.getColor(R.color.pad_ai_icon);

        setOrientation(VERTICAL);
        setBackgroundColor(panelBg);
        // Key order (Russian/English) is independent of UI locale.
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setPadding(dp(6), dp(5), dp(6), dp(6));
        setBaselineAligned(false);
    }

    /** Returns whether the A2 emoji grid is currently visible. */
    public boolean isEmojiOpen() {
        return emojiOpen;
    }

    /** Closes the A2 emoji grid if open; returns true when consumed. */
    public boolean closeEmojiIfOpen() {
        if (!emojiOpen) return false;
        emojiOpen = false;
        rebuild();
        return true;
    }

    /** End an in-flight press or repeat before the IME changes editors or hides this panel. */
    public void cancelGestures() {
        stopDeleteRepeat();
        dismissKeyPreview();
        dismissPunctPopup();
        for (int i = 0; i < spaceControllers.size(); i++) {
            spaceControllers.get(i).cancelGesture(spaceViews.get(i));
        }
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        dispatchTouchEvent(cancel);
        cancel.recycle();
        cancelPendingInputEvents();
    }

    /** Re-reads keyboard preferences (11-key RU, key preview, one-handed mode) and rebuilds if changed. */
    void refreshPrefs() {
        boolean nextCompact11 = ImeKeyboardPrefs.isCompactRussian11(getContext());
        boolean nextPreview = ImeKeyboardPrefs.isKeyPreviewEnabled(getContext());
        int nextOneHand = ImeKeyboardPrefs.getOneHandedMode(getContext());
        boolean needRebuild = nextCompact11 != compactRussian11 || nextOneHand != oneHandedMode;
        compactRussian11 = nextCompact11;
        keyPreviewEnabled = nextPreview;
        oneHandedMode = nextOneHand;
        if (!keyPreviewEnabled || passwordMode) {
            dismissKeyPreview();
        }
        if (needRebuild && getChildCount() > 0) {
            rebuild();
        }
    }

    /**
     * Suppresses floating key previews in password fields and disables MRU emoji
     * history persistence in password / {@code IME_FLAG_NO_PERSONALIZED_LEARNING} fields
     * without altering the user's saved preferences.
     */
    void setEditorPrivacy(boolean isPassword, boolean noLearning) {
        boolean privacyChanged = passwordMode != isPassword || noPersonalizedLearning != noLearning;
        passwordMode = isPassword;
        noPersonalizedLearning = noLearning;
        if (passwordMode) {
            dismissKeyPreview();
        }
        if (privacyChanged && emojiOpen && getChildCount() > 0) {
            rebuild();
        }
    }

    int getOneHandedMode() {
        return oneHandedMode;
    }

    void setOneHandedMode(int mode) {
        int safe = (mode == ImeKeyboardPrefs.ONE_HAND_LEFT || mode == ImeKeyboardPrefs.ONE_HAND_RIGHT)
                ? mode : ImeKeyboardPrefs.ONE_HAND_OFF;
        if (oneHandedMode == safe) return;
        oneHandedMode = safe;
        ImeKeyboardPrefs.setOneHandedMode(getContext(), safe);
        if (getChildCount() > 0) {
            rebuild();
        }
    }

    /** Maps horizontal drag distance from the '.' key to an index in {@link #PUNCTUATION_POPUP_ITEMS}. */
    static int resolvePunctuationPopupIndex(float dxFromOriginPx, float stepPx, int count) {
        if (count <= 1) return 0;
        float leftDist = Math.max(0f, -dxFromOriginPx);
        int idx = Math.round(leftDist / Math.max(1f, stepPx));
        return Math.max(0, Math.min(count - 1, idx));
    }

    void leavePanel() {
        resetCapsLock();
        if (emojiOpen) {
            emojiOpen = false;
            rebuild();
            listener.onOverlayStateChanged();
        } else {
            cancelGestures();
        }
    }

    /** Clears explicit Caps Lock when the IME leaves A2 or moves to a different editor field. */
    void resetCapsLock() {
        if (!shiftState.isLocked()) return;
        shiftState.reset();
        refreshShiftAndLetters();
    }

    public void setUppercase(boolean value) {
        int before = shiftState.mode();
        int after = shiftState.setAutoUppercase(value);
        if (before == after) return;
        refreshShiftAndLetters();
    }

    private void onShiftPressed() {
        int before = shiftState.mode();
        int after = shiftState.onShiftTap(SystemClock.uptimeMillis());
        if (before == after) return;
        refreshShiftAndLetters();
    }

    private void refreshShiftAndLetters() {
        for (Button key : letterKeys) bindLetterCase(key, (String) key.getTag());
        ImageButton shift = findViewById(R.id.letter_shift);
        if (shift != null) updateShift(shift);
    }

    /** Updates the Enter key glyph and accessible description for the current EditorInfo. */
    void setEnterImeOptions(int imeOptions) {
        if (enterImeOptions == imeOptions && enterKeyView != null) return;
        enterImeOptions = imeOptions;
        if (enterKeyView != null) {
            applyEnterIcon(enterKeyView, imeOptions);
        }
    }

    /**
     * Switches the bottom-left key between normal Rhythm dictation, purple cancel
     * with progress arc (background post-processing), and amber recovery warning
     * (post-processing or translation failure while on letters). Never covers digits.
     */
    void setVoiceKeyMode(int mode) {
        if (voiceKeyMode == mode && deferredVoiceKeyMode == -1) return;
        if (voiceKeyPressed) {
            deferredVoiceKeyMode = mode;
            return;
        }
        deferredVoiceKeyMode = -1;
        voiceKeyMode = mode;
        applyVoiceKeyMode();
    }

    int getVoiceKeyMode() {
        return voiceKeyMode;
    }

    /** Returns {@code true} when pressing Enter should invoke {@code performEditorAction}. */
    static boolean shouldPerformEditorAction(int imeOptions) {
        if ((imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) return false;
        int action = imeOptions & EditorInfo.IME_MASK_ACTION;
        return action == EditorInfo.IME_ACTION_GO
                || action == EditorInfo.IME_ACTION_SEARCH
                || action == EditorInfo.IME_ACTION_SEND
                || action == EditorInfo.IME_ACTION_NEXT
                || action == EditorInfo.IME_ACTION_DONE
                || action == EditorInfo.IME_ACTION_PREVIOUS;
    }

    /** Returns the shared Enter icon drawable matching tokens.json enterIcons. */
    static int enterIconForOptions(int imeOptions) {
        int action = imeOptions & EditorInfo.IME_MASK_ACTION;
        boolean noAction = (imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0;
        if (noAction) return R.drawable.vf_return;
        switch (action) {
            case EditorInfo.IME_ACTION_SEARCH:
                return R.drawable.vf_search;
            case EditorInfo.IME_ACTION_SEND:
                return R.drawable.vf_send;
            case EditorInfo.IME_ACTION_NEXT:
            case EditorInfo.IME_ACTION_GO:
                return R.drawable.vf_forward;
            case EditorInfo.IME_ACTION_DONE:
                return R.drawable.vf_check;
            case EditorInfo.IME_ACTION_PREVIOUS:
                return R.drawable.vf_left;
            default:
                return R.drawable.vf_return;
        }
    }

    /** Returns the accessible action label matching the active EditorInfo Enter action. */
    static int enterLabelForOptions(int imeOptions) {
        int action = imeOptions & EditorInfo.IME_MASK_ACTION;
        boolean noAction = (imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0;
        if (noAction) return R.string.ime_enter;
        switch (action) {
            case EditorInfo.IME_ACTION_SEARCH:
                return R.string.ime_enter_search;
            case EditorInfo.IME_ACTION_SEND:
                return R.string.ime_enter_send;
            case EditorInfo.IME_ACTION_NEXT:
                return R.string.ime_enter_next;
            case EditorInfo.IME_ACTION_GO:
                return R.string.ime_enter_go;
            case EditorInfo.IME_ACTION_DONE:
                return R.string.ime_enter_done;
            case EditorInfo.IME_ACTION_PREVIOUS:
                return R.string.ime_enter_previous;
            default:
                return R.string.ime_enter;
        }
    }

    private void applyEnterIcon(ImageView view, int imeOptions) {
        view.setImageResource(enterIconForOptions(imeOptions));
        view.setContentDescription(getResources().getString(enterLabelForOptions(imeOptions)));
    }

    private boolean oneHandedActive() {
        return !wide && oneHandedMode != ImeKeyboardPrefs.ONE_HAND_OFF;
    }

    private boolean compact() {
        return measuredWidthDp < 360 || oneHandedActive();
    }

    private float letterGapDp() {
        if (wide) return 4f;
        if (oneHandedActive()) return 2f;
        if (measuredWidthDp <= 320) return 2f;
        if (measuredWidthDp >= 390) return 3f;
        return 2f + (measuredWidthDp - 320f) / 70f;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int widthPx = MeasureSpec.getSize(widthSpec);
        float density = getResources().getDisplayMetrics().density;
        int widthDp = widthPx > 0 ? Math.round(widthPx / density) : 390;
        boolean isWide = widthDp >= 600;
        boolean widthChanged = Math.abs(widthDp - measuredWidthDp) >= 2;
        if (wide != isWide || widthChanged || getChildCount() == 0) {
            measuredWidthDp = widthDp;
            wide = isWide;
            rebuild();
        }
        int height = resolveSize(getResources().getDimensionPixelSize(R.dimen.ime_panel_height), heightSpec);
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        fitUniformRowSizes();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopDeleteRepeat();
        dismissKeyPreview();
        dismissPunctPopup();
        super.onDetachedFromWindow();
    }

    private void stopDeleteRepeat() {
        if (activeDeleteRepeat != null) {
            repeatHandler.removeCallbacks(activeDeleteRepeat);
            activeDeleteRepeat = null;
        }
    }

    private void rebuild() {
        if (getChildCount() > 0) cancelGestures();
        removeAllViews();
        letterKeys.clear();
        digitKeys.clear();
        spaceControllers.clear();
        spaceViews.clear();
        voiceKeyView = null;
        enterKeyView = null;

        LinearLayout target = this;
        if (oneHandedActive()) {
            LinearLayout shell = horizontal();
            LinearLayout rail = buildOneHandedRail();
            LinearLayout kbCol = new LinearLayout(getContext());
            kbCol.setOrientation(VERTICAL);
            kbCol.setBaselineAligned(false);
            LayoutParams railLp = new LayoutParams(dp(58), FILL);
            LayoutParams kbLp = new LayoutParams(0, FILL, 1f);
            if (oneHandedMode == ImeKeyboardPrefs.ONE_HAND_RIGHT) {
                railLp.setMarginEnd(dp(6));
                shell.addView(rail, railLp);
                shell.addView(kbCol, kbLp);
            } else {
                railLp.setMarginStart(dp(6));
                shell.addView(kbCol, kbLp);
                shell.addView(rail, railLp);
            }
            addView(shell, new LayoutParams(FILL, FILL));
            target = kbCol;
        }
        addTopBar(target);
        addMiddleArea(target);
        addControls(target);
        applyVoiceKeyMode();
    }

    private LinearLayout buildOneHandedRail() {
        LinearLayout rail = new LinearLayout(getContext());
        rail.setOrientation(VERTICAL);
        rail.setGravity(Gravity.CENTER);
        rail.setBaselineAligned(false);

        int btnSize = dp(42);
        int gap = dp(10);

        ImageButton flip = iconKey(
                oneHandedMode == ImeKeyboardPrefs.ONE_HAND_RIGHT ? R.drawable.vf_left : R.drawable.vf_right,
                R.id.letter_one_hand_flip,
                R.string.ime_one_hand_flip,
                () -> setOneHandedMode(oneHandedMode == ImeKeyboardPrefs.ONE_HAND_RIGHT
                        ? ImeKeyboardPrefs.ONE_HAND_LEFT
                        : ImeKeyboardPrefs.ONE_HAND_RIGHT));
        paintKey(flip, actionFill, ink, BOTTOM_KEY_RADIUS_DP);
        rail.addView(flip, new LayoutParams(btnSize, btnSize));

        ImageButton expand = iconKey(
                R.drawable.vf_split,
                R.id.letter_one_hand_expand,
                R.string.ime_one_hand_expand,
                () -> setOneHandedMode(ImeKeyboardPrefs.ONE_HAND_OFF));
        paintKey(expand, actionFill, selectedColor, BOTTOM_KEY_RADIUS_DP);
        LayoutParams expandLp = new LayoutParams(btnSize, btnSize);
        expandLp.topMargin = gap;
        rail.addView(expand, expandLp);

        ImageButton tools = iconKey(
                R.drawable.vf_list,
                R.id.letter_one_hand_tools,
                R.string.ime_tools_open,
                listener::openTools);
        paintKey(tools, actionFill, ink, BOTTOM_KEY_RADIUS_DP);
        LayoutParams toolsLp = new LayoutParams(btnSize, btnSize);
        toolsLp.topMargin = gap;
        rail.addView(tools, toolsLp);

        return rail;
    }

    private void addTopBar(LinearLayout parent) {
        LinearLayout bar = horizontal();
        bar.setId(R.id.letter_top_bar);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int barHeightDp = oneHandedActive() ? 38 : 44;
        LayoutParams barLp = new LayoutParams(FILL, dp(barHeightDp));
        barLp.bottomMargin = dp(4);
        parent.addView(bar, barLp);

        Button symKey = textKey(symbols ? (english ? "ABC" : "АБВ") : "#+=", 14, true, () -> {
            boolean wasEmojiOpen = emojiOpen;
            emojiOpen = false;
            symbols = !symbols;
            rebuild();
            if (wasEmojiOpen) {
                listener.onOverlayStateChanged();
            }
        });
        describe(symKey, R.id.letter_symbols,
                symbols ? R.string.letter_to_letters : R.string.letter_to_numbers);
        symKey.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        paintKey(symKey, actionFill, ink, KEY_RADIUS_DP);

        ImageButton splitKey = null;
        if (wide) {
            splitKey = iconKey(R.drawable.vf_split, R.id.letter_layout,
                    divided() ? R.string.letter_merged : R.string.letter_split, () -> {
                        preferSplit = !preferSplit;
                        prefs.edit().putBoolean("split", preferSplit).apply();
                        rebuild();
                    });
            splitKey.setSelected(divided());
            paintKey(splitKey, actionFill, divided() ? selectedColor : ink, KEY_RADIUS_DP);
        }

        int gapPx = dp(letterGapDp());
        if (divided()) {
            LinearLayout left = horizontal();
            LinearLayout right = horizontal();
            bar.addView(left, new LayoutParams(0, FILL, 1f));
            bar.addView(new Space(getContext()), new LayoutParams(dp(SPLIT_GAP_DP), FILL));
            bar.addView(right, new LayoutParams(0, FILL, 1f));

            for (int i = 0; i < SPLIT_DIGITS_LEFT.length; i++) {
                Button k = digitKey(SPLIT_DIGITS_LEFT[i]);
                LayoutParams lp = new LayoutParams(0, FILL, 1f);
                if (i > 0) lp.setMarginStart(gapPx);
                left.addView(k, lp);
            }
            for (int i = 0; i < SPLIT_DIGITS_RIGHT.length; i++) {
                Button k = digitKey(SPLIT_DIGITS_RIGHT[i]);
                LayoutParams lp = new LayoutParams(0, FILL, 1f);
                if (i > 0) lp.setMarginStart(gapPx);
                right.addView(k, lp);
            }
            if (splitKey != null) {
                LayoutParams splitLp = new LayoutParams(dp(44), FILL);
                splitLp.setMarginStart(gapPx);
                right.addView(splitKey, splitLp);
            }
            LayoutParams symLp = new LayoutParams(dp(40), FILL);
            symLp.setMarginStart(gapPx);
            right.addView(symKey, symLp);
        } else {
            for (int i = 0; i < TOP_NUMBERS.length; i++) {
                Button k = digitKey(TOP_NUMBERS[i]);
                LayoutParams lp = new LayoutParams(0, FILL, 1f);
                if (i > 0) lp.setMarginStart(gapPx);
                bar.addView(k, lp);
            }
            if (splitKey != null) {
                LayoutParams splitLp = new LayoutParams(dp(44), FILL);
                splitLp.setMarginStart(gapPx);
                bar.addView(splitKey, splitLp);
            }
            LayoutParams symLp = new LayoutParams(dp(40), FILL);
            symLp.setMarginStart(gapPx);
            bar.addView(symKey, symLp);
        }
    }

    private Button digitKey(String value) {
        float targetSp = compact() ? NUMBER_COMPACT_SP : NUMBER_NORMAL_SP;
        Button key = textKey(value, targetSp, false, () -> typeCharacter(value));
        key.setTypeface(Typeface.SANS_SERIF);
        key.setPadding(dp(1), 0, dp(1), 0);
        paintKey(key, actionFill, ink, KEY_RADIUS_DP);
        attachKeyPreviewTouch(key);
        digitKeys.add(key);
        return key;
    }

    private void addMiddleArea(LinearLayout parent) {
        LinearLayout middle = new LinearLayout(getContext());
        middle.setOrientation(VERTICAL);
        middle.setBaselineAligned(false);
        LayoutParams middleLp = new LayoutParams(FILL, 0, 1f);
        middleLp.bottomMargin = dp(4);
        parent.addView(middle, middleLp);

        if (emojiOpen) {
            LinearLayout palette = new LinearLayout(getContext());
            LayoutParams palLp = new LayoutParams(FILL, FILL);
            palLp.topMargin = dp(4);
            middle.addView(palette, palLp);
            EmojiPalette.populate(palette, divided(), compact(),
                    !passwordMode && !noPersonalizedLearning, emoji -> {
                        listener.type(emoji);
                        if (closeEmojiIfOpen()) {
                            listener.onOverlayStateChanged();
                        }
                    });
        } else {
            addCharacterRows(middle);
        }
    }

    private void addCharacterRows(LinearLayout container) {
        String[] ruRows = compactRussian11 ? RUSSIAN_11 : RUSSIAN_12;
        String[] rows = symbols ? SYMBOLS : english ? ENGLISH : ruRows;
        int rowGap = dp(4);
        for (int rowIndex = 0; rowIndex < rows.length; rowIndex++) {
            String line = rows[rowIndex];
            List<View> keys = new ArrayList<>();
            boolean last = rowIndex == rows.length - 1;
            if (last && !symbols) {
                ImageButton shift = iconKey(R.drawable.vf_up, R.id.letter_shift,
                        shiftState.isUppercase() ? R.string.letter_lower : R.string.letter_upper,
                        this::onShiftPressed);
                updateShift(shift);
                keys.add(shift);
            }
            for (int i = 0; i < line.length(); i++) {
                String value = line.substring(i, i + 1);
                keys.add(character(value));
            }
            if (last) keys.add(deleteKey());
            int middle = divided() ? (keys.size() + 1) / 2 : keys.size();
            addCharacterRow(container, keys.subList(0, middle), keys.subList(middle, keys.size()),
                    rowIndex > 0 ? rowGap : 0);
        }
    }

    private boolean divided() {
        return wide && preferSplit;
    }

    private void addCharacterRow(LinearLayout container, List<View> left, List<View> right, int topMargin) {
        LinearLayout row = horizontal();
        LayoutParams rowLp = new LayoutParams(FILL, 0, 1f);
        rowLp.topMargin = topMargin;
        container.addView(row, rowLp);
        int gapPx = dp(letterGapDp());
        if (divided()) {
            LinearLayout first = horizontal(), second = horizontal();
            row.addView(first, new LayoutParams(0, FILL, 1f));
            row.addView(new Space(getContext()), new LayoutParams(dp(SPLIT_GAP_DP), FILL));
            row.addView(second, new LayoutParams(0, FILL, 1f));
            addRowKeys(first, left, gapPx);
            addRowKeys(second, right, gapPx);
        } else {
            addRowKeys(row, left, gapPx);
        }
    }

    private void addRowKeys(LinearLayout parent, List<View> keys, int gapPx) {
        for (int i = 0; i < keys.size(); i++) {
            View key = keys.get(i);
            boolean isActionWeight = key.getId() == R.id.letter_shift || key.getId() == R.id.letter_delete;
            float weight = isActionWeight && !symbols ? 1.32f : 1f;
            LayoutParams lp = new LayoutParams(0, FILL, weight);
            if (i > 0) lp.setMarginStart(gapPx);
            parent.addView(key, lp);
        }
    }

    private LinearLayout horizontal() {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        row.setBaselineAligned(false);
        return row;
    }

    /**
     * Unified 44 dp bottom bar matching tokens.json coordinates:
     * [Rhythm/Cancel/Warn 44] [Emoji 38 @ center x=73] [Globe 38] [Space] [Punct/Del 34|36] [Enter 44].
     */
    private void addControls(LinearLayout parent) {
        LinearLayout bar = horizontal();
        bar.setId(R.id.letter_bottom_bar);
        int bottomHeight = getResources().getDimensionPixelSize(R.dimen.ime_bottom_bar_height);
        parent.addView(bar, new LayoutParams(FILL, bottomHeight));

        List<View> left = new ArrayList<>(), right = new ArrayList<>();
        int footGap = dp(4);

        voiceKeyView = new ModeActionKey(getContext());
        voiceKeyView.setId(R.id.letter_voice);
        left.add(bottomFixed(voiceKeyView, 44, footGap));

        ImageButton emoji = iconKey(R.drawable.vf_emoji, R.id.letter_emoji,
                emojiOpen ? R.string.letter_close_emoji : R.string.ime_emojis, () -> {
                    emojiOpen = !emojiOpen;
                    rebuild();
                    listener.onOverlayStateChanged();
                });
        emoji.setSelected(emojiOpen);
        paintEmojiKey(emoji, emojiOpen);
        left.add(bottomFixed(emoji, 38, footGap));

        ImageButton language = iconKey(R.drawable.vf_globe, R.id.letter_language,
                english ? R.string.letter_to_ru : R.string.letter_to_en, () -> {
                    boolean wasEmojiOpen = emojiOpen;
                    emojiOpen = false;
                    english = !english;
                    prefs.edit().putBoolean("english", english).apply();
                    rebuild();
                    if (wasEmojiOpen) {
                        listener.onOverlayStateChanged();
                    }
                });
        String switchKeyboardLabel = getResources().getString(R.string.letter_switch_system_keyboard);
        language.setTooltipText(switchKeyboardLabel);
        language.setHapticFeedbackEnabled(false);
        language.setOnLongClickListener(v -> {
            if (listener.switchSystemKeyboard()) {
                Haptics.cursorTick(v);
            }
            return true;
        });
        ViewCompat.setAccessibilityDelegate(language, new androidx.core.view.AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.addAction(new AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_LONG_CLICK, switchKeyboardLabel));
            }
        });
        paintKey(language, actionFill, ink, BOTTOM_KEY_RADIUS_DP);
        left.add(bottomFixed(language, 38, footGap));

        left.add(spaceKey(divided() ? 0 : footGap));

        if (divided()) {
            right.add(spaceKey(footGap));
        }

        int punctWidthDp = compact() ? 34 : 36;
        if (emojiOpen) {
            ImageButton del = deleteKey();
            paintKey(del, actionFill, ink, BOTTOM_KEY_RADIUS_DP);
            right.add(bottomFixed(del, punctWidthDp, footGap));
        } else {
            Button period = character(".");
            period.setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f);
            period.setPadding(0, 0, dp(2), dp(6));
            paintKey(period, keyFill, ink, BOTTOM_KEY_RADIUS_DP);
            attachPunctuationPopup(period);
            right.add(bottomFixed(period, punctWidthDp, footGap));
        }

        enterKeyView = iconKey(enterIconForOptions(enterImeOptions), R.id.letter_enter,
                enterLabelForOptions(enterImeOptions), listener::enter);
        paintKey(enterKeyView, actionFill, ink, BOTTOM_KEY_RADIUS_DP);
        right.add(bottomFixed(enterKeyView, 44, 0));

        if (divided()) {
            LinearLayout first = horizontal(), second = horizontal();
            bar.addView(first, new LayoutParams(0, FILL, 1f));
            bar.addView(new Space(getContext()), new LayoutParams(dp(SPLIT_GAP_DP), FILL));
            bar.addView(second, new LayoutParams(0, FILL, 1f));
            for (View key : left) first.addView(key);
            for (View key : right) second.addView(key);
        } else {
            for (View key : left) bar.addView(key);
            for (View key : right) bar.addView(key);
        }
    }

    private void applyVoiceKeyMode() {
        if (voiceKeyView == null) return;
        voiceKeyView.bindMode(voiceKeyMode);
    }

    private Button character(String value) {
        float initialSp = symbols
                ? (compact() ? SYMBOL_COMPACT_SP : SYMBOL_NORMAL_SP)
                : (compact() ? 21f : LETTER_CAP_SP);
        Button key = textKey(value, initialSp, false, () -> typeCharacter(cased(value)));
        key.setTypeface(Typeface.SANS_SERIF);
        key.setPadding(dp(1), 0, dp(1), 0);
        if (Character.isLetter(value.charAt(0)) || symbols) {
            letterKeys.add(key);
            key.setTag(value);
            if (Character.isLetter(value.charAt(0))) {
                bindLetterCase(key, value);
            }
            attachKeyPreviewTouch(key);
        }
        return key;
    }

    /**
     * Computes one uniform font size across all letter keys from the narrowest key
     * and the widest Russian/English uppercase/lowercase glyph (cap 26 sp).
     */
    private void fitUniformRowSizes() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        if (!letterKeys.isEmpty()) {
            int narrowestW = Integer.MAX_VALUE;
            int minH = Integer.MAX_VALUE;
            for (Button key : letterKeys) {
                int w = key.getWidth() - key.getPaddingLeft() - key.getPaddingRight();
                int h = key.getHeight();
                if (w > 0 && w < narrowestW) narrowestW = w;
                if (h > 0 && h < minH) minH = h;
            }
            if (narrowestW < Integer.MAX_VALUE && minH < Integer.MAX_VALUE) {
                float capSp = symbols
                        ? (compact() ? SYMBOL_COMPACT_SP : SYMBOL_NORMAL_SP)
                        : LETTER_CAP_SP;
                float maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, capSp, dm);
                labelMeasure.setTypeface(Typeface.SANS_SERIF);
                labelMeasure.setTextSize(100f);
                float maxAdvance = 0.6f;
                if (symbols) {
                    for (Button key : letterKeys) {
                        CharSequence t = key.getText();
                        if (t != null && t.length() > 0) {
                            maxAdvance = Math.max(maxAdvance, labelMeasure.measureText(t, 0, t.length()) / 100f);
                        }
                    }
                } else {
                    for (int i = 0; i < WIDE_GLYPHS.length(); i++) {
                        maxAdvance = Math.max(maxAdvance,
                                labelMeasure.measureText(WIDE_GLYPHS, i, i + 1) / 100f);
                    }
                }
                float clearancePx = 1.75f * dm.density;
                float fitW = Math.max(1f, narrowestW - clearancePx) / maxAdvance;
                float fitH = minH * 0.72f;
                float chosenPx = (float) Math.floor(Math.min(maxPx, Math.min(fitW, fitH)));
                float minPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, dm);
                chosenPx = Math.max(minPx, chosenPx);
                for (Button key : letterKeys) {
                    if (Math.abs(key.getTextSize() - chosenPx) >= 0.5f) {
                        key.setTextSize(TypedValue.COMPLEX_UNIT_PX, chosenPx);
                        remeasureKeyInPlace(key);
                    }
                }
            }
        }
        if (!digitKeys.isEmpty()) {
            int narrowestW = Integer.MAX_VALUE;
            int minH = Integer.MAX_VALUE;
            for (Button key : digitKeys) {
                int w = key.getWidth() - key.getPaddingLeft() - key.getPaddingRight();
                int h = key.getHeight();
                if (w > 0 && w < narrowestW) narrowestW = w;
                if (h > 0 && h < minH) minH = h;
            }
            if (narrowestW < Integer.MAX_VALUE && minH < Integer.MAX_VALUE) {
                float capSp = compact() ? NUMBER_COMPACT_SP : NUMBER_NORMAL_SP;
                float maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, capSp, dm);
                labelMeasure.setTypeface(Typeface.SANS_SERIF);
                labelMeasure.setTextSize(100f);
                float digitW = Math.max(labelMeasure.measureText("0"), labelMeasure.measureText("?")) / 100f;
                float fitW = Math.max(1f, narrowestW - 2f * dm.density) / digitW;
                float fitH = minH * 0.70f;
                float chosenPx = (float) Math.floor(Math.min(maxPx, Math.min(fitW, fitH)));
                float minPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, dm);
                chosenPx = Math.max(minPx, chosenPx);
                for (Button key : digitKeys) {
                    if (Math.abs(key.getTextSize() - chosenPx) >= 0.5f) {
                        key.setTextSize(TypedValue.COMPLEX_UNIT_PX, chosenPx);
                        remeasureKeyInPlace(key);
                    }
                }
            }
        }
    }

    private static void remeasureKeyInPlace(Button key) {
        int w = key.getWidth();
        int h = key.getHeight();
        if (w <= 0 || h <= 0) return;
        key.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        key.layout(key.getLeft(), key.getTop(), key.getRight(), key.getBottom());
    }

    private String cased(String value) {
        return shiftState.isUppercase() ? value.toUpperCase(Locale.ROOT) : value;
    }

    private void updateShift(ImageButton shift) {
        int mode = shiftState.mode();
        if (mode == ShiftState.LOCKED) {
            describe(shift, R.id.letter_shift, R.string.letter_caps_lock);
            shift.setSelected(true);
            paintCapsLockKey(shift, KEY_RADIUS_DP);
        } else if (mode == ShiftState.ONCE) {
            describe(shift, R.id.letter_shift, R.string.letter_lower);
            shift.setSelected(false);
            paintAccentKey(shift, KEY_RADIUS_DP);
        } else {
            describe(shift, R.id.letter_shift, R.string.letter_upper);
            shift.setSelected(false);
            paintKey(shift, actionFill, ink, KEY_RADIUS_DP);
        }
    }

    private void bindLetterCase(Button key, String value) {
        key.setText(cased(value));
        if ("е".equals(value)) {
            attachLongPressAlternate(key, shiftState.isUppercase() ? "Ё" : "ё", compact() ? 9f : 11f);
        } else if ("ь".equals(value)) {
            if (compactRussian11) {
                attachLongPressAlternate(key, shiftState.isUppercase() ? "Ъ" : "ъ", compact() ? 9f : 11f);
            } else {
                key.setForeground(null);
                key.setOnLongClickListener(null);
                key.setLongClickable(false);
            }
        }
    }

    private void attachKeyPreviewTouch(Button key) {
        key.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN && v.isEnabled()) {
                Haptics.keyTap(v);
                if (keyPreviewEnabled && !passwordMode) {
                    CharSequence text = key.getText();
                    if (text != null && text.length() > 0) {
                        showKeyPreview(key, text.toString());
                    }
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                dismissKeyPreview();
            }
            return false;
        });
    }

    private void showKeyPreview(View anchor, String label) {
        if (!keyPreviewEnabled || passwordMode || anchor == null || !anchor.isAttachedToWindow()
                || anchor.getWindowToken() == null || anchor.getWidth() <= 0) {
            return;
        }
        try {
            if (keyPreviewPopup == null) {
                keyPreviewText = new TextView(getContext());
                keyPreviewText.setGravity(Gravity.CENTER);
                keyPreviewText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f);
                keyPreviewText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                keyPreviewText.setIncludeFontPadding(false);
                keyPreviewText.setElevation(dp(6));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(keyFill);
                bg.setCornerRadius(dp(12));
                bg.setStroke(Math.max(1, dp(1.5f)), selectedColor);
                keyPreviewText.setBackground(bg);
                keyPreviewText.setTextColor(ink);

                keyPreviewPopup = new PopupWindow(keyPreviewText, dp(46), dp(52), false);
                keyPreviewPopup.setTouchable(false);
                keyPreviewPopup.setClippingEnabled(false);
                keyPreviewPopup.setAnimationStyle(0);
            }
            keyPreviewText.setText(label);
            int[] loc = new int[2];
            anchor.getLocationInWindow(loc);
            int popupW = dp(46);
            int popupH = dp(52);
            int x = loc[0] + (anchor.getWidth() - popupW) / 2;
            int y = Math.max(0, loc[1] - popupH - dp(4));
            if (keyPreviewPopup.isShowing()) {
                keyPreviewPopup.update(x, y, popupW, popupH);
            } else {
                keyPreviewPopup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
            }
        } catch (RuntimeException ignored) {
            dismissKeyPreview();
        }
    }

    private void dismissKeyPreview() {
        if (keyPreviewPopup != null) {
            try {
                if (keyPreviewPopup.isShowing()) {
                    keyPreviewPopup.dismiss();
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void attachPunctuationPopup(Button key) {
        String label = getResources().getString(R.string.letter_type_alternate, ",");
        key.setTooltipText(label);
        key.setForeground(new CornerHintDrawable(",", secondaryInk, 18f, true,
                getResources().getDisplayMetrics()));
        key.setHapticFeedbackEnabled(false);
        key.setOnLongClickListener(v -> {
            Haptics.cursorTick(v);
            typeCharacter(",");
            return true;
        });
        ViewCompat.setAccessibilityDelegate(key, new androidx.core.view.AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.addAction(new AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_LONG_CLICK, label));
            }
        });

        int longPressMs = ViewConfiguration.getLongPressTimeout();
        final float[] originScreenX = {0f};
        final boolean[] popupActive = {false};
        final boolean[] aborted = {false};
        final int[] selectedIdx = {0};
        final List<TextView> popupCells = new ArrayList<>();

        key.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.setPressed(true);
                    Haptics.keyTap(v);
                    originScreenX[0] = event.getRawX();
                    popupActive[0] = false;
                    aborted[0] = false;
                    selectedIdx[0] = 0;
                    dismissPunctPopup();
                    activePunctLongPress = () -> {
                        if (!v.isPressed() || aborted[0]) return;
                        popupActive[0] = true;
                        selectedIdx[0] = 0;
                        Haptics.cursorTick(v);
                        float cellZeroCenter = showPunctuationPopup(key, popupCells);
                        if (!Float.isNaN(cellZeroCenter)) {
                            originScreenX[0] = cellZeroCenter;
                        }
                    };
                    repeatHandler.postDelayed(activePunctLongPress, longPressMs);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!aborted[0] && popupActive[0]) {
                        int idx = resolvePunctuationPopupIndex(
                                event.getRawX() - originScreenX[0], dp(34), PUNCTUATION_POPUP_ITEMS.length);
                        if (idx != selectedIdx[0]) {
                            selectedIdx[0] = idx;
                            Haptics.cursorTick(v);
                            highlightPunctuationCell(popupCells, idx);
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    v.setPressed(false);
                    boolean wasAborted = aborted[0];
                    boolean wasPopup = popupActive[0];
                    int chosen = selectedIdx[0];
                    aborted[0] = false;
                    popupActive[0] = false;
                    dismissPunctPopup();
                    if (!wasAborted) {
                        if (wasPopup) {
                            typeCharacter(PUNCTUATION_POPUP_ITEMS[chosen]);
                        } else {
                            v.performClick();
                        }
                    }
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:
                    aborted[0] = true;
                    v.setPressed(false);
                    popupActive[0] = false;
                    dismissPunctPopup();
                    return true;
                default:
                    return false;
            }
        });
    }

    /**
     * Shows the right-aligned punctuation strip above {@code anchor} and returns the
     * screen X coordinate of cell 0 ({@code ","}) center for accurate finger tracking.
     */
    private float showPunctuationPopup(View anchor, List<TextView> outCells) {
        outCells.clear();
        if (anchor == null || !anchor.isAttachedToWindow() || anchor.getWindowToken() == null) {
            return Float.NaN;
        }
        try {
            LinearLayout strip = new LinearLayout(getContext());
            strip.setOrientation(HORIZONTAL);
            strip.setPadding(dp(4), dp(4), dp(4), dp(4));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(keyFill);
            bg.setCornerRadius(dp(12));
            bg.setStroke(Math.max(1, dp(1.2f)), selectedColor);
            strip.setBackground(bg);
            strip.setElevation(dp(8));

            int cellW = dp(34);
            int cellH = dp(38);
            // Lay out right-to-left so index 0 (",") sits directly above the '.' key
            TextView[] orderedByIdx = new TextView[PUNCTUATION_POPUP_ITEMS.length];
            for (int i = PUNCTUATION_POPUP_ITEMS.length - 1; i >= 0; i--) {
                TextView cell = new TextView(getContext());
                cell.setText(PUNCTUATION_POPUP_ITEMS[i]);
                cell.setGravity(Gravity.CENTER);
                cell.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
                cell.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                cell.setIncludeFontPadding(false);
                strip.addView(cell, new LayoutParams(cellW, cellH));
                orderedByIdx[i] = cell;
            }
            for (TextView tv : orderedByIdx) {
                outCells.add(tv);
            }
            highlightPunctuationCell(outCells, 0);

            int totalW = cellW * PUNCTUATION_POPUP_ITEMS.length + dp(8);
            int totalH = cellH + dp(8);
            punctPopup = new PopupWindow(strip, totalW, totalH, false);
            punctPopup.setTouchable(false);
            punctPopup.setClippingEnabled(false);
            punctPopup.setAnimationStyle(0);

            int[] winLoc = new int[2];
            int[] scrLoc = new int[2];
            anchor.getLocationInWindow(winLoc);
            anchor.getLocationOnScreen(scrLoc);
            int x = Math.max(dp(4), winLoc[0] + anchor.getWidth() - totalW + dp(4));
            int y = Math.max(0, winLoc[1] - totalH - dp(6));
            punctPopup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
            int windowOffsetX = scrLoc[0] - winLoc[0];
            return windowOffsetX + x + totalW - dp(4) - (cellW / 2f);
        } catch (RuntimeException ignored) {
            dismissPunctPopup();
            return Float.NaN;
        }
    }

    private void highlightPunctuationCell(List<TextView> cells, int activeIdx) {
        for (int i = 0; i < cells.size(); i++) {
            TextView cell = cells.get(i);
            if (i == activeIdx) {
                GradientDrawable hi = new GradientDrawable();
                hi.setColor(accentFill);
                hi.setCornerRadius(dp(8));
                cell.setBackground(hi);
                cell.setTextColor(accentInk);
            } else {
                cell.setBackground(null);
                cell.setTextColor(ink);
            }
        }
    }

    private void dismissPunctPopup() {
        if (activePunctLongPress != null) {
            repeatHandler.removeCallbacks(activePunctLongPress);
            activePunctLongPress = null;
        }
        if (punctPopup != null) {
            try {
                if (punctPopup.isShowing()) {
                    punctPopup.dismiss();
                }
            } catch (RuntimeException ignored) {
            }
            punctPopup = null;
        }
    }

    private void attachLongPressAlternate(Button key, String alternate, float hintSp) {
        String label = getResources().getString(R.string.letter_type_alternate, alternate);
        key.setTooltipText(label);
        key.setForeground(new CornerHintDrawable(alternate, secondaryInk, hintSp,
                ",".equals(alternate), getResources().getDisplayMetrics()));
        key.setOnLongClickListener(v -> {
            Haptics.cursorTick(v);
            typeCharacter(alternate);
            return true;
        });
        ViewCompat.setAccessibilityDelegate(key, new androidx.core.view.AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.addAction(new AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_LONG_CLICK, label));
            }
        });
    }

    private void typeCharacter(String value) {
        listener.type(value);
        if (!symbols) {
            int before = shiftState.mode();
            int after = shiftState.onCharacterTyped();
            if (before != after) {
                refreshShiftAndLetters();
            }
        }
    }

    private void describe(View key, int id, int description) {
        key.setId(id);
        key.setContentDescription(getResources().getString(description));
    }

    private Button textKey(String label, float sizeSp, boolean action, Runnable click) {
        Button key = new Button(getContext(), null, 0);
        key.setText(label);
        key.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        key.setGravity(Gravity.CENTER);
        key.setAllCaps(false);
        key.setMaxLines(1);
        key.setHorizontallyScrolling(false);
        key.setIncludeFontPadding(false);
        setupKey(key, action, click);
        return key;
    }

    private ImageButton iconKey(int icon, int id, int description, Runnable click) {
        ImageButton key = new ImageButton(getContext(), null, 0);
        key.setImageResource(icon);
        key.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        setupKey(key, true, click);
        describe(key, id, description);
        return key;
    }

    private void setupKey(View key, boolean action, Runnable click) {
        key.setPadding(0, 0, 0, 0);
        key.setMinimumWidth(0);
        key.setMinimumHeight(0);
        key.setFocusable(true);
        Haptics.attachKeyTap(key);
        key.setOnClickListener(v -> click.run());
        paintKey(key, action ? actionFill : keyFill, ink, KEY_RADIUS_DP);
    }

    private View bottomFixed(View key, int widthDp, int marginEndPx) {
        LayoutParams lp = new LayoutParams(dp(widthDp), FILL);
        lp.setMarginEnd(marginEndPx);
        key.setLayoutParams(lp);
        return key;
    }

    private void paintKey(View key, int fill, int foreground, float radiusDp) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(fill);
        face.setCornerRadius(dp(radiusDp));
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(pressedColor), face, null));
        if (key instanceof Button) ((Button) key).setTextColor(foreground);
        if (key instanceof ImageView) ((ImageView) key).setImageTintList(ColorStateList.valueOf(foreground));
    }

    private void paintAccentKey(View key, float radiusDp) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(accentFill);
        face.setCornerRadius(dp(radiusDp));
        if (Color.alpha(accentOutline) > 0) {
            face.setStroke(dp(1), accentOutline);
        }
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(pressedColor), face, null));
        if (key instanceof Button) ((Button) key).setTextColor(accentInk);
        if (key instanceof ImageView) ((ImageView) key).setImageTintList(ColorStateList.valueOf(accentInk));
    }

    private void paintCapsLockKey(View key, float radiusDp) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(accentFill);
        face.setCornerRadius(dp(radiusDp));
        face.setStroke(Math.max(1, dp(1.5f)), selectedColor);
        GradientDrawable bar = new GradientDrawable();
        bar.setColor(accentInk);
        bar.setCornerRadius(dp(1.5f));
        LayerDrawable layered = new LayerDrawable(new Drawable[]{face, bar});
        layered.setLayerGravity(1, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        layered.setLayerSize(1, dp(16), Math.max(2, dp(2.5f)));
        layered.setLayerInsetBottom(1, dp(4));
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(pressedColor), layered, null));
        if (key instanceof Button) ((Button) key).setTextColor(accentInk);
        if (key instanceof ImageView) ((ImageView) key).setImageTintList(ColorStateList.valueOf(accentInk));
    }

    private void paintEmojiKey(ImageButton key, boolean open) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(actionFill);
        face.setCornerRadius(dp(BOTTOM_KEY_RADIUS_DP));
        if (open) {
            face.setStroke(Math.max(1, dp(1.5f)), selectedColor);
        }
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(pressedColor), face, null));
        key.setImageTintList(ColorStateList.valueOf(open ? selectedColor : ink));
    }

    private void paintTransparentKey(View key, int foreground, float radiusDp) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(radiusDp));
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(pressedColor), null, mask));
        if (key instanceof Button) ((Button) key).setTextColor(foreground);
    }

    private ImageButton deleteKey() {
        final float radiusDp = emojiOpen ? BOTTOM_KEY_RADIUS_DP : KEY_RADIUS_DP;
        final int dangerFill = getContext().getColor(R.color.pad_rec_start);
        final int dangerInk = getContext().getColor(R.color.pad_rec_icon);
        ImageButton key = iconKey(R.drawable.vf_erase, R.id.letter_delete, R.string.ime_backspace, listener::backspace);
        int longPressMs = ViewConfiguration.getLongPressTimeout();
        DeleteSlideController slide = new DeleteSlideController(dp(20), dp(28), dp(14), dp(10));
        final boolean[] repeatFired = {false};
        final int[] lastWords = {0};
        final boolean[] slideActive = {false};
        final boolean[] gestureAborted = {false};
        key.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.setPressed(true);
                    Haptics.keyTap(v);
                    slide.onDown(event.getRawX(), event.getRawY());
                    repeatFired[0] = false;
                    lastWords[0] = 0;
                    slideActive[0] = false;
                    gestureAborted[0] = false;
                    stopDeleteRepeat();
                    activeDeleteRepeat = new Runnable() {
                        @Override public void run() {
                            if (!v.isPressed() || !slide.isStill() || gestureAborted[0]) return;
                            repeatFired[0] = true;
                            Haptics.cursorTick(v);
                            listener.backspace();
                            repeatHandler.postDelayed(this, DELETE_REPEAT_MS);
                        }
                    };
                    repeatHandler.postDelayed(activeDeleteRepeat, longPressMs);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (repeatFired[0] || gestureAborted[0]) return true;
                    int words = slide.onMove(event.getRawX(), event.getRawY());
                    if (!slide.isStill()) {
                        stopDeleteRepeat();
                    }
                    if (words > 0) slideActive[0] = true;
                    if (words != lastWords[0]) {
                        lastWords[0] = words;
                        Haptics.cursorTick(v);
                        if (words > 0) {
                            paintKey(key, dangerFill, dangerInk, radiusDp);
                            listener.deleteSlideSelect(words);
                        } else {
                            paintKey(key, actionFill, ink, radiusDp);
                            listener.deleteSlideCancel();
                        }
                    }
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    gestureAborted[0] = true;
                    v.setPressed(false);
                    stopDeleteRepeat();
                    paintKey(key, actionFill, ink, radiusDp);
                    if (slideActive[0] || lastWords[0] > 0) {
                        lastWords[0] = 0;
                        slideActive[0] = false;
                        listener.deleteSlideCancel();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    v.setPressed(false);
                    stopDeleteRepeat();
                    paintKey(key, actionFill, ink, radiusDp);
                    if (!gestureAborted[0]) {
                        if (lastWords[0] > 0) {
                            int commitWords = lastWords[0];
                            lastWords[0] = 0;
                            slideActive[0] = false;
                            listener.deleteSlideCommit(commitWords);
                        } else if (slideActive[0]) {
                            slideActive[0] = false;
                            listener.deleteSlideCancel();
                        } else if (!repeatFired[0] && slide.isTap()) {
                            listener.backspace();
                        }
                    }
                    gestureAborted[0] = false;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    gestureAborted[0] = false;
                    v.setPressed(false);
                    stopDeleteRepeat();
                    paintKey(key, actionFill, ink, radiusDp);
                    if (slideActive[0] || lastWords[0] > 0) {
                        lastWords[0] = 0;
                        slideActive[0] = false;
                        listener.deleteSlideCancel();
                    }
                    return true;
                default:
                    return false;
            }
        });
        return key;
    }

    private View spaceKey(int marginEndPx) {
        View key = new View(getContext());
        key.setId(R.id.letter_space);
        key.setMinimumWidth(0);
        key.setMinimumHeight(0);
        key.setClickable(true);
        key.setFocusable(true);
        LayoutParams lp = new LayoutParams(0, FILL, 1f);
        lp.setMarginEnd(marginEndPx);
        key.setLayoutParams(lp);
        SpaceSwipeController ctrl = SpaceSwipeController.attach(key,
                () -> typeCharacter(" "), listener::moveCursor);
        spaceControllers.add(ctrl);
        spaceViews.add(key);
        return key;
    }

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    /**
     * Bottom-left mode key supporting three states:
     * 1) Normal Rhythm mark (tap -> voice, long-press / TalkBack action -> settings)
     * 2) Processing cancel (purple gradient + vf_close + 0.56 rev/s perimeter arc)
     * 3) Recovery warning (amber fill + vf_warn -> opens recovery sheet on tap)
     */
    private final class ModeActionKey extends androidx.appcompat.widget.AppCompatImageButton {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF boundsRect = new RectF();
        private final RectF arcRect = new RectF();
        private final Path perimeterPath = new Path();
        private final PathMeasure perimeterMeasure = new PathMeasure();
        private final Path arcSeg = new Path();
        private final Path arcTail = new Path();
        private int mode = MODE_NORMAL;
        private float arcPhase = 0f;
        private long lastFrameMs = 0L;
        private boolean frameScheduled = false;
        private final Runnable frameTicker = new Runnable() {
            @Override public void run() {
                frameScheduled = false;
                if (mode != MODE_PROCESSING || !isAttachedToWindow() || !ValueAnimator.areAnimatorsEnabled()) {
                    return;
                }
                long now = SystemClock.uptimeMillis();
                float dt = lastFrameMs > 0L ? Math.min(0.1f, (now - lastFrameMs) / 1000f) : 0.016f;
                lastFrameMs = now;
                arcPhase = (arcPhase + dt * 0.56f) % 1f;
                invalidate();
                scheduleNext();
            }
        };

        ModeActionKey(Context context) {
            super(context, null, 0);
            setMinimumWidth(0);
            setMinimumHeight(0);
            setClickable(true);
            setFocusable(true);
            setScaleType(ScaleType.FIT_CENTER);

            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(dp(1));
            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeWidth(dp(2));
            arcPaint.setStrokeCap(Paint.Cap.ROUND);
            arcPaint.setColor(aiArc);

            Haptics.attachKeyTap(this);
            setOnClickListener(v -> {
                if (mode == MODE_PROCESSING) {
                    listener.cancelProcessing();
                } else if (mode == MODE_RECOVERY) {
                    listener.openRecovery();
                } else {
                    listener.voice();
                }
            });
            setOnLongClickListener(v -> {
                if (mode != MODE_NORMAL) return false;
                Haptics.cursorTick(v);
                listener.openSettings();
                return true;
            });
            ViewCompat.setAccessibilityDelegate(this, new androidx.core.view.AccessibilityDelegateCompat() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    if (mode == MODE_NORMAL) {
                        info.addAction(new AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                AccessibilityNodeInfoCompat.ACTION_LONG_CLICK,
                                getResources().getString(R.string.ime_keyboard_settings)));
                    }
                }
            });
            bindMode(MODE_NORMAL);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                voiceKeyPressed = true;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                boolean handled = super.onTouchEvent(event);
                voiceKeyPressed = false;
                if (deferredVoiceKeyMode >= 0) {
                    int next = deferredVoiceKeyMode;
                    deferredVoiceKeyMode = -1;
                    voiceKeyMode = next;
                    applyVoiceKeyMode();
                }
                return handled;
            }
            return super.onTouchEvent(event);
        }

        void bindMode(int nextMode) {
            this.mode = nextMode;
            setLongClickable(nextMode == MODE_NORMAL);
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadius(dp(BOTTOM_KEY_RADIUS_DP));
            setBackground(new RippleDrawable(ColorStateList.valueOf(pressedColor), null, mask));

            if (nextMode == MODE_PROCESSING) {
                setImageResource(R.drawable.vf_close);
                setImageTintList(ColorStateList.valueOf(aiIcon));
                setPadding(dp(10), dp(10), dp(10), dp(10));
                setContentDescription(getResources().getString(R.string.ime_cancel_processing));
                if (isAttachedToWindow() && ValueAnimator.areAnimatorsEnabled()) {
                    lastFrameMs = SystemClock.uptimeMillis();
                    scheduleNext();
                }
            } else if (nextMode == MODE_RECOVERY) {
                stopTicker();
                setImageResource(R.drawable.vf_warn);
                setImageTintList(ColorStateList.valueOf(recoveryInk));
                setPadding(dp(10), dp(10), dp(10), dp(10));
                setContentDescription(getResources().getString(R.string.ime_open_recovery_options));
            } else {
                stopTicker();
                setImageResource(R.drawable.ic_ime_rhythm);
                setImageTintList(ColorStateList.valueOf(accentInk));
                setPadding(dp(8), dp(8), dp(8), dp(8));
                setContentDescription(getResources().getString(R.string.letter_dictate_hold_settings));
            }
            updateShader();
            invalidate();
        }

        private void updateShader() {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (mode == MODE_PROCESSING) {
                fillPaint.setShader(new LinearGradient(0, 0, w, h, aiStart, aiEnd, Shader.TileMode.CLAMP));
            } else {
                fillPaint.setShader(null);
                fillPaint.setColor(mode == MODE_RECOVERY ? recoveryFill : accentFill);
            }
            float inset = dp(2.5f);
            arcRect.set(inset, inset, w - inset, h - inset);
            perimeterPath.reset();
            float arcRadius = Math.max(0f, dp(BOTTOM_KEY_RADIUS_DP) - inset);
            perimeterPath.addRoundRect(arcRect, arcRadius, arcRadius, Path.Direction.CW);
            perimeterMeasure.setPath(perimeterPath, true);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            boundsRect.set(0, 0, w, h);
            updateShader();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (mode == MODE_PROCESSING && ValueAnimator.areAnimatorsEnabled()) {
                lastFrameMs = SystemClock.uptimeMillis();
                scheduleNext();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            stopTicker();
            super.onDetachedFromWindow();
        }

        private void scheduleNext() {
            if (frameScheduled) return;
            frameScheduled = true;
            postOnAnimation(frameTicker);
        }

        private void stopTicker() {
            if (frameScheduled) {
                removeCallbacks(frameTicker);
                frameScheduled = false;
            }
            lastFrameMs = 0L;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float r = dp(BOTTOM_KEY_RADIUS_DP);
            canvas.drawRoundRect(boundsRect, r, r, fillPaint);
            if (mode == MODE_NORMAL && Color.alpha(accentOutline) > 0) {
                strokePaint.setColor(accentOutline);
                float half = strokePaint.getStrokeWidth() / 2f;
                canvas.drawRoundRect(half, half, getWidth() - half, getHeight() - half, r - half, r - half, strokePaint);
            }
            if (mode == MODE_PROCESSING) {
                float total = perimeterMeasure.getLength();
                if (total > 0f) {
                    arcPaint.setAlpha(46);
                    canvas.drawPath(perimeterPath, arcPaint);
                    drawArcSlice(canvas, total, (arcPhase + 0.18f) % 1f, 0.42f, 87);
                    drawArcSlice(canvas, total, arcPhase, 0.24f, 240);
                }
            }
            super.onDraw(canvas);
        }

        private void drawArcSlice(Canvas canvas, float total, float startFraction, float lenFraction, int alpha) {
            float start = startFraction * total;
            float len = lenFraction * total;
            arcPaint.setAlpha(alpha);
            arcSeg.reset();
            if (start + len <= total) {
                perimeterMeasure.getSegment(start, start + len, arcSeg, true);
                canvas.drawPath(arcSeg, arcPaint);
            } else {
                perimeterMeasure.getSegment(start, total, arcSeg, true);
                canvas.drawPath(arcSeg, arcPaint);
                arcTail.reset();
                perimeterMeasure.getSegment(0f, (start + len) - total, arcTail, true);
                canvas.drawPath(arcTail, arcPaint);
            }
        }
    }

    /** Small secondary glyph tucked into the top-right corner of dual-action keys. */
    private static final class CornerHintDrawable extends Drawable {
        private final String hint;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float marginX;
        private final float marginY;
        private final boolean commaStyle;

        CornerHintDrawable(String hint, int color, float sizeSp, boolean commaStyle, DisplayMetrics metrics) {
            this.hint = hint;
            this.commaStyle = commaStyle;
            this.marginX = (commaStyle ? 5f : 3f) * metrics.density;
            this.marginY = (commaStyle ? 0f : 2f) * metrics.density;
            paint.setColor(color);
            paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, metrics));
            paint.setTextAlign(Paint.Align.RIGHT);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;
            Paint.FontMetrics fm = paint.getFontMetrics();
            float baseline = bounds.top + marginY - (commaStyle ? fm.ascent * 0.65f : fm.top);
            canvas.drawText(hint, bounds.right - marginX, baseline, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
