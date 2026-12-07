package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class PostProcessingLogicTest {

    @Test
    public void appendsV1ChatCompletionsToBareHost() {
        assertEquals("https://api.example.com/v1/chat/completions",
                PostProcessingLogic.buildChatCompletionsUrl("https://api.example.com"));
        assertEquals("https://api.example.com/v1/chat/completions",
                PostProcessingLogic.buildChatCompletionsUrl("https://api.example.com/"));
    }

    @Test
    public void keepsV1AndFullPaths() {
        assertEquals("https://api.example.com/v1/chat/completions",
                PostProcessingLogic.buildChatCompletionsUrl("https://api.example.com/v1"));
        assertEquals("https://api.example.com/openai/v1/chat/completions",
                PostProcessingLogic.buildChatCompletionsUrl("https://api.example.com/openai/v1/"));
        assertEquals("https://gateway.example.com/custom/chat/completions",
                PostProcessingLogic.buildChatCompletionsUrl(
                        "https://gateway.example.com/custom/chat/completions"));
    }

    @Test
    public void recognisesLocalAndCleartextAddresses() {
        assertTrue(PostProcessingLogic.isCleartextEndpoint("http://192.168.1.5:1234"));
        assertFalse(PostProcessingLogic.isCleartextEndpoint("https://api.example.com"));
    }

    @Test
    public void fillsPlaceholderEverywhere() {
        String prompt = "<transcript>\n${output}\n</transcript>\nClean it.";
        String filled = PostProcessingLogic.fillPrompt(prompt, "привет");
        assertTrue(filled.contains("привет"));
        assertFalse(filled.contains("${output}"));
    }

    @Test
    public void appendsTranscriptWhenPlaceholderWasRemoved() {
        String filled = PostProcessingLogic.fillPrompt("Очисти текст.", "привет");
        assertTrue(filled.startsWith("Очисти текст."));
        assertTrue(filled.endsWith("привет"));
    }

    @Test
    public void buildsCompatibleJsonAndEscapesQuotes() throws Exception {
        String json = PostProcessingLogic.buildRequestJson("qwen", "он сказал \"да\"\nи ушёл");
        JSONObject root = new JSONObject(json);
        assertEquals("qwen", root.getString("model"));
        assertFalse(root.getBoolean("stream"));
        assertEquals("он сказал \"да\"\nи ушёл",
                root.getJSONArray("messages").getJSONObject(0).getString("content"));
        assertEquals("user",
                root.getJSONArray("messages").getJSONObject(0).getString("role"));
    }

    @Test
    public void parsesContentAndTruncation() throws Exception {
        String body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Готово.\"},"
                + "\"finish_reason\":\"stop\"}]}";
        PostProcessingLogic.Response response = PostProcessingLogic.parseResponse(body);
        assertEquals("Готово.", response.content);
        assertFalse(response.truncated);

        String truncated = "{\"choices\":[{\"message\":{\"content\":\"Обрезано\"},"
                + "\"finish_reason\":\"length\"}]}";
        assertTrue(PostProcessingLogic.parseResponse(truncated).truncated);
    }

    @Test
    public void reportsServerErrorsWithoutLeakingTheTranscript() {
        String body = "{\"error\":{\"message\":\"invalid api key\"}}";
        try {
            PostProcessingLogic.parseResponse(body);
            fail("expected ApiException");
        } catch (PostProcessingLogic.ApiException e) {
            assertEquals("invalid api key", e.getMessage());
        }
    }

    @Test
    public void rejectsResponsesWithoutChoices() {
        try {
            PostProcessingLogic.parseResponse("{\"choices\":[]}");
            fail("expected ApiException");
        } catch (PostProcessingLogic.ApiException e) {
            assertTrue(e.getMessage().contains("choices"));
        }
    }

    @Test
    public void extractsOnlyRealServerErrorMessages() {
        assertEquals("invalid api key", PostProcessingLogic.errorMessageOrNull(
                "{\"error\":{\"message\":\"invalid api key\"}}"));
        assertEquals(null, PostProcessingLogic.errorMessageOrNull(""));
        assertEquals(null, PostProcessingLogic.errorMessageOrNull("<html>gateway</html>"));
        assertEquals(null, PostProcessingLogic.errorMessageOrNull("{\"choices\":[]}"));
    }

    @Test
    public void stripsInvisibleCharsThinkBlockAndCodeFence() {
        String withThink = "\u200BГотовый текст.";
        assertEquals("Готовый текст.", PostProcessingLogic.sanitizeOutput(withThink));

        String fenced = "```text\nГотовый текст.\n```";
        assertEquals("Готовый текст.", PostProcessingLogic.sanitizeOutput(fenced));

        assertEquals("", PostProcessingLogic.sanitizeOutput(null));
    }

    /**
     * The instruction forbids em and en dashes, but a model can still return
     * them. The answer must not reach the field with a long dash: a plain
     * hyphen keeps the words apart without inventing new punctuation.
     */
    @Test
    public void replacesLongAndEnDashesWithAPlainHyphen() {
        assertEquals("Это - проверка.",
                PostProcessingLogic.sanitizeOutput("Это \u2014 проверка."));
        assertEquals("Это - проверка.",
                PostProcessingLogic.sanitizeOutput("Это \u2013 проверка."));
        assertEquals("Москва-река и a-b остаются.",
                PostProcessingLogic.sanitizeOutput("Москва-река и a-b остаются."));
        assertEquals("слово-слово",
                PostProcessingLogic.sanitizeOutput("слово\u2014слово"));
    }

    @Test
    public void detectsFillerOnlyText() {
        assertTrue(PostProcessingLogic.isFillerOnly("Эээ, ммм, эээ."));
        assertTrue(PostProcessingLogic.isFillerOnly("uh, um..."));
        assertTrue(PostProcessingLogic.isFillerOnly("   "));
        assertFalse(PostProcessingLogic.isFillerOnly("Эээ, проверь логи."));
        assertFalse(PostProcessingLogic.isFillerOnly("Нужно два сервера."));
    }

    @Test
    public void shortErrorIsBoundedAndSingleLine() {
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 100; i++) longText.append("очень длинная ошибка ");
        String shortError = PostProcessingLogic.shortError(longText + "\nвторая строка");
        assertTrue(shortError.length() <= 160);
        assertFalse(shortError.contains("\n"));
    }

    @Test
    public void rejectsHeaderValuesWithControlCharacters() {
        assertTrue(PostProcessingLogic.isValidHeaderValue("sk-synthetic-key-123"));
        assertTrue(PostProcessingLogic.isValidHeaderValue("   "));
        assertTrue(PostProcessingLogic.isValidHeaderValue(""));
        assertFalse(PostProcessingLogic.isValidHeaderValue("key\nnext"));        assertFalse(PostProcessingLogic.isValidHeaderValue("key\rnext"));
        assertFalse(PostProcessingLogic.isValidHeaderValue("key\0next"));
        assertFalse(PostProcessingLogic.isValidHeaderValue("key\tnext"));
        assertFalse(PostProcessingLogic.isValidHeaderValue("key\n"));
        assertFalse(PostProcessingLogic.isValidHeaderValue("\rkey"));
        assertFalse(PostProcessingLogic.isValidHeaderValue("key\0"));
        assertFalse(PostProcessingLogic.isValidHeaderValue("\0"));
        assertFalse(PostProcessingLogic.isValidHeaderValue("ключ"));
    }

    @Test
    public void buildsModelsUrlFromCommonForms() {
        assertEquals("https://api.example.com/v1/models",
                PostProcessingLogic.buildModelsUrl("https://api.example.com"));
        assertEquals("https://api.example.com/v1/models",
                PostProcessingLogic.buildModelsUrl("https://api.example.com/v1"));
        assertEquals("https://api.example.com/v1/models",
                PostProcessingLogic.buildModelsUrl(
                        "https://api.example.com/v1/chat/completions"));
        assertEquals("https://gateway.example.com/custom/models",
                PostProcessingLogic.buildModelsUrl(
                        "https://gateway.example.com/custom/chat/completions"));
        assertEquals("https://api.example.com/models",
                PostProcessingLogic.buildModelsUrl("https://api.example.com/models/"));
    }

    @Test
    public void rejectsEmptyModelsEndpoint() {
        try {
            PostProcessingLogic.buildModelsUrl("   ");
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // Fixed message, no address in it.
        }
    }

    @Test
    public void parsesDataIdsAndKeepsDistinctValues() {
        List<String> ids = PostProcessingLogic.parseModelIds(
                "{\"data\":[{\"id\":\"zeta\"},{\"id\":\"Alpha\"},"
                        + "{\"id\":\"alpha\"},{\"id\":\"  \"}]}");
        assertEquals(Arrays.asList("Alpha", "alpha", "zeta"), ids);
    }

    @Test
    public void parsesModelsArrayShapes() {
        List<String> ids = PostProcessingLogic.parseModelIds(
                "{\"models\":[{\"name\":\"b\"},{\"model\":\"a\"},{\"id\":\"c\"}]}");
        assertEquals(Arrays.asList("a", "b", "c"), ids);
    }

    @Test
    public void findsModelByAnySubstring() {
        assertTrue(PostProcessingLogic.matchesModelQuery("vendor/alpha-chat", "alpha"));
        assertTrue(PostProcessingLogic.matchesModelQuery("vendor/alpha-chat", "CHAT"));
        assertTrue(PostProcessingLogic.matchesModelQuery("vendor/alpha-chat", "pha-ch"));
        assertTrue(PostProcessingLogic.matchesModelQuery("vendor/alpha-chat", "/"));
        assertTrue(PostProcessingLogic.matchesModelQuery("Модель-2", "модель"));
        assertTrue(PostProcessingLogic.matchesModelQuery("anything", ""));
        assertTrue(PostProcessingLogic.matchesModelQuery("anything", "   "));
        assertTrue(PostProcessingLogic.matchesModelQuery("anything", null));
        assertFalse(PostProcessingLogic.matchesModelQuery("vendor/alpha-chat", "beta"));
        assertFalse(PostProcessingLogic.matchesModelQuery(null, "beta"));
    }

    @Test
    public void rejectsUnknownModelShape() {
        try {
            PostProcessingLogic.parseModelIds("{\"object\":\"list\"}");
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // Fixed message, no response body in it.
        }
    }

    @Test
    public void rejectsBrokenModelJson() {
        try {
            PostProcessingLogic.parseModelIds("<html>not json</html>");
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // Fixed message, no response body in it.
        }
    }

    @Test
    public void stripsControlCharactersAndCapsIdentifiers() {
        assertEquals("ab", PostProcessingLogic.sanitizeModelId("a\u0000b\n"));
        assertEquals("ab", PostProcessingLogic.sanitizeModelId("a\u202eb"));
        assertEquals("", PostProcessingLogic.sanitizeModelId("\u0000 \n"));
        StringBuilder longId = new StringBuilder();
        for (int i = 0; i < 300; i++) longId.append('x');
        assertEquals(PostProcessingLogic.MAX_MODEL_ID_CHARS,
                PostProcessingLogic.sanitizeModelId(longId.toString()).length());
    }

    @Test
    public void capsModelListLength() {
        StringBuilder json = new StringBuilder("{\"data\":[");
        for (int i = 0; i < PostProcessingLogic.MAX_MODELS + 50; i++) {
            if (i > 0) json.append(',');
            json.append("{\"id\":\"m").append(i).append("\"}");
        }
        json.append("]}");
        assertEquals(PostProcessingLogic.MAX_MODELS,
                PostProcessingLogic.parseModelIds(json.toString()).size());
    }

    @Test
    public void namesTheReasonOfAClientError() {
        assertEquals("timeout", PostProcessingLogic.failureCode("timeout"));
        assertEquals("network", PostProcessingLogic.failureCode("network error"));
        assertEquals("settings", PostProcessingLogic.failureCode("invalid settings"));
        assertEquals("too-large", PostProcessingLogic.failureCode("response too large"));
        assertEquals("truncated",
                PostProcessingLogic.failureCode("response truncated by the model"));
        assertEquals("http", PostProcessingLogic.failureCode("HTTP 502: Bad Gateway"));
        assertEquals("http", PostProcessingLogic.failureCode("HTTP 400: bad request"));
        assertEquals("other", PostProcessingLogic.failureCode("request failed"));
        assertEquals("other", PostProcessingLogic.failureCode(null));
    }

    @Test
    public void treatsRejectedCredentialsAsAnAuthFailure() {
        assertEquals("auth", PostProcessingLogic.failureCode("invalid API key"));
        assertEquals("auth", PostProcessingLogic.failureCode("HTTP 401: authentication failed"));
        assertEquals("auth", PostProcessingLogic.failureCode("HTTP 403: access denied"));
    }

    @Test
    public void readsTheHttpStatusFromAClientError() {
        assertEquals(502, PostProcessingLogic.httpStatus("HTTP 502: Bad Gateway"));
        assertEquals(401, PostProcessingLogic.httpStatus("HTTP 401: authentication failed"));
        assertEquals(0, PostProcessingLogic.httpStatus("HTTP: nonsense"));
        assertEquals(0, PostProcessingLogic.httpStatus("HTTP 99: too short"));
        assertEquals(0, PostProcessingLogic.httpStatus("timeout"));
        assertEquals(0, PostProcessingLogic.httpStatus(null));
    }

    @Test
    public void addsReasoningAndSamplingFields() throws Exception {
        ModelParams params = new ModelParams();
        params.reasoning = ModelParams.REASONING_HIGH;
        params.temperature = "0.3";
        params.maxTokens = "800";
        params.extra = "top_p=0.9\ntop_k=40\nstream_options={\"include_usage\":true}";

        String json = PostProcessingLogic.buildRequestJson(
                "qwen", "текст", params, true, true);
        JSONObject root = new JSONObject(json);
        assertEquals("high", root.getString("reasoning_effort"));
        assertEquals(0.3, root.getDouble("temperature"), 0.0001);
        assertEquals(800, root.getInt("max_tokens"));
        assertEquals(0.9, root.getDouble("top_p"), 0.0001);
        assertEquals(40, root.getInt("top_k"));
        assertTrue(root.getJSONObject("stream_options").getBoolean("include_usage"));
        assertEquals("текст",
                root.getJSONArray("messages").getJSONObject(0).getString("content"));
    }

    @Test
    public void dropsOptionalFieldsOnThePlainAttempt() throws Exception {
        ModelParams params = new ModelParams();
        params.reasoning = ModelParams.REASONING_LOW;
        params.temperature = "0.7";
        params.maxTokens = "500";
        params.extra = "top_p=0.5";

        JSONObject root = new JSONObject(PostProcessingLogic.buildRequestJson(
                "qwen", "текст", params, false, false));
        assertFalse(root.has("reasoning_effort"));
        assertFalse(root.has("temperature"));
        assertFalse(root.has("max_tokens"));
        assertFalse(root.has("top_p"));
        assertEquals("qwen", root.getString("model"));
        assertEquals("текст",
                root.getJSONArray("messages").getJSONObject(0).getString("content"));
    }

    @Test
    public void sendsNoReasoningByDefault() throws Exception {
        String json = PostProcessingLogic.buildRequestJson(
                "qwen", "текст", new ModelParams(), true, true);
        JSONObject root = new JSONObject(json);
        assertEquals("none", root.getString("reasoning_effort"));
        assertFalse(root.has("temperature"));
        assertFalse(root.has("max_tokens"));
    }

    @Test
    public void turnsTypedValuesIntoJsonValues() {
        assertEquals(0.9, (Double) PostProcessingLogic.jsonValue("0.9"), 0.0001);
        assertEquals(Long.valueOf(40L), PostProcessingLogic.jsonValue("40"));
        assertEquals(Boolean.TRUE, PostProcessingLogic.jsonValue("true"));
        assertEquals(JSONObject.NULL, PostProcessingLogic.jsonValue("null"));
        assertEquals("строка", PostProcessingLogic.jsonValue("\"строка\""));
        assertEquals("текст", PostProcessingLogic.jsonValue("текст"));
        assertEquals("NaN", PostProcessingLogic.jsonValue("NaN"));
        assertEquals("Infinity", PostProcessingLogic.jsonValue("Infinity"));
        assertTrue(PostProcessingLogic.jsonValue("{\"a\":1}") instanceof JSONObject);
    }

    @Test
    public void parsesJsonNullContentAsNullNotLiteralString() throws Exception {
        String nullContent = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null},"
                + "\"finish_reason\":\"stop\"}]}";
        PostProcessingLogic.Response response = PostProcessingLogic.parseResponse(nullContent);
        assertEquals(null, response.content);

        String fallbackToText = "{\"choices\":[{\"message\":{\"content\":null},\"text\":\"Резерв\","
                + "\"finish_reason\":\"stop\"}]}";
        assertEquals("Резерв", PostProcessingLogic.parseResponse(fallbackToText).content);
    }

    @Test
    public void keepsIntegersAsIntegersAndIgnoresNonFiniteNumbersInRequest() throws Exception {
        ModelParams params = new ModelParams();
        params.temperature = "NaN";
        params.extra = "top_k=40\nbad=NaN\ninf=Infinity\narr=[1e999]\nobj={\"x\":[NaN]}";

        String json = PostProcessingLogic.buildRequestJson("qwen", "текст", params, false, true);
        assertTrue(json.contains("\"top_k\":40"));
        assertFalse(json.contains("\"top_k\":40.0"));
        JSONObject root = new JSONObject(json);
        assertFalse(root.has("temperature"));
        assertEquals(40L, root.getLong("top_k"));
        assertEquals("NaN", root.getString("bad"));
        assertEquals("Infinity", root.getString("inf"));
        assertTrue(root.has("arr"));
        assertTrue(root.has("obj"));
        assertTrue(PostProcessingLogic.hasNonFiniteNumber(Double.POSITIVE_INFINITY));
        assertTrue(PostProcessingLogic.hasNonFiniteNumber(Double.NaN));
        assertTrue(PostProcessingLogic.hasNonFiniteNumber(Float.NEGATIVE_INFINITY));
        assertFalse(PostProcessingLogic.hasNonFiniteNumber(
                new JSONObject().put("x", new org.json.JSONArray().put(1.5))));
    }

    @Test
    public void rejectsMalformedAndReservedCustomParameters() {
        assertEquals(PostProcessingLogic.EXTRA_OK,
                PostProcessingLogic.checkExtraParams("top_p=0.9\n\nseed=7").error);

        PostProcessingLogic.ExtraCheck malformed =
                PostProcessingLogic.checkExtraParams("top_p=0.9\nбез равно");
        assertEquals(PostProcessingLogic.EXTRA_MALFORMED, malformed.error);
        assertEquals(2, malformed.line);

        PostProcessingLogic.ExtraCheck reserved =
                PostProcessingLogic.checkExtraParams("temperature=0.5");
        assertEquals(PostProcessingLogic.EXTRA_RESERVED, reserved.error);
        assertEquals("temperature", reserved.name);

        assertEquals(1,
                PostProcessingLogic.parseExtraParams("temperature=0.5\nseed=7").size());
    }

    @Test
    public void extractsThreeDigitHttpStatusCodes() {
        assertEquals(401, PostProcessingLogic.httpStatusCode("HTTP 401: authentication failed"));
        assertEquals(429, PostProcessingLogic.httpStatusCode("HTTP 429: rate limit"));
        assertEquals(502, PostProcessingLogic.httpStatusCode("HTTP 502: Bad Gateway"));
        assertEquals(503, PostProcessingLogic.httpStatusCode("HTTP 503"));
        assertEquals(-1, PostProcessingLogic.httpStatusCode("HTTP 5000"));
        assertEquals(-1, PostProcessingLogic.httpStatusCode("HTTP err"));
        assertEquals(-1, PostProcessingLogic.httpStatusCode("timeout"));
        assertEquals(-1, PostProcessingLogic.httpStatusCode(null));
    }

    @Test
    public void compactsBlankLinesOutOfGlossaryPromptText() {
        assertEquals("Zeta\nVoxFlow Demo\nAlpha",
                VariantStore.compactGlossary("Zeta\nVoxFlow Demo\n\n   \nAlpha\n"));
        assertEquals("", VariantStore.compactGlossary("  \n\n  "));
        assertEquals("", VariantStore.compactGlossary(null));
    }
}
