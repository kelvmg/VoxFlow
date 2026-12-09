package dev.voxflow.app;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Collator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class GlossaryActivity extends AppCompatActivity {
    private EditText query;
    private TextView count;
    private ListView list;
    private View bulkButton;
    private View emptyArea;
    private View noMatchesView;
    private ArrayAdapter<String> adapter;
    private String[] lines = {};
    private final List<Integer> sorted = new ArrayList<>();
    private final List<Integer> visible = new ArrayList<>();

    private final ActivityResultLauncher<Intent> editor = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    query.setText(result.getData().getStringExtra(GlossaryTermActivity.TEXT));
                    query.setSelection(query.length());
                }
            });

    private final ActivityResultLauncher<String[]> importFileLauncher = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) importFromUri(uri);
            });

    private final ActivityResultLauncher<String> exportFileLauncher = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("text/plain"), uri -> {
                if (uri != null) exportToUri(uri);
            });

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_glossary);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_glossary_menu).setOnClickListener(v -> showFileMenu());

        query = findViewById(R.id.glossary_query);
        count = findViewById(R.id.glossary_count);
        list = findViewById(R.id.glossary_list);
        bulkButton = findViewById(R.id.btn_glossary_bulk);
        emptyArea = findViewById(R.id.glossary_empty_area);
        noMatchesView = findViewById(R.id.glossary_no_matches_view);

        adapter = new ArrayAdapter<>(this, R.layout.item_glossary_term);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> openEditor(visible.get(position)));
        findViewById(R.id.glossary_add).setOnClickListener(v -> openEditor(-1));

        bulkButton.setOnClickListener(v -> openBulkSheet(GlossaryBulkSheet.TAB_PACKS));
        findViewById(R.id.empty_action_packs).setOnClickListener(v -> openBulkSheet(GlossaryBulkSheet.TAB_PACKS));
        findViewById(R.id.empty_action_paste).setOnClickListener(v -> openBulkSheet(GlossaryBulkSheet.TAB_PASTE));
        findViewById(R.id.empty_action_ai).setOnClickListener(v -> openBulkSheet(GlossaryBulkSheet.TAB_AI));

        getSupportFragmentManager().setFragmentResultListener(GlossaryBulkSheet.RESULT, this, (key, res) -> {
            int added = res.getInt(GlossaryBulkSheet.ADDED_COUNT, 0);
            reload();
            if (added > 0) {
                snack(getString(R.string.glossary_added_toast, added));
            }
        });

        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) { filter(); }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    private void reload() {
        lines = VariantStore.getGlossary(this).split("\n", -1);
        sorted.clear();
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].trim().isEmpty()) sorted.add(i);
        }
        Collator order = Collator.getInstance(getResources().getConfiguration().getLocales().get(0));
        sorted.sort((a, b) -> order.compare(lines[a].trim(), lines[b].trim()));
        filter();
    }

    private void filter() {
        String needle = query.getText().toString().trim().toLowerCase(Locale.ROOT);
        visible.clear();
        adapter.setNotifyOnChange(false);
        adapter.clear();
        for (int index : sorted) {
            String term = lines[index].trim();
            if (term.toLowerCase(Locale.ROOT).contains(needle)) {
                visible.add(index);
                adapter.add(term);
            }
        }
        adapter.notifyDataSetChanged();
        count.setText(getString(needle.isEmpty() ? R.string.glossary_total : R.string.glossary_matches,
                visible.size()));

        boolean dictEmpty = sorted.isEmpty();
        bulkButton.setVisibility(dictEmpty ? View.GONE : View.VISIBLE);
        if (!visible.isEmpty()) {
            list.setVisibility(View.VISIBLE);
            emptyArea.setVisibility(View.GONE);
            noMatchesView.setVisibility(View.GONE);
        } else if (needle.isEmpty()) {
            list.setVisibility(View.GONE);
            emptyArea.setVisibility(View.VISIBLE);
            noMatchesView.setVisibility(View.GONE);
        } else {
            list.setVisibility(View.GONE);
            emptyArea.setVisibility(View.GONE);
            noMatchesView.setVisibility(View.VISIBLE);
        }
    }

    private void openBulkSheet(String tab) {
        GlossaryBulkSheet.create(tab).show(getSupportFragmentManager(), GlossaryBulkSheet.RESULT);
    }

    private void showFileMenu() {
        BottomSheetDialog dialog = new BottomSheetDialog(this);
        View sheet = getLayoutInflater().inflate(R.layout.sheet_picker_list, null);
        ((TextView) sheet.findViewById(R.id.picker_title)).setText(R.string.glossary_file_menu_title);
        sheet.findViewById(R.id.picker_close).setOnClickListener(v -> dialog.dismiss());
        LinearLayout items = sheet.findViewById(R.id.picker_items);
        addMenuItem(items, R.string.glossary_import_file, () -> {
            dialog.dismiss();
            importFileLauncher.launch(new String[]{"text/*", "application/json", "*/*"});
        });
        addMenuItem(items, R.string.glossary_import_url, () -> {
            dialog.dismiss();
            promptImportUrl();
        });
        addMenuItem(items, R.string.glossary_export_file, () -> {
            dialog.dismiss();
            exportFileLauncher.launch("voxflow-glossary.txt");
        });
        dialog.setContentView(sheet);
        dialog.show();
    }

    private void addMenuItem(LinearLayout parent, int textRes, Runnable action) {
        float d = getResources().getDisplayMetrics().density;
        TextView row = new TextView(this);
        row.setText(textRes);
        row.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge);
        row.setMinHeight(Math.round(52 * d));
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Math.round(20 * d), Math.round(12 * d), Math.round(20 * d), Math.round(12 * d));
        android.util.TypedValue bg = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, bg, true);
        row.setBackgroundResource(bg.resourceId);
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> action.run());
        parent.addView(row);
    }

    private void promptImportUrl() {
        TextInputLayout til = new TextInputLayout(this);
        float d = getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);
        til.setPadding(pad, Math.round(12 * d), pad, 0);
        til.setHint(getString(R.string.glossary_url_hint));
        TextInputEditText input = new TextInputEditText(til.getContext());
        input.setInputType(android.text.InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(true);
        til.addView(input);

        androidx.appcompat.app.AlertDialog dlg = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.glossary_import_url)
                .setView(til)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.glossary_url_load, null)
                .create();
        dlg.setOnShowListener(s -> dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String url = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!HttpsTextFetcher.isValidHttpsUrl(url)) {
                        til.setError(getString(R.string.glossary_url_invalid));
                        return;
                    }
                    til.setError(null);
                    dlg.dismiss();
                    fetchGlossaryUrl(url);
                }));
        dlg.show();
    }

    private void fetchGlossaryUrl(String url) {
        new Thread(() -> {
            HttpsTextFetcher.Result res = HttpsTextFetcher.fetch(url);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (res.errorCode != null) {
                    int msg = "too_large".equals(res.errorCode)
                            ? R.string.glossary_url_too_large : R.string.glossary_url_failed;
                    snack(getString(msg));
                    return;
                }
                confirmImportTerms(GlossaryPacks.parseTerms(res.text));
            });
        }, "glossary-url-import").start();
    }

    private void importFromUri(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) {
                snack(getString(R.string.glossary_io_failed));
                return;
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            int total = 0;
            while ((n = in.read(chunk)) != -1) {
                total += n;
                if (total > HttpsTextFetcher.MAX_BYTES) {
                    snack(getString(R.string.glossary_url_too_large));
                    return;
                }
                buf.write(chunk, 0, n);
            }
            String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            confirmImportTerms(GlossaryPacks.parseTerms(text));
        } catch (Exception e) {
            snack(getString(R.string.glossary_io_failed));
        }
    }

    private void confirmImportTerms(List<String> candidates) {
        GlossaryPacks.MergePreview preview = GlossaryPacks.previewMerge(
                VariantStore.getGlossary(this), candidates);
        if (preview.added.isEmpty()) {
            snack(getString(R.string.glossary_import_empty));
            return;
        }
        StringBuilder sample = new StringBuilder();
        sample.append(getString(R.string.glossary_preview_counts, preview.added.size(), preview.duplicates));
        sample.append("\n\n");
        int limit = Math.min(8, preview.added.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) sample.append(", ");
            sample.append(preview.added.get(i));
        }
        if (preview.added.size() > limit) sample.append("…");

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.glossary_bulk_title)
                .setMessage(sample.toString())
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(getString(R.string.glossary_add_selected, preview.added.size()), (d, w) -> {
                    VariantStore.saveGlossary(this, preview.merged);
                    reload();
                    snack(getString(R.string.glossary_added_toast, preview.added.size()));
                })
                .show();
    }

    private void exportToUri(Uri uri) {
        try (OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) {
                snack(getString(R.string.glossary_io_failed));
                return;
            }
            StringBuilder sb = new StringBuilder();
            for (int index : sorted) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(lines[index].trim());
            }
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            snack(getString(R.string.glossary_export_done));
        } catch (Exception e) {
            snack(getString(R.string.glossary_io_failed));
        }
    }

    private void openEditor(int index) {
        Intent intent = new Intent(this, GlossaryTermActivity.class).putExtra(GlossaryTermActivity.INDEX, index);
        intent.putExtra(GlossaryTermActivity.TEXT,
                index < 0 ? query.getText().toString().trim() : lines[index]);
        editor.launch(intent);
    }

    private void snack(String msg) {
        Snackbar.make(findViewById(android.R.id.content), msg, Snackbar.LENGTH_SHORT).show();
    }
}
