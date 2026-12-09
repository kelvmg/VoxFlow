package dev.voxflow.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure helpers for Glossary 2.0: offline starter packs, bulk list parsing,
 * deduplicated merge and .txt / .json import/export.
 */
final class GlossaryPacks {

    static final class Pack {
        final String id;
        final int titleRes;
        final String[] terms;

        Pack(String id, int titleRes, String[] terms) {
            this.id = id;
            this.titleRes = titleRes;
            this.terms = terms;
        }
    }

    static final class MergePreview {
        final List<String> added;
        final int duplicates;
        final String merged;

        MergePreview(List<String> added, int duplicates, String merged) {
            this.added = added;
            this.duplicates = duplicates;
            this.merged = merged;
        }
    }

    static final Pack[] PACKS = {
            new Pack("it", R.string.glossary_pack_it, new String[]{
                    "GitHub", "GitLab", "Docker", "Kubernetes", "PostgreSQL", "ClickHouse",
                    "Redis", "Kafka", "TypeScript", "JavaScript", "Python", "Kotlin",
                    "Rust", "Gradle", "Android", "GraphQL", "REST API", "JSON",
                    "YAML", "CI/CD", "Terraform", "Nginx", "Linux", "OAuth", "JWT", "SSH"
            }),
            new Pack("ai", R.string.glossary_pack_ai, new String[]{
                    "ChatGPT", "OpenAI", "Claude", "Anthropic", "Gemini", "DeepSeek",
                    "Qwen", "OpenRouter", "Groq", "Ollama", "Whisper", "GigaAM",
                    "PyTorch", "Hugging Face", "LLM", "RAG", "LoRA", "GGUF", "ONNX", "MCP"
            }),
            new Pack("business", R.string.glossary_pack_business, new String[]{
                    "KPI", "OKR", "ROI", "EBITDA", "CRM", "ERP", "SLA", "NDA",
                    "B2B", "B2C", "SaaS", "MVP", "P&L", "LTV", "CAC", "NPS",
                    "Roadmap", "Backlog", "Sprint", "Standup", "Retro", "Jira"
            }),
            new Pack("medicine", R.string.glossary_pack_medicine, new String[]{
                    "МРТ", "КТ", "УЗИ", "ЭКГ", "ЭхоКГ", "ОАК", "СОЭ", "СРБ",
                    "ТТГ", "HbA1c", "АД", "ЧСС", "SpO2", "ИМТ", "ОРВИ", "ХБП",
                    "ГЭРБ", "ИБС", "АГ", "НПВС", "СИОЗС", "ДМС"
            }),
            new Pack("legal", R.string.glossary_pack_legal, new String[]{
                    "ГК РФ", "НК РФ", "ТК РФ", "КоАП РФ", "УК РФ", "АПК РФ", "ГПК РФ",
                    "ЕГРЮЛ", "ЕГРИП", "ЕГРН", "ФНС", "ФАС", "Роскомнадзор",
                    "ООО", "АО", "ПАО", "ИП", "ОГРН", "ИНН", "КПП", "ЭЦП", "ЭДО"
            })
    };

    private GlossaryPacks() {
    }

    /**
     * Parses a user-pasted list or imported .txt/.json file into clean single-line terms.
     * Supports newline, comma and semicolon separators, bullet prefixes and JSON arrays/objects.
     */
    static List<String> parseTerms(String raw) {
        if (raw == null) return new ArrayList<>();
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return new ArrayList<>();

        List<String> jsonTerms = tryParseJson(trimmed);
        if (jsonTerms != null) {
            return cleanList(jsonTerms);
        }

        List<String> out = new ArrayList<>();
        for (String line : trimmed.split("\\r?\\n")) {
            String piece = stripBullet(line);
            if (piece.isEmpty()) continue;
            if (piece.contains(",") || piece.contains(";")) {
                for (String token : piece.split("[,;]")) {
                    String clean = stripBullet(token);
                    if (!clean.isEmpty()) out.add(clean);
                }
            } else {
                out.add(piece);
            }
        }
        return cleanList(out);
    }

    private static List<String> tryParseJson(String trimmed) {
        if (!trimmed.startsWith("[") && !trimmed.startsWith("{")) return null;
        try {
            if (trimmed.startsWith("[")) {
                return extractStringArray(new JSONArray(trimmed));
            }
            JSONObject obj = new JSONObject(trimmed);
            if (obj.has("glossary")) {
                Object g = obj.get("glossary");
                if (g instanceof JSONArray) return extractStringArray((JSONArray) g);
                if (g instanceof String) return parseTerms((String) g);
            }
            if (obj.has("terms") && obj.get("terms") instanceof JSONArray) {
                return extractStringArray(obj.getJSONArray("terms"));
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private static List<String> extractStringArray(JSONArray arr) {
        List<String> list = new ArrayList<>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            String val = arr.optString(i, "").trim();
            if (!val.isEmpty()) list.add(val);
        }
        return list;
    }

    private static String stripBullet(String s) {
        String t = s == null ? "" : s.trim();
        while (t.startsWith("-") || t.startsWith("*") || t.startsWith("•") || t.startsWith("–")) {
            t = t.substring(1).trim();
        }
        // Strip leading numbering like "1. " or "12) "
        int i = 0;
        while (i < t.length() && Character.isDigit(t.charAt(i))) i++;
        if (i > 0 && i < t.length() && (t.charAt(i) == '.' || t.charAt(i) == ')')) {
            t = t.substring(i + 1).trim();
        }
        if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\""))
                || (t.startsWith("«") && t.endsWith("»")))) {
            t = t.substring(1, t.length() - 1).trim();
        }
        return t.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static List<String> cleanList(List<String> raw) {
        Set<String> seenLower = new LinkedHashSet<>();
        List<String> result = new ArrayList<>();
        for (String item : raw) {
            String clean = stripBullet(item);
            if (clean.isEmpty() || clean.length() > 120) continue;
            String key = clean.toLowerCase(Locale.ROOT);
            if (seenLower.add(key)) {
                result.add(clean);
            }
        }
        return result;
    }

    /**
     * Merges candidate terms into an existing newline-separated glossary without
     * reordering existing lines and deduplicating case-insensitively.
     */
    static MergePreview previewMerge(String existingRaw, List<String> candidates) {
        Set<String> existingLower = new LinkedHashSet<>();
        StringBuilder merged = new StringBuilder();
        if (existingRaw != null && !existingRaw.trim().isEmpty()) {
            for (String line : existingRaw.split("\n", -1)) {
                String t = line.trim();
                if (!t.isEmpty()) {
                    existingLower.add(t.toLowerCase(Locale.ROOT));
                }
            }
            merged.append(existingRaw.trim());
        }

        List<String> added = new ArrayList<>();
        int duplicates = 0;
        if (candidates != null) {
            for (String candidate : candidates) {
                String clean = stripBullet(candidate);
                if (clean.isEmpty()) continue;
                String key = clean.toLowerCase(Locale.ROOT);
                if (existingLower.contains(key)) {
                    duplicates++;
                    continue;
                }
                existingLower.add(key);
                added.add(clean);
                if (merged.length() > 0) merged.append('\n');
                merged.append(clean);
            }
        }
        return new MergePreview(added, duplicates, merged.toString());
    }
}
