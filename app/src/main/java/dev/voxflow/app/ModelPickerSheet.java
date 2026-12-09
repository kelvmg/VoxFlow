package dev.voxflow.app;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Material 3 bottom sheet to search loaded server models or enter any model ID manually.
 */
public class ModelPickerSheet extends BottomSheetDialogFragment {

    static final String RESULT = "model_picker_result";
    static final String MODEL = "model";
    private static final String ARG_CURRENT = "current";
    private static final String ARG_MODELS = "models";

    public ModelPickerSheet() {
        super(R.layout.sheet_model_picker);
    }

    static ModelPickerSheet create(String currentModel, ArrayList<String> availableModels) {
        Bundle args = new Bundle();
        args.putString(ARG_CURRENT, currentModel == null ? "" : currentModel);
        args.putStringArrayList(ARG_MODELS,
                availableModels == null ? new ArrayList<>() : new ArrayList<>(availableModels));
        ModelPickerSheet sheet = new ModelPickerSheet();
        sheet.setArguments(args);
        return sheet;
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        Bundle args = requireArguments();
        String current = args.getString(ARG_CURRENT, "");
        ArrayList<String> allModels = args.getStringArrayList(ARG_MODELS);
        if (allModels == null) allModels = new ArrayList<>();

        view.findViewById(R.id.model_picker_close).setOnClickListener(v -> dismiss());

        EditText searchInput = view.findViewById(R.id.input_model_search);
        Button useButton = view.findViewById(R.id.btn_use_model_id);
        TextView emptyText = view.findViewById(R.id.text_model_picker_empty);
        ListView listView = view.findViewById(R.id.list_models);

        if (savedInstanceState == null && !current.isEmpty()) {
            searchInput.setText(current);
            searchInput.setSelection(current.length());
        }

        List<String> filtered = new ArrayList<>();
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                requireContext(), android.R.layout.simple_list_item_1, filtered);
        listView.setAdapter(adapter);

        final ArrayList<String> source = allModels;
        Runnable applyFilter = () -> {
            String raw = searchInput.getText() == null ? "" : searchInput.getText().toString().trim();
            String needle = raw.toLowerCase(Locale.ROOT);
            useButton.setEnabled(!raw.isEmpty());
            filtered.clear();
            for (String m : source) {
                if (needle.isEmpty() || m.toLowerCase(Locale.ROOT).contains(needle)) {
                    filtered.add(m);
                }
            }
            adapter.notifyDataSetChanged();
            boolean hasItems = !filtered.isEmpty();
            listView.setVisibility(hasItems ? View.VISIBLE : View.GONE);
            emptyText.setVisibility(source.isEmpty() ? View.VISIBLE : View.GONE);
        };

        // Initially show all loaded models even if current model is in the search box.
        if (!source.isEmpty()) {
            filtered.addAll(source);
            adapter.notifyDataSetChanged();
            listView.setVisibility(View.VISIBLE);
            emptyText.setVisibility(View.GONE);
        } else {
            listView.setVisibility(View.GONE);
            emptyText.setVisibility(View.VISIBLE);
        }
        useButton.setEnabled(!current.trim().isEmpty());

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { applyFilter.run(); }
        });

        Runnable commitManual = () -> {
            String chosen = searchInput.getText() == null ? "" : searchInput.getText().toString().trim();
            if (chosen.isEmpty()) return;
            deliverAndClose(chosen);
        };
        useButton.setOnClickListener(v -> commitManual.run());
        searchInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitManual.run();
                return true;
            }
            return false;
        });

        listView.setOnItemClickListener((parent, itemView, position, id) -> {
            if (position >= 0 && position < filtered.size()) {
                deliverAndClose(filtered.get(position));
            }
        });
    }

    private void deliverAndClose(String model) {
        Bundle out = new Bundle();
        out.putString(MODEL, model);
        getParentFragmentManager().setFragmentResult(RESULT, out);
        dismiss();
    }
}
