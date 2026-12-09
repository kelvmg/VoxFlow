package dev.voxflow.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Known models, including older downloads, read from the bundled
 * {@code assets/models.json}. Every entry carries the exact size and SHA-256
 * of the file at {@code url}, so a download can be verified before it is
 * offered as a model. The file is bundled instead of fetched so the list
 * cannot be changed by the server without an app update.
 *
 * <p>{@link #parse(String)} is plain Java and covered by JVM tests; the tests
 * also read the real asset file, so a typo in it fails the build.
 */
public final class ModelCatalog {
    static final String ASSET = "models.json";
    static final String FILTER_ALL = "all";
    static final String FILTER_RU = "ru";
    static final String FILTER_EN = "en";
    static final String FILTER_ASIA = "asia";
    static final String FILTER_MULTI = "multi";
    static final String ORDINARY_GIGAAM_V4 = "gigaam-v4-ctc-e2e-int8.onnx";
    static final String MULTILINGUAL_V2 = "gigaam-multilingual-v2-rnnt";
    private static final String MULTILINGUAL_ENCODER = "multilingual_v2_rnnt_encoder.int8.onnx";
    private static final List<String> MULTILINGUAL_COMPANIONS = Arrays.asList(
            "multilingual_v2_rnnt_advance.onnx", "multilingual_v2_rnnt_e2e_vocab.txt");
    private static List<Entry> cachedEntries;

    static final class DownloadFile {
        final String name;
        final long bytes;
        final String sha256;
        final String url;

        DownloadFile(String name, long bytes, String sha256, String url) {
            this.name = name;
            this.bytes = bytes;
            this.sha256 = sha256;
            this.url = url;
        }
    }

    /** One catalog entry. Streaming entries are model archives, not GGUF files. */
    public static final class Entry {
        public final String id;
        public final String name;
        public final String file;
        public final long bytes;
        public final String sha256;
        public final String url;
        public final String source;
        public final String license;
        public final String licenseUrl;
        public final String languages;
        public final boolean offerDownload;
        public final Map<String, Long> streamingFiles;
        final List<DownloadFile> bundleFiles;

        Entry(String id, String name, String file, long bytes, String sha256,
              String url, String source, String license, String licenseUrl,
              String languages, boolean offerDownload, Map<String, Long> streamingFiles,
              List<DownloadFile> bundleFiles) {
            this.id = id;
            this.name = name;
            this.file = file;
            this.bytes = bytes;
            this.sha256 = sha256;
            this.url = url;
            this.source = source;
            this.license = license;
            this.licenseUrl = licenseUrl;
            this.languages = languages;
            this.offerDownload = offerDownload;
            this.streamingFiles = Collections.unmodifiableMap(streamingFiles);
            this.bundleFiles = Collections.unmodifiableList(bundleFiles);
        }

        boolean isBundle() {
            return !bundleFiles.isEmpty();
        }

        long downloadBytes() {
            if (!isBundle()) return bytes;
            long total = 0;
            for (DownloadFile file : bundleFiles) total += file.bytes;
            return total;
        }

        public boolean isStreaming() {
            return !streamingFiles.isEmpty();
        }
    }

    private ModelCatalog() {}

    public static synchronized List<Entry> load(Context ctx) throws IOException, JSONException {
        if (cachedEntries == null) {
            try (InputStream in = ctx.getAssets().open(ASSET)) {
                cachedEntries = Collections.unmodifiableList(parse(readUtf8(in)));
            }
        }
        return cachedEntries;
    }

    static String nameForFile(List<Entry> entries, String fileName) {
        for (Entry entry : entries) {
            if (entry.file.equals(fileName)) return entry.name;
        }
        return fileName;
    }

    /** Returns true when a catalog entry belongs to the selected language filter tab. */
    static boolean matchesFilter(Entry entry, String filter) {
        if (entry == null || filter == null || FILTER_ALL.equals(filter)) return true;
        String lang = entry.languages == null ? "" : entry.languages;
        switch (filter) {
            case FILTER_RU:
                return "ru".equals(lang) || "ru-en".equals(lang)
                        || "gigaam21".equals(lang) || "qwen30".equals(lang)
                        || "whisper".equals(lang) || "whisper100".equals(lang);
            case FILTER_EN:
                return "en".equals(lang) || "ru-en".equals(lang)
                        || "asia".equals(lang) || "qwen30".equals(lang)
                        || "euro".equals(lang) || "nemotron".equals(lang)
                        || "whisper".equals(lang) || "whisper100".equals(lang);
            case FILTER_ASIA:
                return "asia".equals(lang) || "qwen30".equals(lang)
                        || "whisper".equals(lang) || "whisper100".equals(lang);
            case FILTER_MULTI:
                return "gigaam21".equals(lang) || "qwen30".equals(lang)
                        || "euro".equals(lang) || "whisper".equals(lang)
                        || "whisper100".equals(lang);
            default:
                return true;
        }
    }

    static List<Entry> parse(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        JSONArray array = root.optJSONArray("models");
        if (array == null || array.length() == 0) {
            throw new JSONException("models: array is missing or empty");
        }

        List<Entry> entries = new ArrayList<>(array.length());
        Set<String> ids = new HashSet<>();
        Set<String> files = new HashSet<>();
        boolean hasStreamingEntry = false;
        for (int i = 0; i < array.length(); i++) {
            JSONObject o = array.getJSONObject(i);
            String where = "models[" + i + "]";

            String id = required(o, "id", where);
            String name = required(o, "name", where);
            String file = required(o, "file", where);
            String sha256 = required(o, "sha256", where).toLowerCase(Locale.ROOT);
            String url = required(o, "url", where);
            String source = required(o, "source", where);
            String license = required(o, "license", where);
            String licenseUrl = o.optString("license_url", "").trim();
            String languages = required(o, "languages", where);
            boolean offerDownload = optionalBoolean(o, "offer_download", true, where);
            long bytes = o.optLong("bytes", -1);
            Map<String, Long> streamingFiles = new LinkedHashMap<>();
            boolean streaming = o.has("streaming_files");
            if (streaming) {
                if (hasStreamingEntry) throw new JSONException(where + ": duplicate streaming model");
                hasStreamingEntry = true;
                JSONObject parts = o.getJSONObject("streaming_files");
                if (parts.length() != 5) throw new JSONException(where + ": expected 5 streaming files");
                java.util.Iterator<String> names = parts.keys();
                while (names.hasNext()) {
                    String part = names.next();
                    long size = parts.getLong(part);
                    if (size <= 0 || !part.matches("rnnt_320ms_[a-z0-9_]+\\.(onnx|model)")) {
                        throw new JSONException(where + ": invalid streaming file " + part);
                    }
                    streamingFiles.put(part, size);
                }
            }

            List<DownloadFile> bundle = new ArrayList<>();
            if (MULTILINGUAL_V2.equals(file)) {
                if (streaming || !url.endsWith("/" + MULTILINGUAL_ENCODER)) {
                    throw new JSONException(where + ": invalid Multilingual v2 encoder");
                }
                bundle.add(new DownloadFile(MULTILINGUAL_ENCODER, bytes, sha256, url));
                String base = url.substring(0, url.lastIndexOf('/') + 1);
                JSONObject companions = o.getJSONObject("companion_files");
                if (companions.length() != MULTILINGUAL_COMPANIONS.size()) {
                    throw new JSONException(where + ": wrong Multilingual v2 companion files");
                }
                for (String part : MULTILINGUAL_COMPANIONS) {
                    JSONObject item = companions.getJSONObject(part);
                    long partBytes = item.getLong("bytes");
                    String partSha = item.getString("sha256");
                    if (partBytes <= 0 || partBytes > Integer.MAX_VALUE
                            || !partSha.matches("[0-9a-f]{64}")) {
                        throw new JSONException(where + ": invalid metadata for " + part);
                    }
                    bundle.add(new DownloadFile(part, partBytes, partSha, base + part));
                }
            } else if (o.has("companion_files")) {
                throw new JSONException(where + ": unexpected companion files");
            }

            if (!ids.add(id)) throw new JSONException(where + ": duplicate id " + id);
            if (!files.add(file)) throw new JSONException(where + ": duplicate file " + file);
            if (streaming ? !file.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,122}\\.zip")
                    : !safeFileName(file) && !ORDINARY_GIGAAM_V4.equals(file) && bundle.isEmpty()) {
                throw new JSONException(where + ": unsafe file name " + file);
            }
            if (bytes <= 0 || (!bundle.isEmpty() && bytes > Integer.MAX_VALUE)) throw new JSONException(where + ": bytes must be positive");
            if (!sha256.matches("[0-9a-f]{64}")) {
                throw new JSONException(where + ": sha256 must be 64 hex characters");
            }
            if (!url.startsWith("https://")) {
                throw new JSONException(where + ": url must use https");
            }
            if (!source.startsWith("https://")) {
                throw new JSONException(where + ": source must use https");
            }
            if (!licenseUrl.isEmpty() && !licenseUrl.startsWith("https://")) {
                throw new JSONException(where + ": license_url must use https");
            }

            entries.add(new Entry(id, name, file, bytes, sha256, url, source,
                    license, licenseUrl, languages, offerDownload, streamingFiles, bundle));
        }
        return entries;
    }

    private static boolean optionalBoolean(JSONObject o, String key, boolean fallback, String where)
            throws JSONException {
        if (!o.has(key)) return fallback;
        Object value = o.get(key);
        if (value instanceof Boolean) return (Boolean) value;
        throw new JSONException(where + ": " + key + " must be a boolean");
    }

    private static String required(JSONObject o, String key, String where)
            throws JSONException {
        String value = o.optString(key, "").trim();
        if (value.isEmpty()) throw new JSONException(where + ": " + key + " is empty");
        return value;
    }

    /**
     * Only a plain file name in the models directory: no path separators and
     * no control characters. A document provider can return a name with a
     * NUL byte, and Java refuses to build a path from it. Reject the name here
     * so the import shows a message instead of failing while taking the lock.
     */
    static boolean safeFileName(String name) {
        if (name.isEmpty() || name.length() > 128) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        return name.toLowerCase(Locale.ROOT).endsWith(".gguf")
                && !name.startsWith(".")
                && name.indexOf('/') < 0
                && name.indexOf('\\') < 0
                && !name.contains("..");
    }

    private static String readUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int read;
        while ((read = in.read(buf)) != -1) out.write(buf, 0, read);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
