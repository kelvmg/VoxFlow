package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;

/**
 * The four numbered processing styles. The radio button on the left selects the
 * active style for the next dictation; tapping the row opens the editor.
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
            RadioButton radio = row.findViewById(R.id.row_radio);
            TextView badge = row.findViewById(R.id.row_badge);
            TextView name = row.findViewById(R.id.row_name);
            TextView customBadge = row.findViewById(R.id.row_custom_badge);
            TextView preview = row.findViewById(R.id.row_preview);

            String styleName = VariantStore.getName(this, i);
            badge.setText(VariantStore.shortLabel(this, i));
            name.setText(styleName);
            customBadge.setVisibility(VariantStore.isStyleCustomized(this, i)
                    ? View.VISIBLE : View.GONE);
            String old = VariantStore.legacyPrompt(this, i);
            preview.setText(firstLine(old == null ? VariantStore.styleTask(this, i) : old));

            boolean isSelected = i == selected;
            radio.setChecked(isSelected);
            radio.setContentDescription(styleName);
            ViewCompat.setStateDescription(radio, getString(isSelected
                    ? R.string.variants_selected : R.string.variants_not_selected));
            row.setSelected(isSelected);

            final int index = i;
            radio.setOnClickListener(v -> {
                VariantStore.setSelected(this, index);
                render();
            });
            row.setOnClickListener(v -> {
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
                params.leftMargin = (int) (54 * getResources().getDisplayMetrics().density);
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
