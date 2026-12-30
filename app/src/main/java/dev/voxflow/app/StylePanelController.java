package dev.voxflow.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Full-height 232 dp style picker sheet: 2x2 grid on phones, 4x1 on wide screens.
 * Preserves user-defined names, all 12 StyleIcon variants, and legacy emoji labels
 * from {@link VariantStore} without overwriting stored settings.
 */
final class StylePanelController {

    interface Listener {
        void onStyleChosen(int index);
        void onEditRequested();
        void onClosed(View returnFocusTarget);
    }

    private final Context context;
    private final View panel;
    private final View mainPanel;
    private final LinearLayout grid;
    private final Listener listener;
    private boolean processingLocked;
    private View openerView;

    StylePanelController(Context context, View root, View mainPanel, Listener listener) {
        this.context = context;
        this.mainPanel = mainPanel;
        this.listener = listener;
        this.panel = root.findViewById(R.id.ime_panel_style);
        this.grid = panel.findViewById(R.id.ime_style_grid);

        View close = panel.findViewById(R.id.ime_style_back);
        Haptics.attachKeyTap(close);
        close.setOnClickListener(v -> close());

        View edit = panel.findViewById(R.id.ime_style_edit);
        Haptics.attachKeyTap(edit);
        edit.setOnClickListener(v -> listener.onEditRequested());

        TouchDelegateGroup group = new TouchDelegateGroup(panel);
        group.add((ViewGroup) panel, close, 44);
        group.add((ViewGroup) panel, edit, 44);
        group.install(panel);

        refresh();
    }

    boolean isOpen() {
        return panel.getVisibility() == View.VISIBLE;
    }

    void setProcessingLocked(boolean locked) {
        if (processingLocked == locked) return;
        processingLocked = locked;
        if (locked && isOpen()) close();
        refresh();
    }

    void open(View opener) {
        open(opener, PostProcessingSettings.isEnabled(context), VariantStore.getSelected(context));
    }

    void open(View opener, boolean effectiveEnabled, int effectiveStyleIndex) {
        if (processingLocked) return;
        this.openerView = opener;
        applyWidePadding();
        refresh(effectiveEnabled, effectiveStyleIndex);
        mainPanel.setVisibility(View.INVISIBLE);
        panel.setVisibility(View.VISIBLE);
        panel.jumpDrawablesToCurrentState();
        View title = panel.findViewById(R.id.ime_style_title);
        if (title != null) title.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
    }

    void close() {
        if (!isOpen()) return;
        panel.setVisibility(View.GONE);
        mainPanel.setVisibility(View.VISIBLE);
        mainPanel.jumpDrawablesToCurrentState();
        View target = openerView;
        openerView = null;
        listener.onClosed(target);
    }

    void closeSilently() {
        if (!isOpen()) return;
        panel.setVisibility(View.GONE);
        openerView = null;
    }

    private void applyWidePadding() {
        int widthPx = panel.getWidth() > 0 ? panel.getWidth()
                : context.getResources().getDisplayMetrics().widthPixels;
        boolean wide = widthPx >= dp(600);
        int hPad = dp(wide ? 60 : 10);
        panel.setPadding(hPad, dp(7), hPad, dp(10));
    }

    void refresh() {
        refresh(PostProcessingSettings.isEnabled(context), VariantStore.getSelected(context));
    }

    void refresh(boolean enabled, int current) {
        if (grid == null) return;
        grid.removeAllViews();
        int widthPx = panel.getWidth() > 0 ? panel.getWidth()
                : context.getResources().getDisplayMetrics().widthPixels;
        boolean wide = widthPx >= dp(600);
        boolean compact = widthPx < dp(360);

        if (wide) {
            LinearLayout row = makeRow(0);
            for (int i = 0; i < VariantStore.COUNT; i++) {
                row.addView(buildTile(i, enabled && i == current, compact), tileParams(i > 0));
            }
            grid.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            LinearLayout top = makeRow(0);
            LinearLayout bottom = makeRow(dp(6));
            top.addView(buildTile(0, enabled && current == 0, compact), tileParams(false));
            top.addView(buildTile(1, enabled && current == 1, compact), tileParams(true));
            bottom.addView(buildTile(2, enabled && current == 2, compact), tileParams(false));
            bottom.addView(buildTile(3, enabled && current == 3, compact), tileParams(true));
            grid.addView(top, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            grid.addView(bottom, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }
    }

    private LinearLayout makeRow(int topMargin) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = topMargin;
        row.setLayoutParams(lp);
        return row;
    }

    private LinearLayout.LayoutParams tileParams(boolean marginStart) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        if (marginStart) lp.setMarginStart(dp(6));
        return lp;
    }

    private View buildTile(int index, boolean selected, boolean compact) {
        int bgColor = context.getColor(selected ? R.color.ime_selected_bg : R.color.ime_key_action_fill);
        int fgColor = context.getColor(selected ? R.color.ime_selected : R.color.ime_text);
        int rippleColor = context.getColor(R.color.ime_pressed);

        FrameLayout card = new FrameLayout(context);
        card.setId(tileId(index));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(13));
        card.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), bg, null));
        card.setClickable(!processingLocked);
        card.setFocusable(true);
        card.setSelected(selected);

        LinearLayout center = new LinearLayout(context);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(8), dp(6), dp(8), dp(6));

        StyleIcon icon = VariantStore.getIcon(context, index);
        if (icon != null) {
            ImageView iv = new ImageView(context);
            iv.setImageResource(icon.drawable);
            iv.setImageTintList(ColorStateList.valueOf(fgColor));
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            center.addView(iv, new LinearLayout.LayoutParams(dp(22), dp(22)));
        } else {
            TextView legacy = new TextView(context);
            legacy.setText(VariantStore.shortLabel(context, index));
            legacy.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
            legacy.setTextColor(fgColor);
            legacy.setIncludeFontPadding(false);
            legacy.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            center.addView(legacy, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        String fullName = VariantStore.getName(context, index);
        TextView nameView = new TextView(context);
        nameView.setText(fullName);
        nameView.setTextColor(fgColor);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 14f : 15f);
        nameView.setMaxLines(1);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        nameView.setGravity(Gravity.CENTER);
        nameView.setTypeface(Typeface.SANS_SERIF);
        nameView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameLp.topMargin = dp(6);
        center.addView(nameView, nameLp);

        card.addView(center, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (selected) {
            ImageView tick = new ImageView(context);
            tick.setImageResource(R.drawable.vf_check);
            tick.setImageTintList(ColorStateList.valueOf(fgColor));
            tick.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            FrameLayout.LayoutParams tickLp = new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.TOP | Gravity.END);
            tickLp.setMargins(0, dp(8), dp(9), 0);
            card.addView(tick, tickLp);
        }

        card.setContentDescription(selected
                ? context.getString(R.string.variant_selected_desc, fullName)
                : fullName);

        Haptics.attachKeyTap(card);
        card.setOnClickListener(v -> {
            if (processingLocked) return;
            listener.onStyleChosen(index);
        });
        return card;
    }

    private static int tileId(int index) {
        switch (index) {
            case 0: return R.id.ime_variant_1;
            case 1: return R.id.ime_variant_2;
            case 2: return R.id.ime_variant_3;
            default: return R.id.ime_variant_4;
        }
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
