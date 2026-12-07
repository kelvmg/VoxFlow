package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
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

import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Local manual editing surface. Only the IME owns the connection to the current editor. */
public final class LetterKeyboardView extends LinearLayout {
    public interface Listener {
        void type(String text);
        void backspace();
        void enter();
        void voice();
        void moveCursor(int steps);
    }

    private static final String[] RUSSIAN = {"йцукенгшщзхъ", "фывапролджэ", "ячсмитьбю"};
    private static final String[] ENGLISH = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    private static final String[] SYMBOLS = {"1234567890", "@#₽$%&*()-+", "!?,«»/:;'_\"="};
    private static final int FILL = LayoutParams.MATCH_PARENT;
    private static final int LETTER_SIZE_SP = 28;

    private final Listener listener;
    private final SharedPreferences prefs;
    private final int keyFill;
    private final int actionFill;
    private final int accentFill;
    private final int ink;
    private final int accentInk;
    private final int ripple;
    private boolean wide;
    private boolean preferSplit;
    private boolean english;
    private boolean uppercase;
    private boolean symbols;
    private boolean emojiOpen;
    private final List<Button> letterKeys = new ArrayList<>();
    private final Paint labelMeasure = new Paint();

    public LetterKeyboardView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        prefs = context.getSharedPreferences("letter_keyboard", Context.MODE_PRIVATE);
        preferSplit = prefs.getBoolean("split", true);
        english = prefs.getBoolean("english", false);
        keyFill = color(com.google.android.material.R.attr.colorSurfaceContainerLowest);
        actionFill = color(com.google.android.material.R.attr.colorSurfaceContainerHighest);
        accentFill = color(com.google.android.material.R.attr.colorPrimaryContainer);
        ink = color(com.google.android.material.R.attr.colorOnSurface);
        accentInk = color(com.google.android.material.R.attr.colorOnPrimaryContainer);
        ripple = color(android.R.attr.colorControlHighlight);
        setOrientation(VERTICAL);
        // Key order (including the Russian/English layouts) is independent of the UI locale.
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setPadding(dp(4), dp(2), dp(4), dp(2));
        setBaselineAligned(false);
    }

    /** End an in-flight press before the IME changes editors or hides this panel. */
    public void cancelGestures() {
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        dispatchTouchEvent(cancel);
        cancel.recycle();
        cancelPendingInputEvents();
    }

    void leavePanel() {
        if (emojiOpen) {
            emojiOpen = false;
            rebuild();
        } else {
            cancelGestures();
        }
    }

    public void setUppercase(boolean value) {
        if (uppercase == value) return;
        uppercase = value;
        // A second finger can already be pressing the next letter when Shift
        // releases. Keep the existing touch targets alive while changing case.
        for (Button key : letterKeys) bindLetterCase(key, (String) key.getTag());
        Button shift = findViewById(R.id.letter_shift);
        if (shift != null) updateShift(shift);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        boolean isWide = MeasureSpec.getSize(widthSpec) >= dp(600);
        if (wide != isWide || getChildCount() == 0) {
            wide = isWide;
            rebuild();
        }
        int height = resolveSize(getResources().getDimensionPixelSize(R.dimen.ime_panel_height), heightSpec);
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    private void rebuild() {
        if (getChildCount() > 0) cancelGestures();
        removeAllViews();
        letterKeys.clear();
        if (emojiOpen) {
            LinearLayout palette = new LinearLayout(getContext());
            EmojiPalette.populate(palette, emoji -> {
                listener.type(emoji);
                leavePanel();
            });
            addView(palette, new LayoutParams(FILL, 0, 3));
        } else {
            addCharacterRows();
        }
        addControls();
    }

    private void addCharacterRows() {
        for (String line : symbols ? SYMBOLS : english ? ENGLISH : RUSSIAN) {
            List<View> keys = new ArrayList<>();
            boolean last = getChildCount() == 2;
            if (last && !symbols) {
                Button shift = textKey("⇧", 19, true, () -> setUppercase(!uppercase));
                updateShift(shift);
                keys.add(shift);
            }
            for (int i = 0; i < line.length(); i++) {
                String value = line.substring(i, i + 1);
                keys.add(character(value));
            }
            if (last) keys.add(deleteKey());
            int middle = divided() ? (keys.size() + 1) / 2 : keys.size();
            addRow(keys.subList(0, middle), keys.subList(middle, keys.size()));
        }
    }

    private boolean divided() {
        return wide && preferSplit;
    }

    private void addRow(List<View> left, List<View> right) {
        LinearLayout row = horizontal();
        addView(row, new LayoutParams(FILL, 0, 1));
        if (divided()) {
            LinearLayout first = horizontal(), second = horizontal();
            row.addView(first, new LayoutParams(0, FILL, 1));
            row.addView(new android.widget.Space(getContext()), new LayoutParams(dp(54), FILL));
            row.addView(second, new LayoutParams(0, FILL, 1));
            for (View key : left) first.addView(key);
            for (View key : right) second.addView(key);
        } else {
            for (View key : left) row.addView(key);
            for (View key : right) row.addView(key);
        }
    }

    private LinearLayout horizontal() {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        row.setBaselineAligned(false);
        return row;
    }

    private void addControls() {
        List<View> left = new ArrayList<>(), right = new ArrayList<>();
        // The original adaptive icon includes its Android mask safe-zone. FIT_CENTER
        // uses that intrinsic padding to produce a 24dp mark on a 48dp key.
        ImageButton voice = iconKey(R.drawable.ic_launcher_monochrome, R.id.letter_voice,
                R.string.letter_dictate, listener::voice);
        voice.setScaleType(ImageView.ScaleType.FIT_CENTER);
        paintKey(voice, accentFill, accentInk);
        left.add(fixed(voice, 48));

        Button numbers = textKey(symbols ? (english ? "ABC" : "АБВ") : "123", 13, true, () -> {
            emojiOpen = false;
            symbols = !symbols;
            rebuild();
        });
        describe(numbers, R.id.letter_symbols, symbols ? R.string.letter_to_letters : R.string.letter_to_numbers);
        left.add(fixed(numbers, 40));
        ImageButton language = iconKey(R.drawable.letter_globe, R.id.letter_language,
                english ? R.string.letter_to_ru : R.string.letter_to_en, () -> {
                    emojiOpen = false;
                    english = !english;
                    symbols = false;
                    prefs.edit().putBoolean("english", english).apply();
                    rebuild();
                });
        left.add(fixed(language, 40));
        left.add(spaceKey());
        if (divided()) right.add(spaceKey());
        ImageButton emoji = iconKey(R.drawable.ic_emoji, R.id.letter_emoji, R.string.ime_emojis, () -> {
            emojiOpen = !emojiOpen;
            rebuild();
        });
        emoji.setSelected(emojiOpen);
        if (emojiOpen) paintKey(emoji, accentFill, accentInk);
        right.add(fixed(emoji, 42));
        if (wide) {
            ImageButton layout = iconKey(R.drawable.letter_split_icon, R.id.letter_layout,
                    divided() ? R.string.letter_merged : R.string.letter_split, () -> {
                        preferSplit = !preferSplit;
                        prefs.edit().putBoolean("split", preferSplit).apply();
                        rebuild();
                    });
            layout.setSelected(divided());
            if (divided()) paintKey(layout, keyFill, ink);
            right.add(fixed(layout, 48));
        }
        right.add(fixed(character("."), 32));
        right.add(fixed(iconKey(R.drawable.ic_enter, R.id.letter_enter, R.string.ime_enter, listener::enter), 48));
        addRow(left, right);
    }

    private Button character(String value) {
        boolean isLetter = Character.isLetter(value.charAt(0));
        Button key = textKey(value, isLetter ? LETTER_SIZE_SP : 18, false, () -> typeCharacter(cased(value)));
        if (isLetter) {
            key.setTypeface(Typeface.SANS_SERIF);
            key.setPadding(dp(1.5f), 0, dp(1.5f), 0);
            fitOnResize(key, LETTER_SIZE_SP);
            letterKeys.add(key);
            key.setTag(value);
            bindLetterCase(key, value);
        }
        return key;
    }

    private String cased(String value) {
        return uppercase ? value.toUpperCase(Locale.ROOT) : value;
    }

    private void updateShift(Button shift) {
        describe(shift, R.id.letter_shift, uppercase ? R.string.letter_lower : R.string.letter_upper);
        paintKey(shift, uppercase ? accentFill : actionFill, uppercase ? accentInk : ink);
    }

    private void bindLetterCase(Button key, String value) {
        key.setText(cased(value));
        fitLabel(key, LETTER_SIZE_SP);
        if ("е".equals(value)) {
            String alternate = uppercase ? "Ё" : "ё";
            String label = getResources().getString(R.string.letter_type_alternate, alternate);
            key.setTooltipText(label);
            key.setOnLongClickListener(v -> {
                typeCharacter(alternate);
                return true;
            });
            ViewCompat.replaceAccessibilityAction(key, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
                    label, (view, args) -> view.performLongClick());
        }
    }

    private void fitOnResize(Button key, int maxSp) {
        key.setAutoSizeTextTypeWithDefaults(Button.AUTO_SIZE_TEXT_TYPE_NONE);
        key.setHorizontallyScrolling(false);
        key.setLetterSpacing(0);
        key.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (r - l != oldR - oldL || b - t != oldB - oldT) fitLabel(key, maxSp);
        });
    }

    private void fitLabel(Button key, int maxSp) {
        int width = key.getWidth() - key.getPaddingLeft() - key.getPaddingRight();
        if (width <= 0 || key.getHeight() <= 0) return;
        float max = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, maxSp,
                getResources().getDisplayMetrics());
        labelMeasure.set(key.getPaint());
        labelMeasure.setTextSize(max);
        float widthScale = width / labelMeasure.measureText(key.getText(), 0, key.length());
        float heightScale = key.getHeight() / (labelMeasure.descent() - labelMeasure.ascent());
        float size = (float) Math.floor(max * Math.min(1f, Math.min(widthScale, heightScale)));
        if (key.getTextSize() != size) key.setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
    }

    private void typeCharacter(String value) {
        listener.type(value);
        if (!symbols) setUppercase(false);
    }

    private void describe(View key, int id, int description) {
        key.setId(id);
        key.setContentDescription(getResources().getString(description));
    }

    private Button textKey(String label, int size, boolean action, Runnable click) {
        Button key = new Button(getContext(), null, 0);
        key.setText(label);
        key.setTextSize(size);
        key.setGravity(Gravity.CENTER);
        key.setAllCaps(false);
        key.setSingleLine(true);
        key.setIncludeFontPadding(false);
        key.setAutoSizeTextTypeUniformWithConfiguration(9, size, 1, TypedValue.COMPLEX_UNIT_SP);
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
        key.setOnClickListener(v -> click.run());
        key.setLayoutParams(weighted(1));
        paintKey(key, action ? actionFill : keyFill, ink);
    }

    private View fixed(View key, int widthDp) {
        LayoutParams lp = (LayoutParams) key.getLayoutParams();
        lp.width = dp(widthDp);
        lp.weight = 0;
        return key;
    }

    private LayoutParams weighted(float weight) {
        LayoutParams lp = new LayoutParams(0, FILL, weight);
        lp.setMargins(dp(1), dp(2), dp(1), dp(2));
        return lp;
    }

    private void paintKey(View key, int fill, int foreground) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(fill);
        face.setCornerRadius(dp(7));
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), face, null));
        if (key instanceof Button) ((Button) key).setTextColor(foreground);
        else ((ImageButton) key).setImageTintList(ColorStateList.valueOf(foreground));
    }

    private ImageButton deleteKey() {
        ImageButton key = iconKey(R.drawable.ic_backspace, R.id.letter_delete, R.string.ime_backspace, listener::backspace);
        Runnable repeat = new Runnable() {
            @Override public void run() {
                if (key.isShown() && key.isPressed()) {
                    listener.backspace();
                    key.postDelayed(this, 50);
                }
            }
        };
        key.setOnLongClickListener(v -> {
            listener.backspace();
            if (key.isPressed()) key.postDelayed(repeat, 50);
            return true;
        });
        key.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() != MotionEvent.ACTION_MOVE) key.removeCallbacks(repeat);
            return false;
        });
        return key;
    }

    private Button spaceKey() {
        Button key = textKey(getResources().getString(R.string.ime_space), 14, true, () -> listener.type(" "));
        fitOnResize(key, 14);
        key.setContentDescription(getResources().getString(R.string.letter_space_hint));
        key.setLayoutParams(weighted(3.4f));
        key.setOnTouchListener(new SpaceGesture());
        ViewCompat.addAccessibilityAction(key, getResources().getString(R.string.letter_move_left),
                (view, args) -> { listener.moveCursor(-1); return true; });
        ViewCompat.addAccessibilityAction(key, getResources().getString(R.string.letter_move_right),
                (view, args) -> { listener.moveCursor(1); return true; });
        return key;
    }

    /** A drag consumes the gesture so that lifting a finger never inserts a space. */
    private final class SpaceGesture implements OnTouchListener {
        private final int step = dp(12);
        private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        private float startX, startY, anchorX;
        private boolean dragged, cancelled;

        @Override public boolean onTouch(View key, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startX = anchorX = event.getX();
                    startY = event.getY();
                    dragged = cancelled = false;
                    key.setPressed(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    move(event);
                    return true;
                case MotionEvent.ACTION_UP:
                    move(event);
                    key.setPressed(false);
                    if (!dragged && !cancelled) key.performClick();
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:
                    cancelled = true;
                    key.setPressed(false);
                    return true;
                default:
                    return true;
            }
        }

        private void move(MotionEvent event) {
            float dx = event.getX() - startX;
            float dy = event.getY() - startY;
            if (!dragged && Math.abs(dy) > slop && Math.abs(dy) > Math.abs(dx)) cancelled = true;
            if (cancelled || (!dragged && Math.abs(dx) <= slop)) return;
            dragged = true;
            int steps = (int) ((event.getX() - anchorX) / step);
            if (steps != 0) {
                listener.moveCursor(steps);
                anchorX += steps * step;
            }
        }
    }

    private int color(int attribute) {
        return MaterialColors.getColor(this, attribute, Color.TRANSPARENT);
    }

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
