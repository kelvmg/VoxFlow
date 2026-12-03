package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;

/**
 * The four numbered processing variants. A tap selects the variant for the next
 * dictation, so the screen and the keyboard panel choose the same thing; the
 * arrow opens the editor.
 */
public class VariantsActivity extends AppCompatActivity {

    private LinearLayout list;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_variants);

        list = findViewById(R.id.variants_list);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }

    private void render() {
        list.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);
        int selected = VariantStore.getSelected(this);
        for (int i = 0; i < VariantStore.COUNT; i++) {
            View row = inflater.inflate(R.layout.item_variant_row, list, false);
            TextView badge = row.findViewById(R.id.row_badge);
            TextView name = row.findViewById(R.id.row_name);
            TextView preview = row.findViewById(R.id.row_preview);
            View check = row.findViewById(R.id.row_check);

            badge.setText(VariantStore.shortLabel(this, i));
            name.setText(VariantStore.getName(this, i));
            String old = VariantStore.legacyPrompt(this, i);
            preview.setText(firstLine(old == null ? VariantStore.styleTask(this, i) : old));
            boolean isSelected = i == selected;
            check.setVisibility(isSelected ? View.VISIBLE : View.GONE);
            // The check mark ignores accessibility, so the row itself must say
            // whether this variant is the active one.
            row.setSelected(isSelected);
            ViewCompat.setStateDescription(row, getString(isSelected
                    ? R.string.variants_selected : R.string.variants_not_selected));
            // The drawable is white, so it needs an image tint, not a
            // background tint, or the mark disappears in the light theme.
            ((android.widget.ImageView) check).setImageTintList(
                    android.content.res.ColorStateList.valueOf(
                            ContextCompat.getColor(this, R.color.status_ok)));

            final int index = i;
            row.setOnClickListener(v -> {
                VariantStore.setSelected(this, index);
                render();
            });
            row.findViewById(R.id.row_edit).setOnClickListener(v -> {
                Intent intent = new Intent(this, VariantEditActivity.class);
                intent.putExtra(VariantEditActivity.EXTRA_INDEX, index);
                startActivity(intent);
            });
            list.addView(row);
            if (i < VariantStore.COUNT - 1) {
                View divider = new View(this);
                int height = (int) (1 * getResources().getDisplayMetrics().density);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, height);
                params.leftMargin = (int) (66 * getResources().getDisplayMetrics().density);
                divider.setLayoutParams(params);
                divider.setBackgroundColor(ContextCompat.getColor(this, R.color.md_outline_variant));
                list.addView(divider);
            }
        }
    }

    private String firstLine(String prompt) {
        String text = prompt == null ? "" : prompt.trim();
        int cut = text.indexOf("\n\n");
        return cut > 0 ? text.substring(0, cut) : text;
    }
}
