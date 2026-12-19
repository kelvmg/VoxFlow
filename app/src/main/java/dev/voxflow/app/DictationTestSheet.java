package dev.voxflow.app;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;

/**
 * In-place scratchpad sheet for testing live voice dictation with the active speech model.
 * Guides the user through missing prerequisites (mic permission, installed model) before
 * focusing the input field and opening the keyboard.
 */
public class DictationTestSheet extends BottomSheetDialogFragment {

    private static final String ARG_MODEL = "model";
    private static final String ARG_MODE = "mode";

    private TextView activeLabel;
    private View prereqsBox;
    private View prereqMicRow;
    private View prereqModelRow;
    private View readyContainer;
    private EditText input;
    private boolean focusedOnce = false;
    private boolean askedMicOnce = false;

    private final ActivityResultLauncher<String> micPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (isAdded()) refreshReadiness();
            });

    public DictationTestSheet() {
        super(R.layout.sheet_dictation_test);
    }

    static DictationTestSheet create(String modelName, String modeLabel) {
        Bundle args = new Bundle();
        args.putString(ARG_MODEL, modelName);
        args.putString(ARG_MODE, modeLabel);
        DictationTestSheet sheet = new DictationTestSheet();
        sheet.setArguments(args);
        return sheet;
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        activeLabel = view.findViewById(R.id.test_dictation_active);
        prereqsBox = view.findViewById(R.id.test_dictation_prereqs);
        prereqMicRow = view.findViewById(R.id.row_test_prereq_mic);
        prereqModelRow = view.findViewById(R.id.row_test_prereq_model);
        readyContainer = view.findViewById(R.id.test_dictation_ready_container);
        input = view.findViewById(R.id.input_test_dictation);

        view.findViewById(R.id.btn_close_dictation_test).setOnClickListener(v -> dismiss());
        view.findViewById(R.id.btn_clear_dictation_test).setOnClickListener(v -> input.setText(""));
        view.findViewById(R.id.btn_switch_kb).setOnClickListener(v -> {
            InputMethodManager imm = (InputMethodManager) requireContext()
                    .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showInputMethodPicker();
        });
        view.findViewById(R.id.btn_test_prereq_mic).setOnClickListener(v -> requestMicOrSettings());
        view.findViewById(R.id.btn_test_prereq_model).setOnClickListener(v -> {
            startActivity(new Intent(requireContext(), ModelsActivity.class));
        });

        refreshReadiness();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (getView() != null) {
            refreshReadiness();
        }
    }

    private void requestMicOrSettings() {
        Context ctx = requireContext();
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            refreshReadiness();
            return;
        }
        if (askedMicOnce && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", ctx.getPackageName(), null));
            startActivity(intent);
            return;
        }
        askedMicOnce = true;
        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
    }

    private void refreshReadiness() {
        Context ctx = requireContext();
        boolean hasMic = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        boolean streaming = StreamingSettings.enabled(ctx) && StreamingSettings.hasModel(ctx);
        String ordinaryName = ModelStore.ordinaryModelName(ctx);
        boolean hasModel = streaming || (ordinaryName != null && !ordinaryName.isEmpty());

        String modelName = streaming
                ? getString(R.string.model_gigaam_v4)
                : (ordinaryName != null ? ordinaryName : getString(R.string.home_model_missing));
        String modeLabel = getString(streaming
                ? R.string.models_badge_streaming : R.string.models_badge_ordinary);
        activeLabel.setText(getString(R.string.models_test_dictation_active, modelName, modeLabel));

        if (!hasMic || !hasModel) {
            prereqsBox.setVisibility(View.VISIBLE);
            prereqMicRow.setVisibility(hasMic ? View.GONE : View.VISIBLE);
            prereqModelRow.setVisibility(hasModel ? View.GONE : View.VISIBLE);
            readyContainer.setVisibility(View.GONE);
            focusedOnce = false;
            return;
        }

        prereqsBox.setVisibility(View.GONE);
        readyContainer.setVisibility(View.VISIBLE);
        if (!focusedOnce) {
            focusedOnce = true;
            input.post(() -> {
                if (!isAdded() || readyContainer.getVisibility() != View.VISIBLE) return;
                input.requestFocus();
                InputMethodManager imm = (InputMethodManager) requireContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            });
        }
    }
}
