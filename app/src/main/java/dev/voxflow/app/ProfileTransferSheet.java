package dev.voxflow.app;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.checkbox.MaterialCheckBox;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * M3 bottom sheet for exporting/importing a portable VoxFlow profile
 * (styles, common rules and term dictionary, strictly excluding API keys).
 */
public class ProfileTransferSheet extends BottomSheetDialogFragment {

    static final String RESULT = "profile_transfer_result";
    static final String MESSAGE = "message";

    private CheckBox chkStyles;
    private CheckBox chkRules;
    private CheckBox chkGlossary;

    private final ActivityResultLauncher<String> exportLauncher = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/json"), uri -> {
                if (uri != null) exportToUri(uri);
            });

    private final ActivityResultLauncher<String[]> importLauncher = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) importFromUri(uri);
            });

    public ProfileTransferSheet() {
        super(R.layout.sheet_profile_transfer);
    }

    static ProfileTransferSheet create() {
        return new ProfileTransferSheet();
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        view.findViewById(R.id.btn_close_profile).setOnClickListener(v -> dismiss());

        chkStyles = view.findViewById(R.id.chk_profile_styles);
        chkRules = view.findViewById(R.id.chk_profile_rules);
        chkGlossary = view.findViewById(R.id.chk_profile_glossary);
        Button exportBtn = view.findViewById(R.id.btn_profile_export);

        Context ctx = requireContext();
        chkStyles.setText(getString(R.string.profile_include_styles, VariantStore.COUNT));
        chkGlossary.setText(getString(R.string.profile_include_glossary, VariantStore.glossaryCount(ctx)));

        Runnable syncExport = () -> exportBtn.setEnabled(
                chkStyles.isChecked() || chkRules.isChecked() || chkGlossary.isChecked());
        chkStyles.setOnCheckedChangeListener((b, c) -> syncExport.run());
        chkRules.setOnCheckedChangeListener((b, c) -> syncExport.run());
        chkGlossary.setOnCheckedChangeListener((b, c) -> syncExport.run());
        syncExport.run();

        exportBtn.setOnClickListener(v -> exportLauncher.launch("voxflow-profile.json"));
        view.findViewById(R.id.btn_profile_import_file).setOnClickListener(v ->
                importLauncher.launch(new String[]{"application/json", "text/*", "*/*"}));
        view.findViewById(R.id.btn_profile_import_url).setOnClickListener(v -> promptImportUrl());
    }

    private void exportToUri(Uri uri) {
        Context ctx = requireContext();
        try (OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
            if (out == null) {
                finishWithMessage(getString(R.string.glossary_io_failed));
                return;
            }
            List<VoxFlowProfile.StyleEntry> styles = new ArrayList<>();
            for (int i = 0; i < VariantStore.COUNT; i++) {
                StyleIcon icon = VariantStore.getIcon(ctx, i);
                String legacy = VariantStore.legacyPrompt(ctx, i);
                styles.add(new VoxFlowProfile.StyleEntry(
                        VariantStore.getName(ctx, i),
                        icon == null ? "" : icon.name(),
                        legacy != null ? legacy : VariantStore.styleTask(ctx, i)));
            }
            List<String> terms = GlossaryPacks.parseTerms(VariantStore.getGlossary(ctx));
            VoxFlowProfile profile = new VoxFlowProfile(styles, VariantStore.commonRules(ctx), terms);
            String json = profile.toJson(chkStyles.isChecked(), chkRules.isChecked(), chkGlossary.isChecked());
            out.write(json.getBytes(StandardCharsets.UTF_8));
            finishWithMessage(getString(R.string.profile_export_done));
        } catch (Exception e) {
            finishWithMessage(getString(R.string.glossary_io_failed));
        }
    }

    private void importFromUri(Uri uri) {
        Context ctx = requireContext();
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) {
                finishWithMessage(getString(R.string.glossary_io_failed));
                return;
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            int total = 0;
            while ((n = in.read(chunk)) != -1) {
                total += n;
                if (total > HttpsTextFetcher.MAX_BYTES) {
                    finishWithMessage(getString(R.string.glossary_url_too_large));
                    return;
                }
                buf.write(chunk, 0, n);
            }
            handleImportedJson(new String(buf.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            finishWithMessage(getString(R.string.glossary_io_failed));
        }
    }

    private void promptImportUrl() {
        Context ctx = requireContext();
        TextInputLayout til = new TextInputLayout(ctx);
        float d = getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);
        til.setPadding(pad, Math.round(12 * d), pad, 0);
        til.setHint("https://example.com/voxflow-profile.json");
        TextInputEditText input = new TextInputEditText(til.getContext());
        input.setInputType(android.text.InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(true);
        til.addView(input);

        androidx.appcompat.app.AlertDialog dlg = new MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.profile_import_url)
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
                    new Thread(() -> {
                        HttpsTextFetcher.Result res = HttpsTextFetcher.fetch(url);
                        if (!isAdded()) return;
                        requireActivity().runOnUiThread(() -> {
                            if (!isAdded()) return;
                            if (res.errorCode != null) {
                                int msg = "too_large".equals(res.errorCode)
                                        ? R.string.glossary_url_too_large : R.string.glossary_url_failed;
                                finishWithMessage(getString(msg));
                            } else {
                                handleImportedJson(res.text);
                            }
                        });
                    }, "profile-url-import").start();
                }));
        dlg.show();
    }

    private void handleImportedJson(String raw) {
        VoxFlowProfile profile = VoxFlowProfile.parse(raw);
        if (profile == null) {
            finishWithMessage(getString(R.string.profile_import_invalid));
            return;
        }
        Context ctx = requireContext();
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        float d = getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);
        box.setPadding(pad, Math.round(8 * d), pad, 0);

        MaterialCheckBox cbStyles = null;
        if (profile.styles != null && !profile.styles.isEmpty()) {
            cbStyles = new MaterialCheckBox(ctx);
            cbStyles.setChecked(true);
            cbStyles.setText(getString(R.string.profile_include_styles, profile.styles.size()));
            box.addView(cbStyles);
        }
        MaterialCheckBox cbRules = null;
        if (profile.commonRules != null) {
            cbRules = new MaterialCheckBox(ctx);
            cbRules.setChecked(true);
            cbRules.setText(R.string.profile_include_rules);
            box.addView(cbRules);
        }
        MaterialCheckBox cbGlossary = null;
        GlossaryPacks.MergePreview glossaryPreview = null;
        if (profile.glossary != null && !profile.glossary.isEmpty()) {
            glossaryPreview = GlossaryPacks.previewMerge(VariantStore.getGlossary(ctx), profile.glossary);
            cbGlossary = new MaterialCheckBox(ctx);
            cbGlossary.setChecked(true);
            cbGlossary.setText(getString(R.string.profile_include_glossary, glossaryPreview.added.size()));
            box.addView(cbGlossary);
        }

        final MaterialCheckBox fStyles = cbStyles;
        final MaterialCheckBox fRules = cbRules;
        final MaterialCheckBox fGlossary = cbGlossary;
        final GlossaryPacks.MergePreview fPreview = glossaryPreview;

        new MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.profile_import_preview_title)
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.profile_import_apply, (dlg, w) -> {
                    if (fStyles != null && fStyles.isChecked() && profile.styles != null) {
                        for (int i = 0; i < Math.min(VariantStore.COUNT, profile.styles.size()); i++) {
                            VoxFlowProfile.StyleEntry entry = profile.styles.get(i);
                            StyleIcon parsedIcon = StyleIcon.fromKey(entry.iconKey);
                            VariantStore.save(ctx, i, entry.name,
                                    parsedIcon != null ? parsedIcon : VariantStore.defaultIcon(i),
                                    entry.task, false);
                        }
                    }
                    if (fRules != null && fRules.isChecked() && profile.commonRules != null) {
                        VariantStore.saveCommonRules(ctx, profile.commonRules);
                    }
                    if (fGlossary != null && fGlossary.isChecked() && fPreview != null && !fPreview.added.isEmpty()) {
                        VariantStore.saveGlossary(ctx, fPreview.merged);
                    }
                    finishWithMessage(getString(R.string.profile_import_done));
                })
                .show();
    }

    private void finishWithMessage(String msg) {
        if (!isAdded()) return;
        Bundle out = new Bundle();
        out.putString(MESSAGE, msg);
        getParentFragmentManager().setFragmentResult(RESULT, out);
        dismiss();
    }
}
