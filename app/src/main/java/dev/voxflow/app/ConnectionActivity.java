package dev.voxflow.app;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Local connection settings and the user-initiated server check. */
public class ConnectionActivity extends AppCompatActivity {

    private static final String[] PROVIDER_ENDPOINTS = {
            "",
            "https://api.openai.com/v1",
            "https://openrouter.ai/api/v1",
            "https://api.deepseek.com/v1",
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://api.moonshot.ai/v1",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "https://api.groq.com/openai/v1",
            "https://api.z.ai/api/paas/v4"
    };
    private static final String[] PROVIDER_MODELS = {
            "",
            "gpt-4o-mini",
            "openai/gpt-4o-mini",
            "deepseek-chat",
            "qwen-plus",
            "moonshot-v1-8k",
            "gemini-2.0-flash",
            "llama-3.3-70b-versatile",
            "glm-4-flash"
    };

    private TextView providerValue;
    private TextInputEditText endpointInput;
    private TextInputEditText keyInput;
    private TextView modelValue;
    private AutoCompleteTextView reasoningInput;
    private AutoCompleteTextView temperatureInput;
    private TextInputEditText maxTokensInput;
    private View testButton;
    private TextView testResult;
    private TextView cleartextWarning;
    private TextView keyHint;
    private TextView advancedSummary;
    private ImageView advancedChevron;
    private String[] providerNames;
    private String[] reasoningLabels;
    private String[] temperatureLabels;
    /** Request fields the dropdowns map to; indexes follow the label arrays. */
    private static final String[] REASONING_VALUES = {
            ModelParams.REASONING_NONE, ModelParams.REASONING_LOW, ModelParams.REASONING_HIGH
    };
    private static final String[] TEMPERATURE_VALUES = {"", "0", "0.3", "0.7", "1"};
    private String selectedProvider = "";
    private String selectedModel = "";
    private ArrayList<String> fetchedModels = new ArrayList<>();
    private int reasoningIndex;
    private int temperatureIndex;
    /** True while the parameter fields are filled from storage. */
    private boolean loadingParams;
    /** True while the form is filled from storage, so watchers stay quiet. */
    private boolean loading;
    private boolean adjustingKey;
    /** Bumped by every edit, so an answer for the previous settings is dropped. */
    private int testGeneration;

