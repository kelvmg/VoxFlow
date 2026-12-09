package dev.voxflow.app;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class Wave2LogicTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void parsesPlainListBulletsCommasAndJson() {
        List<String> list = GlossaryPacks.parseTerms("- Kubernetes\n2. ClickHouse, PostgreSQL; clickhouse\n• \"VoxFlow\"");
        assertEquals(Arrays.asList("Kubernetes", "ClickHouse", "PostgreSQL", "VoxFlow"), list);

        List<String> jsonArr = GlossaryPacks.parseTerms("[\"Alpha\", \"Beta\", \"alpha\"]");
        assertEquals(Arrays.asList("Alpha", "Beta"), jsonArr);

        List<String> jsonObj = GlossaryPacks.parseTerms("{\"glossary\": [\"Rust\", \"Gradle\"]}");
        assertEquals(Arrays.asList("Rust", "Gradle"), jsonObj);
    }

    @Test
    public void mergePreservesOrderAndCountsDuplicatesCaseInsensitively() {
        GlossaryPacks.MergePreview preview = GlossaryPacks.previewMerge(
                "Zeta\nVoxFlow",
                Arrays.asList("voxflow", "Alpha", "ALPHA", "Beta"));
        assertEquals(Arrays.asList("Alpha", "Beta"), preview.added);
        assertEquals(2, preview.duplicates);
        assertEquals("Zeta\nVoxFlow\nAlpha\nBeta", preview.merged);
    }

    @Test
    public void commonRulesBuilderRoundTripsAndDetectsManualEdits() {
        String factory = "FACTORY_DEFAULT_RULES";
        CommonRulesBuilder.Options def = new CommonRulesBuilder.Options();
        assertEquals(factory, CommonRulesBuilder.build(def, factory, true));
        assertEquals(def, CommonRulesBuilder.match(factory, factory, true));

        CommonRulesBuilder.Options custom = new CommonRulesBuilder.Options(false, true, true, false, false);
        String builtRu = CommonRulesBuilder.build(custom, factory, true);
        assertFalse(builtRu.contains("\u2014"));
        assertEquals(custom, CommonRulesBuilder.match(builtRu, factory, true));

        String builtEn = CommonRulesBuilder.build(custom, factory, false);
        assertFalse(builtEn.contains("\u2014"));
        assertEquals(custom, CommonRulesBuilder.match(builtEn, factory, false));

        assertNull(CommonRulesBuilder.match("Keep the demo names.", factory, true));
    }

    @Test
    public void profileRoundTripExcludesSecretsAndParsesSafely() throws Exception {
        VoxFlowProfile original = new VoxFlowProfile(
                Arrays.asList(
                        new VoxFlowProfile.StyleEntry("Tidy", "TEXT", "Fix punctuation."),
                        new VoxFlowProfile.StyleEntry("Work", "MAIL", "Be concise.")
                ),
                "Preserve numbers.",
                Arrays.asList("VoxFlow", "ClickHouse")
        );
        String json = original.toJson(true, true, true);
        assertFalse(json.contains("apiKey"));
        assertFalse(json.contains("endpoint"));

        VoxFlowProfile parsed = VoxFlowProfile.parse(json);
        assertNotNull(parsed);
        assertEquals(2, parsed.styles.size());
        assertEquals("Tidy", parsed.styles.get(0).name);
        assertEquals("MAIL", parsed.styles.get(1).iconKey);
        assertEquals("Preserve numbers.", parsed.commonRules);
        assertEquals(Arrays.asList("VoxFlow", "ClickHouse"), parsed.glossary);

        assertNull(VoxFlowProfile.parse("not json"));
        assertNull(VoxFlowProfile.parse("{}"));
    }

    @Test
    public void httpsFetcherRejectsPlainHttpAndInvalidUrls() {
        assertTrue(HttpsTextFetcher.isValidHttpsUrl("https://example.com/terms.txt"));
        assertFalse(HttpsTextFetcher.isValidHttpsUrl("http://example.com/terms.txt"));
        assertFalse(HttpsTextFetcher.isValidHttpsUrl("file:///etc/passwd"));
        assertFalse(HttpsTextFetcher.isValidHttpsUrl("https://"));
        assertFalse(HttpsTextFetcher.isValidHttpsUrl(""));
    }

    @Test
    public void readUtf8StreamEnforcesMaxBytesAndHandlesNull() throws Exception {
        HttpsTextFetcher.Result nullRes = HttpsTextFetcher.readUtf8Stream(null);
        assertEquals("io", nullRes.errorCode);

        String sample = "VoxFlow\nКириллица\nClickHouse";
        HttpsTextFetcher.Result ok = HttpsTextFetcher.readUtf8Stream(
                new ByteArrayInputStream(sample.getBytes(StandardCharsets.UTF_8)));
        assertNull(ok.errorCode);
        assertEquals(sample, ok.text);

        byte[] exact = new byte[HttpsTextFetcher.MAX_BYTES];
        Arrays.fill(exact, (byte) 'a');
        HttpsTextFetcher.Result atLimit = HttpsTextFetcher.readUtf8Stream(new ByteArrayInputStream(exact));
        assertNull(atLimit.errorCode);
        assertEquals(HttpsTextFetcher.MAX_BYTES, atLimit.text.length());

        byte[] oversized = new byte[HttpsTextFetcher.MAX_BYTES + 1];
        Arrays.fill(oversized, (byte) 'a');
        HttpsTextFetcher.Result tooLarge = HttpsTextFetcher.readUtf8Stream(new ByteArrayInputStream(oversized));
        assertEquals("too_large", tooLarge.errorCode);
        assertNull(tooLarge.text);
    }

    @Test
    public void profilePartialExportAndStyleTemplatesCatalogIntegrity() throws Exception {
        VoxFlowProfile full = new VoxFlowProfile(
                Arrays.asList(new VoxFlowProfile.StyleEntry("Custom", "UNKNOWN_ICON", "Keep short.")),
                "Rules only.",
                Arrays.asList("TermA")
        );
        String rulesOnlyJson = full.toJson(false, true, false);
        VoxFlowProfile parsed = VoxFlowProfile.parse(rulesOnlyJson);
        assertNotNull(parsed);
        assertNull(parsed.styles);
        assertEquals("Rules only.", parsed.commonRules);
        assertNull(parsed.glossary);

        assertEquals(6, StyleTemplates.ALL.length);
        for (StyleTemplates.Template tpl : StyleTemplates.ALL) {
            assertNotNull(tpl.icon);
            assertTrue(tpl.nameRes != 0);
            assertTrue(tpl.subtitleRes != 0);
            assertTrue(tpl.taskRes != 0);
        }
    }

    @Test
    public void writeNativeGlossaryFileSyncsAtomicallyAndDeletesOnEmpty() throws Exception {
        File dir = tempFolder.newFolder("files");
        File target = new File(dir, VariantStore.NATIVE_GLOSSARY_FILE);
        File tmp = new File(dir, VariantStore.NATIVE_GLOSSARY_FILE + ".tmp");

        VariantStore.writeNativeGlossaryFile(dir, "  VoxFlow \n\n  Кириллица  \nClickHouse\n");
        assertTrue(target.isFile());
        assertFalse(tmp.exists());
        String content = new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8);
        assertEquals("VoxFlow\nКириллица\nClickHouse", content);

        VariantStore.writeNativeGlossaryFile(dir, "   \n  ");
        assertFalse(target.exists());
        assertFalse(tmp.exists());
    }
}
