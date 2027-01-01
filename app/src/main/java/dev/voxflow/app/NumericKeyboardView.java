package dev.voxflow.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;

/**
 * Large 3x4 numeric and phone keypad aligned to VoxFlow's 244 dp IME shell.
 * Automatically shown for {@code TYPE_CLASS_NUMBER}, {@code TYPE_CLASS_DATETIME},
 * and {@code TYPE_CLASS_PHONE} fields so digits get ~4.5x larger touch targets.
 */
final class NumericKeyboardView extends LinearLayout {
    interface Listener {
        void type(String text);
        void backspace();
        void enter();
        void openLetters();
    }

    static final int MODE_NUMBER = 0;
    static final int MODE_PHONE = 1;

    private static final String[] DIGITS = {"1", "2", "3", "4", "5", "6", "7", "8", "9"};
    private static final long DELETE_REPEAT_MS = 50L;

    private final Listener listener;
    private final int panelBg;
    private final int keyFill;
    private final int actionFill;
    private final int accentFill;
    private final int accentOutline;
    private final int ink;
    private final int secondaryInk;
    private final int accentInk;
    private final int pressedColor;
    private final Handler repeatHandler = new Handler(Looper.getMainLooper());

    private int mode = MODE_NUMBER;
    private int enterImeOptions = 0;
    private ImageButton enterKeyView;
    private Runnable activeDeleteRepeat;

    NumericKeyboardView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        panelBg = context.getColor(R.color.ime_panel_bg);
        keyFill = context.getColor(R.color.ime_key_letter_fill);
        actionFill = context.getColor(R.color.ime_key_action_fill);
        accentFill = context.getColor(R.color.ime_accent);
        accentOutline = context.getColor(R.color.ime_accent_outline);
        ink = context.getColor(R.color.ime_text);
        secondaryInk = context.getColor(R.color.ime_text_secondary);
        accentInk = context.getColor(R.color.ime_on_accent);
        pressedColor = context.getColor(R.color.ime_pressed);

