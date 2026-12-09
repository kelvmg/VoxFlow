package dev.voxflow.app;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class Wave2LogicTest {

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
}
