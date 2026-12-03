package dev.voxflow.app;

import android.app.Dialog;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.fragment.app.DialogFragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public class GlossaryDialog extends DialogFragment {
    static GlossaryDialog commonRules() {
        GlossaryDialog dialog = new GlossaryDialog();
        Bundle args = new Bundle();
        args.putBoolean("rules", true);
        dialog.setArguments(args);
        return dialog;
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(Bundle state) {
        View view = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_glossary, null);
        EditText terms = view.findViewById(R.id.input_glossary);
        boolean rules = getArguments() != null && getArguments().getBoolean("rules");
        if (rules) {
            ((android.widget.TextView) view.findViewById(R.id.editor_hint)).setText(R.string.common_hint);
        }
        terms.setText(rules ? VariantStore.commonRules(requireContext()) : VariantStore.getGlossary(requireContext()));
        return new MaterialAlertDialogBuilder(requireContext())
                .setTitle(rules ? R.string.common_rules : R.string.glossary_title)
                .setView(view)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.variant_save, (dialog, which) -> {
                    String text = terms.getText().toString();
                    if (rules) VariantStore.saveCommonRules(requireContext(), text);
                    else VariantStore.saveGlossary(requireContext(), text);
                })
                .create();
    }

}
