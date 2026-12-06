package dev.voxflow.app;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;

/** Returns a draft choice to the editor. Dismissing the sheet makes no change. */
public class StyleIconSheet extends BottomSheetDialogFragment {
    static final String RESULT = "style_icon_choice";
    static final String ICON = "icon";

    public StyleIconSheet() {
        super(R.layout.style_icon_sheet);
    }

    static StyleIconSheet create(StyleIcon current) {
        Bundle args = new Bundle();
        if (current != null) args.putString(ICON, current.name());
        StyleIconSheet sheet = new StyleIconSheet();
        sheet.setArguments(args);
        return sheet;
    }

    @Override
    public void onViewCreated(View view, Bundle state) {
        super.onViewCreated(view, state);
        view.findViewById(R.id.close_icons).setOnClickListener(v -> dismiss());
        LinearLayout grid = view.findViewById(R.id.icon_grid);
        LayoutInflater inflater = LayoutInflater.from(grid.getContext());
        String current = requireArguments().getString(ICON);
        StyleIcon[] icons = StyleIcon.values();
        for (int start = 0; start < icons.length; start += 4) {
            LinearLayout row = new LinearLayout(grid.getContext());
            grid.addView(row);
            for (int i = start; i < Math.min(start + 4, icons.length); i++) {
                StyleIcon icon = icons[i];
                MaterialButton tile = (MaterialButton) inflater.inflate(R.layout.style_icon_choice, row, false);
                boolean selected = icon.name().equals(current);
                int ink = MaterialColors.getColor(tile, selected
                        ? com.google.android.material.R.attr.colorOnPrimaryContainer
                        : com.google.android.material.R.attr.colorOnSurface);
                int fill = MaterialColors.getColor(tile, selected
                        ? com.google.android.material.R.attr.colorPrimaryContainer
                        : com.google.android.material.R.attr.colorSurfaceContainerLow);
                tile.setIconResource(icon.drawable);
                tile.setText(icon.label);
                tile.setIconTint(ColorStateList.valueOf(ink));
                tile.setTextColor(ink);
                tile.setBackgroundTintList(ColorStateList.valueOf(fill));
                tile.setSelected(selected);
                tile.setOnClickListener(v -> {
                    Bundle result = new Bundle();
                    result.putString(ICON, icon.name());
                    getParentFragmentManager().setFragmentResult(RESULT, result);
                    dismiss();
                });
                row.addView(tile);
            }
        }
    }
}
