package dev.voxflow.app;

import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;

/**
 * In-place scratchpad sheet for testing live voice dictation with the active speech model.
 */
public class DictationTestSheet extends BottomSheetDialogFragment {

    private static final String ARG_MODEL = "model";
    private static final String ARG_MODE = "mode";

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
        Bundle args = requireArguments();
        String model = args.getString(ARG_MODEL, "");
        String mode = args.getString(ARG_MODE, "");
        TextView activeLabel = view.findViewById(R.id.test_dictation_active);
        activeLabel.setText(getString(R.string.models_test_dictation_active, model, mode));

        EditText input = view.findViewById(R.id.input_test_dictation);
        view.findViewById(R.id.btn_close_dictation_test).setOnClickListener(v -> dismiss());
        view.findViewById(R.id.btn_clear_dictation_test).setOnClickListener(v -> input.setText(""));
        view.findViewById(R.id.btn_switch_kb).setOnClickListener(v -> {
            InputMethodManager imm = (InputMethodManager) requireContext()
                    .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showInputMethodPicker();
        });

        input.post(() -> {
            if (!isAdded()) return;
            input.requestFocus();
            InputMethodManager imm = (InputMethodManager) requireContext()
                    .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        });
    }
}
