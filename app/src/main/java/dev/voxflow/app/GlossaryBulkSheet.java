package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.checkbox.MaterialCheckBox;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Unified M3 bottom sheet for Glossary 2.0 (8A) with 3 tabs:
 * offline starter packs, bulk list paste and LLM-assisted term suggestions.
 */
public class GlossaryBulkSheet extends BottomSheetDialogFragment {

    static final String RESULT = "glossary_bulk_result";
    static final String ADDED_COUNT = "added_count";
    static final String TAB_PACKS = "packs";
    static final String TAB_PASTE = "paste";
    static final String TAB_AI = "ai";
    private static final String ARG_TAB = "tab";

    private PostProcessor.Task aiTask;
    private final Set<String> selectedPackIds = new LinkedHashSet<>();
    private final List<CheckBox> aiCheckboxes = new ArrayList<>();

    public GlossaryBulkSheet() {
        super(R.layout.sheet_glossary_bulk);
    }

    static GlossaryBulkSheet create(String initialTab) {
        Bundle args = new Bundle();
        args.putString(ARG_TAB, initialTab == null ? TAB_PACKS : initialTab);
        GlossaryBulkSheet sheet = new GlossaryBulkSheet();
        sheet.setArguments(args);
        return sheet;
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        view.findViewById(R.id.btn_close_bulk).setOnClickListener(v -> dismiss());

        TextView tabPacks = view.findViewById(R.id.tab_packs);
        TextView tabPaste = view.findViewById(R.id.tab_paste);
        TextView tabAi = view.findViewById(R.id.tab_ai);
        View panePacks = view.findViewById(R.id.pane_packs);
        View panePaste = view.findViewById(R.id.pane_paste);
        View paneAi = view.findViewById(R.id.pane_ai);

        Runnable[] switcher = new Runnable[1];
        final String[] currentTab = {
                savedInstanceState != null
                        ? savedInstanceState.getString(ARG_TAB, TAB_PACKS)
                        : requireArguments().getString(ARG_TAB, TAB_PACKS)
        };
        switcher[0] = () -> {
            HomeActivity.styleSegment(tabPacks, TAB_PACKS.equals(currentTab[0]));
            HomeActivity.styleSegment(tabPaste, TAB_PASTE.equals(currentTab[0]));
            HomeActivity.styleSegment(tabAi, TAB_AI.equals(currentTab[0]));
            panePacks.setVisibility(TAB_PACKS.equals(currentTab[0]) ? View.VISIBLE : View.GONE);
            panePaste.setVisibility(TAB_PASTE.equals(currentTab[0]) ? View.VISIBLE : View.GONE);
            paneAi.setVisibility(TAB_AI.equals(currentTab[0]) ? View.VISIBLE : View.GONE);
        };
        tabPacks.setOnClickListener(v -> { currentTab[0] = TAB_PACKS; switcher[0].run(); });
        tabPaste.setOnClickListener(v -> { currentTab[0] = TAB_PASTE; switcher[0].run(); });
        tabAi.setOnClickListener(v -> { currentTab[0] = TAB_AI; switcher[0].run(); });
        switcher[0].run();

        setupPacksPane(view);
        setupPastePane(view);
        setupAiPane(view);
    }

    private void setupPacksPane(View view) {
        LinearLayout container = view.findViewById(R.id.packs_container);
        Button addBtn = view.findViewById(R.id.btn_add_packs);
        container.removeAllViews();

        Runnable updatePackButton = () -> {
            List<String> combined = new ArrayList<>();
            for (GlossaryPacks.Pack p : GlossaryPacks.PACKS) {
                if (selectedPackIds.contains(p.id)) {
                    combined.addAll(Arrays.asList(p.terms));
                }
            }
            GlossaryPacks.MergePreview preview = GlossaryPacks.previewMerge(
                    VariantStore.getGlossary(requireContext()), combined);
            int count = preview.added.size();
            addBtn.setText(getString(R.string.glossary_add_selected, count));
            addBtn.setEnabled(count > 0);
        };

        float d = getResources().getDisplayMetrics().density;
        for (GlossaryPacks.Pack pack : GlossaryPacks.PACKS) {
            MaterialCheckBox cb = new MaterialCheckBox(requireContext());
            cb.setText(getString(R.string.glossary_pack_label,
                    getString(pack.titleRes),
                    getResources().getQuantityString(R.plurals.processing_glossary_count,
                            pack.terms.length, pack.terms.length)));
            cb.setMinimumHeight(Math.round(48 * d));
            cb.setChecked(selectedPackIds.contains(pack.id));
            cb.setOnCheckedChangeListener((btn, checked) -> {
                if (checked) selectedPackIds.add(pack.id);
                else selectedPackIds.remove(pack.id);
                updatePackButton.run();
            });
            container.addView(cb);
        }
        updatePackButton.run();

        addBtn.setOnClickListener(v -> {
            List<String> combined = new ArrayList<>();
            for (GlossaryPacks.Pack p : GlossaryPacks.PACKS) {
                if (selectedPackIds.contains(p.id)) {
                    combined.addAll(Arrays.asList(p.terms));
                }
            }
            commitTerms(combined);
        });
    }

