package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Local manual editing surface aligned with the unified 224dp IME shell. */
public final class LetterKeyboardView extends LinearLayout {
    public interface Listener {
        void type(String text);
        void backspace();
        void enter();
        void voice();
        void moveCursor(int steps);
        default void openSettings() {}
    }

    private static final String[] RUSSIAN = {"йцукенгшщзхъ", "фывапролджэ", "ячсмитьбю"};
    private static final String[] ENGLISH = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    private static final String[] SYMBOLS = {"-_«»/:;'\"()", "@#₽$%&*+=|^", "№€[]{}~\\<>"};
    private static final String[] TOP_NUMBERS = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "?"};
    private static final int FILL = LayoutParams.MATCH_PARENT;
    private static final int CHARACTER_SIZE_SP = 28;
    private static final int NUMBER_SIZE_SP = 22;
    private static final float KEY_RADIUS_DP = 7f;
    private static final float BOTTOM_KEY_RADIUS_DP = 9f;

    private final Listener listener;
    private final SharedPreferences prefs;
    private final int keyFill;
    private final int quickFill;
    private final int actionFill;
    private final int accentFill;
    private final int ink;
    private final int mutedInk;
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

    // Persistent top-bar status overlay state so background LLM status updates
    // never rebuild the keyboard or interrupt active letter presses.
    private boolean statusOverlayActive;
    private int overlayDotColor;
    private CharSequence overlayChipText;
    private int overlayIconRes;
    private int overlayIconColor;
    private String overlayStatusText;
    private int overlayPillColor;
    private int overlayTextColor;
    private int overlayActionIconRes;
    private String overlayActionDesc;
    private Runnable overlayActionHandler;

    private LinearLayout quickStripContainer;
    private LinearLayout statusOverlayContainer;
    private LinearLayout overlayPillContainer;
    private View overlayDotView;
    private TextView overlayChipView;
    private ImageView overlayIconView;
    private TextView overlayTextView;
    private ImageView overlayActionView;

    public LetterKeyboardView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        prefs = context.getSharedPreferences("letter_keyboard", Context.MODE_PRIVATE);
        preferSplit = prefs.getBoolean("split", true);
        english = prefs.getBoolean("english", false);
        keyFill = context.getColor(R.color.ime_key_letter_fill);
        quickFill = context.getColor(R.color.ime_key_quick_fill);
        actionFill = context.getColor(R.color.ime_key_action_fill);
        accentFill = color(com.google.android.material.R.attr.colorPrimaryContainer);
        ink = color(com.google.android.material.R.attr.colorOnSurface);
        mutedInk = color(com.google.android.material.R.attr.colorOnSurfaceVariant);
        accentInk = color(com.google.android.material.R.attr.colorOnPrimaryContainer);
        ripple = color(android.R.attr.colorControlHighlight);
        setOrientation(VERTICAL);
        // Key order (including the Russian/English layouts) is independent of the UI locale.
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setPadding(0, 0, 0, 0);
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

    /**
     * Temporarily replaces the top quick-punctuation strip with background
     * post-processing or notice status while keeping Settings pinned on the right.
     */
    void setStatusOverlay(int dotColor, CharSequence chipText, int iconRes, int iconColor,
                          String statusText, int actionIconRes, String actionDesc,
                          Runnable onAction) {
        setStatusOverlay(dotColor, chipText, iconRes, iconColor, statusText,
                Color.TRANSPARENT, ink, actionIconRes, actionDesc, onAction);
    }

    void setStatusOverlay(int dotColor, CharSequence chipText, int iconRes, int iconColor,
                          String statusText, int pillColor, int textColor,
                          int actionIconRes, String actionDesc, Runnable onAction) {
        statusOverlayActive = true;
        overlayDotColor = dotColor;
        overlayChipText = chipText;
        overlayIconRes = iconRes;
        overlayIconColor = iconColor;
        overlayStatusText = statusText == null ? "" : statusText;
        overlayPillColor = pillColor;
        overlayTextColor = textColor;
        overlayActionIconRes = actionIconRes;
        overlayActionDesc = actionDesc;
        overlayActionHandler = onAction;
        bindStatusOverlayViews();
    }

    void clearStatusOverlay() {
        if (!statusOverlayActive) return;
        statusOverlayActive = false;
        overlayActionHandler = null;
        bindStatusOverlayViews();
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
        addTopBar();
        addMiddleArea();
        addControls();
    }

    private void addTopBar() {
        LinearLayout bar = horizontal();
        bar.setId(R.id.letter_top_bar);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), 0, dp(4), 0);
        int topHeight = getResources().getDimensionPixelSize(R.dimen.ime_top_bar_height);
        addView(bar, new LayoutParams(FILL, topHeight));

        // 11 weighted columns (1..0 + ?) + 1 weighted column (Settings) = exact 12-column
        // alignment with the Russian top letter row (й..ъ) on phones.
        android.widget.FrameLayout slot = new android.widget.FrameLayout(getContext());
        bar.addView(slot, new LayoutParams(0, FILL, wide ? 1f : TOP_NUMBERS.length));

        quickStripContainer = horizontal();
        quickStripContainer.setGravity(Gravity.CENTER_VERTICAL);
        for (String value : TOP_NUMBERS) {
            Button key = textKey(value, NUMBER_SIZE_SP, false, () -> typeCharacter(value));
            key.setTypeface(Typeface.SANS_SERIF);
            key.setPadding(dp(1.5f), 0, dp(1.5f), 0);
            fitOnResize(key, NUMBER_SIZE_SP);
            paintKey(key, quickFill, "?".equals(value) ? mutedInk : ink, KEY_RADIUS_DP);
            key.setLayoutParams(weighted(1));
            if ("?".equals(value)) {
                attachLongPressAlternate(key, "!", 9.5f);
            }
            quickStripContainer.addView(key);
        }
        slot.addView(quickStripContainer, new android.widget.FrameLayout.LayoutParams(FILL, FILL));

        statusOverlayContainer = horizontal();
        statusOverlayContainer.setGravity(Gravity.CENTER_VERTICAL);
        statusOverlayContainer.setPadding(dp(2), 0, 0, 0);

        LinearLayout chipBox = horizontal();
        chipBox.setGravity(Gravity.CENTER_VERTICAL);
        chipBox.setPadding(dp(9), 0, dp(9), 0);
        GradientDrawable chipBg = new GradientDrawable();
        chipBg.setCornerRadius(dp(8));
        chipBg.setColor(quickFill);
        chipBox.setBackground(chipBg);
        LayoutParams chipBoxLp = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(32));
        chipBoxLp.setMarginEnd(dp(6));

        overlayDotView = new View(getContext());
        GradientDrawable dotDrawable = new GradientDrawable();
        dotDrawable.setShape(GradientDrawable.OVAL);
        overlayDotView.setBackground(dotDrawable);
        LayoutParams dotLp = new LayoutParams(dp(7), dp(7));
        dotLp.setMarginEnd(dp(6));
        chipBox.addView(overlayDotView, dotLp);

        overlayChipView = new TextView(getContext());
        overlayChipView.setMaxLines(1);
        overlayChipView.setIncludeFontPadding(false);
        overlayChipView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        overlayChipView.setTextColor(ink);
        chipBox.addView(overlayChipView, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        statusOverlayContainer.addView(chipBox, chipBoxLp);

        android.widget.FrameLayout pillSlot = new android.widget.FrameLayout(getContext());
        overlayPillContainer = horizontal();
        overlayPillContainer.setGravity(Gravity.CENTER_VERTICAL);
        overlayPillContainer.setPadding(dp(9), 0, dp(10), 0);

        overlayIconView = new ImageView(getContext());
        overlayIconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LayoutParams iconLp = new LayoutParams(dp(16), dp(16));
        iconLp.setMarginEnd(dp(5));
        overlayPillContainer.addView(overlayIconView, iconLp);

        overlayTextView = new TextView(getContext());
        overlayTextView.setMaxLines(1);
        overlayTextView.setEllipsize(TextUtils.TruncateAt.END);
        overlayTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        overlayTextView.setTextColor(ink);
        overlayPillContainer.addView(overlayTextView,
                new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        android.widget.FrameLayout.LayoutParams pillLp =
                new android.widget.FrameLayout.LayoutParams(
                        LayoutParams.WRAP_CONTENT, dp(28), Gravity.CENTER_VERTICAL);
        pillSlot.addView(overlayPillContainer, pillLp);
        statusOverlayContainer.addView(pillSlot, new LayoutParams(0, FILL, 1));

        overlayActionView = new ImageView(getContext());
        overlayActionView.setId(R.id.letter_status_action);
        overlayActionView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        overlayActionView.setPadding(dp(7), dp(7), dp(7), dp(7));
        overlayActionView.setImageTintList(ColorStateList.valueOf(mutedInk));
        overlayActionView.setBackground(getContext().getDrawable(R.drawable.bg_ime_chip));
        overlayActionView.setClickable(true);
        overlayActionView.setFocusable(true);
        Haptics.attachKeyTap(overlayActionView);
        overlayActionView.setOnClickListener(v -> {
            if (overlayActionHandler != null) overlayActionHandler.run();
        });
        LayoutParams actLp = new LayoutParams(dp(34), dp(32));
        actLp.setMarginEnd(dp(4));
        statusOverlayContainer.addView(overlayActionView, actLp);
        slot.addView(statusOverlayContainer, new android.widget.FrameLayout.LayoutParams(FILL, FILL));

        if (wide) {
            ImageButton layout = iconKey(R.drawable.letter_split_icon, R.id.letter_layout,
                    divided() ? R.string.letter_merged : R.string.letter_split, () -> {
                        preferSplit = !preferSplit;
                        prefs.edit().putBoolean("split", preferSplit).apply();
                        rebuild();
                    });
            layout.setSelected(divided());
            paintKey(layout, divided() ? keyFill : quickFill, ink, KEY_RADIUS_DP);
            LayoutParams layoutLp = new LayoutParams(dp(38), dp(32));
            layoutLp.setMarginEnd(dp(4));
            layout.setLayoutParams(layoutLp);
            bar.addView(layout);
        }

        ImageView settings = new ImageView(getContext());
        settings.setId(R.id.letter_settings);
        settings.setImageResource(R.drawable.ic_settings);
        settings.setScaleType(ImageView.ScaleType.FIT_CENTER);
        settings.setPadding(dp(6), dp(6), dp(6), dp(6));
        settings.setImageTintList(ColorStateList.valueOf(ink));
        GradientDrawable settingsFace = new GradientDrawable();
        settingsFace.setColor(quickFill);
        settingsFace.setCornerRadius(dp(KEY_RADIUS_DP));
        settings.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), settingsFace, null));
        settings.setClickable(true);
        settings.setFocusable(true);
        settings.setContentDescription(getResources().getString(R.string.ime_settings));
        Haptics.attachKeyTap(settings);
        settings.setOnClickListener(v -> listener.openSettings());
        if (wide) {
            bar.addView(settings, new LayoutParams(dp(38), dp(36)));
        } else {
            // Wrap in a zero-margin weight=1 slot so 11:1 outer division matches
            // the 12 equal weighted(1) columns of the Russian top letter row exactly.
            android.widget.FrameLayout settingsSlot = new android.widget.FrameLayout(getContext());
            android.widget.FrameLayout.LayoutParams innerLp =
                    new android.widget.FrameLayout.LayoutParams(FILL, FILL);
            innerLp.setMargins(dp(1), dp(2), dp(1), dp(2));
            settingsSlot.addView(settings, innerLp);
            bar.addView(settingsSlot, new LayoutParams(0, FILL, 1f));
        }

        bindStatusOverlayViews();
    }

    private void bindStatusOverlayViews() {
        if (quickStripContainer == null || statusOverlayContainer == null) return;
        quickStripContainer.setVisibility(statusOverlayActive ? GONE : VISIBLE);
        statusOverlayContainer.setVisibility(statusOverlayActive ? VISIBLE : GONE);
        if (!statusOverlayActive) return;

        overlayDotView.setBackgroundTintList(ColorStateList.valueOf(overlayDotColor));
        overlayChipView.setText(overlayChipText != null ? overlayChipText : "");
        if (overlayIconRes != 0) {
            overlayIconView.setVisibility(VISIBLE);
            overlayIconView.setImageResource(overlayIconRes);
            overlayIconView.setColorFilter(overlayIconColor);
        } else {
            overlayIconView.setVisibility(GONE);
        }
        overlayTextView.setText(overlayStatusText);
        overlayTextView.setTextColor(overlayTextColor);
        overlayTextView.setVisibility(overlayStatusText.isEmpty() ? GONE : VISIBLE);
        if (overlayPillContainer != null) {
            if (overlayPillColor != Color.TRANSPARENT) {
                GradientDrawable pillBg = new GradientDrawable();
                pillBg.setCornerRadius(dp(99));
                pillBg.setColor(overlayPillColor);
                overlayPillContainer.setBackground(pillBg);
                overlayPillContainer.setPadding(dp(9), 0, dp(10), 0);
            } else {
                overlayPillContainer.setBackground(null);
                overlayPillContainer.setPadding(dp(4), 0, dp(4), 0);
            }
        }
        if (overlayActionIconRes != 0 && overlayActionHandler != null) {
            overlayActionView.setVisibility(VISIBLE);
            overlayActionView.setImageResource(overlayActionIconRes);
            overlayActionView.setContentDescription(overlayActionDesc);
        } else {
            overlayActionView.setVisibility(GONE);
        }
    }

    private void addMiddleArea() {
        LinearLayout middle = new LinearLayout(getContext());
        middle.setOrientation(VERTICAL);
        middle.setPadding(dp(4), 0, dp(4), 0);
        middle.setBaselineAligned(false);
        addView(middle, new LayoutParams(FILL, 0, 1));

        if (emojiOpen) {
            LinearLayout palette = new LinearLayout(getContext());
            EmojiPalette.populate(palette, emoji -> {
                listener.type(emoji);
                leavePanel();
            });
            middle.addView(palette, new LayoutParams(FILL, FILL));
        } else {
            addCharacterRows(middle);
        }
    }

    private void addCharacterRows(LinearLayout container) {
        String[] rows = symbols ? SYMBOLS : english ? ENGLISH : RUSSIAN;
        for (int rowIndex = 0; rowIndex < rows.length; rowIndex++) {
            String line = rows[rowIndex];
            List<View> keys = new ArrayList<>();
            boolean last = rowIndex == rows.length - 1;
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
            addCharacterRow(container, keys.subList(0, middle), keys.subList(middle, keys.size()));
        }
    }

    private boolean divided() {
        return wide && preferSplit;
    }

    private void addCharacterRow(LinearLayout container, List<View> left, List<View> right) {
        LinearLayout row = horizontal();
        container.addView(row, new LayoutParams(FILL, 0, 1));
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

    /**
     * Unified 46dp bottom bar matching ime_layout.xml anchor coordinates:
     * Left anchors [Wave 48dp][Emoji 42dp], right anchor [Enter 48dp], 9dp radius.
     */
    private void addControls() {
        LinearLayout bar = horizontal();
        bar.setId(R.id.letter_bottom_bar);
        bar.setPadding(dp(4), dp(3), dp(4), dp(4));
        int bottomHeight = getResources().getDimensionPixelSize(R.dimen.ime_bottom_bar_height);
        addView(bar, new LayoutParams(FILL, bottomHeight));

        List<View> left = new ArrayList<>(), right = new ArrayList<>();

        // The original adaptive icon includes its Android mask safe-zone. FIT_CENTER
        // uses that intrinsic padding to produce a 24dp mark on a 48dp key.
        ImageButton voice = iconKey(R.drawable.ic_launcher_monochrome, R.id.letter_voice,
                R.string.letter_dictate, listener::voice);
        voice.setScaleType(ImageView.ScaleType.FIT_CENTER);
        paintKey(voice, accentFill, accentInk, BOTTOM_KEY_RADIUS_DP);
        left.add(bottomFixed(voice, 48, true));

        ImageButton emoji = iconKey(R.drawable.ic_emoji, R.id.letter_emoji, R.string.ime_emojis, () -> {
            emojiOpen = !emojiOpen;
            rebuild();
        });
        emoji.setSelected(emojiOpen);
        paintKey(emoji, emojiOpen ? accentFill : actionFill, emojiOpen ? accentInk : ink, BOTTOM_KEY_RADIUS_DP);
        left.add(bottomFixed(emoji, 42, true));

        Button numbers = textKey(symbols ? (english ? "ABC" : "АБВ") : "#+=", 13, true, () -> {
            emojiOpen = false;
            symbols = !symbols;
            rebuild();
        });
        describe(numbers, R.id.letter_symbols, symbols ? R.string.letter_to_letters : R.string.letter_to_numbers);
        paintKey(numbers, actionFill, ink, BOTTOM_KEY_RADIUS_DP);
        left.add(bottomFixed(numbers, 38, true));

        ImageButton language = iconKey(R.drawable.letter_globe, R.id.letter_language,
                english ? R.string.letter_to_ru : R.string.letter_to_en, () -> {
                    emojiOpen = false;
                    english = !english;
                    symbols = false;
                    prefs.edit().putBoolean("english", english).apply();
                    rebuild();
                });
        paintKey(language, actionFill, ink, BOTTOM_KEY_RADIUS_DP);
        left.add(bottomFixed(language, 36, true));

        left.add(spaceKey(!divided()));

        if (divided()) {
            right.add(spaceKey(true));
        }

        Button period = character(".");
        paintKey(period, keyFill, ink, BOTTOM_KEY_RADIUS_DP);
        attachLongPressAlternate(period, ",", 12f);
        right.add(bottomFixed(period, 36, true));

        ImageButton enter = iconKey(R.drawable.ic_enter, R.id.letter_enter, R.string.ime_enter, listener::enter);
        paintKey(enter, actionFill, ink, BOTTOM_KEY_RADIUS_DP);
        right.add(bottomFixed(enter, 48, false));

        if (divided()) {
            LinearLayout first = horizontal(), second = horizontal();
            bar.addView(first, new LayoutParams(0, FILL, 1));
            bar.addView(new android.widget.Space(getContext()), new LayoutParams(dp(54), FILL));
            bar.addView(second, new LayoutParams(0, FILL, 1));
            for (View key : left) first.addView(key);
            for (View key : right) second.addView(key);
        } else {
            for (View key : left) bar.addView(key);
            for (View key : right) bar.addView(key);
        }
    }

    private Button character(String value) {
        Button key = textKey(value, CHARACTER_SIZE_SP, false, () -> typeCharacter(cased(value)));
        key.setTypeface(Typeface.SANS_SERIF);
        key.setPadding(dp(1.5f), 0, dp(1.5f), 0);
        fitOnResize(key, CHARACTER_SIZE_SP);
        if (Character.isLetter(value.charAt(0))) {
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
        paintKey(shift, uppercase ? accentFill : actionFill, uppercase ? accentInk : ink, KEY_RADIUS_DP);
    }

    private void bindLetterCase(Button key, String value) {
        key.setText(cased(value));
        fitLabel(key, CHARACTER_SIZE_SP);
        if ("е".equals(value)) {
            attachLongPressAlternate(key, uppercase ? "Ё" : "ё", 9f);
        }
    }

    private void attachLongPressAlternate(Button key, String alternate, float hintSp) {
        String label = getResources().getString(R.string.letter_type_alternate, alternate);
        key.setTooltipText(label);
        key.setForeground(new CornerHintDrawable(alternate, mutedInk, hintSp, getResources().getDisplayMetrics()));
        key.setOnLongClickListener(v -> {
            Haptics.cursorTick(v);
            typeCharacter(alternate);
            return true;
        });
        ViewCompat.replaceAccessibilityAction(key, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
                label, (view, args) -> view.performLongClick());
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
        Haptics.attachKeyTap(key);
        key.setOnClickListener(v -> click.run());
        key.setLayoutParams(weighted(1));
        paintKey(key, action ? actionFill : keyFill, ink, KEY_RADIUS_DP);
    }

    private View bottomFixed(View key, int widthDp, boolean gapAfter) {
        LayoutParams lp = new LayoutParams(dp(widthDp), FILL);
        lp.setMargins(0, 0, gapAfter ? dp(3) : 0, 0);
        key.setLayoutParams(lp);
        return key;
    }

    private LayoutParams weighted(float weight) {
        LayoutParams lp = new LayoutParams(0, FILL, weight);
        lp.setMargins(dp(1), dp(2), dp(1), dp(2));
        return lp;
    }

    private void paintKey(View key, int fill, int foreground, float radiusDp) {
        GradientDrawable face = new GradientDrawable();
        face.setColor(fill);
        face.setCornerRadius(dp(radiusDp));
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), face, null));
        if (key instanceof Button) ((Button) key).setTextColor(foreground);
        else ((ImageButton) key).setImageTintList(ColorStateList.valueOf(foreground));
    }

    private ImageButton deleteKey() {
        ImageButton key = iconKey(R.drawable.ic_backspace, R.id.letter_delete, R.string.ime_backspace, listener::backspace);
        Runnable repeat = new Runnable() {
            @Override public void run() {
                if (key.isShown() && key.isPressed()) {
                    Haptics.cursorTick(key);
                    listener.backspace();
                    key.postDelayed(this, 50);
                }
            }
        };
        key.setOnLongClickListener(v -> {
            Haptics.cursorTick(v);
            listener.backspace();
            if (key.isPressed()) key.postDelayed(repeat, 50);
            return true;
        });
        key.setOnTouchListener((v, e) -> {
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN && v.isEnabled()) {
                Haptics.keyTap(v);
            } else if (act != MotionEvent.ACTION_MOVE) {
                key.removeCallbacks(repeat);
            }
            return false;
        });
        return key;
    }

    private Button spaceKey(boolean gapAfter) {
        Button key = textKey(getResources().getString(R.string.ime_space), 14, true, () -> listener.type(" "));
        fitOnResize(key, 14);
        paintKey(key, keyFill, ink, BOTTOM_KEY_RADIUS_DP);
        LayoutParams lp = new LayoutParams(0, FILL, 1f);
        lp.setMargins(0, 0, gapAfter ? dp(3) : 0, 0);
        key.setLayoutParams(lp);
        SpaceSwipeController.attach(key, () -> listener.type(" "), listener::moveCursor);
        return key;
    }

    private int color(int attribute) {
        return MaterialColors.getColor(this, attribute, Color.TRANSPARENT);
    }

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    /** Subtle top-right long-press hint (e.g. "ё" on the "е" key) without altering the key label. */
    private static final class CornerHintDrawable extends Drawable {
        private final String hint;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float insetX;
        private final float insetY;

        CornerHintDrawable(String hint, int mutedInk, float hintSp, DisplayMetrics metrics) {
            this.hint = hint;
            int alpha = Math.round(255 * 0.65f);
            paint.setColor((alpha << 24) | (mutedInk & 0x00FFFFFF));
            paint.setTypeface(Typeface.SANS_SERIF);
            paint.setTextAlign(Paint.Align.RIGHT);
            paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, hintSp, metrics));
            insetX = 3.5f * metrics.density;
            insetY = (hintSp > 10f ? 2f : 3f) * metrics.density;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.width() <= 0 || bounds.height() <= 0) return;
            Paint.FontMetrics fm = paint.getFontMetrics();
            canvas.drawText(hint, bounds.right - insetX, bounds.top + insetY - fm.ascent, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
