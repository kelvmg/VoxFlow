package dev.voxflow.app;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.color.MaterialColors;

import org.json.JSONObject;

/**
 * M3 bottom sheet for VariantEditActivity (10A): offline style templates + AI style generator.
 */
public class StyleAssistantSheet extends BottomSheetDialogFragment {

    static final String RESULT = "style_assistant_result";
    static final String NAME = "name";
    static final String ICON = "icon";
    static final String TASK = "task";

    private PostProcessor.Task aiTask;

    public StyleAssistantSheet() {
        super(R.layout.sheet_style_assistant);
    }

    static StyleAssistantSheet create() {
        return new StyleAssistantSheet();
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        view.findViewById(R.id.btn_close_style_assistant).setOnClickListener(v -> dismiss());

        TextView tabTpl = view.findViewById(R.id.tab_style_templates);
        TextView tabAi = view.findViewById(R.id.tab_style_ai);
        View paneTpl = view.findViewById(R.id.pane_style_templates);
        View paneAi = view.findViewById(R.id.pane_style_ai);

        final boolean[] aiMode = {false};
        Runnable renderTabs = () -> {
            HomeActivity.styleSegment(tabTpl, !aiMode[0]);
            HomeActivity.styleSegment(tabAi, aiMode[0]);
            paneTpl.setVisibility(aiMode[0] ? View.GONE : View.VISIBLE);
            paneAi.setVisibility(aiMode[0] ? View.VISIBLE : View.GONE);
        };
        tabTpl.setOnClickListener(v -> { aiMode[0] = false; renderTabs.run(); });
        tabAi.setOnClickListener(v -> { aiMode[0] = true; renderTabs.run(); });
        renderTabs.run();

        populateTemplates(view.findViewById(R.id.pane_style_templates));
        setupAiPane(view);
    }

    private void populateTemplates(LinearLayout container) {
        container.removeAllViews();
        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(container, com.google.android.material.R.attr.colorOnSurface);
        int onSurfaceVar = MaterialColors.getColor(container, com.google.android.material.R.attr.colorOnSurfaceVariant);

        for (int i = 0; i < StyleTemplates.ALL.length; i++) {
            StyleTemplates.Template tpl = StyleTemplates.ALL[i];
            LinearLayout row = new LinearLayout(requireContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Math.round(58 * d));
            row.setPadding(Math.round(12 * d), Math.round(10 * d), Math.round(12 * d), Math.round(10 * d));
            row.setBackgroundResource(R.drawable.bg_icon_box);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) rlp.topMargin = Math.round(8 * d);
            row.setLayoutParams(rlp);
            row.setClickable(true);
            row.setFocusable(true);

            ImageView iv = new ImageView(requireContext());
            int sz = Math.round(22 * d);
            iv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
            iv.setImageResource(tpl.icon.drawable);
            iv.setImageTintList(ColorStateList.valueOf(onSurface));
            iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(iv);

            LinearLayout textCol = new LinearLayout(requireContext());
            textCol.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            clp.setMarginStart(Math.round(12 * d));
            textCol.setLayoutParams(clp);

            TextView name = new TextView(requireContext());
            name.setText(tpl.nameRes);
            name.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall);
            name.setTextColor(onSurface);
            textCol.addView(name);

            TextView sub = new TextView(requireContext());
            sub.setText(tpl.subtitleRes);
            sub.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
            sub.setTextColor(onSurfaceVar);
            textCol.addView(sub);

            row.addView(textCol);
            row.setOnClickListener(v -> deliver(
                    getString(tpl.nameRes), tpl.icon.name(), getString(tpl.taskRes)));
            container.addView(row);
        }
    }

    private void setupAiPane(View view) {
        boolean configured = PostProcessingSettings.isConfigured(requireContext());
        view.findViewById(R.id.style_ai_not_configured).setVisibility(configured ? View.GONE : View.VISIBLE);
        view.findViewById(R.id.style_ai_form).setVisibility(configured ? View.VISIBLE : View.GONE);
        view.findViewById(R.id.btn_style_ai_conn).setOnClickListener(v -> {
            dismiss();
            startActivity(new Intent(requireContext(), ConnectionActivity.class));
        });

        EditText wishInput = view.findViewById(R.id.input_style_ai_wish);
        TextView errorView = view.findViewById(R.id.text_style_ai_error);
        Button genBtn = view.findViewById(R.id.btn_style_ai_generate);

        genBtn.setOnClickListener(v -> {
            String wish = wishInput.getText() == null ? "" : wishInput.getText().toString().trim();
            if (wish.isEmpty()) return;
            if (aiTask != null) aiTask.cancel();
            errorView.setVisibility(View.GONE);
            genBtn.setEnabled(false);
            genBtn.setText(R.string.processing_test_running_text);

            String prompt = "You design a concise voice-dictation post-processing style task. "
                    + "Given the user's description below, return a JSON object with keys \"name\" (1-2 words, <=24 chars) "
                    + "and \"task\" (2-4 clear sentences instructing how to format/adjust tone while preserving all facts, "
                    + "numbers, names and negations). Use the same language as the user description. "
                    + "Return ONLY raw JSON without markdown fences.\n\n"
                    + "Description:\n\"\"\"\n" + PostProcessingLogic.PLACEHOLDER + "\n\"\"\"";
            AiExecutionGateway gateway = AiExecutionGateway.forApp(requireContext());
            PostProcessor.Config cfg = gateway.buildExplicitTestConfig(prompt, false);
            aiTask = gateway.run(wish, cfg, true, true, (text, error) -> {
                aiTask = null;
                if (!isAdded()) return;
                genBtn.setEnabled(true);
                genBtn.setText(R.string.style_ai_generate);
                if (error != null || text == null || text.trim().isEmpty()) {
                    errorView.setText(error != null
                            ? PostProcessingFailure.describe(requireContext(), error, cfg.timeoutMs)
                            : getString(R.string.ime_empty));
                    errorView.setVisibility(View.VISIBLE);
                    return;
                }
                String clean = text.trim();
                String name = "";
                String task = clean;
                try {
                    int start = clean.indexOf('{');
                    int end = clean.lastIndexOf('}');
                    if (start >= 0 && end > start) {
                        JSONObject obj = new JSONObject(clean.substring(start, end + 1));
                        String parsedName = obj.optString("name", "").trim();
                        String parsedTask = obj.optString("task", "").trim();
                        if (!parsedTask.isEmpty()) {
                            name = parsedName;
                            task = parsedTask;
                        }
                    }
                } catch (Exception ignored) {
                    // Fall back to using plain generated text as the task.
                }
                deliver(name, null, task);
            });
        });
    }

    private void deliver(String name, String iconKey, String task) {
        Bundle out = new Bundle();
        if (name != null && !name.isEmpty()) out.putString(NAME, name);
        if (iconKey != null && !iconKey.isEmpty()) out.putString(ICON, iconKey);
        out.putString(TASK, task);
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