    private void setupPastePane(View view) {
        EditText input = view.findViewById(R.id.input_paste_terms);
        TextView counts = view.findViewById(R.id.text_paste_counts);
        Button addBtn = view.findViewById(R.id.btn_add_pasted);

        Runnable update = () -> {
            String raw = input.getText() == null ? "" : input.getText().toString();
            List<String> parsed = GlossaryPacks.parseTerms(raw);
            GlossaryPacks.MergePreview preview = GlossaryPacks.previewMerge(
                    VariantStore.getGlossary(requireContext()), parsed);
            int n = preview.added.size();
            counts.setText(getString(R.string.glossary_preview_counts, n, preview.duplicates));
            addBtn.setText(getString(R.string.glossary_add_selected, n));
            addBtn.setEnabled(n > 0);
        };
        update.run();

        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { update.run(); }
        });

        addBtn.setOnClickListener(v -> {
            String raw = input.getText() == null ? "" : input.getText().toString();
            commitTerms(GlossaryPacks.parseTerms(raw));
        });
    }

    private void setupAiPane(View view) {
        boolean configured = PostProcessingSettings.isConfigured(requireContext());
        view.findViewById(R.id.ai_not_configured).setVisibility(configured ? View.GONE : View.VISIBLE);
        view.findViewById(R.id.ai_form_area).setVisibility(configured ? View.VISIBLE : View.GONE);
        view.findViewById(R.id.btn_ai_open_conn).setOnClickListener(v -> {
            dismiss();
            startActivity(new Intent(requireContext(), ConnectionActivity.class));
        });

        EditText topicInput = view.findViewById(R.id.input_ai_topic);
        Button generateBtn = view.findViewById(R.id.btn_ai_generate);
        TextView errorView = view.findViewById(R.id.text_ai_error);
        LinearLayout suggestionsBox = view.findViewById(R.id.ai_suggestions_container);
        Button addAiBtn = view.findViewById(R.id.btn_add_ai_terms);

        Runnable updateAiButton = () -> {
            List<String> picked = new ArrayList<>();
            for (CheckBox cb : aiCheckboxes) {
                if (cb.isChecked()) picked.add(cb.getText().toString());
            }
            GlossaryPacks.MergePreview preview = GlossaryPacks.previewMerge(
                    VariantStore.getGlossary(requireContext()), picked);
            int n = preview.added.size();
            addAiBtn.setText(getString(R.string.glossary_add_selected, n));
            addAiBtn.setEnabled(n > 0);
        };

        generateBtn.setOnClickListener(v -> {
            String topic = topicInput.getText() == null ? "" : topicInput.getText().toString().trim();
            if (topic.isEmpty()) return;
            if (aiTask != null) aiTask.cancel();
            errorView.setVisibility(View.GONE);
            generateBtn.setEnabled(false);
            generateBtn.setText(R.string.glossary_ai_generating);

            String prompt = "You help build a speech-recognition term dictionary. "
                    + "Given the user's topic or sample text below, return 15 to 25 specific proper nouns, "
                    + "brand names, abbreviations or domain terms in their exact canonical spelling, "
                    + "one term per line, with no numbering, no bullets and no explanations.\n\n"
                    + "Topic:\n\"\"\"\n" + PostProcessingLogic.PLACEHOLDER + "\n\"\"\"";
            AiExecutionGateway gateway = AiExecutionGateway.forApp(requireContext());
            PostProcessor.Config cfg = gateway.buildExplicitTestConfig(prompt, false);
            aiTask = gateway.run(topic, cfg, true, true, (text, error) -> {
                aiTask = null;
                if (!isAdded()) return;
                generateBtn.setEnabled(true);
                generateBtn.setText(R.string.glossary_ai_generate);
                if (error != null) {
                    errorView.setText(PostProcessingFailure.describe(requireContext(), error, cfg.timeoutMs));
                    errorView.setVisibility(View.VISIBLE);
                    return;
                }
                List<String> terms = GlossaryPacks.parseTerms(text);
                GlossaryPacks.MergePreview preview = GlossaryPacks.previewMerge(
                        VariantStore.getGlossary(requireContext()), terms);
                suggestionsBox.removeAllViews();
                aiCheckboxes.clear();
                if (preview.added.isEmpty()) {
                    errorView.setText(R.string.glossary_import_empty);
                    errorView.setVisibility(View.VISIBLE);
                    addAiBtn.setVisibility(View.GONE);
                    return;
                }
                float d = getResources().getDisplayMetrics().density;
                for (String term : preview.added) {
                    MaterialCheckBox cb = new MaterialCheckBox(requireContext());
                    cb.setText(term);
                    cb.setChecked(true);
                    cb.setMinimumHeight(Math.round(44 * d));
                    cb.setOnCheckedChangeListener((b, c) -> updateAiButton.run());
                    suggestionsBox.addView(cb);
                    aiCheckboxes.add(cb);
                }
                addAiBtn.setVisibility(View.VISIBLE);
                updateAiButton.run();
            });
        });

        addAiBtn.setOnClickListener(v -> {
            List<String> picked = new ArrayList<>();
            for (CheckBox cb : aiCheckboxes) {
                if (cb.isChecked()) picked.add(cb.getText().toString());
            }
            commitTerms(picked);
        });
    }

    private void commitTerms(List<String> candidates) {
        GlossaryPacks.MergePreview preview = GlossaryPacks.previewMerge(
                VariantStore.getGlossary(requireContext()), candidates);
        if (!preview.added.isEmpty()) {
            VariantStore.saveGlossary(requireContext(), preview.merged);
        }
        Bundle out = new Bundle();
        out.putInt(ADDED_COUNT, preview.added.size());
        getParentFragmentManager().setFragmentResult(RESULT, out);
        dismiss();
    }

    @Override
    public void onDestroyView() {
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        super.onDestroyView();
    }
}
