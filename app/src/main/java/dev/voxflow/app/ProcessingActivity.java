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
    /** True while the form is filled from storage, so watchers stay quiet. */
    private boolean loading;
    /** The key and host as they were loaded; a key never follows a new host. */
    private String loadedKey = "";
    /** The host that was current when the key field was last filled by hand. */
    private String keyEntryHost = "";
    /** Set when the key field was emptied because the host changed. */
    private boolean keyClearedForHostChange;
    private boolean adjustingKey;

    private PostProcessor.Task testTask;
    /** Result of the last check; null means it has not run in this session. */
    private Boolean lastTestOk;
    private String lastTestMessage;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_processing);

        processingSwitch = findViewById(R.id.switch_processing);
        providerInput = findViewById(R.id.input_provider);
        endpointInput = findViewById(R.id.input_endpoint);
        keyInput = findViewById(R.id.input_key);
        modelInput = findViewById(R.id.input_model);
        connectionGroup = findViewById(R.id.group_connection);
        testButton = findViewById(R.id.btn_test);
        testResult = findViewById(R.id.text_test_result);
        statusTitle = findViewById(R.id.text_status_title);
        statusDesc = findViewById(R.id.text_status_desc);
        statusIcon = findViewById(R.id.img_status);
        variantsValue = findViewById(R.id.text_variants_value);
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

        processingSwitch.setChecked(PostProcessingSettings.isEnabled(this));
        processingSwitch.setOnCheckedChangeListener((b, checked) -> {
            PostProcessingSettings.setEnabled(this, checked);
            refreshStatus();
        });

        testButton.setOnClickListener(v -> runTest());

        // Fill the form before the watchers exist: writing the endpoint used
        // to fire the watcher and save an empty model over the stored one.
        loadFields();
        endpointInput.addTextChangedListener(saveWatcher());
        modelInput.addTextChangedListener(saveWatcher());
        keyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (adjustingKey || loading) return;
                keyClearedForHostChange = false;
                String host = PostProcessingSettings.hostOf(
                        endpointInput.getText().toString());
                keyEntryHost = host;
                // Store the key right away: leaving the screen is not the only
                // way out, and a provider change must not lose a typed key.
                if (host.isEmpty()) return;
                String value = s.toString();
                PostProcessingSettings.setApiKey(ProcessingActivity.this, value);
                loadedKey = value.trim();
            }
        });
        refreshStatus();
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
        if (key != null && !key.isEmpty()) {
            keyInput.setText(key);
        }
        loadedKey = key == null ? "" : key;
        keyEntryHost = PostProcessingSettings.hostOf(
                endpointInput.getText().toString());
        keyClearedForHostChange = false;
        modelInput.setText(PostProcessingSettings.getModel(this), false);
        loading = false;
    }

    private TextWatcher saveWatcher() {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (loading) return;
                PostProcessingSettings.setEndpoint(ProcessingActivity.this,
                        endpointInput.getText().toString());
                PostProcessingSettings.setModel(ProcessingActivity.this,
                        modelInput.getText().toString());
                refreshStatus();
            }
        };
    }

    private void saveFields() {
        PostProcessingSettings.setEndpoint(this, endpointInput.getText().toString());
        PostProcessingSettings.setModel(this, modelInput.getText().toString());
        PostProcessingSettings.setProvider(this, providerInput.getText().toString());
        String key = keyInput.getText().toString();
        // A key that was loaded here is never written back under another host.
        // The field clears on a host change; leaving it empty must not erase a
        // key that still belongs to the previous server.
        boolean keepOldKey = keyClearedForHostChange && key.isEmpty();
        if (!keepOldKey && !key.equals(loadedKey)) {
            PostProcessingSettings.setApiKey(this, key);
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
        for (int id : new int[]{R.id.layout_provider, R.id.layout_endpoint, R.id.layout_key,
                R.id.layout_model, R.id.btn_test}) {
            findViewById(id).setEnabled(enabled);
        }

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
        String host = PostProcessingSettings.hostOf(endpoint);
        if (!host.equals(keyEntryHost)
                && !keyInput.getText().toString().isEmpty()) {
            // The stored key belongs to another server: take it out of the
            // field so it cannot be sent to the new address by accident.
            adjustingKey = true;
            keyInput.setText("");
            adjustingKey = false;
            keyClearedForHostChange = true;
        }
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
        saveFields();
        String endpoint = PostProcessingSettings.getEndpoint(this);
        if (endpoint.isEmpty()) {
            showTestResult(false, getString(R.string.processing_test_no_endpoint));
            return;
        }
        testButton.setEnabled(false);
        testResult.setVisibility(View.VISIBLE);
        testResult.setText(R.string.processing_test_running);
        testResult.setTextColor(ContextCompat.getColor(this, R.color.md_on_surface_variant));

        testTask = PostProcessor.listModels(this, (models, error) -> {
            testTask = null;
            testButton.setEnabled(true);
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
        switch (error) {
            case "timeout":
                return getString(R.string.processing_error_timeout);
            case "unauthorized":
                return getString(R.string.processing_error_key);
            case "not found":
                return getString(R.string.processing_error_address);
            case "not configured":
                return getString(R.string.processing_test_no_endpoint);
            default:
                return getString(R.string.processing_error_network);
        }
    }
}
