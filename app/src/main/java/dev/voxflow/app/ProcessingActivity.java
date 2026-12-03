package dev.voxflow.app;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.List;

/**
 * Server and variants for the optional text processing.
 *
 * <p>Everything here is optional: with the switch off the app inserts the raw
 * transcript and never opens a connection. The screen never tests the server on
 * its own; "Check connection" is the only request, and it sends no dictation.
 */
public class ProcessingActivity extends AppCompatActivity {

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

    private MaterialSwitch processingSwitch;
    private AutoCompleteTextView providerInput;
    private TextInputEditText endpointInput;
    private TextInputEditText keyInput;
    private AutoCompleteTextView modelInput;
    private AutoCompleteTextView reasoningInput;
    private AutoCompleteTextView temperatureInput;
    private TextInputEditText maxTokensInput;
    private View connectionGroup;
    private View testButton;
    private TextView testResult;
    private TextView statusTitle;
    private TextView statusDesc;
    private ImageView statusIcon;
    private TextView variantsValue;
    private TextView cleartextWarning;
    private TextView keyHint;
    private String[] providerNames;
    private String[] reasoningLabels;
    private String[] temperatureLabels;
    /** Request fields the dropdowns map to; indexes follow the label arrays. */
    private static final String[] REASONING_VALUES = {
            ModelParams.REASONING_NONE, ModelParams.REASONING_LOW, ModelParams.REASONING_HIGH
    };
    private static final String[] TEMPERATURE_VALUES = {"", "0", "0.3", "0.7", "1"};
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
    /** Result of the last check; null means it has not run in this session. */
    private Boolean lastTestOk;
    private String lastTestMessage;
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
        setContentView(R.layout.activity_processing);

