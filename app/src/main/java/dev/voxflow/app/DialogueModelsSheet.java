package dev.voxflow.app;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.ArrayList;
import java.util.List;

/**
 * Unified Material 3 bottom sheet for Dialogue Translator: lets the user switch
 * between Side A (You) and Side B (Partner), see at a glance which languages
 * already have an offline model installed vs need a download, and pick or
 * download any compatible local ASR model for the selected language.
 */
public class DialogueModelsSheet extends BottomSheetDialogFragment {
    static final String TAG = "dialogue_models_sheet";
    private static final String STATE_EDITING_SIDE_A = "editing_side_a";

    interface Listener {
        void onDialogueModelsChanged();
    }

    private TextView tabSideA;
    private TextView tabSideB;
    private ChipGroup langChips;
    private TextView modelsHeading;
    private TextView missingModelBanner;
    private LinearLayout modelsList;
    private TextView switchHintView;
    private MaterialSwitch autoSpeakSwitch;

    private boolean editingSideA = true;
    private List<ModelCatalog.Entry> catalog = new ArrayList<>();
    private List<DialogueSettings.InstalledModel> installed = new ArrayList<>();

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.sheet_dialogue_models, container, false);
        tabSideA = view.findViewById(R.id.tab_dialogue_side_a);
        tabSideB = view.findViewById(R.id.tab_dialogue_side_b);
        langChips = view.findViewById(R.id.sheet_lang_chips);
        modelsHeading = view.findViewById(R.id.txt_sheet_models_heading);
        missingModelBanner = view.findViewById(R.id.sheet_missing_model_banner);
        modelsList = view.findViewById(R.id.sheet_models_list);
        switchHintView = view.findViewById(R.id.txt_sheet_switch_hint);
        autoSpeakSwitch = view.findViewById(R.id.switch_dialogue_auto_speak);

        loadCatalogAndInstalled();
        if (savedInstanceState != null) {
            editingSideA = savedInstanceState.getBoolean(STATE_EDITING_SIDE_A, true);
        } else {
            // If Side A is ready and Side B is missing a model, open straight on Side B.
            boolean readyA = DialogueSettings.hasCompatibleInstalledModel(
                    installed, DialogueSettings.getLangA(requireContext()));
            boolean readyB = DialogueSettings.hasCompatibleInstalledModel(
                    installed, DialogueSettings.getLangB(requireContext()));
            editingSideA = !readyA || readyB;
        }

        tabSideA.setOnClickListener(v -> {
            if (editingSideA) return;
            editingSideA = true;
            Haptics.keyTap(v);
            render();
        });
        tabSideB.setOnClickListener(v -> {
            if (!editingSideA) return;
            editingSideA = false;
            Haptics.keyTap(v);
            render();
        });

        autoSpeakSwitch.setChecked(DialogueSettings.isAutoSpeak(requireContext()));
        autoSpeakSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            DialogueSettings.setAutoSpeak(requireContext(), isChecked);
            notifyHost();
        });
        view.findViewById(R.id.row_dialogue_auto_speak).setOnClickListener(v -> autoSpeakSwitch.toggle());

        view.findViewById(R.id.btn_sheet_open_models).setOnClickListener(v -> {
            dismissAllowingStateLoss();
            startActivity(new Intent(requireContext(), ModelsActivity.class));
        });

        render();
        return view;
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_EDITING_SIDE_A, editingSideA);
    }

    private void loadCatalogAndInstalled() {
        catalog = new ArrayList<>();
        try {
            catalog = ModelCatalog.load(requireContext());
        } catch (Exception ignored) {
        }
        installed = DialogueSettings.listInstalledModels(requireContext(), catalog);
    }

    private void render() {
        String langA = DialogueSettings.getLangA(requireContext());
        String langB = DialogueSettings.getLangB(requireContext());
        String prefA = DialogueSettings.getPreferredModelA(requireContext());
        String prefB = DialogueSettings.getPreferredModelB(requireContext());
        DialogueSettings.InstalledModel resolvedA = DialogueSettings.resolveModel(installed, langA, prefA);
        DialogueSettings.InstalledModel resolvedB = DialogueSettings.resolveModel(installed, langB, prefB);

        tabSideA.setText(getString(R.string.dialogue_tab_you, DialogueSettings.shortCode(langA)));
        tabSideB.setText(getString(R.string.dialogue_tab_partner, DialogueSettings.shortCode(langB)));
        styleTab(tabSideA, editingSideA);
        styleTab(tabSideB, !editingSideA);

        String activeLang = editingSideA ? langA : langB;
        DialogueSettings.InstalledModel activeResolved = editingSideA ? resolvedA : resolvedB;

        renderLanguageChips(activeLang);
        renderModelsForLanguage(activeLang, activeResolved);

        if (resolvedA == null || resolvedB == null) {
            switchHintView.setText(installed.isEmpty()
                    ? R.string.dialogue_no_model_body : R.string.dialogue_pair_incomplete);
        } else if (DialogueSettings.isZeroReloadPair(resolvedA, resolvedB)) {
            switchHintView.setText(R.string.dialogue_pair_instant);
        } else {
            switchHintView.setText(R.string.dialogue_pair_reload);
        }
    }

    private void styleTab(TextView tab, boolean selected) {
        tab.setSelected(selected);
        if (selected) {
            tab.setBackgroundResource(R.drawable.bg_pill_lime);
            tab.setTextColor(requireContext().getColor(R.color.md_on_primary_container));
        } else {
            tab.setBackground(null);
            tab.setTextColor(MaterialColors.getColor(tab,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158));
        }
    }

    private void renderLanguageChips(String selectedLangTag) {
        langChips.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(requireContext());
        int okColor = requireContext().getColor(R.color.status_ok);
        int onLime = requireContext().getColor(R.color.md_on_primary_container);
        int onSurface = MaterialColors.getColor(langChips,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);

        for (DialogueSettings.LangOption opt : DialogueSettings.LANGUAGES) {
            View chip = inflater.inflate(R.layout.item_dialogue_lang_chip, langChips, false);
            View dot = chip.findViewById(R.id.lang_chip_dot);
            TextView label = chip.findViewById(R.id.lang_chip_label);

            boolean selected = opt.tag.equals(selectedLangTag);
            boolean ready = DialogueSettings.hasCompatibleInstalledModel(installed, opt.tag);

            label.setText(opt.nativeLabel);
            chip.setTag(opt.tag);
            chip.setSelected(selected);
            chip.setContentDescription(DialogueSettings.buttonLabel(requireContext(), opt.tag));

            if (selected) {
                chip.setBackgroundResource(R.drawable.bg_pill_lime);
                label.setTextColor(onLime);
                if (ready) {
                    dot.setBackgroundResource(R.drawable.bg_ime_record);
                    dot.setBackgroundTintList(ColorStateList.valueOf(onLime));
                } else {
                    dot.setBackground(makeRingDrawable(onLime));
                    dot.setBackgroundTintList(null);
                }
            } else {
                chip.setBackgroundResource(R.drawable.bg_filter_chip);
                label.setTextColor(onSurface);
                if (ready) {
                    dot.setBackgroundResource(R.drawable.bg_ime_record);
                    dot.setBackgroundTintList(ColorStateList.valueOf(okColor));
                } else {
                    dot.setBackgroundResource(R.drawable.bg_dot_ring);
                    dot.setBackgroundTintList(null);
                }
            }

            chip.setOnClickListener(v -> {
                if (opt.tag.equals(selectedLangTag)) return;
                Haptics.keyTap(v);
                if (editingSideA) {
                    DialogueSettings.setLangA(requireContext(), opt.tag);
                    DialogueSettings.setPreferredModelA(requireContext(), DialogueSettings.MODEL_AUTO);
                } else {
                    DialogueSettings.setLangB(requireContext(), opt.tag);
                    DialogueSettings.setPreferredModelB(requireContext(), DialogueSettings.MODEL_AUTO);
                }
                render();
                notifyHost();
            });
            langChips.addView(chip);
        }
    }

    private void renderModelsForLanguage(String langTag, DialogueSettings.InstalledModel activeResolved) {
        modelsHeading.setText(getString(R.string.dialogue_models_for_lang,
                DialogueSettings.buttonLabel(requireContext(), langTag)));
        modelsList.removeAllViews();

        List<DialogueSettings.InstalledModel> compatInstalled =
                DialogueSettings.compatibleInstalledModels(installed, langTag);
        boolean hasRuntime = StreamingSettings.runtimePath(requireContext()) != null;
        List<ModelCatalog.Entry> compatDownload =
                DialogueSettings.compatibleDownloadableModels(catalog, installed, langTag, hasRuntime);

        missingModelBanner.setVisibility(compatInstalled.isEmpty() ? View.VISIBLE : View.GONE);

        LayoutInflater inflater = LayoutInflater.from(requireContext());
        int okColor = requireContext().getColor(R.color.status_ok);
        int onLime = requireContext().getColor(R.color.md_on_primary_container);
        int onSurface = MaterialColors.getColor(modelsList,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int onSurfaceVariant = MaterialColors.getColor(modelsList,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);

        for (DialogueSettings.InstalledModel model : compatInstalled) {
            View item = inflater.inflate(R.layout.item_dialogue_model_row, modelsList, false);
            if (modelsList.getChildCount() > 0) {
                item.findViewById(R.id.dlg_model_divider).setVisibility(View.VISIBLE);
            }
            View dot = item.findViewById(R.id.dlg_model_dot);
            TextView name = item.findViewById(R.id.dlg_model_name);
            TextView sub = item.findViewById(R.id.dlg_model_sub);
            TextView action = item.findViewById(R.id.dlg_model_action);

            boolean isActive = activeResolved != null && activeResolved.key.equals(model.key);
            dot.setBackgroundResource(R.drawable.bg_ime_record);
            dot.setBackgroundTintList(ColorStateList.valueOf(okColor));
            name.setText(model.name);
            String mode = getString(model.streaming
                    ? R.string.models_badge_streaming : R.string.models_badge_ordinary);
            sub.setText(getString(R.string.dialogue_model_installed_sub, mode));
            sub.setTextColor(okColor);

            if (isActive) {
                action.setText(R.string.dialogue_model_active_pill);
                action.setBackgroundResource(R.drawable.bg_pill_lime);
                action.setTextColor(onLime);
            } else {
                action.setText(R.string.dialogue_model_use_pill);
                action.setBackgroundResource(R.drawable.bg_filter_chip);
                action.setTextColor(onSurface);
            }

            item.findViewById(R.id.dlg_model_row).setOnClickListener(v -> {
                if (isActive) return;
                Haptics.keyTap(v);
                if (editingSideA) {
                    DialogueSettings.setPreferredModelA(requireContext(), model.key);
                } else {
                    DialogueSettings.setPreferredModelB(requireContext(), model.key);
                }
                render();
                notifyHost();
            });
            modelsList.addView(item);
        }

        for (ModelCatalog.Entry entry : compatDownload) {
            View item = inflater.inflate(R.layout.item_dialogue_model_row, modelsList, false);
            if (modelsList.getChildCount() > 0) {
                item.findViewById(R.id.dlg_model_divider).setVisibility(View.VISIBLE);
            }
            View dot = item.findViewById(R.id.dlg_model_dot);
            TextView name = item.findViewById(R.id.dlg_model_name);
            TextView sub = item.findViewById(R.id.dlg_model_sub);
            TextView action = item.findViewById(R.id.dlg_model_action);

            dot.setBackgroundResource(R.drawable.bg_dot_ring);
            dot.setBackgroundTintList(null);
            name.setText(entry.name);
            String size = Formatter.formatShortFileSize(requireContext(), entry.downloadBytes());
            String mode = getString(entry.isStreaming()
                    ? R.string.models_badge_streaming : R.string.models_badge_ordinary);
            sub.setText(getString(R.string.dialogue_model_download_sub, mode, size));
            sub.setTextColor(onSurfaceVariant);

            action.setText(R.string.dialogue_model_download_pill);
            action.setBackgroundResource(R.drawable.bg_filter_chip);
            action.setTextColor(onSurface);

            item.findViewById(R.id.dlg_model_row).setOnClickListener(v -> {
                Intent intent = new Intent(requireContext(), ModelsActivity.class);
                intent.putExtra(ModelsActivity.EXTRA_FILTER,
                        DialogueSettings.catalogFilterForLanguage(langTag));
                dismissAllowingStateLoss();
                startActivity(intent);
            });
            modelsList.addView(item);
        }
    }

    private GradientDrawable makeRingDrawable(int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(0x00000000);
        int strokePx = Math.max(1, Math.round(1.6f * getResources().getDisplayMetrics().density));
        d.setStroke(strokePx, strokeColor);
        return d;
    }

    private void notifyHost() {
        if (getActivity() instanceof Listener) {
            ((Listener) getActivity()).onDialogueModelsChanged();
        }
    }
}
