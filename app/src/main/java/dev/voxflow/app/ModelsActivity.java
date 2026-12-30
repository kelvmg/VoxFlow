package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.format.Formatter;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Lets the user pick a model from the catalog or import a GGUF file. Catalog downloads go
 * straight into the app's storage and are verified against the size and
 * SHA-256 shipped in {@code assets/models.json}; no audio or text is involved.
 * Import still goes through the system file picker (SAF).
 *
 * The selection is stored as marker files in filesDir (same pattern as the
 * other settings), read by the Rust engine loader:
 *   - {@code active_model}: see {@link ModelStore}.
 *   - {@code model_language}: optional language hint for GGUF models.
 */
public class ModelsActivity extends AppCompatActivity {
    private static final String TAG = "ModelsActivity";
    static final String EXTRA_FILTER = "catalog_filter";
    private static final String STATE_CATALOG_FILTER = "catalog_filter";
    /** Keep this much free space beyond the model file itself. */
    private static final long FREE_SPACE_MARGIN = 64L * 1024 * 1024;

    static {
        try {
            System.loadLibrary("c++_shared");
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "Failed to load c++_shared", e);
        }
        System.loadLibrary("voxflow");
        NativeMemoryTrimmer.markNativeLoaded();
    }

    private LinearLayout modelList;
    private TextView statusText;
    private View testDictationButton;
    private TextView languageDescText;
    private View importArea;
    private ProgressBar importBar;
    private TextView importText;
    private Button importButton;
    private LinearLayout catalogList;
    private TextView catalogEmptyText;
    private TextView catalogErrorText;
    private TextView chipFilterAll;
    private TextView chipFilterRu;
    private TextView chipFilterEn;
    private TextView chipFilterAsia;
    private TextView chipFilterMulti;
    private String activeFilter = ModelCatalog.FILTER_ALL;
    private List<ModelCatalog.Entry> catalog = new ArrayList<>();
    private String catalogError;
    private final java.util.Map<String, String> downloadErrors = new java.util.HashMap<>();

    private ModelDownloader downloader;
    private String downloadingId;
    private ProgressBar downloadingBar;
    private TextView downloadingSub;
    private Button downloadingButton;
    private long downloadingReceived;
    private long downloadingTotal;
    private int downloadingPermille;
    private boolean installingArchive;

    private final ActivityResultLauncher<String[]> modelFilePicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), this::handlePickedModelUri);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_models);
        findViewById(R.id.btn_back).setOnClickListener(v -> navigateBack());
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { navigateBack(); }
        });

        modelList = findViewById(R.id.model_list);
        statusText = findViewById(R.id.txt_model_status);
        testDictationButton = findViewById(R.id.btn_test_dictation);
        languageDescText = findViewById(R.id.text_model_language_desc);
        importArea = findViewById(R.id.import_area);
        importBar = findViewById(R.id.import_progress);
        importText = findViewById(R.id.txt_import);
        importButton = findViewById(R.id.btn_import);
        catalogList = findViewById(R.id.catalog_list);
        catalogEmptyText = findViewById(R.id.txt_catalog_empty);
        catalogErrorText = findViewById(R.id.txt_catalog_error);
        chipFilterAll = findViewById(R.id.chip_filter_all);
        chipFilterRu = findViewById(R.id.chip_filter_ru);
        chipFilterEn = findViewById(R.id.chip_filter_en);
        chipFilterAsia = findViewById(R.id.chip_filter_asia);
        chipFilterMulti = findViewById(R.id.chip_filter_multi);
        if (savedInstanceState != null) {
            String restored = savedInstanceState.getString(STATE_CATALOG_FILTER);
            if (restored != null) activeFilter = restored;
        } else if (getIntent() != null) {
            String requested = getIntent().getStringExtra(EXTRA_FILTER);
            if (requested != null && !requested.isEmpty()) {
                activeFilter = requested;
            }
        }
        setupFilterChips();

        try {
            catalog = ModelCatalog.load(this);
        } catch (Exception e) {
            Log.e(TAG, "Model catalog is unusable", e);
            catalogError = String.valueOf(e.getMessage());
        }
        ModelStore.cleanupPartialDownloads(this);

        importButton.setOnClickListener(v -> modelFilePicker.launch(new String[]{"*/*"}));
        testDictationButton.setOnClickListener(v -> openDictationTest());

        setupLanguageChoice();
        setupThreadsChoice();

        refreshList();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_CATALOG_FILTER, activeFilter);
    }

    private void setupFilterChips() {
        bindFilterChip(chipFilterAll, ModelCatalog.FILTER_ALL);
        bindFilterChip(chipFilterRu, ModelCatalog.FILTER_RU);
        bindFilterChip(chipFilterEn, ModelCatalog.FILTER_EN);
        bindFilterChip(chipFilterAsia, ModelCatalog.FILTER_ASIA);
        bindFilterChip(chipFilterMulti, ModelCatalog.FILTER_MULTI);
        refreshFilterChips();
    }

    private void bindFilterChip(TextView chip, String filterKey) {
        if (chip == null) return;
        chip.setOnClickListener(v -> {
            if (filterKey.equals(activeFilter)) return;
            activeFilter = filterKey;
            refreshFilterChips();
            refreshCatalog();
        });
    }

    private void refreshFilterChips() {
        styleFilterChip(chipFilterAll, ModelCatalog.FILTER_ALL.equals(activeFilter));
        styleFilterChip(chipFilterRu, ModelCatalog.FILTER_RU.equals(activeFilter));
        styleFilterChip(chipFilterEn, ModelCatalog.FILTER_EN.equals(activeFilter));
        styleFilterChip(chipFilterAsia, ModelCatalog.FILTER_ASIA.equals(activeFilter));
        styleFilterChip(chipFilterMulti, ModelCatalog.FILTER_MULTI.equals(activeFilter));
    }

    private void styleFilterChip(TextView chip, boolean selected) {
        if (chip == null) return;
        chip.setSelected(selected);
        if (selected) {
            chip.setBackgroundResource(R.drawable.bg_pill_lime);
            chip.setTextColor(getColor(R.color.md_on_primary_container));
        } else {
            chip.setBackgroundResource(R.drawable.bg_filter_chip);
            chip.setTextColor(MaterialColors.getColor(chip,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158));
        }
    }

    // --- Language selection -------------------------------------------------

    /**
     * Locales offered in the language dropdown. The empty tag is the model's
     * automatic mode; display names come from {@link Locale#getDisplayName()},
     * so they follow the device language without needing translations. Tags a
     * model doesn't support are degraded by the engine at run time.
     */
    private static final String[] LANGUAGE_TAGS = {
            "", "bg-BG", "hr-HR", "cs-CZ", "da-DK", "nl-NL", "en-US", "en-GB",
            "et-EE", "fi-FI", "fr-FR", "de-DE", "el-GR", "hu-HU", "it-IT",
            "lv-LV", "lt-LT", "mt-MT", "pl-PL", "pt-PT", "pt-BR", "ro-RO",
            "ru-RU", "sk-SK", "sl-SI", "es-ES", "sv-SE", "uk-UA",
            "ar-SA", "zh-CN", "yue-HK", "hi-IN", "ja-JP", "ko-KR", "tr-TR",
    };

    private void setupLanguageChoice() {
        String stored = readConfig("model_language");

        List<String> tags = new ArrayList<>(Arrays.asList(LANGUAGE_TAGS));
        // A value from an older version (free-text field) stays selectable.
        if (!stored.isEmpty() && !tags.contains(stored)) {
            tags.add(stored);
        }

        List<String> labels = new ArrayList<>(tags.size());
        for (String tag : tags) {
            labels.add(tag.isEmpty()
                    ? getString(R.string.models_language_auto)
                    : Locale.forLanguageTag(tag).getDisplayName() + " (" + tag + ")");
        }

        setupConfigChoice(R.id.row_model_language, R.id.text_model_language_value,
                R.string.models_language_section,
                "model_language", tags, labels, R.string.models_language_saved);
    }

    // --- Inference threads --------------------------------------------------

    /**
     * CPU thread count for inference, stored in {@code model_threads}. Empty =
     * automatic (the engine derives it from the CPU topology). Offered values
     * cover the realistic range on phones; the engine treats anything invalid
     * as automatic.
     */
    private void setupThreadsChoice() {
        String stored = readConfig("model_threads");

        List<String> values = new ArrayList<>(
                Arrays.asList("", "1", "2", "3", "4", "5", "6", "8"));
        if (!stored.isEmpty() && !values.contains(stored)) {
            values.add(stored);
        }

        List<String> labels = new ArrayList<>(values.size());
        for (String v : values) {
            labels.add(v.isEmpty() ? getString(R.string.models_threads_auto) : v);
        }

        setupConfigChoice(R.id.row_model_threads, R.id.text_model_threads_value,
                R.string.models_threads_section,
                "model_threads", values, labels, 0);
    }

    private void setupConfigChoice(int rowId, int valueId, int title, String key, List<String> values,
                                   List<String> labels, int savedMessage) {
        TextView valueView = findViewById(valueId);
        valueView.setText(labels.get(Math.max(0, values.indexOf(readConfig(key)))));
        CharSequence[] choices = labels.toArray(new CharSequence[0]);
        findViewById(rowId).setOnClickListener(v -> new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setSingleChoiceItems(choices, Math.max(0, values.indexOf(readConfig(key))),
                        (dialog, position) -> {
                            dialog.dismiss();
                            String value = values.get(position);
                            if (value.equals(readConfig(key))) return;
                            writeConfig(key, value);
                            valueView.setText(labels.get(position));
                            if (savedMessage != 0) snackbar(getString(savedMessage));
                            setStatus(getString(R.string.models_loading));
                            reloadModelNative(this);
                        })
                .setNegativeButton(android.R.string.cancel, null)
                .show());
    }

    // --- Model list -------------------------------------------------------

    private String readConfig(String name) {
        File f = new File(getFilesDir(), name);
        if (!f.exists()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private void writeConfig(String name, String value) {
        File f = new File(getFilesDir(), name);
        if (value == null || value.isEmpty()) {
            f.delete();
            return;
        }
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(value.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "Failed to write " + name, e);
        }
    }

    private void refreshList() {
        ModelStore.ensureValidSelection(this);
        refreshCatalog();
    }

    /** Shows a catalog name for a downloaded file instead of its file name. */
    private String catalogName(String fileName) {
        return ModelCatalog.nameForFile(catalog, fileName);
    }

    private boolean catalogContains(String fileName) {
        for (ModelCatalog.Entry entry : catalog) {
            if (entry.file.equals(fileName)) return true;
        }
        return false;
    }

    private void addImportedRow(String fileName, boolean active) {
        View row = getLayoutInflater().inflate(R.layout.item_model_catalog, modelList, false);
        ((TextView) row.findViewById(R.id.txt_catalog_name)).setText(fileName);
        showMode(row, false);
        ((TextView) row.findViewById(R.id.txt_catalog_sub)).setText(
                formattedSize(new File(ModelStore.modelsDir(this), fileName).length()));
        View info = row.findViewById(R.id.catalog_info);
        info.setClickable(false);
        info.setFocusable(false);
        View delete = row.findViewById(R.id.btn_catalog_delete);
        delete.setVisibility(View.VISIBLE);
        delete.setContentDescription(getString(R.string.models_delete_named, fileName));
        delete.setOnClickListener(v -> confirmDelete(fileName, false));
        bindSelection(row, fileName, false, active);
        addModelRow(modelList, row);
    }

    private void bindSelection(View row, String fileName, boolean streaming, boolean active) {
        Button action = row.findViewById(R.id.btn_catalog_action);
        if (active) {
            action.setVisibility(View.GONE);
            row.findViewById(R.id.catalog_active).setVisibility(View.VISIBLE);
        } else {
            action.setText(R.string.models_catalog_use);
            action.setContentDescription(getString(R.string.models_select_named, catalogName(fileName)));
            styleActionPill(action, true);
            action.setOnClickListener(v -> selectModel(fileName, streaming));
        }
    }

    private void styleActionPill(Button button, boolean primaryAccent) {
        if (!(button instanceof MaterialButton)) return;
        MaterialButton pill = (MaterialButton) button;
        if (primaryAccent) {
            pill.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.md_primary_container)));
            pill.setTextColor(getColor(R.color.md_on_primary_container));
        } else {
            int bg = MaterialColors.getColor(pill,
                    com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFFEFEFE9);
            int ink = MaterialColors.getColor(pill,
                    com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
            pill.setBackgroundTintList(ColorStateList.valueOf(bg));
            pill.setTextColor(ink);
        }
    }

    private void selectModel(String fileName, boolean streaming) {
        boolean wasStreaming = StreamingSettings.enabled(this);
        if (streaming && (!StreamingSettings.available(this) || !StreamingSettings.hasModel(this))) {
            refreshList();
            return;
        }
        if (!streaming) {
            ModelStore.setActiveModel(this, fileName);
            if (!fileName.equals(ModelStore.activeModel(this))) {
                snackbar(getString(R.string.models_select_failed));
                refreshList();
                return;
            }
        }
        MarkerPrefs.setEnabled(this, MarkerPrefs.STREAMING_MODE, false, streaming);
        if (StreamingSettings.enabled(this) != streaming) {
            snackbar(getString(R.string.models_select_failed));
            refreshList();
            return;
        }
        if (wasStreaming && !streaming) RustInputMethodService.dropStreamingModel();
        refreshList();
        if (streaming) {
            setStatus("");
        } else {
            setStatus(getString(R.string.models_loading));
            reloadModelNative(this);
        }
    }

    private void confirmDelete(String fileName, boolean streaming) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_delete)
                .setMessage(getString(R.string.models_delete_confirm, catalogName(fileName)))
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    try {
                        if (streaming) {
                            removeStreamingModel();
                            return;
                        }
                        ModelStore.deleteDirectory(new File(ModelStore.modelsDir(this), fileName));
                    } catch (IOException | RuntimeException e) {
                        Log.w(TAG, "Failed to delete model " + fileName, e);
                        snackbar(getString(R.string.models_delete_failed));
                        refreshList();
                        return;
                    }
                    ModelStore.forgetVerified(this, fileName);
                    boolean removedOrdinarySelection = fileName.equals(ModelStore.activeModel(this));
                    refreshList();
                    if (removedOrdinarySelection && !StreamingSettings.enabled(this)) {
                        setStatus(getString(R.string.models_loading));
                        reloadModelNative(this);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void removeStreamingModel() throws IOException {
        boolean wasStreaming = StreamingSettings.enabled(this);
        StreamingSettings.remove(this);
        RustInputMethodService.dropStreamingModel();
        refreshList();
        if (wasStreaming) {
            String ordinary = ModelStore.ordinaryModelName(this);
            snackbar(ordinary == null ? getString(R.string.home_model_missing)
                    : getString(R.string.models_streaming_removed, ordinary));
        }
    }

    // --- Model catalog -----------------------------------------------------

    private void refreshCatalog() {
        catalogList.removeAllViews();
        modelList.removeAllViews();
        if (catalogError != null) {
            catalogErrorText.setText(getString(R.string.models_catalog_broken, catalogError));
            catalogErrorText.setVisibility(View.VISIBLE);
        } else {
            catalogErrorText.setVisibility(View.GONE);
        }

        boolean useStreaming = StreamingSettings.enabled(this);
        String active = ModelStore.activeModel(this);
        boolean hasRuntime = StreamingSettings.runtimePath(this) != null;
        for (ModelCatalog.Entry entry : catalog) {
            boolean streaming = entry.isStreaming();
            if ((streaming || entry.isBundle() || ModelCatalog.ORDINARY_GIGAAM_V4.equals(entry.file))
                    && !hasRuntime) continue;
            boolean installed = ModelStore.isInstalled(this, entry);
            if (!installed && !entry.offerDownload) continue;
            if (!installed && !entry.id.equals(downloadingId)
                    && !ModelCatalog.matchesFilter(entry, activeFilter)) {
                continue;
            }
            boolean selected = installed && isSelected(entry, useStreaming, active);
            addCatalogRow(entry, installed, selected);
        }
        for (String fileName : ModelStore.importedModels(this)) {
            if (!catalogContains(fileName)) {
                addImportedRow(fileName, !useStreaming && fileName.equals(active));
            }
        }
        boolean hasInstalled = modelList.getChildCount() > 0;
        View downloadedCard = findViewById(R.id.card_downloaded_models);
        if (downloadedCard != null) {
            downloadedCard.setVisibility(hasInstalled ? View.VISIBLE : View.GONE);
        }
        findViewById(R.id.no_model_area).setVisibility(hasInstalled ? View.GONE : View.VISIBLE);
        refreshFirstRunGuide(hasInstalled, hasRuntime);
        testDictationButton.setVisibility(hasInstalled ? View.VISIBLE : View.GONE);
        if (catalogEmptyText != null) {
            boolean showEmpty = catalogError == null && catalogList.getChildCount() == 0;
            catalogEmptyText.setVisibility(showEmpty ? View.VISIBLE : View.GONE);
        }
        refreshLanguageHint(useStreaming, active);
        androidx.fragment.app.Fragment existingDetail =
                getSupportFragmentManager().findFragmentByTag(ModelDetailSheet.TAG);
        if (existingDetail instanceof ModelDetailSheet) {
            ((ModelDetailSheet) existingDetail).refreshIfAttached();
        }
    }

    private int guideSelection = 0;

    private ModelCatalog.Entry findCatalogById(String id) {
        if (id == null) return null;
        for (ModelCatalog.Entry e : catalog) {
            if (id.equals(e.id) && e.offerDownload) return e;
        }
        return null;
    }

    private void refreshFirstRunGuide(boolean hasInstalled, boolean hasRuntime) {
        View guide = findViewById(R.id.models_first_guide);
        if (guide == null) return;
        if (hasInstalled || catalogError != null) {
            guide.setVisibility(View.GONE);
            return;
        }
        ModelCatalog.Entry opt1 = null;
        ModelCatalog.Entry opt2 = null;
        boolean asiaMode = ModelCatalog.FILTER_ASIA.equals(activeFilter);
        if (asiaMode) {
            opt1 = findCatalogById("sensevoice-small");
            opt2 = findCatalogById("qwen3-asr-0.6b");
        } else if (ModelCatalog.FILTER_ALL.equals(activeFilter)
                || ModelCatalog.FILTER_RU.equals(activeFilter)) {
            if (hasRuntime) {
                opt1 = findCatalogById("gigaam-v4-stream-320-int8");
                opt2 = findCatalogById("gigaam-v4-ctc-e2e-int8");
            }
        }
        if (opt1 == null || opt2 == null) {
            guide.setVisibility(View.GONE);
            return;
        }
        guide.setVisibility(View.VISIBLE);
        TextView title = findViewById(R.id.txt_guide_title);
        View box1 = findViewById(R.id.guide_option_1);
        View box2 = findViewById(R.id.guide_option_2);
        TextView t1 = findViewById(R.id.txt_guide_opt1_title);
        TextView d1 = findViewById(R.id.txt_guide_opt1_desc);
        TextView m1 = findViewById(R.id.txt_guide_opt1_meta);
        TextView t2 = findViewById(R.id.txt_guide_opt2_title);
        TextView d2 = findViewById(R.id.txt_guide_opt2_desc);
        TextView m2 = findViewById(R.id.txt_guide_opt2_meta);
        TextView hint = findViewById(R.id.txt_guide_hint);
        Button dlBtn = findViewById(R.id.btn_guide_download);

        if (asiaMode) {
            title.setText(R.string.models_guide_title_asia);
            t1.setText(R.string.models_guide_asia_compact);
            d1.setText(languagesLabel(opt1.languages));
            m1.setText(opt1.name + " · " + formattedSize(opt1.downloadBytes()));
            t2.setText(R.string.models_guide_asia_wide);
            d2.setText(languagesLabel(opt2.languages));
            m2.setText(opt2.name + " · " + formattedSize(opt2.downloadBytes()));
        } else {
            title.setText(R.string.models_guide_title);
            t1.setText(R.string.models_guide_while_speaking);
            d1.setText(R.string.model_detail_streaming);
            m1.setText(opt1.name + " · " + languagesLabel(opt1.languages)
                    + " · " + formattedSize(opt1.downloadBytes()));
            t2.setText(R.string.models_guide_after_stop);
            d2.setText(R.string.model_detail_ordinary);
            m2.setText(opt2.name + " · " + languagesLabel(opt2.languages)
                    + " · " + formattedSize(opt2.downloadBytes()));
        }

        boolean firstSelected = guideSelection == 0;
        box1.setBackgroundResource(firstSelected ? R.drawable.bg_turn_card_active : R.drawable.bg_turn_card);
        box2.setBackgroundResource(firstSelected ? R.drawable.bg_turn_card : R.drawable.bg_turn_card_active);
        int muted = MaterialColors.getColor(guide,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        m1.setTextColor(firstSelected ? getColor(R.color.md_primary) : muted);
        m2.setTextColor(firstSelected ? muted : getColor(R.color.md_primary));

        box1.setOnClickListener(v -> {
            guideSelection = 0;
            refreshFirstRunGuide(false, hasRuntime);
        });
        box2.setOnClickListener(v -> {
            guideSelection = 1;
            refreshFirstRunGuide(false, hasRuntime);
        });

        final ModelCatalog.Entry chosen = firstSelected ? opt1 : opt2;
        boolean busy = chosen.id.equals(downloadingId);
        hint.setVisibility(busy ? View.VISIBLE : View.GONE);
        if (busy) {
            dlBtn.setText(R.string.models_catalog_cancel);
            dlBtn.setOnClickListener(v -> cancelDownload());
        } else if (downloadErrors.containsKey(chosen.id)) {
            dlBtn.setText(getString(R.string.models_guide_retry_size, formattedSize(chosen.downloadBytes())));
            dlBtn.setOnClickListener(v -> startDownload(chosen));
        } else {
            dlBtn.setText(getString(R.string.models_guide_download_size, formattedSize(chosen.downloadBytes())));
            dlBtn.setOnClickListener(v -> startDownload(chosen));
        }
    }

    private void openDictationTest() {
        boolean streaming = StreamingSettings.enabled(this);
        String name = streaming ? getString(R.string.model_gigaam_v4) : ModelStore.ordinaryModelName(this);
        if (name == null) name = getString(R.string.home_model_missing);
        String mode = getString(streaming ? R.string.models_badge_streaming : R.string.models_badge_ordinary);
        DictationTestSheet.create(name, mode).show(getSupportFragmentManager(), "dictation_test");
    }

    private void refreshLanguageHint(boolean streaming, String activeFile) {
        if (streaming) {
            languageDescText.setText(getString(R.string.models_language_fixed_hint,
                    getString(R.string.model_gigaam_v4)));
            return;
        }
        for (ModelCatalog.Entry entry : catalog) {
            if (!entry.isStreaming() && entry.file.equals(activeFile)) {
                if ("ru".equals(entry.languages) || "en".equals(entry.languages)) {
                    languageDescText.setText(getString(R.string.models_language_fixed_hint, entry.name));
                    return;
                }
                break;
            }
        }
        languageDescText.setText(R.string.models_language_desc);
    }

    private static boolean isSelected(ModelCatalog.Entry entry, boolean useStreaming, String ordinary) {
        return useStreaming ? entry.isStreaming() : !entry.isStreaming() && entry.file.equals(ordinary);
    }

    private void addCatalogRow(ModelCatalog.Entry entry, boolean installed, boolean active) {
        LinearLayout list = installed ? modelList : catalogList;
        View row = getLayoutInflater().inflate(R.layout.item_model_catalog, list, false);
        TextView name = row.findViewById(R.id.txt_catalog_name);
        TextView sub = row.findViewById(R.id.txt_catalog_sub);
        Button action = row.findViewById(R.id.btn_catalog_action);
        ProgressBar progress = row.findViewById(R.id.catalog_progress);

        name.setText(entry.name);
        row.findViewById(R.id.catalog_info)
                .setOnClickListener(v -> showCatalogDetails(entry));

        boolean streaming = entry.isStreaming();
        String size = formattedSize(entry.downloadBytes());
        String metadata = getString(R.string.models_catalog_metadata,
                languagesLabel(entry.languages), size);
        View delete = row.findViewById(R.id.btn_catalog_delete);
        if (installed) {
            delete.setVisibility(View.VISIBLE);
            delete.setContentDescription(getString(R.string.models_delete_named, entry.name));
            delete.setOnClickListener(v -> confirmDelete(entry.file, streaming));
        }

        if (entry.id.equals(downloadingId)) {
            // Render the last known progress, not zero: this row is rebuilt
            // whenever the list changes, for example after selecting a model.
            sub.setText(installingArchive ? getString(R.string.models_catalog_installing)
                    : getString(R.string.models_catalog_progress, downloadingPermille / 10,
                            formattedSize(downloadingReceived),
                            formattedSize(Math.max(0, downloadingTotal))));
            action.setText(R.string.models_catalog_cancel);
            styleActionPill(action, false);
            action.setOnClickListener(v -> cancelDownload());
            progress.setVisibility(View.VISIBLE);
            progress.setIndeterminate(installingArchive);
            progress.setMax(1000);
            progress.setProgress(downloadingPermille);
            downloadingBar = progress;
            downloadingSub = sub;
            downloadingButton = action;
        } else if (installed) {
            sub.setText(metadata);
            showMode(row, streaming);
            bindSelection(row, entry.file, streaming, active);
        } else if (downloadErrors.containsKey(entry.id)) {
            sub.setText(getString(R.string.models_catalog_sub_error,
                    downloadErrors.get(entry.id), size));
            action.setText(R.string.models_catalog_retry);
            styleActionPill(action, false);
            action.setOnClickListener(v -> startDownload(entry));
        } else {
            sub.setText(metadata);
            showMode(row, streaming);
            action.setText(R.string.models_catalog_download);
            styleActionPill(action, false);
            action.setOnClickListener(v -> startDownload(entry));
        }
        addModelRow(list, row);
    }

    private void showMode(View row, boolean streaming) {
        TextView badge = row.findViewById(R.id.catalog_mode_badge);
        badge.setText(streaming ? R.string.models_badge_streaming : R.string.models_badge_ordinary);
        badge.setContentDescription(getString(streaming
                ? R.string.models_mode_streaming : R.string.models_mode_ordinary));
        if (streaming) {
            badge.setBackgroundResource(R.drawable.bg_pill_streaming);
            badge.setTextColor(getColor(R.color.md_primary));
        } else {
            badge.setBackgroundResource(R.drawable.bg_model_capability);
            badge.setTextColor(MaterialColors.getColor(badge,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158));
        }
        badge.setVisibility(View.VISIBLE);
    }

    private void addModelRow(LinearLayout list, View row) {
        if (list.getChildCount() != 0) row.findViewById(R.id.catalog_divider).setVisibility(View.VISIBLE);
        list.addView(row);
    }

    private String languagesLabel(String key) {
        switch (key) {
            case "gigaam21": return getString(R.string.models_lang_gigaam21, 21);
            case "qwen30": return getString(R.string.models_lang_qwen30);
            case "ru": return getString(R.string.models_lang_ru);
            case "ru-en": return getString(R.string.models_lang_ru_en);
            case "en": return getString(R.string.models_lang_en);
            case "asia": return getString(R.string.models_lang_asia);
            case "whisper": return getString(R.string.models_lang_whisper);
            case "whisper100": return getString(R.string.models_lang_whisper100);
            case "nemotron": return getString(R.string.models_lang_nemotron);
            case "euro": return getString(R.string.models_lang_euro);
            default: return key;
        }
    }

    private String formattedSize(long bytes) {
        return Formatter.formatShortFileSize(this, bytes);
    }

    private void startDownload(ModelCatalog.Entry entry) {
        if (downloadingId != null) {
            snackbar(getString(R.string.models_catalog_busy));
            return;
        }
        boolean streaming = entry.isStreaming();
        File dest = new File(streaming ? getCacheDir() : ModelStore.modelsDir(this), entry.file);
        // The catalog only offers a download while the file is absent, but an
        // import may have published it since the last redraw.
        if (ModelStore.isInstalled(this, entry)) {
            refreshList();
            return;
        }
        long usable = getFilesDir().getUsableSpace();
        long margin = FREE_SPACE_MARGIN + (streaming ? StreamingSettings.installedBytes(entry) : 0);
        long shortfall = ModelDownloader.freeSpaceShortfall(usable, entry.downloadBytes(), margin);
        if (shortfall > 0) {
            downloadErrors.put(entry.id, getString(R.string.models_catalog_failed_space,
                    formattedSize(shortfall)));
            refreshCatalog();
            return;
        }
        // The claim covers the whole operation, including writing the marker,
        // so an import cannot slip in between the rename and the marker.
        if (!ModelStore.claimTarget(dest)) {
            snackbar(getString(R.string.models_catalog_busy));
            return;
        }

        File part = streaming ? new File(dest.getPath() + ".part") : ModelStore.newPartFile(dest);
        downloadErrors.remove(entry.id);
        downloadingId = entry.id;
        downloadingReceived = 0;
        downloadingTotal = entry.downloadBytes();
        downloadingPermille = 0;
        refreshCatalog();

        ModelDownloader d = new ModelDownloader();
        downloader = d;
        Context app = getApplicationContext();
        new Thread(() -> {
            ModelDownloader.Result result;
            try {
                if (entry.isBundle()) {
                    result = downloadBundle(entry, dest, part, d);
                } else {
                    if (streaming) Files.deleteIfExists(dest.toPath());
                    result = d.download(
                            entry.url, dest, part, entry.bytes, entry.sha256, margin,
                            (received, total) -> runOnUiThread(
                                    () -> onDownloadProgress(entry.id, received, total)));
                }
                // Record the check here, not in the UI callback: the screen may be
                // gone by the time a long download ends, and the marker belongs to
                // the file, not to this instance.
                if (result.failure == ModelDownloader.Failure.NONE) {
                    if (streaming) {
                        runOnUiThread(() -> {
                            if (isDestroyed() || !entry.id.equals(downloadingId)) return;
                            installingArchive = true;
                            if (downloadingSub != null) {
                                downloadingSub.setText(R.string.models_catalog_installing);
                            }
                            if (downloadingBar != null) downloadingBar.setIndeterminate(true);
                        });
                        StreamingSettings.installVerifiedArchive(app, entry, dest, d);
                    } else {
                        ModelStore.markVerified(app, entry.file, entry.sha256);
                    }
                }
            } catch (InterruptedIOException e) {
                result = new ModelDownloader.Result(ModelDownloader.Failure.CANCELLED, "");
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Failed to install model " + entry.id, e);
                result = new ModelDownloader.Result(ModelDownloader.Failure.SAVE, "");
            } finally {
                if (streaming) {
                    ModelDownloader.deleteQuietly(dest);
                    ModelDownloader.deleteQuietly(part);
                } else {
                    if (entry.isBundle()) {
                        try {
                            ModelStore.deleteDirectory(part);
                        } catch (IOException | RuntimeException e) {
                            Log.w(TAG, "Failed to remove partial bundle", e);
                        }
                    }
                    ModelStore.releasePart(part);
                }
                ModelStore.releaseTarget(dest);
            }
            ModelDownloader.Result completed = result;
            runOnUiThread(() -> onDownloadFinished(entry, completed));
        }, "model-download").start();
    }

    private ModelDownloader.Result downloadBundle(ModelCatalog.Entry entry, File dest,
                                                  File staging, ModelDownloader transfer)
            throws IOException {
        Files.createDirectory(staging.toPath());
        long completed = 0;
        long downloadBytes = entry.downloadBytes();
        for (ModelCatalog.DownloadFile file : entry.bundleFiles) {
            long base = completed;
            File target = new File(staging, file.name);
            File partial = new File(staging, file.name + ".part");
            ModelDownloader.Result result = transfer.download(file.url, target, partial,
                    file.bytes, file.sha256, FREE_SPACE_MARGIN + downloadBytes - base - file.bytes,
                    (received, total) -> runOnUiThread(
                            () -> onDownloadProgress(entry.id, base + received, downloadBytes)));
            if (result.failure != ModelDownloader.Failure.NONE) return result;
            completed += file.bytes;
        }
        // The target claim prevents another install from modifying this directory.
        ModelStore.deleteDirectory(dest);
        transfer.publishInstallation(staging.toPath(), dest.toPath());
        return new ModelDownloader.Result(ModelDownloader.Failure.NONE, "");
    }

    private void cancelDownload() {
        if (downloadingButton != null) downloadingButton.setEnabled(false);
        if (downloader != null) downloader.cancel();
    }

    private void onDownloadProgress(String id, long received, long total) {
        if (isDestroyed() || !id.equals(downloadingId)) return;
        long safeTotal = Math.max(1, total);
        int permille = (int) Math.min(1000, received * 1000 / safeTotal);
        downloadingReceived = received;
        downloadingTotal = total;
        downloadingPermille = permille;
        if (downloadingBar == null || downloadingSub == null) return;
        downloadingBar.setProgress(permille);
        downloadingSub.setText(getString(R.string.models_catalog_progress,
                permille / 10, formattedSize(received), formattedSize(safeTotal)));
    }

    private void onDownloadFinished(ModelCatalog.Entry entry, ModelDownloader.Result result) {
        if (isDestroyed()) return;
        downloadingId = null;
        downloadingBar = null;
        downloadingSub = null;
        downloadingButton = null;
        downloadingReceived = 0;
        downloadingTotal = 0;
        downloadingPermille = 0;
        downloader = null;
        installingArchive = false;

        switch (result.failure) {
            case NONE:
                snackbar(getString(R.string.models_catalog_done, entry.name));
                break;
            case CANCELLED:
                snackbar(getString(R.string.models_catalog_cancelled));
                break;
            default:
                String message = getString(R.string.models_catalog_failed,
                        failureText(result));
                downloadErrors.put(entry.id, message);
                snackbar(message);
                break;
        }

        // Without a bundled model the first download becomes active, so the
        // engine has to reload just like after an import.
        String before = ModelStore.activeModel(this);
        refreshList();
        if (!before.equals(ModelStore.activeModel(this)) && !StreamingSettings.enabled(this)) {
            setStatus(getString(R.string.models_loading));
            reloadModelNative(this);
        }
    }

    private String failureText(ModelDownloader.Result result) {
        switch (result.failure) {
            case SPACE:
                // The pre-flight check knows the exact missing amount. A write
                // error carries no number: the cause may be something else, so
                // do not claim the user must free the whole model size.
                if (result.shortfall > 0) {
                    return getString(R.string.models_catalog_failed_space,
                            formattedSize(result.shortfall));
                }
                return getString(R.string.models_catalog_failed_space_unknown);
            case NETWORK:
                return getString(R.string.models_catalog_failed_network);
            case HTTP:
                return getString(R.string.models_catalog_failed_http, result.detail);
            case SIZE:
                return getString(R.string.models_catalog_failed_size,
                        formattedSize(result.received), formattedSize(result.expected));
            case CHECKSUM:
                return getString(R.string.models_catalog_failed_checksum, result.detail);
            case SAVE:
                return getString(R.string.models_catalog_failed_save);
            default:
                return getString(R.string.models_catalog_failed_unknown);
        }
    }

    private void showCatalogDetails(ModelCatalog.Entry entry) {
        boolean installed = ModelStore.isInstalled(this, entry);
        if (!installed && !entry.offerDownload) {
            return;
        }
        if (getSupportFragmentManager().findFragmentByTag(ModelDetailSheet.TAG) != null) {
            return;
        }
        ModelDetailSheet.create(entry.id).show(getSupportFragmentManager(), ModelDetailSheet.TAG);
    }

    ModelCatalog.Entry findCatalogEntry(String entryId) {
        for (ModelCatalog.Entry entry : catalog) {
            if (entry.id.equals(entryId)) return entry;
        }
        return null;
    }

    String entryMetadata(ModelCatalog.Entry entry) {
        return getString(R.string.models_catalog_metadata,
                languagesLabel(entry.languages), formattedSize(entry.downloadBytes()));
    }

    boolean isEntrySelected(ModelCatalog.Entry entry) {
        return isSelected(entry, StreamingSettings.enabled(this), ModelStore.activeModel(this));
    }

    boolean isEntryDownloading(ModelCatalog.Entry entry) {
        return entry.id.equals(downloadingId);
    }

    boolean isAnyDownloadRunning() {
        return downloadingId != null;
    }

    void onDetailActionClicked(ModelCatalog.Entry entry, boolean installed, boolean inProgress) {
        if (installed) selectModel(entry.file, entry.isStreaming());
        else if (inProgress) cancelDownload();
        else startDownload(entry);
    }

    private void navigateBack() {
        if (downloadingId != null) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.models_exit_download)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.variant_exit_confirm, (dialog, which) -> finish())
                    .show();
        } else {
            finish();
        }
    }

    @Override
    protected void onStop() {
        // Leaving the screen cancels the download, so an unfinished transfer
        // does not continue in the background. The partial file is removed on
        // a best-effort basis: a refused delete leaves it for the next cleanup.
        if (downloader != null) downloader.cancel();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (downloader != null) downloader.cancel();
        super.onDestroy();
    }

    void openInBrowser(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException e) {
            snackbar(getString(R.string.models_no_browser));
        }
    }

    // --- Import ------------------------------------------------------------

    private void handlePickedModelUri(Uri uri) {
        if (uri == null) return;

        String name = queryDisplayName(uri);
        long size = querySize(uri);

        // A document provider chooses the display name. It must be one plain
        // file name in files/models/: path components would escape the model
        // directory and could give one file two different lock keys.
        if (name == null || !ModelCatalog.safeFileName(name)) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.models_import_bad_title)
                    .setMessage(R.string.models_import_bad_body)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return;
        }
        if (size > 0 && getFilesDir().getUsableSpace() < size + FREE_SPACE_MARGIN) {
            snackbar(getString(R.string.models_import_no_space));
            return;
        }

        importModel(uri, name, size);
    }

    private void importModel(Uri uri, String name, long size) {
        File dest = new File(ModelStore.modelsDir(this), name);
        // A download publishing the same file must not race with this import:
        // either one finishes first, the other is refused.
        if (!ModelStore.claimTarget(dest)) {
            snackbar(getString(R.string.models_catalog_busy));
            return;
        }
        importButton.setEnabled(false);
        importArea.setVisibility(View.VISIBLE);
        importBar.setIndeterminate(size < 0);
        importBar.setMax(100);
        importBar.setProgress(0);
        importText.setText(getString(R.string.models_importing, name));

        File tmp = ModelStore.newPartFile(dest);
        Context app = getApplicationContext();

        new Thread(() -> {
            boolean success = false;
            try {
                // The copy answers true only after both streams closed without
                // an error. A close failure is thrown, so a provider that
                // truncates its document while closing cannot replace the
                // installed model.
                boolean ok = false;
                try {
                    ok = ModelImport.importTo(
                            () -> getContentResolver().openInputStream(uri), tmp, size,
                            copied -> {
                                int pct = (int) (copied * 100 / size);
                                runOnUiThread(() -> importBar.setProgress(pct));
                            });
                } catch (IOException e) {
                    Log.e(TAG, "Model import failed", e);
                }
                if (!ok) Log.w(TAG, "Model import read no bytes, a short document or a failing stream");

                // Drop the marker before replacing the bytes. A crash between
                // the two steps then leaves an unverified file, never a
                // verified marker on someone else's bytes. A marker that cannot
                // be removed stops the import instead of blessing new bytes.
                if (ok && !ModelStore.forgetVerified(app, name)) {
                    Log.w(TAG, "Kept the old checksum marker, import refused");
                    ok = false;
                }
                success = ok && tmp.renameTo(dest);
            } catch (RuntimeException e) {
                // A provider can also fail with SecurityException, not only
                // IOException. The lock and the temporary file are still ours,
                // so the cleanup below must run instead of killing the process.
                Log.e(TAG, "Model import failed", e);
            } finally {
                try {
                    if (!success) {
                        try {
                            tmp.delete();
                        } catch (RuntimeException e) {
                            // A provider can fail even while the temporary file
                            // is removed. The lock must still be released and
                            // the user must still see the result.
                            Log.w(TAG, "Failed to delete the partial import", e);
                        }
                    }
                } finally {
                    ModelStore.releasePart(tmp);
                    ModelStore.releaseTarget(dest);
                }
            }
            boolean imported = success;
            runOnUiThread(() -> {
                importButton.setEnabled(true);
                importArea.setVisibility(View.GONE);
                if (imported) {
                    snackbar(getString(R.string.models_import_done, name));
                    String before = ModelStore.activeModel(this);
                    refreshList();
                    // Without a bundled model, the first import becomes active.
                    if (!before.equals(ModelStore.activeModel(this)) && !StreamingSettings.enabled(this)) {
                        setStatus(getString(R.string.models_loading));
                        reloadModelNative(this);
                    }
                } else {
                    snackbar(getString(R.string.models_import_failed));
                }
            });
        }, "model-import").start();
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query display name", e);
        }
        return uri.getLastPathSegment();
    }

    /**
     * The size the provider declares, or -1 when the column is absent or null.
     * An explicit zero is kept: it means an empty document, not an unknown
     * length, and must not let a non-empty stream through.
     */
    private long querySize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query size", e);
        }
        return -1;
    }

    private void snackbar(String message) {
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_LONG).show();
    }

    /** Shows engine status below the list; empty hides it. */
    private void setStatus(String status) {
        statusText.setText(status);
        statusText.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);
    }

    // Called from Rust with load progress ("Loading model...", "Ready", "Error: ...").
    // Having no model at all is explained by the no-model hint instead.
    public void onStatusUpdate(String status) {
        runOnUiThread(() -> setStatus(ModelStore.NO_MODEL_STATUS.equals(status) ? "" : status));
    }

    private native void reloadModelNative(ModelsActivity activity);
}