        processingSwitch = findViewById(R.id.switch_processing);
        providerInput = findViewById(R.id.input_provider);
        endpointInput = findViewById(R.id.input_endpoint);
        keyInput = findViewById(R.id.input_key);
        modelInput = findViewById(R.id.input_model);
        reasoningInput = findViewById(R.id.input_reasoning);
        temperatureInput = findViewById(R.id.input_temperature);
        maxTokensInput = findViewById(R.id.input_max_tokens);
        connectionGroup = findViewById(R.id.group_connection);
        testButton = findViewById(R.id.btn_test);
        testResult = findViewById(R.id.text_test_result);
        statusTitle = findViewById(R.id.text_status_title);
        statusDesc = findViewById(R.id.text_status_desc);
        statusIcon = findViewById(R.id.img_status);
        variantsValue = settingRow(R.id.row_variants, R.string.processing_variants);
        settingRow(R.id.row_common_rules, R.string.common_rules).setText(R.string.common_desc);
        settingRow(R.id.btn_glossary, R.string.glossary_title).setText(R.string.dictionary_desc);
        findViewById(R.id.btn_glossary).setOnClickListener(v ->
                new GlossaryDialog().show(getSupportFragmentManager(), "glossary"));
        findViewById(R.id.row_common_rules).setOnClickListener(v ->
                GlossaryDialog.commonRules().show(getSupportFragmentManager(), "common_rules"));
        cleartextWarning = findViewById(R.id.text_cleartext_warning);
        keyHint = findViewById(R.id.text_key_hint);
        providerNames = getResources().getStringArray(R.array.processing_providers);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.row_variants).setOnClickListener(v ->
                startActivity(new android.content.Intent(this, VariantsActivity.class)));

        providerInput.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, providerNames));
        providerInput.setOnItemClickListener((parent, view, position, id) -> {
            PostProcessingSettings.setProvider(this, providerNames[position]);
            String endpoint = PROVIDER_ENDPOINTS[position];
            if (!endpoint.isEmpty()) {
                endpointInput.setText(endpoint);
            }
            if (modelInput.getText().toString().trim().isEmpty()
                    && !PROVIDER_MODELS[position].isEmpty()) {
                modelInput.setText(PROVIDER_MODELS[position]);
            }
            refreshStatus();
        });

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

        processingSwitch.setChecked(PostProcessingSettings.isEnabled(this));
        processingSwitch.setOnCheckedChangeListener((b, checked) -> {
            PostProcessingSettings.setEnabled(this, checked);
            // Consent withdrawn: a check already in flight must not report a
            // result for a switch the user has just turned off.
            if (!checked) invalidateTest(true);
            refreshStatus();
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
                saveEndpointAndModel();
                syncKeyFieldToHost();
                loadParams();
                invalidateTest(true);
                refreshStatus();
            }
        });
        modelInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (loading) return;
                saveEndpointAndModel();
                loadParams();
                invalidateTest(false);
                refreshStatus();
            }
        });
        keyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (adjustingKey || loading) return;
                // The key belongs to the address in the field, not to the one
                // saved last: the two may differ while the user edits. If the
                // address could not be stored, its key must not be bound to
                // the old server either.
                if (!saveEndpointAndModel()) return;
                String endpoint = endpointInput.getText().toString();
                if (PostProcessingSettings.hostOf(endpoint).isEmpty()) return;
                // Store the key right away: leaving the screen is not the only
                // way out, and a provider change must not lose a typed key.
                int keyState = PostProcessingSettings.setApiKeyForEndpoint(
                        ProcessingActivity.this, endpoint, s.toString());
                showKeyError(keyState);
                invalidateTest(false);
                refreshStatus();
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

    private TextView settingRow(int id, int title) {
        android.view.View row = findViewById(id);
        ((TextView) row.findViewById(R.id.setting_title)).setText(title);
        return row.findViewById(R.id.setting_value);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshVariants();
        refreshStatus();
    }

    @Override
    protected void onPause() {
        saveFields();
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (testTask != null) {
            testTask.cancel();
            testTask = null;
        }
        super.onStop();
    }

    private void loadFields() {
        loading = true;
        String provider = PostProcessingSettings.getProvider(this);
        providerInput.setText(provider, false);
        endpointInput.setText(PostProcessingSettings.getEndpoint(this));
        String key = PostProcessingSettings.getApiKey(this);
        keyInput.setText(key == null ? "" : key);
        modelInput.setText(PostProcessingSettings.getModel(this), false);
        loadedKeyHost = PostProcessingSettings.hostOf(
                PostProcessingSettings.getEndpoint(this));
        loading = false;
        loadParams();
    }

    /** Shows the parameters stored for the endpoint and model in the fields. */
    private void loadParams() {
        loadingParams = true;
        ModelParams params = ModelParams.load(this,
                endpointInput.getText().toString(), modelInput.getText().toString());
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
    }

    /** Stores the fields for the endpoint and model they belong to. */
    private void saveParams() {
        if (loading || loadingParams) return;
        String endpoint = endpointInput.getText().toString();
        String model = modelInput.getText().toString();
        if (PostProcessingSettings.hostOf(endpoint).isEmpty() || model.trim().isEmpty()) {
            return;
        }
        ModelParams params = ModelParams.load(this, endpoint, model);
        params.reasoning = REASONING_VALUES[reasoningIndex];
        params.temperature = TEMPERATURE_VALUES[temperatureIndex];
        params.maxTokens = maxTokensInput.getText().toString().trim();
        params.save(this, endpoint, model);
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
        final String model = modelInput.getText().toString();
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
                    invalidateTest(false);
                }));
        dialog.show();
    }

    private boolean saveEndpointAndModel() {
        boolean endpointSaved = PostProcessingSettings.setEndpoint(
                this, endpointInput.getText().toString());
        PostProcessingSettings.setModel(this, modelInput.getText().toString());
        View layout = findViewById(R.id.layout_endpoint);
        if (layout instanceof TextInputLayout) {
            ((TextInputLayout) layout).setError(endpointSaved
                    ? null : getString(R.string.pp_endpoint_not_saved));
        }
        if (!endpointSaved && PostProcessingSettings.hasUnsettledKeyRemoval(this)) {
            // The address is blocked by a key that could not be removed yet.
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
        String host = PostProcessingSettings.hostOf(endpointInput.getText().toString());
        boolean hasHost = !host.isEmpty();
        // The layout also owns the enabled state of the field; keep the two in
        // step so a typed key is never accepted while processing is off.
        boolean enabled = hasHost && PostProcessingSettings.isEnabled(this);
        keyInput.setEnabled(enabled);
        findViewById(R.id.layout_key).setEnabled(enabled);
        // An error from a failed save belongs to the previous address.
        showKeyError(PostProcessingSettings.KEY_SAVED);
        if (PostProcessingSettings.hasUnsettledKeyRemoval(this)) {
            // The old key may still be on disk. Do not show it and do not let
            // the screen look ready until a new key is written.
            showKeyError(PostProcessingSettings.KEY_UNSETTLED);
        }
        // An address change already settled a key inherited from 0.5.0 in
        // PostProcessingSettings.setEndpoint: the key is bound to the original
        // host or dropped before the new address is stored. Here the field
        // only decides what to show for the address in the field.
        // The field shows only a key stored for this host. An inherited key
        // from 0.5.0 has no host, so it is shown only while the address is the
        // one this screen was opened with; changing the address clears it
        // instead of carrying the key to another server.
        String ownedKey = hasHost
                ? PostProcessingSettings.getApiKeyFor(this,
                        endpointInput.getText().toString())
                : "";
        if (ownedKey.isEmpty() && hasHost && host.equals(loadedKeyHost)) {
            String inherited = PostProcessingSettings.getApiKey(this);
            if (!inherited.isEmpty()
                    && PostProcessingSettings.getKeyHost(this).isEmpty()) {
                ownedKey = inherited;
            }
        }
        if (!keyInput.getText().toString().equals(ownedKey)) {
            adjustingKey = true;
            keyInput.setText(ownedKey);
            adjustingKey = false;
        }
        keyHint.setText(PostProcessingSettings.isKeyBoundToOtherHost(this)
                ? R.string.processing_key_other_host : R.string.processing_key_hint);
    }

    /** Saves the form; false means the address or key could not be stored. */
    private boolean saveFields() {
        boolean endpointSaved = saveEndpointAndModel();
        PostProcessingSettings.setProvider(this, providerInput.getText().toString());
        if (!endpointSaved) {
            // The field shows why. Do not bind its key to an address that is
            // not stored, or the key would belong to another server.
            return false;
        }
        String endpoint = endpointInput.getText().toString();
        if (PostProcessingSettings.hostOf(endpoint).isEmpty()) {
            // Without a host the key field is disabled and holds no value.
            return endpointSaved
                    && lastKeyState == PostProcessingSettings.KEY_SAVED;
        }
        String key = keyInput.getText().toString();
        // A failed removal makes an empty field indistinguishable from a
        // confirmed one. Write the field once more so the removal is retried
        // instead of being taken for done.
        boolean retryRemoval = PostProcessingSettings.hasUnsettledKeyRemoval(this);
        // The field shows exactly the key usable for this host. Writing it back
        // only when it differs keeps a key for another server intact.
        if (retryRemoval
                || !key.equals(PostProcessingSettings.getApiKeyFor(this, endpoint))) {
            showKeyError(PostProcessingSettings.setApiKeyForEndpoint(this, endpoint, key));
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

    private void refreshVariants() {
        int index = VariantStore.getSelected(this);
        variantsValue.setText(getString(R.string.processing_variants_value,
                VariantStore.shortLabel(this, index),
                VariantStore.getName(this, index)));
    }

    private void refreshStatus() {
        boolean enabled = PostProcessingSettings.isEnabled(this);
        boolean configured = PostProcessingSettings.isConfigured(this);

        connectionGroup.setAlpha(enabled ? 1f : 0.5f);
        for (int id : new int[]{R.id.layout_provider, R.id.layout_endpoint,
                R.id.layout_model, R.id.layout_reasoning, R.id.layout_temperature,
                R.id.layout_max_tokens}) {
            findViewById(id).setEnabled(enabled);
        }
        findViewById(R.id.btn_params).setEnabled(enabled);
        // A key without a host cannot be bound to a server. TextInputLayout
        // disables its child field recursively, so this also locks the input
        // instead of letting the user type a value that would be dropped.
        boolean hasHost = !PostProcessingSettings.hostOf(
                endpointInput.getText().toString()).isEmpty();
        findViewById(R.id.layout_key).setEnabled(enabled && hasHost);
        // Stay disabled while a check runs, so a second tap cannot race it.
        testButton.setEnabled(enabled && testTask == null);

        String title;
        String desc;
        boolean ok;
        if (!enabled) {
            title = getString(R.string.processing_status_off);
            desc = getString(R.string.processing_status_off_desc);
            ok = false;
        } else if (!configured) {
            title = getString(R.string.processing_status_bare);
            desc = getString(R.string.processing_status_bare_desc);
            ok = false;
        } else if (Boolean.FALSE.equals(lastTestOk)) {
            title = getString(R.string.processing_status_error);
            desc = lastTestMessage == null
                    ? getString(R.string.processing_status_error_desc) : lastTestMessage;
            ok = false;
        } else {
            title = getString(R.string.processing_status_ready);
            desc = getString(R.string.processing_status_ready_desc);
            ok = true;
        }
        String endpoint = PostProcessingSettings.getEndpoint(this);
        cleartextWarning.setVisibility(
                endpoint.toLowerCase(java.util.Locale.ROOT).startsWith("http://")
                        ? View.VISIBLE : View.GONE);
        keyHint.setText(PostProcessingSettings.isKeyBoundToOtherHost(this)
                ? R.string.processing_key_other_host : R.string.processing_key_hint);

        statusTitle.setText(title);
        statusDesc.setText(desc);
        statusIcon.setImageResource(ok ? R.drawable.ic_check_circle : R.drawable.ic_error);
        statusIcon.setImageTintList(android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this,
                        ok ? R.color.status_ok
                                : enabled ? R.color.status_warn : R.color.md_on_surface_variant)));
    }

    private void runTest() {
        if (!saveFields()) {
            // A field shows the reason. Do not start a check that would use
            // the previously stored value while the form shows another one
            // that was rejected.
            View endpointLayout = findViewById(R.id.layout_endpoint);
            boolean endpointError = endpointLayout instanceof TextInputLayout
                    && ((TextInputLayout) endpointLayout).getError() != null;
            lastTestOk = false;
            lastTestMessage = getString(endpointError
                    ? R.string.pp_endpoint_not_saved
                    : R.string.processing_test_key_not_saved);
            showTestResult(false, lastTestMessage);
            refreshStatus();
            return;
        }
        String endpoint = PostProcessingSettings.getEndpoint(this);
        // A half-typed address ("https:/") has no host, so a check would ask
        // for a server that is not named yet. Treat it as empty.
        if (PostProcessingSettings.hostOf(endpoint).isEmpty()) {
            showTestResult(false, getString(R.string.processing_test_no_endpoint));
            return;
        }
        if (testTask != null) testTask.cancel();
        final int generation = ++testGeneration;
        final String testedEndpoint = endpoint;
        testButton.setEnabled(false);
        testResult.setVisibility(View.VISIBLE);
        testResult.setText(R.string.processing_test_running);
        testResult.setTextColor(ContextCompat.getColor(this, R.color.md_on_surface_variant));

        testTask = PostProcessor.listModels(this, (models, error) -> {
            // The address, model or key changed while the request was running:
            // this answer describes another server and must not be applied.
            if (generation != testGeneration
                    || !testedEndpoint.equals(PostProcessingSettings.getEndpoint(this))) {
                return;
            }
            testTask = null;
            if (error != null) {
                lastTestOk = false;
                lastTestMessage = describeError(error);
                showTestResult(false, getString(R.string.processing_test_failed, lastTestMessage));
            } else {
                lastTestOk = true;
                lastTestMessage = null;
                showTestResult(true, getString(R.string.processing_test_ok,
                        models == null ? 0 : models.size()));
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
        lastTestOk = null;
        lastTestMessage = null;
        testResult.setVisibility(View.GONE);
        if (clearModels) modelInput.setAdapter(null);
    }

    private void populateModels(List<String> models) {
        if (models == null || models.isEmpty()) return;
        List<String> sorted = new ArrayList<>(models);
        java.util.Collections.sort(sorted);
        modelInput.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, sorted));
        if (modelInput.getText().toString().trim().isEmpty()) {
            String saved = PostProcessingSettings.getModel(this);
            if (!saved.isEmpty()) modelInput.setText(saved, false);
        }
    }

    private void showTestResult(boolean ok, String message) {
        testResult.setVisibility(View.VISIBLE);
        testResult.setText(message);
        testResult.setTextColor(ContextCompat.getColor(this,
                ok ? R.color.status_ok : R.color.md_error));
    }

    private String describeError(String error) {
        if (error == null) return getString(R.string.processing_error_network);
        // The client prefixes HTTP failures with the status, so match the
        // status rather than the whole string.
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
        if (error.equals("unauthorized") || error.startsWith("HTTP 401")
                || error.startsWith("HTTP 403")) {
            return getString(R.string.processing_error_key);
        }
        if (error.equals("not found") || error.startsWith("HTTP 404")) {
            return getString(R.string.processing_error_address);
        }
        return getString(R.string.processing_error_network);
    }
}
