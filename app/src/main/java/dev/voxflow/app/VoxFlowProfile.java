package dev.voxflow.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Portable JSON profile for VoxFlow styles, common rules and term dictionary.
 *
 * <p>API keys, tokens and server addresses are deliberately excluded so profile files
 * can be safely backed up or shared across devices.
 */
final class VoxFlowProfile {

    static final int SCHEMA_VERSION = 1;

    static final class StyleEntry {
        final String name;
        final String iconKey;
        final String task;

        StyleEntry(String name, String iconKey, String task) {
            this.name = name == null ? "" : name.trim();
            this.iconKey = iconKey == null ? "" : iconKey.trim();
            this.task = task == null ? "" : task.trim();
        }
    }

    final List<StyleEntry> styles;
    final String commonRules;
    final List<String> glossary;

    VoxFlowProfile(List<StyleEntry> styles, String commonRules, List<String> glossary) {
        this.styles = styles;
        this.commonRules = commonRules;
        this.glossary = glossary;
    }

    String toJson(boolean includeStyles, boolean includeRules, boolean includeGlossary) throws JSONException {
        JSONObject root = new JSONObject();
        root.put("format", "voxflow-profile");
        root.put("version", SCHEMA_VERSION);
        if (includeStyles && styles != null) {
            JSONArray arr = new JSONArray();
            for (StyleEntry s : styles) {
                JSONObject item = new JSONObject();
                item.put("name", s.name);
                if (!s.iconKey.isEmpty()) item.put("icon", s.iconKey);
                item.put("task", s.task);
                arr.put(item);
            }
            root.put("styles", arr);
        }
        if (includeRules && commonRules != null && !commonRules.trim().isEmpty()) {
            root.put("commonRules", commonRules.trim());
        }
        if (includeGlossary && glossary != null) {
            JSONArray terms = new JSONArray();
            for (String t : glossary) {
                if (t != null && !t.trim().isEmpty()) terms.put(t.trim());
            }
            root.put("glossary", terms);
        }
        return root.toString(2);
    }

    /**
     * Parses a VoxFlow profile JSON string. Returns null if malformed or empty.
     */
    static VoxFlowProfile parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(raw.trim());
            List<StyleEntry> styles = null;
            if (root.has("styles") && root.get("styles") instanceof JSONArray) {
                JSONArray arr = root.getJSONArray("styles");
                styles = new ArrayList<>();
                int limit = Math.min(arr.length(), VariantStore.COUNT);
                for (int i = 0; i < limit; i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    String name = item.optString("name", "").trim();
                    String icon = item.optString("icon", "").trim();
                    String task = item.optString("task", "").trim();
                    if (!name.isEmpty() && !task.isEmpty()) {
                        styles.add(new StyleEntry(name, icon, task));
                    }
                }
                if (styles.isEmpty()) styles = null;
            }

            String rules = null;
            if (root.has("commonRules") && root.get("commonRules") instanceof String) {
                String r = root.getString("commonRules").trim();
                if (!r.isEmpty()) rules = r;
            }

            List<String> glossary = null;
            if (root.has("glossary")) {
                Object g = root.get("glossary");
                if (g instanceof JSONArray) {
                    glossary = GlossaryPacks.parseTerms(g.toString());
                } else if (g instanceof String) {
                    glossary = GlossaryPacks.parseTerms((String) g);
                }
            }

            if (styles == null && rules == null && (glossary == null || glossary.isEmpty())) {
                return null;
            }
            return new VoxFlowProfile(styles, rules, glossary);
        } catch (Exception e) {
            return null;
        }
    }
}
