package dev.voxflow.app;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.color.MaterialColors;

/**
 * Material 3 bottom sheet to pick a provider preset in ConnectionActivity.
 */
public class ProviderPickerSheet extends BottomSheetDialogFragment {

    static final String RESULT = "provider_picker_result";
    static final String INDEX = "index";
    private static final String ARG_CURRENT = "current";

    public ProviderPickerSheet() {
        super(R.layout.sheet_picker_list);
    }

    static ProviderPickerSheet create(String currentName) {
        Bundle args = new Bundle();
        args.putString(ARG_CURRENT, currentName == null ? "" : currentName);
        ProviderPickerSheet sheet = new ProviderPickerSheet();
        sheet.setArguments(args);
        return sheet;
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        ((TextView) view.findViewById(R.id.picker_title))
                .setText(R.string.processing_provider_picker_title);
        view.findViewById(R.id.picker_close).setOnClickListener(v -> dismiss());

        String current = requireArguments().getString(ARG_CURRENT, "");
        String[] providers = getResources().getStringArray(R.array.processing_providers);
        LinearLayout container = view.findViewById(R.id.picker_items);
        float density = getResources().getDisplayMetrics().density;
        int padH = Math.round(20 * density);
        int padV = Math.round(12 * density);
        int minH = Math.round(52 * density);
        int iconSize = Math.round(20 * density);

        int primary = MaterialColors.getColor(container, com.google.android.material.R.attr.colorPrimary);
        int onSurface = MaterialColors.getColor(container, com.google.android.material.R.attr.colorOnSurface);

        for (int i = 0; i < providers.length; i++) {
            final int position = i;
            String label = providers[i];
            boolean selected = label.equals(current) || (current.isEmpty() && i == 0);

            LinearLayout row = new LinearLayout(requireContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(minH);
            row.setPadding(padH, padV, padH, padV);
            android.util.TypedValue bg = new android.util.TypedValue();
            requireContext().getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackground, bg, true);
            row.setBackgroundResource(bg.resourceId);
            row.setClickable(true);
            row.setFocusable(true);

            TextView text = new TextView(requireContext());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            text.setLayoutParams(lp);
            text.setText(label);
            text.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge);
            text.setTextColor(selected ? primary : onSurface);
            row.addView(text);

            if (selected) {
                ImageView check = new ImageView(requireContext());
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(iconSize, iconSize);
                clp.setMarginStart(Math.round(8 * density));
                check.setLayoutParams(clp);
                check.setImageResource(R.drawable.ic_check_circle);
                check.setImageTintList(ColorStateList.valueOf(primary));
                check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                row.addView(check);
            }

            row.setOnClickListener(v -> {
                Bundle out = new Bundle();
                out.putInt(INDEX, position);
                getParentFragmentManager().setFragmentResult(RESULT, out);
                dismiss();
            });
            container.addView(row);
        }
    }
}