        setOrientation(VERTICAL);
        setBackgroundColor(panelBg);
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setPadding(dp(6), dp(6), dp(6), dp(6));
        setBaselineAligned(false);
        rebuild();
    }

    void setMode(int newMode) {
        int safe = newMode == MODE_PHONE ? MODE_PHONE : MODE_NUMBER;
        if (mode == safe && getChildCount() > 0) return;
        mode = safe;
        rebuild();
    }

    int getMode() {
        return mode;
    }

    void setEnterImeOptions(int imeOptions) {
        enterImeOptions = imeOptions;
        if (enterKeyView != null) {
            enterKeyView.setImageResource(LetterKeyboardView.enterIconForOptions(imeOptions));
            enterKeyView.setContentDescription(
                    getResources().getString(LetterKeyboardView.enterLabelForOptions(imeOptions)));
        }
    }

    void cancelGestures() {
        stopDeleteRepeat();
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        dispatchTouchEvent(cancel);
        cancel.recycle();
        cancelPendingInputEvents();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int height = resolveSize(getResources().getDimensionPixelSize(R.dimen.ime_panel_height), heightSpec);
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    @Override
    protected void onDetachedFromWindow() {
        stopDeleteRepeat();
        super.onDetachedFromWindow();
    }

    private void stopDeleteRepeat() {
        if (activeDeleteRepeat != null) {
            repeatHandler.removeCallbacks(activeDeleteRepeat);
            activeDeleteRepeat = null;
        }
    }

    private void rebuild() {
        stopDeleteRepeat();
        removeAllViews();
        enterKeyView = null;

        int gap = dp(5);
        int sideLeftW = dp(52);
        int sideRightW = dp(56);
        boolean phone = mode == MODE_PHONE;
        String[] phoneSubLabels = phone
                ? getResources().getStringArray(R.array.numpad_phone_sublabels)
                : null;

        String[] leftCol = phone
                ? new String[]{"+", "-", "*", "#"}
                : new String[]{"-", "+", "(", ","};

        for (int r = 0; r < 4; r++) {
            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(HORIZONTAL);
            row.setBaselineAligned(false);
            LayoutParams rowLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
            if (r > 0) rowLp.topMargin = gap;
            addView(row, rowLp);

            // Left symbol column
            String leftSym = leftCol[r];
            Button leftBtn = sideTextKey(leftSym, 20f, () -> listener.type(leftSym));
            if (!phone && "(".equals(leftSym)) {
                leftBtn.setOnLongClickListener(v -> {
                    Haptics.cursorTick(v);
                    listener.type(")");
                    return true;
                });
            }
            LayoutParams leftLp = new LayoutParams(sideLeftW, LayoutParams.MATCH_PARENT);
            leftLp.setMarginEnd(gap);
            row.addView(leftBtn, leftLp);

            // Center 3x4 digit area
            if (r < 3) {
                for (int c = 0; c < 3; c++) {
                    int idx = r * 3 + c;
                    String digit = DIGITS[idx];
                    String sub = (phone && phoneSubLabels != null && idx < phoneSubLabels.length)
                            ? phoneSubLabels[idx] : "";
                    View digitBtn = digitTile(digit, sub);
                    LayoutParams dLp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
                    if (c > 0) dLp.setMarginStart(gap);
                    row.addView(digitBtn, dLp);
                }
            } else {
                // Bottom row: [.] [0] [,] or wide [0 (+)] in phone mode
                if (phone) {
                    View zeroBtn = digitTile("0", "+");
                    zeroBtn.setOnLongClickListener(v -> {
                        Haptics.cursorTick(v);
                        listener.type("+");
                        return true;
                    });
                    LayoutParams zLp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 3f);
                    row.addView(zeroBtn, zLp);
                } else {
                    Button dotBtn = sideTextKey(".", 24f, () -> listener.type("."));
                    LayoutParams dotLp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
                    row.addView(dotBtn, dotLp);

                    View zeroBtn = digitTile("0", "");
                    LayoutParams zLp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
                    zLp.setMarginStart(gap);
                    row.addView(zeroBtn, zLp);

                    Button colonBtn = sideTextKey(":", 22f, () -> listener.type(":"));
                    LayoutParams cLp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
                    cLp.setMarginStart(gap);
                    row.addView(colonBtn, cLp);
                }
            }

            // Right action column: [Delete] [Space] [АБВ] [Enter]
            View rightKey;
            if (r == 0) {
                rightKey = deleteKey();
            } else if (r == 1) {
                ImageButton space = iconKey(R.drawable.vf_space, View.NO_ID,
                        R.string.letter_space_hint, () -> listener.type(" "));
                rightKey = space;
            } else if (r == 2) {
                Button lettersBtn = sideTextKey(
                        getResources().getString(R.string.numpad_letters_label),
                        14f, listener::openLetters);
                lettersBtn.setId(R.id.numpad_letters);
                lettersBtn.setContentDescription(getResources().getString(R.string.letter_to_letters));
                rightKey = lettersBtn;
            } else {
                enterKeyView = iconKey(
                        LetterKeyboardView.enterIconForOptions(enterImeOptions),
                        R.id.numpad_enter,
                        LetterKeyboardView.enterLabelForOptions(enterImeOptions),
                        listener::enter);
                paintAccent(enterKeyView);
                rightKey = enterKeyView;
            }
            LayoutParams rightLp = new LayoutParams(sideRightW, LayoutParams.MATCH_PARENT);
            rightLp.setMarginStart(gap);
            row.addView(rightKey, rightLp);
        }
    }

    private View digitTile(String digit, String subLabel) {
        LinearLayout tile = new LinearLayout(getContext());
        tile.setOrientation(VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setClickable(true);
        tile.setFocusable(true);
        paintKey(tile, keyFill, ink);
        Haptics.attachKeyTap(tile);
        tile.setOnClickListener(v -> listener.type(digit));
        tile.setContentDescription(digit);

        android.widget.TextView main = new android.widget.TextView(getContext());
        main.setText(digit);
        main.setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f);
        main.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        main.setTextColor(ink);
        main.setIncludeFontPadding(false);
        main.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(main, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        if (!subLabel.isEmpty()) {
            android.widget.TextView sub = new android.widget.TextView(getContext());
            sub.setText(subLabel);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
            sub.setTextColor(secondaryInk);
            sub.setIncludeFontPadding(false);
            sub.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            tile.addView(sub, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        }
        return tile;
    }

    private Button sideTextKey(String label, float sp, Runnable onClick) {
        Button btn = new Button(getContext(), null, 0);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btn.setAllCaps(false);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(0, 0, 0, 0);
        btn.setMinimumWidth(0);
        btn.setMinimumHeight(0);
        btn.setIncludeFontPadding(false);
        btn.setFocusable(true);
        paintKey(btn, actionFill, ink);
        Haptics.attachKeyTap(btn);
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    private ImageButton iconKey(int iconRes, int id, int descRes, Runnable onClick) {
        ImageButton btn = new ImageButton(getContext(), null, 0);
        if (id != View.NO_ID) btn.setId(id);
        btn.setImageResource(iconRes);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btn.setPadding(0, 0, 0, 0);
        btn.setMinimumWidth(0);
        btn.setMinimumHeight(0);
        btn.setFocusable(true);
        btn.setContentDescription(getResources().getString(descRes));
        paintKey(btn, actionFill, ink);
        Haptics.attachKeyTap(btn);
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    private ImageButton deleteKey() {
        ImageButton btn = iconKey(R.drawable.vf_erase, R.id.numpad_delete,
                R.string.ime_backspace, listener::backspace);
        int longPressMs = ViewConfiguration.getLongPressTimeout();
        btn.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.setPressed(true);
                    Haptics.keyTap(v);
                    listener.backspace();
                    stopDeleteRepeat();
                    activeDeleteRepeat = new Runnable() {
                        @Override
                        public void run() {
                            if (!v.isPressed()) return;
                            Haptics.cursorTick(v);
                            listener.backspace();
                            repeatHandler.postDelayed(this, DELETE_REPEAT_MS);
                        }
                    };
                    repeatHandler.postDelayed(activeDeleteRepeat, longPressMs);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.setPressed(false);
                    stopDeleteRepeat();
                    return true;
                default:
                    return false;
            }
        });
        return btn;
    }

    private void paintKey(View key, int fill, int fg) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(fill);
        face.setCornerRadius(dp(11));
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(pressedColor), face, null));
        if (key instanceof Button) ((Button) key).setTextColor(fg);
        if (key instanceof ImageView) ((ImageView) key).setImageTintList(ColorStateList.valueOf(fg));
    }

    private void paintAccent(ImageButton key) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(accentFill);
        face.setCornerRadius(dp(11));
        if (Color.alpha(accentOutline) > 0) {
            face.setStroke(dp(1), accentOutline);
        }
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(pressedColor), face, null));
        key.setImageTintList(ColorStateList.valueOf(accentInk));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
