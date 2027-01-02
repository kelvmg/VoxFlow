package dev.voxflow.app;

import android.content.Intent;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.widget.NestedScrollView;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;

/**
 * Four-step Quick Start bottom sheet ("Шаг N из 4") matching setupDark.png:
 * 1) Speech model, 2) Enable keyboard, 3) Select VoxFlow, 4) Microphone permission.
 * Always reflects live Android state and never blocks reading or manual typing.
 */
final class QuickStartSheet {
    interface Callbacks {
        boolean isModelReady();
        String activeModelName();
        boolean isKeyboardEnabled();
        boolean isKeyboardSelected();
        boolean hasMicPermission();
        void requestMicPermission();
    }

    private QuickStartSheet() {}

    static int completedSteps(Callbacks cb) {
        int done = 0;
        if (cb.isModelReady()) done++;
        if (cb.isKeyboardEnabled()) done++;
        if (cb.isKeyboardSelected()) done++;
        if (cb.hasMicPermission()) done++;
        return done;
    }

    static BottomSheetDialog show(AppCompatActivity activity, Callbacks cb) {
        BottomSheetDialog dialog = new BottomSheetDialog(activity);
        float d = activity.getResources().getDisplayMetrics().density;

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(Math.round(16 * d), Math.round(16 * d), Math.round(16 * d), Math.round(20 * d));

        int onSurface = MaterialColors.getColor(root,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(root,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int primary = MaterialColors.getColor(root,
                com.google.android.material.R.attr.colorPrimary, 0xFF4A5600);
        int dividerColor = MaterialColors.getColor(root,
                com.google.android.material.R.attr.colorOutlineVariant, 0xFFDADBD2);

        TextView header = new TextView(activity);
        header.setText(R.string.settings_quick_start);
        header.setTextColor(onSurface);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        header.setTypeface(null, android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = Math.round(14 * d);
        header.setLayoutParams(hlp);
        root.addView(header);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_group_card);

        addStepRow(activity, card, d, onSurface, muted, primary,
                cb.isModelReady(),
                activity.getString(R.string.settings_step_model),
                cb.isModelReady() ? cb.activeModelName() : activity.getString(R.string.settings_choose_action),
                () -> {
                    dialog.dismiss();
                    activity.startActivity(new Intent(activity, ModelsActivity.class));
                });
        addDivider(activity, card, d, dividerColor);
        addStepRow(activity, card, d, onSurface, muted, primary,
                cb.isKeyboardEnabled(),
                activity.getString(R.string.settings_step_enable_kb),
                "",
                () -> {
                    dialog.dismiss();
                    activity.startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
                });
        addDivider(activity, card, d, dividerColor);
        addStepRow(activity, card, d, onSurface, muted, primary,
                cb.isKeyboardSelected(),
                activity.getString(R.string.settings_step_select_kb),
                "",
                () -> {
                    dialog.dismiss();
                    InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
                    if (imm != null) imm.showInputMethodPicker();
                });
        addDivider(activity, card, d, dividerColor);
        addStepRow(activity, card, d, onSurface, muted, primary,
                cb.hasMicPermission(),
                activity.getString(R.string.settings_step_mic),
                "",
                () -> {
                    dialog.dismiss();
                    cb.requestMicPermission();
                });

        root.addView(card);

        LinearLayout hintRow = new LinearLayout(activity);
        hintRow.setOrientation(LinearLayout.HORIZONTAL);
        hintRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = Math.round(14 * d);
        hintLp.bottomMargin = Math.round(16 * d);
        hintRow.setLayoutParams(hintLp);

        ImageView shield = new ImageView(activity);
        shield.setLayoutParams(new LinearLayout.LayoutParams(Math.round(18 * d), Math.round(18 * d)));
        shield.setImageResource(R.drawable.ic_shield);
        shield.setColorFilter(primary);
        shield.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        hintRow.addView(shield);

        TextView hint = new TextView(activity);
        LinearLayout.LayoutParams txtLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        txtLp.setMarginStart(Math.round(10 * d));
        hint.setLayoutParams(txtLp);
        hint.setText(R.string.settings_step_mic_hint);
        hint.setTextColor(muted);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        hintRow.addView(hint);
        root.addView(hintRow);

        MaterialButton doneBtn = new MaterialButton(activity);
        doneBtn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(52 * d)));
        doneBtn.setCornerRadius(Math.round(16 * d));
        doneBtn.setText(R.string.settings_done);
        doneBtn.setOnClickListener(v -> dialog.dismiss());
        root.addView(doneBtn);

        NestedScrollView scroll = new NestedScrollView(activity);
        scroll.setFillViewport(true);
        scroll.addView(root, new NestedScrollView.LayoutParams(
                NestedScrollView.LayoutParams.MATCH_PARENT,
                NestedScrollView.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(scroll);
        dialog.show();
        return dialog;
    }

    private static void addStepRow(AppCompatActivity activity, LinearLayout parent, float d,
                                   int onSurface, int muted, int primary,
                                   boolean done, String label, String value, Runnable onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Math.round(56 * d));
        row.setPadding(Math.round(16 * d), Math.round(12 * d), Math.round(16 * d), Math.round(12 * d));
        row.setClickable(true);
        row.setFocusable(true);
        TypedValue ripple = new TypedValue();
        activity.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
        if (ripple.resourceId != 0) row.setBackgroundResource(ripple.resourceId);

        ImageView check = new ImageView(activity);
        check.setLayoutParams(new LinearLayout.LayoutParams(Math.round(20 * d), Math.round(20 * d)));
        check.setImageResource(done ? R.drawable.vf_check : R.drawable.vf_right);
        check.setColorFilter(done ? primary : muted);
        check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(check);

        TextView title = new TextView(activity);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(Math.round(14 * d));
        title.setLayoutParams(tlp);
        title.setText(label);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        row.addView(title);

        if (value != null && !value.isEmpty()) {
            TextView val = new TextView(activity);
            val.setText(value);
            val.setTextColor(muted);
            val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            vlp.setMarginEnd(Math.round(6 * d));
            val.setLayoutParams(vlp);
            row.addView(val);
        }

        ImageView arrow = new ImageView(activity);
        arrow.setLayoutParams(new LinearLayout.LayoutParams(Math.round(18 * d), Math.round(18 * d)));
        arrow.setImageResource(R.drawable.vf_right);
        arrow.setColorFilter(muted);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(arrow);

        row.setOnClickListener(v -> {
            Haptics.keyTap(v);
            onClick.run();
        });
        parent.addView(row);
    }

    private static void addDivider(AppCompatActivity activity, LinearLayout parent, float d, int color) {
        View div = new View(activity);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(d)));
        lp.setMargins(Math.round(16 * d), 0, Math.round(16 * d), 0);
        div.setLayoutParams(lp);
        div.setBackgroundColor(color);
        parent.addView(div);
    }
}
