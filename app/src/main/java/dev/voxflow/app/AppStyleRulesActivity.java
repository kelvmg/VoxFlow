package dev.voxflow.app;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Manages per-app dictation mode/style rules ({@link AppStyleRules}).
 */
public class AppStyleRulesActivity extends AppCompatActivity {
    private LinearLayout listContainer;
    private View emptyView;

    private static final class InstalledApp {
        final String packageName;
        final String label;
        final Drawable icon;

        InstalledApp(String packageName, String label, Drawable icon) {
            this.packageName = packageName;
            this.label = label;
            this.icon = icon;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_app_style_rules);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        listContainer = findViewById(R.id.app_styles_list_container);
        emptyView = findViewById(R.id.txt_app_styles_empty);
        findViewById(R.id.btn_add_app_style).setOnClickListener(v -> {
            Haptics.keyTap(v);
            openAppPickerSheet();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshList();
    }

    private void refreshList() {
        List<AppStyleRules.Rule> rules = AppStyleRules.list(this);
        listContainer.removeAllViews();
        if (rules.isEmpty()) {
            listContainer.setVisibility(View.GONE);
            emptyView.setVisibility(View.VISIBLE);
            return;
        }
        listContainer.setVisibility(View.VISIBLE);
        emptyView.setVisibility(View.GONE);

        float d = getResources().getDisplayMetrics().density;
        PackageManager pm = getPackageManager();
        int onSurface = MaterialColors.getColor(listContainer,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(listContainer,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF666A73);
        int dividerColor = MaterialColors.getColor(listContainer,
                com.google.android.material.R.attr.colorOutlineVariant, 0x33888888);

        for (int i = 0; i < rules.size(); i++) {
            AppStyleRules.Rule rule = rules.get(i);
            if (i > 0) {
                View div = new View(this);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(d)));
                dlp.setMarginStart(Math.round(58 * d));
                div.setLayoutParams(dlp);
                div.setBackgroundColor(dividerColor);
                listContainer.addView(div);
            }

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Math.round(62 * d));
            row.setPadding(Math.round(14 * d), Math.round(10 * d), Math.round(8 * d), Math.round(10 * d));
            row.setClickable(true);
            row.setFocusable(true);

            ImageView icon = new ImageView(this);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(Math.round(32 * d), Math.round(32 * d));
            ilp.setMarginEnd(Math.round(12 * d));
            icon.setLayoutParams(ilp);
            try {
                icon.setImageDrawable(pm.getApplicationIcon(rule.packageName));
            } catch (Exception e) {
                icon.setImageResource(R.drawable.ic_style_text);
                icon.setColorFilter(muted);
            }
            row.addView(icon);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView title = new TextView(this);
            title.setText(rule.appLabel);
            title.setTextColor(onSurface);
            title.setTextSize(15.5f);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            col.addView(title);

            TextView sub = new TextView(this);
            sub.setText(rule.isLocal()
                    ? getString(R.string.app_styles_mode_local)
                    : getString(R.string.app_styles_mode_style_prefix,
                            VariantStore.getName(this, rule.variantIndex)));
            sub.setTextColor(muted);
            sub.setTextSize(13f);
            col.addView(sub);
            row.addView(col);

            ImageButton del = new ImageButton(this);
            del.setImageResource(R.drawable.ic_delete);
            del.setBackgroundResource(R.drawable.bg_ime_icon_button);
            del.setColorFilter(muted);
            del.setContentDescription(getString(R.string.journal_delete));
            del.setLayoutParams(new LinearLayout.LayoutParams(Math.round(44 * d), Math.round(44 * d)));
            del.setOnClickListener(v -> {
                Haptics.keyTap(v);
                AppStyleRules.remove(this, rule.packageName);
                refreshList();
            });
            row.addView(del);

            row.setOnClickListener(v -> {
                Haptics.keyTap(v);
                openModeChooser(rule.packageName, rule.appLabel, rule);
            });
            listContainer.addView(row);
        }
    }

