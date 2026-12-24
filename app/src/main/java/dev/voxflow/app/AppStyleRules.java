package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Per-application dictation mode/style rules keyed by Android {@code packageName}
 * (inspired by Hex's per-app Output routing).
 *
 * <p>Each rule maps an app package to either {@link #MODE_LOCAL} (stay strictly on-device
 * as-is) or {@link #MODE_STYLE} with a specific {@link VariantStore} index.
 * Global settings are never mutated when a per-app rule applies, and server consent
 * gates remain mandatory before any network transmission.
 */
final class AppStyleRules {
    static final String MODE_LOCAL = "local";
    static final String MODE_STYLE = "style";

    private static final String PREFS = "app_style_rules";
    private static final String KEY_RULES_JSON = "rules_json";

    static final class Rule {
        final String packageName;
        final String appLabel;
        final String mode;
        final int variantIndex;

        Rule(String packageName, String appLabel, String mode, int variantIndex) {
            this.packageName = packageName == null ? "" : packageName.trim();
            this.appLabel = appLabel == null || appLabel.trim().isEmpty()
                    ? this.packageName : appLabel.trim();
            this.mode = MODE_STYLE.equals(mode) ? MODE_STYLE : MODE_LOCAL;
            this.variantIndex = Math.max(0, Math.min(VariantStore.COUNT - 1, variantIndex));
        }

        boolean isLocal() {
            return MODE_LOCAL.equals(mode);
        }
    }

    private AppStyleRules() {}

    static synchronized List<Rule> list(Context context) {
        if (context == null) return Collections.emptyList();
        return decodeJson(prefs(context).getString(KEY_RULES_JSON, ""));
    }

    static synchronized int count(Context context) {
        return list(context).size();
    }

    static synchronized Rule findForPackage(Context context, String packageName) {
        return resolveForPackage(packageName, list(context));
    }

    static synchronized void put(Context context, Rule rule) {
        if (context == null || rule == null || rule.packageName.isEmpty()) return;
        List<Rule> cur = new ArrayList<>(list(context));
        boolean replaced = false;
        for (int i = 0; i < cur.size(); i++) {
            if (cur.get(i).packageName.equals(rule.packageName)) {
                cur.set(i, rule);
                replaced = true;
                break;
            }
        }
        if (!replaced) cur.add(rule);
        cur.sort((a, b) -> a.appLabel.compareToIgnoreCase(b.appLabel));
        saveAll(context, cur);
    }

    static synchronized void remove(Context context, String packageName) {
        if (context == null || packageName == null) return;
        List<Rule> cur = new ArrayList<>(list(context));
        cur.removeIf(r -> r.packageName.equals(packageName));
        saveAll(context, cur);
    }

    private static void saveAll(Context context, List<Rule> rules) {
        prefs(context).edit().putString(KEY_RULES_JSON, encodeJson(rules)).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // --- Pure-Java Helpers (JVM-testable) ---

    static Rule resolveForPackage(String packageName, List<Rule> rules) {
        if (packageName == null || packageName.trim().isEmpty() || rules == null) return null;
        String pkg = packageName.trim();
        for (Rule r : rules) {
            if (r != null && pkg.equals(r.packageName)) {
                return r;
            }
        }
        return null;
    }

    static String encodeJson(List<Rule> rules) {
        JSONArray arr = new JSONArray();
        if (rules != null) {
            for (Rule r : rules) {
                if (r == null || r.packageName.isEmpty()) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("pkg", r.packageName);
                    o.put("label", r.appLabel);
                    o.put("mode", r.mode);
                    o.put("variant", r.variantIndex);
                    arr.put(o);
                } catch (Exception ignored) {}
            }
        }
        return arr.toString();
    }

    static List<Rule> decodeJson(String json) {
        List<Rule> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String pkg = o.optString("pkg", "").trim();
                if (pkg.isEmpty()) continue;
                out.add(new Rule(
                        pkg,
                        o.optString("label", pkg),
                        o.optString("mode", MODE_LOCAL),
                        o.optInt("variant", 0)));
            }
        } catch (Exception ignored) {}
        return out;
    }
}
