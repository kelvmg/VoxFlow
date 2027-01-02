package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.color.MaterialColors;

/**
 * Reusable M3 bottom sheet to test current LLM processing or an unsaved style draft
 * on a synthetic sample phrase and show response latency in ms.
 */
public class ProcessingTestSheet extends BottomSheetDialogFragment {

    private static final String ARG_TITLE = "title";
    private static final String ARG_PROMPT = "prompt";
    private static final String ARG_INCLUDE_TRANSLATION = "include_translation";

    private PostProcessor.Task activeTask;

    public ProcessingTestSheet() {
        super(R.layout.sheet_processing_test);
    }

    static ProcessingTestSheet forActiveSettings(String styleName) {
        return create(styleName, null, true);
    }

    static ProcessingTestSheet forStyleDraft(String styleName, String fullPrompt) {
        return create(styleName, fullPrompt, false);
    }

    private static ProcessingTestSheet create(String title, String promptOverride, boolean includeTranslation) {
        Bundle args = new Bundle();
        args.putString(ARG_TITLE, title);
        if (promptOverride != null) args.putString(ARG_PROMPT, promptOverride);
        args.putBoolean(ARG_INCLUDE_TRANSLATION, includeTranslation);
        ProcessingTestSheet sheet = new ProcessingTestSheet();
        sheet.setArguments(args);
        return sheet;
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        Bundle args = requireArguments();
        String styleTitle = args.getString(ARG_TITLE, "");
        String promptOverride = args.getString(ARG_PROMPT, null);
        boolean includeTranslation = args.getBoolean(ARG_INCLUDE_TRANSLATION, true);

        ((TextView) view.findViewById(R.id.test_sheet_title))
                .setText(getString(R.string.processing_test_sheet_title, styleTitle));
        view.findViewById(R.id.btn_close_processing_test).setOnClickListener(v -> dismiss());

        boolean configured = PostProcessingSettings.isConfigured(requireContext());
        view.findViewById(R.id.test_not_configured_box)
                .setVisibility(configured ? View.GONE : View.VISIBLE);
        view.findViewById(R.id.test_form_area)
                .setVisibility(configured ? View.VISIBLE : View.GONE);
        view.findViewById(R.id.btn_open_connection).setOnClickListener(v -> {
            dismiss();
            startActivity(new Intent(requireContext(), ConnectionActivity.class));
        });

        EditText phraseInput = view.findViewById(R.id.input_test_phrase);
        if (savedInstanceState == null) {
            phraseInput.setText(R.string.processing_test_sample);
        }

        View resultBox = view.findViewById(R.id.test_result_box);
        TextView resultText = view.findViewById(R.id.test_result_text);
        TextView latencyBadge = view.findViewById(R.id.test_sheet_latency);
        Button runButton = view.findViewById(R.id.btn_run_processing_test);

        runButton.setOnClickListener(v -> {
            String phrase = phraseInput.getText() == null ? "" : phraseInput.getText().toString().trim();
            if (phrase.isEmpty()) return;
            if (activeTask != null) activeTask.cancel();

            runButton.setEnabled(false);
            runButton.setText(R.string.processing_test_running_text);
            latencyBadge.setVisibility(View.GONE);
            resultBox.setVisibility(View.VISIBLE);
            resultBox.setBackgroundResource(R.drawable.bg_privacy_banner);
            resultText.setText(R.string.processing_test_running_text);
            resultText.setTextColor(MaterialColors.getColor(resultText,
                    com.google.android.material.R.attr.colorOnSurfaceVariant));

            long startedMs = SystemClock.elapsedRealtime();
            AiExecutionGateway gateway = AiExecutionGateway.forApp(requireContext());
            PostProcessor.Config config = gateway.buildExplicitTestConfig(
                    promptOverride, includeTranslation);
            activeTask = gateway.run(phrase, config, true, true, (text, error) -> {
                activeTask = null;
                if (!isAdded()) return;
                long elapsedMs = Math.max(1L, SystemClock.elapsedRealtime() - startedMs);
                runButton.setEnabled(true);
                runButton.setText(R.string.processing_test_run);
                if (error != null && !PostProcessor.TRANSLATION_FAILED.equals(error)) {
                    resultBox.setBackgroundResource(R.drawable.bg_error_banner);
                    resultText.setText(PostProcessingFailure.describe(
                            requireContext(), error, config.timeoutMs));
                    resultText.setTextColor(MaterialColors.getColor(resultText,
                            com.google.android.material.R.attr.colorOnErrorContainer));
                } else {
                    latencyBadge.setText(getString(R.string.processing_latency_ms, elapsedMs));
                    latencyBadge.setVisibility(View.VISIBLE);
                    resultBox.setBackgroundResource(R.drawable.bg_privacy_banner);
                    resultText.setText(text == null || text.trim().isEmpty()
                            ? getString(R.string.ime_empty) : text);
                    resultText.setTextColor(MaterialColors.getColor(resultText,
                            com.google.android.material.R.attr.colorOnSurface));
                }
            });
        });
    }

    @Override
    public void onDestroyView() {
        if (activeTask != null) {
            activeTask.cancel();
            activeTask = null;
        }
        super.onDestroyView();
    }
}