    private List<InstalledApp> loadInstalledApps() {
        PackageManager pm = getPackageManager();
        Intent query = new Intent(Intent.ACTION_MAIN);
        query.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(query, 0);
        Set<String> seen = new HashSet<>();
        List<InstalledApp> apps = new ArrayList<>();
        for (ResolveInfo ri : resolved) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || !seen.add(pkg)) continue;
            CharSequence lbl = ri.loadLabel(pm);
            String name = lbl == null || lbl.toString().trim().isEmpty() ? pkg : lbl.toString().trim();
            Drawable icon = null;
            try {
                icon = ri.loadIcon(pm);
            } catch (Exception ignored) {}
            apps.add(new InstalledApp(pkg, name, icon));
        }
        apps.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
        return apps;
    }

    private void openAppPickerSheet() {
        List<InstalledApp> allApps = loadInstalledApps();
        BottomSheetDialog dialog = new BottomSheetDialog(this);
        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(listContainer,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(listContainer,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF666A73);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(Math.round(16 * d), Math.round(12 * d), Math.round(16 * d), Math.round(20 * d));

        TextView title = new TextView(this);
        title.setText(R.string.app_styles_pick_app);
        title.setTextColor(onSurface);
        title.setTextSize(18f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setPadding(Math.round(4 * d), Math.round(4 * d), Math.round(4 * d), Math.round(10 * d));
        root.addView(title);

        EditText search = new EditText(this);
        search.setHint(R.string.app_styles_search_hint);
        search.setSingleLine(true);
        search.setTextColor(onSurface);
        search.setHintTextColor(muted);
        search.setPadding(Math.round(12 * d), Math.round(10 * d), Math.round(12 * d), Math.round(10 * d));
        search.setBackgroundResource(R.drawable.bg_group);
        root.addView(search);

        ScrollView scroll = new ScrollView(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(360 * d));
        slp.topMargin = Math.round(10 * d);
        scroll.setLayoutParams(slp);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(container);
        root.addView(scroll);

        Runnable render = () -> {
            container.removeAllViews();
            String q = search.getText() == null ? "" : search.getText().toString().trim().toLowerCase(Locale.ROOT);
            for (InstalledApp app : allApps) {
                if (!q.isEmpty() && !app.label.toLowerCase(Locale.ROOT).contains(q)
                        && !app.packageName.toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(Math.round(52 * d));
                row.setPadding(Math.round(6 * d), Math.round(8 * d), Math.round(6 * d), Math.round(8 * d));
                row.setClickable(true);
                row.setFocusable(true);

                ImageView iv = new ImageView(this);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(Math.round(28 * d), Math.round(28 * d));
                ilp.setMarginEnd(Math.round(12 * d));
                iv.setLayoutParams(ilp);
                if (app.icon != null) iv.setImageDrawable(app.icon);
                row.addView(iv);

                TextView tv = new TextView(this);
                tv.setText(app.label);
                tv.setTextColor(onSurface);
                tv.setTextSize(15f);
                row.addView(tv);

                row.setOnClickListener(v -> {
                    dialog.dismiss();
                    openModeChooser(app.packageName, app.label, AppStyleRules.findForPackage(this, app.packageName));
                });
                container.addView(row);
            }
        };
        render.run();
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { render.run(); }
        });

        dialog.setContentView(root);
        dialog.show();
    }

    private void openModeChooser(String packageName, String appLabel, AppStyleRules.Rule existing) {
        CharSequence[] labels = new CharSequence[VariantStore.COUNT + 1];
        labels[0] = getString(R.string.app_styles_mode_local);
        for (int i = 0; i < VariantStore.COUNT; i++) {
            labels[i + 1] = getString(R.string.app_styles_mode_style_prefix, VariantStore.getName(this, i));
        }
        int checked = 0;
        if (existing != null && !existing.isLocal()) {
            checked = existing.variantIndex + 1;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.app_styles_pick_mode, appLabel))
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    if (which == 0) {
                        AppStyleRules.put(this, new AppStyleRules.Rule(
                                packageName, appLabel, AppStyleRules.MODE_LOCAL, 0));
                    } else {
                        AppStyleRules.put(this, new AppStyleRules.Rule(
                                packageName, appLabel, AppStyleRules.MODE_STYLE, which - 1));
                    }
                    d.dismiss();
                    refreshList();
                })
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }
}
