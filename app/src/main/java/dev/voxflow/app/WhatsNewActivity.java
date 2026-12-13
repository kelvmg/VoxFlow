package dev.voxflow.app;

import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.color.MaterialColors;

import java.util.List;
import java.util.Locale;

/**
 * Offline "What's new" screen for VoxFlow 0.40.0 (accessible from Help).
 */
public class WhatsNewActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_whats_new);

        boolean ru = HelpArticles.isRussian(Locale.getDefault());
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        TextView versionLabel = findViewById(R.id.txt_whats_new_version);
        versionLabel.setText(getString(R.string.app_name) + " " + appVersionName());

        LinearLayout container = findViewById(R.id.whats_new_list);
        List<HelpArticles.ReleaseHighlight> items = HelpArticles.whatsNew040();
        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(container,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(container,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int dividerColor = MaterialColors.getColor(container,
                com.google.android.material.R.attr.colorOutlineVariant, 0xFFDADBD2);

        TypedValue ripple = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);

        for (int i = 0; i < items.size(); i++) {
            HelpArticles.ReleaseHighlight item = items.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Math.round(64 * d));
            row.setPadding(Math.round(16 * d), Math.round(12 * d), Math.round(16 * d), Math.round(12 * d));
            row.setClickable(true);
            row.setFocusable(true);
            if (ripple.resourceId != 0) row.setBackgroundResource(ripple.resourceId);

            ImageView icon = new ImageView(this);
            icon.setLayoutParams(new LinearLayout.LayoutParams(Math.round(22 * d), Math.round(22 * d)));
            icon.setImageResource(item.iconRes);
            icon.setColorFilter(onSurface);
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(icon);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            clp.setMarginStart(Math.round(14 * d));
            col.setLayoutParams(clp);

            TextView title = new TextView(this);
            title.setText(ru ? item.titleRu : item.titleEn);
            title.setTextColor(onSurface);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            col.addView(title);

            TextView sub = new TextView(this);
            sub.setText(ru ? item.subtitleRu : item.subtitleEn);
            sub.setTextColor(muted);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            col.addView(sub);

            row.addView(col);

            ImageView chevron = new ImageView(this);
            chevron.setLayoutParams(new LinearLayout.LayoutParams(Math.round(18 * d), Math.round(18 * d)));
            chevron.setImageResource(R.drawable.vf_right);
            chevron.setColorFilter(muted);
            chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(chevron);

            row.setOnClickListener(v -> {
                Haptics.keyTap(v);
                Intent intent = new Intent(this, HelpActivity.class);
                intent.putExtra(HelpActivity.EXTRA_TOPIC_ID, item.topicId);
                startActivity(intent);
            });
            container.addView(row);

            if (i + 1 < items.size()) {
                View divider = new View(this);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(d)));
                dlp.setMargins(Math.round(16 * d), 0, Math.round(16 * d), 0);
                divider.setLayoutParams(dlp);
                divider.setBackgroundColor(dividerColor);
                container.addView(divider);
            }
        }
    }

    private String appVersionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && pi.versionName != null) {
                return pi.versionName.replace("-debug", "");
            }
        } catch (Exception ignored) {
        }
        return "0.40.0";
    }
}