    private PostProcessor.Task testTask;
    private static final long KEY_SAVE_DEBOUNCE_MS = 400L;
    private final Handler keySaveHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingKeySave;
    private String pendingKeyEndpoint;
    private String pendingKeyValue;
    /** Last host observed in endpointInput so same-host path edits keep failed key edits intact. */
    private String currentEndpointHost = "";
    /** True when Keystore temporarily failed to read the stored key. */
    private boolean keyReadUnavailable;
    /** True once the user explicitly edits the key field after the last sync. */
    private boolean keyEditedByUser;
    /** Outcome of the last key write; a failed write blocks the check. */
    private int lastKeyState = PostProcessingSettings.KEY_SAVED;
    /**
     * Host the screen was opened with. A key inherited from 0.5.0 has no host
     * of its own, so it is shown and bound only for this address: editing the
     * address must not carry that key to another server.
     */
    private String loadedKeyHost = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_connection);
        LayoutWidthHelper.applyToFirstScrollContent(
                findViewById(android.R.id.content), getResources().getConfiguration(), 16);

        providerValue = findViewById(R.id.text_provider_value);
        endpointInput = findViewById(R.id.input_endpoint);
        keyInput = findViewById(R.id.input_key);
        modelValue = findViewById(R.id.text_model_value);
        reasoningInput = findViewById(R.id.input_reasoning);
        temperatureInput = findViewById(R.id.input_temperature);
        maxTokensInput = findViewById(R.id.input_max_tokens);
        testButton = findViewById(R.id.btn_test);
        testResult = findViewById(R.id.text_test_result);
        cleartextWarning = findViewById(R.id.text_cleartext_warning);
        keyHint = findViewById(R.id.text_key_hint);
        advancedSummary = findViewById(R.id.text_advanced_summary);
        advancedChevron = findViewById(R.id.icon_advanced_chevron);
        providerNames = getResources().getStringArray(R.array.processing_providers);

        if (savedInstanceState != null) {
            ArrayList<String> restored = savedInstanceState.getStringArrayList("fetched_models");
            if (restored != null) fetchedModels = restored;
        }

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        showAdvanced(savedInstanceState != null && savedInstanceState.getBoolean("advanced"));
        findViewById(R.id.btn_advanced).setOnClickListener(v -> {
            if (!findViewById(R.id.btn_advanced).isEnabled()) return;
            showAdvanced(findViewById(R.id.advanced_fields).getVisibility() != View.VISIBLE);
        });

        getSupportFragmentManager().setFragmentResultListener(
                ProviderPickerSheet.RESULT, this, (key, result) -> {
                    int position = result.getInt(ProviderPickerSheet.INDEX, 0);
                    if (position >= 0 && position < providerNames.length) {
                        onProviderSelected(position);
                    }
                });
        getSupportFragmentManager().setFragmentResultListener(
                ModelPickerSheet.RESULT, this, (key, result) -> {
                    String model = result.getString(ModelPickerSheet.MODEL, "");
                    onModelSelected(model);
                });

        findViewById(R.id.row_provider).setOnClickListener(v ->
                ProviderPickerSheet.create(selectedProvider)
                        .show(getSupportFragmentManager(), ProviderPickerSheet.RESULT));
        findViewById(R.id.row_model).setOnClickListener(v ->
                ModelPickerSheet.create(selectedModel, fetchedModels)
                        .show(getSupportFragmentManager(), ModelPickerSheet.RESULT));

        reasoningLabels = getResources().getStringArray(R.array.processing_reasoning_values);
        temperatureLabels = getResources().getStringArray(R.array.processing_temperature_values);
        reasoningInput.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, reasoningLabels));
        temperatureInput.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, temperatureLabels));
        reasoningInput.setOnItemClickListener((parent, view, position, id) -> {
            if (loadingParams) return;
            reasoningIndex = position;
            saveParams();
            invalidateTest(false);
        });
        temperatureInput.setOnItemClickListener((parent, view, position, id) -> {
            if (loadingParams) return;
            temperatureIndex = position;
            saveParams();
            invalidateTest(false);
        });

        testButton.setOnClickListener(v -> runTest());

        // Fill the form before the watchers exist: writing the endpoint used
        // to fire the watcher and save an empty model over the stored one.
        loadFields();
        endpointInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (loading) return;
                // Commit any debounced key edit to its original endpoint before
                // changing the address or re-syncing the key field, so editing
                // the URL path within 400 ms never reverts a key change or deletion.
                boolean flushedOk = flushPendingKeySave();
                saveEndpointAndModel();
                String nextHost = PostProcessingSettings.hostOf(s.toString());
                boolean sameHost = nextHost.equals(currentEndpointHost);
                currentEndpointHost = nextHost;
                if (!sameHost || (flushedOk && !keyEditedByUser)) {
                    syncKeyFieldToHost();
                }
                loadParams();
                invalidateTest(!sameHost);
            }
        });
        keyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (adjustingKey || loading) return;
                keyEditedByUser = true;
                invalidateTest(false);
                // Debounce Keystore writes while typing; onPause(), runTest()
                // and address edits flush synchronously so no key edit is lost.
                cancelPendingKeySave();
                pendingKeyEndpoint = endpointInput.getText().toString();
                pendingKeyValue = s.toString();
                pendingKeySave = () -> flushPendingKeySave();
                keySaveHandler.postDelayed(pendingKeySave, KEY_SAVE_DEBOUNCE_MS);
            }
        });
        syncKeyFieldToHost();
        maxTokensInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (loading || loadingParams) return;
                String text = s.toString().trim();
                boolean valid = text.isEmpty() || isPositiveNumber(text);
                View layout = findViewById(R.id.layout_max_tokens);
                if (layout instanceof TextInputLayout) {
                    ((TextInputLayout) layout).setError(valid
                            ? null : getString(R.string.processing_max_tokens_invalid));
                }
                if (!valid) return;
                saveParams();
                invalidateTest(false);
            }
        });
        findViewById(R.id.btn_params).setOnClickListener(v -> editExtraParams());
        refreshStatus();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        LayoutWidthHelper.applyToFirstScrollContent(findViewById(android.R.id.content), newConfig, 16);
    }

    private void onProviderSelected(int position) {
        selectedProvider = providerNames[position];
        renderProvider();
        PostProcessingSettings.setProvider(this, selectedProvider);
        String endpoint = PROVIDER_ENDPOINTS[position];
        if (!endpoint.isEmpty()) {
            endpointInput.setText(endpoint);
        }
        if (selectedModel.trim().isEmpty() && !PROVIDER_MODELS[position].isEmpty()) {
            onModelSelected(PROVIDER_MODELS[position]);
        } else {
            refreshStatus();
        }
    }

    private void onModelSelected(String model) {
        selectedModel = model == null ? "" : model.trim();
        renderModel();
        saveEndpointAndModel();
        loadParams();
        invalidateTest(false);
    }

    private void renderProvider() {
        String label = selectedProvider == null || selectedProvider.trim().isEmpty()
                ? providerNames[0] : selectedProvider;
        providerValue.setText(label);
    }

    private void renderModel() {
        if (selectedModel == null || selectedModel.trim().isEmpty()) {
            modelValue.setText(R.string.processing_model_empty);
            modelValue.setTextColor(MaterialColors.getColor(modelValue,
                    com.google.android.material.R.attr.colorOnSurfaceVariant));
        } else {
            modelValue.setText(selectedModel);
            modelValue.setTextColor(MaterialColors.getColor(modelValue,
                    com.google.android.material.R.attr.colorOnSurface));
        }
    }

    private void showAdvanced(boolean open) {
        findViewById(R.id.advanced_fields).setVisibility(open ? View.VISIBLE : View.GONE);
        advancedChevron.setImageResource(open ? R.drawable.ic_chevron_up : R.drawable.ic_chevron_down);
        ViewCompat.setStateDescription(findViewById(R.id.btn_advanced), getString(open
                ? R.string.processing_expanded : R.string.processing_collapsed));
    }

    private void refreshAdvancedSummary() {
        List<String> parts = new ArrayList<>();
        if (reasoningIndex > 0 && reasoningIndex < reasoningLabels.length) {
            parts.add(getString(R.string.processing_reasoning) + ": " + reasoningLabels[reasoningIndex]);
        }
        if (temperatureIndex > 0 && temperatureIndex < temperatureLabels.length) {
            parts.add(getString(R.string.processing_temperature) + ": " + temperatureLabels[temperatureIndex]);
        }
        String tokens = maxTokensInput.getText() == null ? "" : maxTokensInput.getText().toString().trim();
        if (!tokens.isEmpty()) {
            parts.add(getString(R.string.processing_max_tokens) + ": " + tokens);
        }
        String endpoint = endpointInput.getText() == null ? "" : endpointInput.getText().toString();
        if (!PostProcessingSettings.hostOf(endpoint).isEmpty() && !selectedModel.trim().isEmpty()) {
            String extra = ModelParams.load(this, endpoint, selectedModel).extra;
            if (extra != null && !extra.trim().isEmpty()) {
                parts.add(getString(R.string.processing_params));
            }
        }
        advancedSummary.setText(parts.isEmpty()
                ? getString(R.string.processing_advanced_default)
                : String.join(" · ", parts));
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("advanced", findViewById(R.id.advanced_fields).getVisibility() == View.VISIBLE);
        state.putStringArrayList("fetched_models", fetchedModels);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    @Override
    protected void onPause() {
        saveFields();
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (testTask != null) invalidateTest(false);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        cancelPendingKeySave();
        super.onDestroy();
    }

    private void cancelPendingKeySave() {
        if (pendingKeySave != null) {
            keySaveHandler.removeCallbacks(pendingKeySave);
            pendingKeySave = null;
        }
        pendingKeyEndpoint = null;
        pendingKeyValue = null;
    }

    private boolean flushPendingKeySave() {
        if (pendingKeySave == null) return true;
        String endpoint = pendingKeyEndpoint;
        String key = pendingKeyValue;
        cancelPendingKeySave();
        if (isFinishing() || isDestroyed() || endpoint == null || key == null) return true;
        String host = PostProcessingSettings.hostOf(endpoint);
        if (host.isEmpty()) return true;
        String storedHost = PostProcessingSettings.hostOf(PostProcessingSettings.getEndpoint(this));
        if (!host.equals(storedHost)) return true;
        int keyState = PostProcessingSettings.setApiKeyForEndpoint(this, endpoint, key);
        if (keyState == PostProcessingSettings.KEY_SAVED) {
            keyReadUnavailable = false;
            keyEditedByUser = false;
        }
        showKeyError(keyState);
        return keyState == PostProcessingSettings.KEY_SAVED;
    }

    private void loadFields() {
        loading = true;
        selectedProvider = PostProcessingSettings.getProvider(this);
        renderProvider();
        endpointInput.setText(PostProcessingSettings.getEndpoint(this));
        String key = PostProcessingSettings.getApiKey(this);
        keyInput.setText(key == null ? "" : key);
        selectedModel = PostProcessingSettings.getModel(this);
        renderModel();
        loadedKeyHost = PostProcessingSettings.hostOf(
                PostProcessingSettings.getEndpoint(this));
        currentEndpointHost = loadedKeyHost;
        loading = false;
        loadParams();
    }

    /** Shows the parameters stored for the endpoint and model in the fields. */
    private void loadParams() {
        loadingParams = true;
        ModelParams params = ModelParams.load(this,
                endpointInput.getText().toString(), selectedModel);
        reasoningIndex = indexOf(REASONING_VALUES, params.reasoning);
        temperatureIndex = indexOf(TEMPERATURE_VALUES, params.temperature);
        reasoningInput.setText(reasoningLabels[reasoningIndex], false);
        temperatureInput.setText(temperatureLabels[temperatureIndex], false);
        maxTokensInput.setText(params.maxTokens);
        View layout = findViewById(R.id.layout_max_tokens);
        if (layout instanceof TextInputLayout) {
            ((TextInputLayout) layout).setError(null);
        }
        loadingParams = false;
        refreshAdvancedSummary();
    }

    /** Stores the fields for the endpoint and model they belong to. */
    private void saveParams() {
        if (loading || loadingParams) return;
        String endpoint = endpointInput.getText().toString();
        String model = selectedModel;
        if (PostProcessingSettings.hostOf(endpoint).isEmpty() || model.trim().isEmpty()) {
            return;
        }
        ModelParams params = ModelParams.load(this, endpoint, model);
        params.reasoning = REASONING_VALUES[reasoningIndex];
        params.temperature = TEMPERATURE_VALUES[temperatureIndex];
        params.maxTokens = maxTokensInput.getText().toString().trim();
        params.save(this, endpoint, model);
        refreshAdvancedSummary();
    }

    private static int indexOf(String[] values, String value) {
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(value == null ? "" : value)) return i;
        }
        return 0;
    }

    private static boolean isPositiveNumber(String text) {
        if (text.length() > 9) return false;
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) return false;
        }
        try {
            return Integer.parseInt(text) > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Edits the custom request fields as one name=value line per field. */
    private void editExtraParams() {
        final String endpoint = endpointInput.getText().toString();
        final String model = selectedModel;
        if (PostProcessingSettings.hostOf(endpoint).isEmpty() || model.trim().isEmpty()) {
            return;
        }
        View content = getLayoutInflater().inflate(R.layout.dialog_extra_params, null);
        TextInputLayout layout = content.findViewById(R.id.layout_extra_params);
        TextInputEditText input = content.findViewById(R.id.input_extra_params);
        input.setText(ModelParams.load(this, endpoint, model).extra);
        androidx.appcompat.app.AlertDialog dialog =
                new MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.processing_params_title)
                        .setView(content)
                        .setNegativeButton(R.string.processing_params_cancel, null)
                        .setPositiveButton(R.string.processing_params_save, null)
                        .create();
        dialog.setOnShowListener(shown -> dialog.getButton(
                androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String raw = input.getText() == null ? "" : input.getText().toString();
                    PostProcessingLogic.ExtraCheck check =
                            PostProcessingLogic.checkExtraParams(raw);
                    if (check.error == PostProcessingLogic.EXTRA_MALFORMED) {
                        layout.setError(getString(
                                R.string.processing_params_line_error, check.line));
                        return;
                    }
                    if (check.error == PostProcessingLogic.EXTRA_RESERVED) {
                        layout.setError(getString(
                                R.string.processing_params_reserved_error, check.name));
                        return;
                    }
                    layout.setError(null);
                    ModelParams params = ModelParams.load(this, endpoint, model);
                    params.extra = raw;
                    params.save(this, endpoint, model);
                    dialog.dismiss();
                    refreshAdvancedSummary();
                    invalidateTest(false);
                }));
        dialog.show();
    }

    private boolean saveEndpointAndModel() {
        boolean endpointSaved = PostProcessingSettings.setEndpoint(
                this, endpointInput.getText().toString());
        PostProcessingSettings.setModel(this, selectedModel);
        View layout = findViewById(R.id.layout_endpoint);
        if (layout instanceof TextInputLayout) {
            ((TextInputLayout) layout).setError(endpointSaved
                    ? null : getString(R.string.pp_endpoint_not_saved));
        }
        if (!endpointSaved && PostProcessingSettings.hasUnsettledKeyRemoval(this)) {
            showKeyError(PostProcessingSettings.KEY_UNSETTLED);
        }
        return endpointSaved;
    }

    /**
     * Shows the key that belongs to the host in the address field: the stored
     * one when the host owns it, an empty field when the key belongs to another
     * server. The field is disabled until the address names a host at all.
     */
    private void syncKeyFieldToHost() {
        syncKeyFieldToHost(PostProcessingSettings.readBoundKey(this));
    }

    private void syncKeyFieldToHost(SecretStore.ReadResult read) {
        String host = PostProcessingSettings.hostOf(endpointInput.getText().toString());
        boolean hasHost = !host.isEmpty();
        showKeyError(PostProcessingSettings.KEY_SAVED);
        if (PostProcessingSettings.hasUnsettledKeyRemoval(this)) {
            showKeyError(PostProcessingSettings.KEY_UNSETTLED);
        }
        keyReadUnavailable = read.isTemporaryError();
        keyEditedByUser = false;
        if (keyReadUnavailable) {
            showKeyError(PostProcessingSettings.KEY_STORE_FAILED);
            if (!keyInput.getText().toString().isEmpty()) {
                adjustingKey = true;
                keyInput.setText("");
                adjustingKey = false;
            }
            keyHint.setText(R.string.processing_key_hint);
            return;
        }
        String endpoint = endpointInput.getText().toString();
        String ownedKey = hasHost ? PostProcessingSettings.keyFor(endpoint, read.pair) : "";
        if (ownedKey.isEmpty() && hasHost && host.equals(loadedKeyHost)
                && read.pair != null && read.pair.length >= 2
                && (read.pair[0] == null || read.pair[0].isEmpty())
                && read.pair[1] != null && !read.pair[1].isEmpty()
                && PostProcessingSettings.getStoredKeyHost(this).isEmpty()) {
            ownedKey = read.pair[1];
        }
        if (!keyInput.getText().toString().equals(ownedKey)) {
            adjustingKey = true;
            keyInput.setText(ownedKey);
            adjustingKey = false;
        }
        keyHint.setText(PostProcessingSettings.isKeyBoundToOtherHost(this, read.pair)
                ? R.string.processing_key_other_host : R.string.processing_key_hint);
    }

    /** Saves the form; false means the address or key could not be stored. */
    private boolean saveFields() {
        cancelPendingKeySave();
        boolean endpointSaved = saveEndpointAndModel();
        PostProcessingSettings.setProvider(this, selectedProvider);
        if (!endpointSaved) {
            return false;
        }
        String endpoint = endpointInput.getText().toString();
        if (PostProcessingSettings.hostOf(endpoint).isEmpty()) {
            return endpointSaved
                    && lastKeyState == PostProcessingSettings.KEY_SAVED;
        }
        SecretStore.ReadResult currentRead = PostProcessingSettings.readBoundKey(this);
        if (currentRead.isTemporaryError() && !keyEditedByUser) {
            keyReadUnavailable = true;
            showKeyError(PostProcessingSettings.KEY_STORE_FAILED);
            return false;
        }
        if (keyReadUnavailable && !keyEditedByUser) {
            keyReadUnavailable = false;
            syncKeyFieldToHost(currentRead);
        }
        String key = keyInput.getText().toString();
        boolean retryRemoval = PostProcessingSettings.hasUnsettledKeyRemoval(this);
        String storedForHost = currentRead.isTemporaryError()
                ? null : PostProcessingSettings.keyFor(endpoint, currentRead.pair);
        if (retryRemoval || storedForHost == null || !key.equals(storedForHost)) {
            int state = PostProcessingSettings.setApiKeyForEndpoint(this, endpoint, key);
            if (state == PostProcessingSettings.KEY_SAVED) {
                keyReadUnavailable = false;
                keyEditedByUser = false;
            }
            showKeyError(state);
        } else {
            showKeyError(PostProcessingSettings.KEY_SAVED);
        }
        return endpointSaved && lastKeyState == PostProcessingSettings.KEY_SAVED;
    }

    /** Explains why the key field could not be stored; clears the error. */
    private void showKeyError(int keyState) {
        lastKeyState = keyState;
        View layout = findViewById(R.id.layout_key);
        if (!(layout instanceof TextInputLayout)) return;
        TextInputLayout keyLayout = (TextInputLayout) layout;
        switch (keyState) {
            case PostProcessingSettings.KEY_INVALID:
                keyLayout.setError(getString(R.string.pp_key_invalid));
                break;
            case PostProcessingSettings.KEY_STORE_FAILED:
                keyLayout.setError(getString(R.string.pp_key_store_failed));
                break;
            case PostProcessingSettings.KEY_NO_HOST:
                keyLayout.setError(getString(R.string.processing_key_no_host));
                break;
            case PostProcessingSettings.KEY_UNSETTLED:
                keyLayout.setError(getString(R.string.pp_key_unsettled));
                break;
            default:
                keyLayout.setError(null);
                break;
        }
    }

    private void refreshStatus() {
        boolean hasHost = !PostProcessingSettings.hostOf(endpointInput.getText().toString()).isEmpty();
        boolean hasModel = !selectedModel.trim().isEmpty();
        findViewById(R.id.layout_key).setEnabled(hasHost);
        View advBtn = findViewById(R.id.btn_advanced);
        advBtn.setEnabled(hasHost && hasModel);
        advBtn.setAlpha(hasHost && hasModel ? 1f : 0.5f);
        if (!hasHost || !hasModel) showAdvanced(false);
        testButton.setEnabled(hasHost && testTask == null);
        String endpoint = endpointInput.getText().toString();
        cleartextWarning.setVisibility(
                endpoint.toLowerCase(java.util.Locale.ROOT).startsWith("http://")
                        ? View.VISIBLE : View.GONE);
        keyHint.setText(PostProcessingSettings.isKeyBoundToOtherHost(this)
                ? R.string.processing_key_other_host : R.string.processing_key_hint);
        refreshAdvancedSummary();
    }

    private void runTest() {
        if (!saveFields()) {
            View endpointLayout = findViewById(R.id.layout_endpoint);
            boolean endpointError = endpointLayout instanceof TextInputLayout
                    && ((TextInputLayout) endpointLayout).getError() != null;
            String message = getString(endpointError
                    ? R.string.pp_endpoint_not_saved
                    : R.string.processing_test_key_not_saved);
            showTestResult(false, message);
            refreshStatus();
            return;
        }
        String endpoint = PostProcessingSettings.getEndpoint(this);
        if (PostProcessingSettings.hostOf(endpoint).isEmpty()) {
            showTestResult(false, getString(R.string.processing_test_no_endpoint));
            return;
        }
        if (testTask != null) testTask.cancel();
        final int generation = ++testGeneration;
        final String testedEndpoint = endpoint;
        final long startedMs = SystemClock.elapsedRealtime();
        testButton.setEnabled(false);
        testResult.setVisibility(View.VISIBLE);
        testResult.setBackgroundResource(R.drawable.bg_privacy_banner);
        testResult.setText(R.string.processing_test_running);
        testResult.setTextColor(ContextCompat.getColor(this, R.color.md_on_surface_variant));

        testTask = PostProcessor.listModelsForUserTest(this, (models, error) -> {
            if (generation != testGeneration
                    || !testedEndpoint.equals(PostProcessingSettings.getEndpoint(this))) {
                return;
            }
            testTask = null;
            long elapsedMs = Math.max(1L, SystemClock.elapsedRealtime() - startedMs);
            if (error != null) {
                showTestResult(false, getString(R.string.processing_test_failed, describeError(error)));
            } else {
                int count = models == null ? 0 : models.size();
                showTestResult(true, getString(R.string.processing_test_ok_latency, elapsedMs, count));
                populateModels(models);
            }
            refreshStatus();
        });
    }

    /** Drops the previous answer and cancels the check that produced it. */
    private void invalidateTest(boolean clearModels) {
        testGeneration++;
        if (testTask != null) {
            testTask.cancel();
            testTask = null;
        }

        testResult.setVisibility(View.GONE);
        if (clearModels) fetchedModels.clear();
        refreshStatus();
    }

    private void populateModels(List<String> models) {
        fetchedModels.clear();
        if (models == null || models.isEmpty()) return;
        fetchedModels.addAll(models);
        Collections.sort(fetchedModels);
        if (selectedModel.trim().isEmpty()) {
            String saved = PostProcessingSettings.getModel(this);
            if (!saved.isEmpty()) {
                selectedModel = saved;
                renderModel();
            }
        }
    }

    private void showTestResult(boolean ok, String message) {
        testResult.setVisibility(View.VISIBLE);
        testResult.setText(message);
        testResult.setBackgroundResource(ok ? R.drawable.bg_privacy_banner : R.drawable.bg_error_banner);
        testResult.setTextColor(ContextCompat.getColor(this,
                ok ? R.color.status_ok : R.color.md_on_error_container));
    }

    private String describeError(String error) {
        if (error == null) return getString(R.string.processing_error_network);
        if (error.equals("timeout")) {
            return getString(R.string.processing_error_timeout,
                    PostProcessingSettings.getTimeoutMs(this) / 1000);
        }
        if (error.equals("disabled")) {
            return getString(R.string.processing_request_disabled);
        }
        if (error.equals("not configured")) {
            return getString(R.string.processing_test_no_endpoint);
        }
        int status = PostProcessingLogic.httpStatusCode(error);
        if (error.equals("unauthorized") || status == 401 || status == 403) {
            return getString(R.string.processing_error_key);
        }
        if (error.equals("not found") || status == 404) {
            return getString(R.string.processing_error_address);
        }
        if (status == 429) {
            return getString(R.string.processing_error_rate_limit);
        }
        if (status >= 500 && status <= 599) {
            return getString(R.string.processing_error_server, String.valueOf(status));
        }
        return getString(R.string.processing_error_network);
    }
}
