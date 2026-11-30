package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Request parameters kept per server host and model name.
 *
 * <p>A parameter belongs to a request, not to a model, and servers disagree
 * about which fields they accept. The values are therefore stored under the
 * address host and the model, so switching models restores that model's own
 * settings and an unknown model starts from the defaults.
 *
 * <p>Reasoning is off by default. Cleaning a dictation is a rewrite, not a
 * problem to solve: deliberating tokens are slow, are billed as output and
 * delay the text the user is waiting for.
 *
 * <p>Only names and numbers are stored here. No dictation text, key or audio
 * ever reaches this class.
 */
final class ModelParams {

    static final String REASONING_NONE = "none";
    static final String REASONING_LOW = "low";
    static final String REASONING_HIGH = "high";

    private static final String PREFS = "processing_model_params";
    private static final String FIELD_REASONING = "reasoning";
    private static final String FIELD_TEMPERATURE = "temperature";
    private static final String FIELD_MAX_TOKENS = "max_tokens";
    private static final String FIELD_EXTRA = "extra";

    /** One of the reasoning constants; never null. */
    String reasoning = REASONING_NONE;
    /** Decimal text; empty means the server default. */
    String temperature = "";
    /** Whole number text; empty means the server default. */
    String maxTokens = "";
    /** Lines of {@code name=value}, sent with the request as they are. */
    String extra = "";

    static boolean isReasoningValue(String value) {
        return REASONING_NONE.equals(value)
                || REASONING_LOW.equals(value)
                || REASONING_HIGH.equals(value);
    }

    static ModelParams load(Context context, String endpoint, String model) {
        ModelParams params = new ModelParams();
        String key = key(endpoint, model);
        if (key == null) return params;
        String raw = prefs(context).getString(key, null);
        if (raw == null) return params;
        try {
            JSONObject stored = new JSONObject(raw);
            String reasoning = stored.optString(FIELD_REASONING, REASONING_NONE);
            params.reasoning = isReasoningValue(reasoning) ? reasoning : REASONING_NONE;
            params.temperature = stored.optString(FIELD_TEMPERATURE, "");
            params.maxTokens = stored.optString(FIELD_MAX_TOKENS, "");
            params.extra = stored.optString(FIELD_EXTRA, "");
        } catch (JSONException ignored) {
            // A damaged entry falls back to the defaults instead of failing.
        }
        return params;
    }

    void save(Context context, String endpoint, String model) {
        String key = key(endpoint, model);
        if (key == null) return;
        try {
            JSONObject stored = new JSONObject();
            stored.put(FIELD_REASONING, isReasoningValue(reasoning) ? reasoning : REASONING_NONE);
            stored.put(FIELD_TEMPERATURE, temperature == null ? "" : temperature);
            stored.put(FIELD_MAX_TOKENS, maxTokens == null ? "" : maxTokens);
            stored.put(FIELD_EXTRA, extra == null ? "" : extra);
            prefs(context).edit().putString(key, stored.toString()).apply();
        } catch (JSONException ignored) {
            // Strings only; storing them cannot fail in practice.
        }
    }

    /** True when any field beyond the reasoning level is set. */
    boolean hasOptionalValues() {
        return !temperature.isEmpty() || !maxTokens.isEmpty() || !extra.trim().isEmpty();
    }

    /** A copy, so a running request keeps the settings it started with. */
    ModelParams copy() {
        ModelParams copy = new ModelParams();
        copy.reasoning = reasoning;
        copy.temperature = temperature;
        copy.maxTokens = maxTokens;
        copy.extra = extra;
        return copy;
    }

    private static String key(String endpoint, String model) {
        String host = PostProcessingSettings.hostOf(endpoint);
        String name = model == null ? "" : model.trim();
        if (host.isEmpty() || name.isEmpty()) return null;
        return host + "\n" + name;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
