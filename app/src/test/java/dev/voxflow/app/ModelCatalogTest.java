package dev.voxflow.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ModelCatalogTest {
    private static final String SHA =
            "7dd44c74a331d788a4e5f8b16913b3feb29ced22cf5613aad0e0f6cd30516296";

    private static String json(String file, long bytes, String sha, String url) {
        return "{\"models\":[{"
                + "\"id\":\"m\","
                + "\"name\":\"Model\","
                + "\"file\":\"" + file + "\","
                + "\"bytes\":" + bytes + ","
                + "\"sha256\":\"" + sha + "\","
                + "\"url\":\"" + url + "\","
                + "\"source\":\"https://example.org/model\","
                + "\"license\":\"MIT\","
                + "\"languages\":\"ru\""
                + "}]}";
    }

    @Test
    public void parsesEntry() throws Exception {
        List<ModelCatalog.Entry> entries = ModelCatalog.parse(
                json("model.gguf", 123, SHA, "https://example.org/model.gguf"));
        assertEquals(1, entries.size());
        ModelCatalog.Entry e = entries.get(0);
        assertEquals("m", e.id);
        assertEquals("Model", e.name);
        assertEquals("model.gguf", e.file);
        assertEquals(123, e.bytes);
        assertEquals(SHA, e.sha256);
        assertEquals("MIT", e.license);
        assertEquals("ru", e.languages);
        assertTrue(e.offerDownload);
        assertFalse(e.isStreaming());
    }

    @Test
    public void acceptsUppercaseSha() throws Exception {
        List<ModelCatalog.Entry> entries = ModelCatalog.parse(
                json("model.gguf", 1, SHA.toUpperCase(), "https://example.org/m.gguf"));
        assertEquals(SHA, entries.get(0).sha256);
    }

    /** Every field the downloader depends on must be present, not defaulted. */
    @Test
    public void rejectsMissingRequiredFields() throws Exception {
        String[] fields = {"id", "name", "file", "bytes", "sha256", "url", "source",
                "license", "languages"};
        for (String field : fields) {
            JSONObject o = new JSONObject();
            o.put("id", "m");
            o.put("name", "Model");
            o.put("file", "model.gguf");
            o.put("bytes", 1);
            o.put("sha256", SHA);
            o.put("url", "https://example.org/model.gguf");
            o.put("source", "https://example.org/model");
            o.put("license", "MIT");
            o.put("languages", "ru");
            o.remove(field);
            JSONObject root = new JSONObject().put("models", new JSONArray().put(o));
            try {
                ModelCatalog.parse(root.toString());
                fail("accepted missing " + field);
            } catch (JSONException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains(field));
            }
        }
    }

    @Test
    public void rejectsUnsafeFileNames() {
        String[] names = {"../model.gguf", "dir/model.gguf", ".model.gguf", "model.bin"};
        for (String name : names) {
            try {
                ModelCatalog.parse(json(name, 1, SHA, "https://example.org/m.gguf"));
                fail("accepted " + name);
            } catch (JSONException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("file"));
            }
        }
    }

    @Test
    public void rejectsBadSize() {
        try {
            ModelCatalog.parse(json("model.gguf", 0, SHA, "https://example.org/m.gguf"));
            fail("accepted zero size");
        } catch (JSONException expected) {
            assertTrue(expected.getMessage().contains("bytes"));
        }
    }

    @Test
    public void rejectsBadChecksum() {
        try {
            ModelCatalog.parse(json("model.gguf", 1, "abc", "https://example.org/m.gguf"));
            fail("accepted short checksum");
        } catch (JSONException expected) {
            assertTrue(expected.getMessage().contains("sha256"));
        }
    }

    @Test
    public void rejectsPlainHttp() {
        try {
            ModelCatalog.parse(json("model.gguf", 1, SHA, "http://example.org/m.gguf"));
            fail("accepted http");
        } catch (JSONException expected) {
            assertTrue(expected.getMessage().contains("https"));
        }
    }

    @Test
    public void rejectsDuplicateFiles() throws Exception {
        String one = json("model.gguf", 1, SHA, "https://example.org/m.gguf");
        String two = one.replace("\"id\":\"m\"", "\"id\":\"other\"");
        String both = "{\"models\":["
                + one.substring(one.indexOf('[') + 1, one.lastIndexOf(']')) + ","
                + two.substring(two.indexOf('[') + 1, two.lastIndexOf(']'))
                + "]}";
        try {
            ModelCatalog.parse(both);
            fail("accepted duplicate file");
        } catch (JSONException expected) {
            assertTrue(expected.getMessage().contains("duplicate"));
        }
    }

    @Test
    public void safeFileNameChecks() {
        assertTrue(ModelCatalog.safeFileName("model.gguf"));
        assertFalse(ModelCatalog.safeFileName("/model.gguf"));
        assertFalse(ModelCatalog.safeFileName("dir\\model.gguf"));
        assertFalse(ModelCatalog.safeFileName("model.gguf "));
        assertFalse(ModelCatalog.safeFileName(".."));
        assertFalse(ModelCatalog.safeFileName(""));
        assertFalse("NUL byte", ModelCatalog.safeFileName("model\u0000.gguf"));
        assertFalse("newline", ModelCatalog.safeFileName("model\n.gguf"));
        assertFalse("delete character", ModelCatalog.safeFileName("model\u007f.gguf"));
    }

    @Test
    public void rejectsFileNamesWithControlCharacters() {
        // The escape reaches JSONObject as a real NUL byte in the decoded name.
        String text = json("model.gguf", 1, SHA, "https://example.org/m.gguf")
                .replace("\"model.gguf\"", "\"model\\u0000.gguf\"");
        try {
            ModelCatalog.parse(text);
            fail("accepted a NUL byte in the file name");
        } catch (JSONException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("file"));
        }
    }

    @Test
    public void rejectsInvalidStreamingMetadata() throws Exception {
        JSONObject root = new JSONObject(json(
                "streaming.zip", 123, SHA, "https://example.org/streaming.zip"));
        JSONArray models = root.getJSONArray("models");
        JSONObject entry = models.getJSONObject(0);
        JSONObject parts = new JSONObject()
                .put("rnnt_320ms_frontend.onnx", 1)
                .put("rnnt_320ms_encoder.onnx", 2)
                .put("rnnt_320ms_decoder.onnx", 3)
                .put("rnnt_320ms_joint.onnx", 4);
        entry.put("streaming_files", parts);
        assertRejected(root, "expected 5 streaming files");

        parts.put("../rnnt_320ms_e2e_tokenizer.model", 5);
        assertRejected(root, "invalid streaming file");
        parts.remove("../rnnt_320ms_e2e_tokenizer.model");
        parts.put("rnnt_320ms_e2e_tokenizer.model", 5);

        entry.put("file", "streaming.gguf");
        assertRejected(root, "unsafe file name");
        entry.put("file", "streaming.zip");
        assertTrue(ModelCatalog.parse(root.toString()).get(0).isStreaming());

        models.put(new JSONObject(entry.toString())
                .put("id", "other").put("file", "other.zip"));
        assertRejected(root, "duplicate streaming model");
    }

    @Test
    public void rejectsUnexpectedMultilingualCompanion() throws Exception {
        JSONObject root = new JSONObject(json(ModelCatalog.MULTILINGUAL_V2, 1, SHA,
                "https://example.org/multilingual_v2_rnnt_encoder.int8.onnx"));
        JSONObject metadata = new JSONObject().put("bytes", 1).put("sha256", SHA);
        JSONObject entry = root.getJSONArray("models").getJSONObject(0);
        JSONObject companions = new JSONObject().put("multilingual_v2_rnnt_advance.onnx", metadata);
        entry.put("companion_files", companions);
        assertRejected(root, "wrong Multilingual v2 companion files");

        companions.put("../tokens.txt", metadata);
        assertRejected(root, "multilingual_v2_rnnt_e2e_vocab.txt");
        companions.remove("../tokens.txt");
        companions.put("multilingual_v2_rnnt_e2e_vocab.txt", metadata);
        assertTrue(ModelCatalog.parse(root.toString()).get(0).isBundle());
    }

    @Test
    public void requiresBooleanDownloadFlag() throws Exception {
        JSONObject root = new JSONObject(json(
                "model.gguf", 1, SHA, "https://example.org/model.gguf"));
        JSONObject entry = root.getJSONArray("models").getJSONObject(0);
        entry.put("offer_download", "true");
        assertRejected(root, "offer_download");
        entry.put("offer_download", true);
        assertTrue(ModelCatalog.parse(root.toString()).get(0).offerDownload);
    }

    private static void assertRejected(JSONObject root, String reason) {
        try {
            ModelCatalog.parse(root.toString());
            fail("Accepted catalog with " + reason);
        } catch (JSONException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(reason));
        }
    }

    /** The catalog shipped in the APK must be valid, not only hand-written samples. */
    @Test
    public void bundledCatalogIsValid() throws Exception {
        File asset = new File("src/main/assets/models.json");
        if (!asset.isFile()) asset = new File("app/src/main/assets/models.json");
        assertTrue("models.json not found at " + asset.getAbsolutePath(), asset.isFile());

        String text = new String(Files.readAllBytes(asset.toPath()), StandardCharsets.UTF_8);
        List<ModelCatalog.Entry> entries = ModelCatalog.parse(text);
        assertEquals(11, entries.size());

        Set<String> ids = new HashSet<>();
        Set<String> files = new HashSet<>();
        int streaming = 0;
        Set<String> offered = new HashSet<>();
        int ordinaryV4 = 0;
        int multilingual = 0;
        for (ModelCatalog.Entry e : entries) {
            assertNotNull(e.id);
            if (e.offerDownload) offered.add(e.id);
            assertTrue(e.bytes > 0);
            assertTrue(e.sha256.matches("[0-9a-f]{64}"));
            assertTrue(e.url.startsWith("https://"));
            assertTrue(e.source.startsWith("https://"));
            assertFalse(e.license.isEmpty());
            assertTrue(ids.add(e.id));
            assertTrue(files.add(e.file));
            if (e.file.equals(ModelCatalog.ORDINARY_GIGAAM_V4)) {
                ordinaryV4++;
                assertFalse(e.isStreaming());
                assertEquals(242080937, e.bytes);
                assertFalse(ModelCatalog.safeFileName(e.file));
            }
            if (e.isBundle()) {
                multilingual++;
                assertEquals(ModelCatalog.MULTILINGUAL_V2, e.file);
                assertEquals(3, e.bundleFiles.size());
                assertEquals(803752058L, e.downloadBytes());
            }
            if (e.isStreaming()) {
                streaming++;
                assertEquals("gigaam-v4-stream-320-int8", e.id);
                assertTrue(e.file.endsWith(".zip"));
                assertFalse(ModelCatalog.safeFileName(e.file));
                assertEquals(5, e.streamingFiles.size());
            }
        }
        assertEquals(1, streaming);
        assertEquals(new HashSet<>(Arrays.asList(
                "gigaam-v4-ctc-e2e-int8",
                "gigaam-v4-stream-320-int8",
                "gigaam-multilingual-v2-rnnt",
                "parakeet-tdt-110m",
                "sensevoice-small",
                "qwen3-asr-0.6b")), offered);
        assertEquals(1, ordinaryV4);
        assertEquals(1, multilingual);

        // The removable GigaAM v3 must keep the file name used by earlier versions.
        for (ModelCatalog.Entry e : entries) {
            if (e.id.equals("gigaam-v3-e2e-rnnt")) {
                assertEquals("gigaam-v3-e2e-rnnt-Q6_K.gguf", e.file);
                assertEquals(227953952, e.bytes);
            }
        }
    }

    @Test
    public void sha256HelperMatchesKnownVector() throws Exception {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ModelDownloader.sha256Hex("abc".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void hexPadsEachByte() {
        assertEquals("000f10ff", ModelDownloader.hex(new byte[]{0, 15, 16, (byte) 255}));
    }

    @Test
    public void matchesFilterGroupsBundledModels() throws Exception {
        File asset = new File("src/main/assets/models.json");
        if (!asset.exists()) asset = new File("app/src/main/assets/models.json");
        List<ModelCatalog.Entry> entries = ModelCatalog.parse(
                new String(Files.readAllBytes(asset.toPath()), StandardCharsets.UTF_8));
        Set<String> ru = new HashSet<>();
        Set<String> en = new HashSet<>();
        Set<String> asia = new HashSet<>();
        Set<String> multi = new HashSet<>();
        for (ModelCatalog.Entry e : entries) {
            if (!e.offerDownload) continue;
            assertTrue(ModelCatalog.matchesFilter(e, ModelCatalog.FILTER_ALL));
            if (ModelCatalog.matchesFilter(e, ModelCatalog.FILTER_RU)) ru.add(e.id);
            if (ModelCatalog.matchesFilter(e, ModelCatalog.FILTER_EN)) en.add(e.id);
            if (ModelCatalog.matchesFilter(e, ModelCatalog.FILTER_ASIA)) asia.add(e.id);
            if (ModelCatalog.matchesFilter(e, ModelCatalog.FILTER_MULTI)) multi.add(e.id);
        }
        assertTrue(ru.contains("gigaam-v4-stream-320-int8"));
        assertTrue(ru.contains("gigaam-v4-ctc-e2e-int8"));
        assertTrue(ru.contains("qwen3-asr-0.6b"));
        assertFalse(ru.contains("parakeet-tdt-110m"));

        assertTrue(en.contains("parakeet-tdt-110m"));
        assertTrue(en.contains("sensevoice-small"));
        assertTrue(en.contains("qwen3-asr-0.6b"));
        assertFalse(en.contains("gigaam-v4-stream-320-int8"));

        assertEquals(new HashSet<>(Arrays.asList("sensevoice-small", "qwen3-asr-0.6b")), asia);
        assertEquals(new HashSet<>(Arrays.asList("gigaam-multilingual-v2-rnnt", "qwen3-asr-0.6b")), multi);
    }
}
