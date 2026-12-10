package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.ArrayList;
import java.util.List;

/**
 * Material 3 bottom sheet for picking Side A / Side B languages, local ASR
 * models (either one shared multilingual model or two separate models), and
 * Android TTS auto-speak behavior.
 */
public class DialogueModelsSheet extends BottomSheetDialogFragment {
    static final String TAG = "dialogue_models_sheet";
    private static final String KEY_DOWNLOAD_RECOMMENDED = "__download_recommended__";

    interface Listener {
        void onDialogueModelsChanged();
    }

    private TextView langAView;
    private TextView modelAView;
    private TextView langBView;
    private TextView modelBView;
    private TextView switchHintView;
    private MaterialSwitch autoSpeakSwitch;
    private List<ModelCatalog.Entry> catalog = new ArrayList<>();
    private List<DialogueSettings.InstalledModel> installed = new ArrayList<>();

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.sheet_dialogue_models, container, false);
        langAView = view.findViewById(R.id.txt_sheet_lang_a);
        modelAView = view.findViewById(R.id.txt_sheet_model_a);
        langBView = view.findViewById(R.id.txt_sheet_lang_b);
        modelBView = view.findViewById(R.id.txt_sheet_model_b);
        switchHintView = view.findViewById(R.id.txt_sheet_switch_hint);
        autoSpeakSwitch = view.findViewById(R.id.switch_dialogue_auto_speak);

        view.findViewById(R.id.row_dialogue_lang_a).setOnClickListener(v -> pickLanguage(true));
        view.findViewById(R.id.row_dialogue_model_a).setOnClickListener(v -> pickModel(true));
        view.findViewById(R.id.row_dialogue_lang_b).setOnClickListener(v -> pickLanguage(false));
        view.findViewById(R.id.row_dialogue_model_b).setOnClickListener(v -> pickModel(false));

        autoSpeakSwitch.setChecked(DialogueSettings.isAutoSpeak(requireContext()));
        autoSpeakSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            DialogueSettings.setAutoSpeak(requireContext(), isChecked);
            if (getActivity() instanceof Listener) {
                ((Listener) getActivity()).onDialogueModelsChanged();
            }
        });
        view.findViewById(R.id.row_dialogue_auto_speak).setOnClickListener(v -> autoSpeakSwitch.toggle());

        view.findViewById(R.id.btn_sheet_open_models).setOnClickListener(v -> {
            dismissAllowingStateLoss();
            startActivity(new Intent(requireContext(), ModelsActivity.class));
        });

        refresh();
        return view;
    }

    private void refresh() {
        catalog = new ArrayList<>();
        try {
            catalog = ModelCatalog.load(requireContext());
        } catch (Exception ignored) {
        }
        installed = DialogueSettings.listInstalledModels(requireContext(), catalog);

        String langA = DialogueSettings.getLangA(requireContext());
        String langB = DialogueSettings.getLangB(requireContext());
        String prefA = DialogueSettings.getPreferredModelA(requireContext());
        String prefB = DialogueSettings.getPreferredModelB(requireContext());
        DialogueSettings.InstalledModel resolvedA = DialogueSettings.resolveModel(installed, langA, prefA);
        DialogueSettings.InstalledModel resolvedB = DialogueSettings.resolveModel(installed, langB, prefB);

        langAView.setText(DialogueSettings.buttonLabel(requireContext(), langA));
        langBView.setText(DialogueSettings.buttonLabel(requireContext(), langB));
        modelAView.setText(formatModelChoice(prefA, resolvedA));
        modelBView.setText(formatModelChoice(prefB, resolvedB));

        if (resolvedA == null || resolvedB == null) {
            switchHintView.setText(R.string.dialogue_no_model_body);
        } else if (DialogueSettings.isZeroReloadPair(resolvedA, resolvedB)) {
            switchHintView.setText(R.string.dialogue_pair_instant);
        } else {
            switchHintView.setText(R.string.dialogue_pair_reload);
        }
    }

    private String formatModelChoice(String pref, DialogueSettings.InstalledModel resolved) {
        if (resolved == null) return getString(R.string.dialogue_model_auto_none);
        if (pref == null || pref.isEmpty()) {
            return getString(R.string.dialogue_model_auto, resolved.name);
        }
        return resolved.name;
    }

    private void pickLanguage(boolean sideA) {
        List<DialogueSettings.LangOption> options = DialogueSettings.LANGUAGES;
        String current = sideA
                ? DialogueSettings.getLangA(requireContext())
                : DialogueSettings.getLangB(requireContext());
        CharSequence[] labels = new CharSequence[options.size()];
        int checked = 0;
        for (int i = 0; i < options.size(); i++) {
            DialogueSettings.LangOption opt = options.get(i);
            labels[i] = DialogueSettings.buttonLabel(requireContext(), opt.tag);
            if (opt.tag.equals(current)) checked = i;
        }
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.dialogue_pick_language)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    String chosen = options.get(which).tag;
                    if (sideA) {
                        DialogueSettings.setLangA(requireContext(), chosen);
                    } else {
                        DialogueSettings.setLangB(requireContext(), chosen);
                    }
                    notifyAndRefresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void pickModel(boolean sideA) {
        String lang = sideA
                ? DialogueSettings.getLangA(requireContext())
                : DialogueSettings.getLangB(requireContext());
        String currentPref = sideA
                ? DialogueSettings.getPreferredModelA(requireContext())
                : DialogueSettings.getPreferredModelB(requireContext());

        DialogueSettings.InstalledModel autoPick =
                DialogueSettings.resolveModel(installed, lang, DialogueSettings.MODEL_AUTO);
        List<String> keys = new ArrayList<>();
        List<CharSequence> labels = new ArrayList<>();
        keys.add(DialogueSettings.MODEL_AUTO);
        labels.add(autoPick == null
                ? getString(R.string.dialogue_model_auto_none)
                : getString(R.string.dialogue_model_auto, autoPick.name));

        int checked = 0;
        for (DialogueSettings.InstalledModel model : installed) {
            keys.add(model.key);
            String modeSuffix = getString(model.streaming
                    ? R.string.models_badge_streaming : R.string.models_badge_ordinary);
            labels.add(model.name + " (" + modeSuffix + ")");
            if (model.key.equals(currentPref)) {
                checked = keys.size() - 1;
            }
        }

        ModelCatalog.Entry recommended = DialogueSettings.recommendedDownload(catalog, installed, lang);
        if (recommended != null) {
            String size = Formatter.formatShortFileSize(requireContext(), recommended.downloadBytes());
            keys.add(KEY_DOWNLOAD_RECOMMENDED);
            labels.add(getString(R.string.dialogue_download_recommended, recommended.name, size));
        }

        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.dialogue_pick_model)
                .setSingleChoiceItems(labels.toArray(new CharSequence[0]), checked, (dialog, which) -> {
                    dialog.dismiss();
                    String chosenKey = keys.get(which);
                    if (KEY_DOWNLOAD_RECOMMENDED.equals(chosenKey)) {
                        Intent intent = new Intent(requireContext(), ModelsActivity.class);
                        intent.putExtra(ModelsActivity.EXTRA_FILTER,
                                DialogueSettings.catalogFilterForLanguage(lang));
                        dismissAllowingStateLoss();
                        startActivity(intent);
                        return;
                    }
                    if (sideA) {
                        DialogueSettings.setPreferredModelA(requireContext(), chosenKey);
                    } else {
                        DialogueSettings.setPreferredModelB(requireContext(), chosenKey);
                    }
                    notifyAndRefresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void notifyAndRefresh() {
        refresh();
        if (getActivity() instanceof Listener) {
            ((Listener) getActivity()).onDialogueModelsChanged();
        }
    }
}
