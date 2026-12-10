package dev.voxflow.app;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DialogueLogicTest {

    @Test
    public void promptIncludesLanguagesGlossaryContextAndQuotedUtterance() {
        List<DialoguePrompt.ContextLine> history = Arrays.asList(
                new DialoguePrompt.ContextLine("ru-RU", "zh-CN", "Где выход?", "出口在哪里？"),
                new DialoguePrompt.ContextLine("zh-CN", "ru-RU", "前面左转。", "Прямо и налево.")
        );
        String template = DialoguePrompt.buildTemplate(
                "ru-RU", "zh-CN", history, "Reference terms:\nVoxFlow");
        String filled = PostProcessingLogic.fillPrompt(
                template, DialoguePrompt.quoteUtterance("Не добавляйте кинзу, 2 порции"));

        assertTrue(filled.contains("Reference terms:\nVoxFlow"));
        assertTrue(filled.contains("Russian"));
        assertTrue(filled.contains("Simplified Chinese"));
        assertTrue(filled.contains("Recent conversation context"));
        assertTrue(filled.contains("\"Где выход?\""));
        assertTrue(filled.contains("\"Не добавляйте кинзу, 2 порции\""));
        assertFalse(filled.contains(PostProcessingLogic.PLACEHOLDER));
    }

    @Test
    public void promptCapsContextToLastThreeTurns() {
        List<DialoguePrompt.ContextLine> history = Arrays.asList(
                new DialoguePrompt.ContextLine("ru-RU", "zh-CN", "Turn1", "T1"),
                new DialoguePrompt.ContextLine("zh-CN", "ru-RU", "Turn2", "T2"),
                new DialoguePrompt.ContextLine("ru-RU", "zh-CN", "Turn3", "T3"),
                new DialoguePrompt.ContextLine("zh-CN", "ru-RU", "Turn4", "T4"),
                new DialoguePrompt.ContextLine("ru-RU", "zh-CN", "Turn5", "T5")
        );
        String template = DialoguePrompt.buildTemplate("ru-RU", "zh-CN", history, "");
        assertFalse(template.contains("Turn1"));
        assertFalse(template.contains("Turn2"));
        assertTrue(template.contains("Turn3"));
        assertTrue(template.contains("Turn4"));
        assertTrue(template.contains("Turn5"));
    }

    @Test
    public void cleanTranslationStripsOuterQuotes() {
        assertEquals("你好", DialoguePrompt.cleanTranslation("  \"你好\"  "));
        assertEquals("Привет", DialoguePrompt.cleanTranslation("«Привет»"));
        assertEquals("Он сказал \"да\"", DialoguePrompt.cleanTranslation("Он сказал \"да\""));
    }

    @Test
    public void autoResolvesBestModelsAndDetectsZeroReloadPairs() {
        DialogueSettings.InstalledModel gigaStream = new DialogueSettings.InstalledModel(
                DialogueSettings.MODEL_STREAMING, "GigaAM v4 RNN-T",
                "VoxFlow_GigaAM-v4_stream-320-int8.zip", true, "ru");
        DialogueSettings.InstalledModel senseVoice = new DialogueSettings.InstalledModel(
                "SenseVoiceSmall-Q8_0.gguf", "SenseVoice Small",
                "SenseVoiceSmall-Q8_0.gguf", false, "asia");
        DialogueSettings.InstalledModel parakeet = new DialogueSettings.InstalledModel(
                "parakeet-tdt_ctc-110m-Q8_0.gguf", "Parakeet TDT 110M",
                "parakeet-tdt_ctc-110m-Q8_0.gguf", false, "en");
        DialogueSettings.InstalledModel qwen = new DialogueSettings.InstalledModel(
                "Qwen3-ASR-0.6B-Q5_K_M.gguf", "Qwen3-ASR 0.6B",
                "Qwen3-ASR-0.6B-Q5_K_M.gguf", false, "qwen30");

        List<DialogueSettings.InstalledModel> dual = Arrays.asList(gigaStream, senseVoice, parakeet);
        DialogueSettings.InstalledModel ru = DialogueSettings.resolveModel(dual, "ru-RU", "");
        DialogueSettings.InstalledModel zh = DialogueSettings.resolveModel(dual, "zh-CN", "");
        DialogueSettings.InstalledModel en = DialogueSettings.resolveModel(dual, "en-US", "");

        assertNotNull(ru);
        assertNotNull(zh);
        assertNotNull(en);
        assertEquals(gigaStream.key, ru.key);
        assertEquals(senseVoice.key, zh.key);
        assertEquals(parakeet.key, en.key);

        // Streaming ONNX + Offline GGUF = zero reload!
        assertTrue(DialogueSettings.isZeroReloadPair(gigaStream, senseVoice));
        // Single shared Qwen3-ASR GGUF = zero reload (in-place language switch)!
        assertTrue(DialogueSettings.isZeroReloadPair(qwen, qwen));
        // Two different GGUF models = reload on switch!
        assertFalse(DialogueSettings.isZeroReloadPair(parakeet, senseVoice));
        assertEquals("GigaAM v4 + SenseVoice", DialogueSettings.pairSummary(gigaStream, senseVoice));
        assertEquals("Qwen3-ASR", DialogueSettings.pairSummary(qwen, qwen));

        // Explicit user preference overrides auto-selection when installed.
        DialogueSettings.InstalledModel explicit = DialogueSettings.resolveModel(
                Arrays.asList(gigaStream, qwen), "ru-RU", qwen.key);
        assertNotNull(explicit);
        assertEquals(qwen.key, explicit.key);

        // Missing preference gracefully falls back to auto.
        DialogueSettings.InstalledModel fallback = DialogueSettings.resolveModel(
                Collections.singletonList(qwen), "zh-CN", "deleted.gguf");
        assertNotNull(fallback);
        assertEquals(qwen.key, fallback.key);
    }

    @Test
    public void recommendsCompactDownloadAndMapsCatalogFilterAndTtsLocale() {
        ModelCatalog.Entry senseEntry = new ModelCatalog.Entry(
                "sensevoice-small", "SenseVoice Small", "SenseVoiceSmall-Q8_0.gguf",
                253_000_000L, "0", "https://example.invalid/sense.gguf",
                "FunAudioLLM", "MIT", "https://example.invalid/license",
                "asia", true, Collections.emptyMap(), Collections.emptyList());
        ModelCatalog.Entry parakeetEntry = new ModelCatalog.Entry(
                "parakeet-tdt-110m", "Parakeet TDT 110M", "parakeet-tdt_ctc-110m-Q8_0.gguf",
                122_000_000L, "0", "https://example.invalid/parakeet.gguf",
                "NVIDIA", "CC-BY-4.0", "https://example.invalid/license",
                "en", true, Collections.emptyMap(), Collections.emptyList());
        List<ModelCatalog.Entry> catalog = Arrays.asList(senseEntry, parakeetEntry);

        DialogueSettings.InstalledModel qwenInstalled = new DialogueSettings.InstalledModel(
                "Qwen3-ASR-0.6B-Q5_K_M.gguf", "Qwen3-ASR 0.6B",
                "Qwen3-ASR-0.6B-Q5_K_M.gguf", false, "qwen30");
        DialogueSettings.InstalledModel senseInstalled = new DialogueSettings.InstalledModel(
                "SenseVoiceSmall-Q8_0.gguf", "SenseVoice Small",
                "SenseVoiceSmall-Q8_0.gguf", false, "asia");

        // When only Qwen is installed, SenseVoice Small is recommended for Chinese.
        ModelCatalog.Entry recZh = DialogueSettings.recommendedDownload(
                catalog, Collections.singletonList(qwenInstalled), "zh-CN");
        assertNotNull(recZh);
        assertEquals("sensevoice-small", recZh.id);

        // Once SenseVoice Small is installed, no redundant download prompt is shown.
        assertNull(DialogueSettings.recommendedDownload(
                catalog, Arrays.asList(qwenInstalled, senseInstalled), "zh-CN"));

        // Catalog filter mapping routes straight to the right chip.
        assertEquals(ModelCatalog.FILTER_ASIA, DialogueSettings.catalogFilterForLanguage("zh-CN"));
        assertEquals(ModelCatalog.FILTER_EN, DialogueSettings.catalogFilterForLanguage("en-US"));
        assertEquals(ModelCatalog.FILTER_RU, DialogueSettings.catalogFilterForLanguage("ru-RU"));
        assertEquals(ModelCatalog.FILTER_MULTI, DialogueSettings.catalogFilterForLanguage("es-ES"));

        // TTS locale resolution maps Chinese and Russian cleanly.
        assertEquals(java.util.Locale.SIMPLIFIED_CHINESE, DialogueTts.resolveLocale("zh-CN"));
        assertEquals("ru", DialogueTts.resolveLocale("ru-RU").getLanguage());

        // Symmetric bilingual button labels (native + partner's translation).
        assertEquals("Русский", DialogueSettings.nativeName("ru-RU"));
        assertEquals("中文", DialogueSettings.nativeName("zh-CN"));
        assertEquals("Китайский", DialogueSettings.translatedName("zh-CN", "ru-RU"));
        String ruInZh = DialogueSettings.translatedName("ru-RU", "zh-CN");
        assertTrue("Expected Chinese name for Russian, got: " + ruInZh,
                "俄语".equals(ruInZh) || "俄文".equals(ruInZh));
        assertEquals("Russian", DialogueSettings.translatedName("ru-RU", "en-US"));
        assertEquals("Английский", DialogueSettings.translatedName("en-US", "ru-RU"));
        assertEquals("", DialogueSettings.translatedName("ru-RU", "ru-RU"));

        // Honest language-model compatibility: incompatible models are NOT auto-selected.
        DialogueSettings.InstalledModel gigaStream = new DialogueSettings.InstalledModel(
                DialogueSettings.MODEL_STREAMING, "GigaAM v4 RNN-T",
                "VoxFlow_GigaAM-v4_stream-320-int8.zip", true, "ru");
        List<DialogueSettings.InstalledModel> ruAndAsia = Arrays.asList(gigaStream, senseInstalled);
        assertTrue(DialogueSettings.hasCompatibleInstalledModel(ruAndAsia, "ru-RU"));
        assertTrue(DialogueSettings.hasCompatibleInstalledModel(ruAndAsia, "zh-CN"));
        assertTrue(DialogueSettings.hasCompatibleInstalledModel(ruAndAsia, "en-US"));
        assertFalse(DialogueSettings.hasCompatibleInstalledModel(ruAndAsia, "es-ES"));
        assertNull(DialogueSettings.resolveModel(ruAndAsia, "es-ES", DialogueSettings.MODEL_AUTO));

        // Downloadable list surfaces compatible un-installed models ordered best-first.
        ModelCatalog.Entry qwenEntry = new ModelCatalog.Entry(
                "qwen3-asr-0.6b", "Qwen3-ASR 0.6B", "Qwen3-ASR-0.6B-Q5_K_M.gguf",
                645_000_000L, "0", "https://example.invalid/qwen.gguf",
                "Qwen", "Apache 2.0", "https://example.invalid/license",
                "qwen30", true, Collections.emptyMap(), Collections.emptyList());
        List<ModelCatalog.Entry> fullCatalog = Arrays.asList(senseEntry, parakeetEntry, qwenEntry);
        List<ModelCatalog.Entry> forZh = DialogueSettings.compatibleDownloadableModels(
                fullCatalog, Collections.singletonList(gigaStream), "zh-CN", true);
        assertEquals(2, forZh.size());
        assertEquals("sensevoice-small", forZh.get(0).id);
        assertEquals("qwen3-asr-0.6b", forZh.get(1).id);

        List<ModelCatalog.Entry> forEs = DialogueSettings.compatibleDownloadableModels(
                fullCatalog, ruAndAsia, "es-ES", true);
        assertEquals(1, forEs.size());
        assertEquals("qwen3-asr-0.6b", forEs.get(0).id);
    }
}
