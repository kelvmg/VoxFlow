package dev.voxflow.app;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Direct JVM seam tests for {@link AiExecutionGateway} using an in-memory
 * {@link AiExecutionGateway.SettingsStore} adapter and a deterministic mock
 * {@link AiExecutionGateway.Transport} adapter.
 */
public class AiExecutionGatewayTest {

    private static final class InMemorySettingsStore implements AiExecutionGateway.SettingsStore {
        String endpoint = "https://api.example.invalid/v1";
        String model = "synth-model";
        String apiKey = "synth-key";
        int timeoutMs = 15_000;
        ModelParams modelParams = new ModelParams();
        String defaultPrompt = "Clean: ${output}";
        String glossaryPrefix = "";
        int glossaryCount = 0;
        boolean revocationUnsettled = false;
        long globalRevocationEpoch = 1L;
        long consentEpoch = 1L;
        boolean keyboardProcessingEnabled = false;
        boolean translationEnabled = false;
        long translationEpoch = 1L;
        String selectedTranslationLanguage = TranslationSettings.ORIGINAL;
        boolean failConsentPersist = false;
        final Map<AiExecutionGateway.ConsentScope, String> consents =
                new EnumMap<>(AiExecutionGateway.ConsentScope.class);

        void revokeAll() {
            consents.clear();
            keyboardProcessingEnabled = false;
            translationEnabled = false;
            consentEpoch++;
            globalRevocationEpoch++;
            translationEpoch++;
        }

        void changeModel(String nextModel) {
            model = nextModel;
            revokeAll();
        }

        @Override public boolean isConfigured() {
            return !PostProcessingSettings.hostOf(endpoint).isEmpty() && !model.trim().isEmpty();
        }
        @Override public String getEndpoint() { return endpoint; }
        @Override public String getModel() { return model; }
        @Override public String getDisplayHost() { return PostProcessingSettings.hostOf(endpoint); }
        @Override public String getRecipientKey() {
            return PostProcessingSettings.recipientKeyFor(endpoint, model);
        }
        int apiKeyReadCount = 0;

        @Override public String getApiKeyFor(String ep) {
            apiKeyReadCount++;
            return endpoint.equals(ep) ? apiKey : "";
        }
        @Override public int getTimeoutMs() { return timeoutMs; }
        @Override public ModelParams getModelParams(String ep, String m) { return modelParams.copy(); }
        @Override public String getDefaultPrompt() { return defaultPrompt; }
        @Override public String getPromptForVariantIndex(int idx) { return "Variant " + idx + ": ${output}"; }
        @Override public String getGlossaryPrefix() { return glossaryPrefix; }
        @Override public int getGlossaryCount() { return glossaryCount; }
        @Override public boolean isRevocationUnsettled() { return revocationUnsettled; }
        @Override public long getGlobalRevocationEpoch() { return globalRevocationEpoch; }
        @Override public long getConsentEpoch() { return consentEpoch; }
        @Override public boolean isKeyboardProcessingEnabled() { return !revocationUnsettled && keyboardProcessingEnabled; }
        @Override public boolean isTranslationFeatureEnabled() { return translationEnabled; }
        @Override public long getTranslationEpoch() { return translationEpoch; }
        @Override public String getSelectedTranslationLanguage() { return selectedTranslationLanguage; }

        @Override
        public boolean hasScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
            if (revocationUnsettled || expectedRecipient == null || expectedRecipient.isEmpty()) return false;
            return expectedRecipient.equals(getRecipientKey())
                    && expectedRecipient.equals(consents.get(scope));
        }

        @Override
        public boolean recordScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
            if (revocationUnsettled || failConsentPersist) return false;
            if (expectedRecipient == null || !expectedRecipient.equals(getRecipientKey())) return false;
            consents.put(scope, expectedRecipient);
            return true;
        }
    }

    private interface CompleteHandler {
        OpenAiCompatibleClient.Result handle(String prompt, boolean withReasoning, boolean withOptional,
                                             OpenAiCompatibleClient.ConnectionSink sink);
    }

    private InMemorySettingsStore store;
    private ScheduledExecutorService watchdog;
    private AtomicLong fakeClock;
    private AtomicInteger completeCount;
    private AtomicInteger listModelsCount;
    private CompleteHandler completeHandler;
    private OpenAiCompatibleClient.Models nextModelsResult;
    private AiExecutionGateway gateway;

    @Before
    public void setUp() {
        store = new InMemorySettingsStore();
        watchdog = Executors.newSingleThreadScheduledExecutor();
        fakeClock = new AtomicLong(1_000_000L);
        completeCount = new AtomicInteger(0);
        listModelsCount = new AtomicInteger(0);
        completeHandler = (prompt, r, o, sink) -> OpenAiCompatibleClient.Result.ok("Cleaned text.");
        nextModelsResult = OpenAiCompatibleClient.Models.ok(Arrays.asList("model-a", "model-b"));

        AiExecutionGateway.Transport transport = new AiExecutionGateway.Transport() {
            @Override
            public OpenAiCompatibleClient.Result complete(String endpoint, String model, String apiKey,
                                                          String prompt, int timeoutMs, ModelParams params,
                                                          boolean withReasoning, boolean withOptional,
                                                          OpenAiCompatibleClient.ConnectionSink sink) {
                completeCount.incrementAndGet();
                return completeHandler.handle(prompt, withReasoning, withOptional, sink);
            }

            @Override
            public OpenAiCompatibleClient.Models listModels(String endpoint, String apiKey,
                                                            int timeoutMs,
                                                            OpenAiCompatibleClient.ConnectionSink sink) {
                listModelsCount.incrementAndGet();
                if (sink != null && sink.isCancelled()) {
                    return OpenAiCompatibleClient.Models.cancelled();
                }
                return nextModelsResult;
            }

            @Override
            public void abortAsync(HttpURLConnection connection) {}
        };

        gateway = new AiExecutionGateway(
                transport,
                store,
                Runnable::run,
                watchdog,
                Runnable::run,
                fakeClock::get);
    }

    @After
    public void tearDown() {
        watchdog.shutdownNow();
    }

    @Test
    public void persistentScopesAreIsolatedAndFailClosedUntilConfirmed() {
        AiExecutionGateway.ConsentCheck noteCheck = gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.NOTE_AI, "Summarize: ${output}", 90_000, true);
        assertTrue(noteCheck.needsConsent());
        assertEquals(90_000, noteCheck.timeoutMs());
        assertNull("Unconfirmed check must fail closed on authorizeExisting",
                gateway.authorizeExisting(noteCheck));

        PostProcessor.Config confirmed = gateway.confirmAndAuthorize(noteCheck);
        assertNotNull(confirmed);
        assertEquals(AiExecutionGateway.ConsentScope.NOTE_AI, confirmed.scope);

        // Next NOTE_AI prepare is immediately authorized, while RECORDING_AI & DIALOGUE_LIVE stay isolated.
        assertTrue(gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.NOTE_AI, "Clean: ${output}", 90_000, true).isAuthorized());
        assertTrue(gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.RECORDING_AI, "Summary: ${output}", 90_000, true).needsConsent());
        assertTrue(gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.DIALOGUE_LIVE, "Translate: ${output}", 0, false).needsConsent());
    }

    @Test
    public void dialogueSingleShotNeverAutoAuthorizesAndNeverPersistsConsent() {
        // Even with persistent DIALOGUE_LIVE consent already granted...
        AiExecutionGateway.ConsentCheck live = gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.DIALOGUE_LIVE, "T: ${output}", 0, false);
        assertNotNull(gateway.confirmAndAuthorize(live));
        assertTrue(store.hasScopeConsent(AiExecutionGateway.ConsentScope.DIALOGUE_LIVE, store.getRecipientKey()));

        // ...a pre-boundary / saved-history DIALOGUE_SINGLE_SHOT check ALWAYS requires explicit confirmation.
        AiExecutionGateway.ConsentCheck single = gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.DIALOGUE_SINGLE_SHOT, "T: ${output}", 0, false);
        assertTrue(single.needsConsent());
        assertNull(gateway.authorizeExisting(single));

        // Clear live consent and confirm single-shot: live consent must REMAIN unset.
        store.consents.remove(AiExecutionGateway.ConsentScope.DIALOGUE_LIVE);
        PostProcessor.Config singleCfg = gateway.confirmAndAuthorize(single);
        assertNotNull(singleCfg);
        assertFalse("Single-shot approval must never persist DIALOGUE_LIVE consent",
                store.hasScopeConsent(AiExecutionGateway.ConsentScope.DIALOGUE_LIVE, store.getRecipientKey()));
        assertTrue(gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.DIALOGUE_LIVE, "T: ${output}", 0, false).needsConsent());

        // Single-shot permit allows exactly one logical run (including internal 400/422 fallback),
        // and rejects any second reuse of the same Config with zero transport calls.
        store.modelParams = new ModelParams();
        store.modelParams.reasoning = ModelParams.REASONING_LOW;
        AiExecutionGateway.ConsentCheck singleWithParams = gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.DIALOGUE_SINGLE_SHOT, "T: ${output}", 0, false);
        PostProcessor.Config oneShotCfg = gateway.confirmAndAuthorize(singleWithParams);
        assertNotNull(oneShotCfg);
        assertNull("Re-confirming the same single-shot ConsentCheck must fail closed",
                gateway.confirmAndAuthorize(singleWithParams));

        completeHandler = (prompt, withReasoning, withOptional, sink) -> {
            if (withReasoning) {
                return OpenAiCompatibleClient.Result.error("unknown field reasoning_effort", 400);
            }
            return OpenAiCompatibleClient.Result.ok("Translated once.");
        };

        AtomicReference<String> firstText = new AtomicReference<>();
        AtomicReference<String> firstErr = new AtomicReference<>();
        gateway.run("фраза", oneShotCfg, true, true, (t, e) -> {
            firstText.set(t);
            firstErr.set(e);
        });
        assertEquals("Translated once.", firstText.get());
        assertNull(firstErr.get());
        assertEquals("Internal 400 fallback belongs to the single logical run", 2, completeCount.get());

        // Replaying the same single-shot Config a second time must fail closed with 0 extra transport calls.
        AtomicReference<String> replayText = new AtomicReference<>("sentinel");
        AtomicReference<String> replayErr = new AtomicReference<>();
        gateway.run("другая фраза", oneShotCfg, true, true, (t, e) -> {
            replayText.set(t);
            replayErr.set(e);
        });
        assertNull(replayText.get());
        assertEquals("disabled", replayErr.get());
        assertEquals("Replay of single-shot Config must not hit transport", 2, completeCount.get());

        // Constructing a DIALOGUE_SINGLE_SHOT Config directly (bypassing confirmAndAuthorize)
        // never receives a permit and must fail closed with 0 transport calls.
        PostProcessor.Config unpermitted = new PostProcessor.Config(
                null, true, store.endpoint, store.model, store.apiKey, "T: ${output}", 15_000,
                null, 0L, store.globalRevocationEpoch, 0L, "", "",
                AiExecutionGateway.ConsentScope.DIALOGUE_SINGLE_SHOT, null);
        assertFalse(unpermitted.hasSingleShotPermit());
        assertTrue(gateway.isConsentWithdrawn(unpermitted));
        AtomicReference<String> unpermErr = new AtomicReference<>();
        gateway.run("фраза", unpermitted, true, true, (t, e) -> unpermErr.set(e));
        assertEquals("disabled", unpermErr.get());
        assertEquals(2, completeCount.get());
    }

    @Test
    public void recipientChangeOrUnsettledRevocationBlocksConfirmAndInFlightDelivery() {
        AiExecutionGateway.ConsentCheck check = gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.RECORDING_AI, "Summary: ${output}", 90_000, true);
        assertTrue(check.needsConsent());

        // Model changes while the disclosure dialog is open.
        store.changeModel("other-model");
        assertNull("Confirm must abort if model changed while dialog was open",
                gateway.confirmAndAuthorize(check));
        assertEquals(0, completeCount.get());

        // Re-prepare for new model, confirm, then revoke in flight during transport.complete().
        AiExecutionGateway.ConsentCheck fresh = gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.RECORDING_AI, "Summary: ${output}", 90_000, true);
        PostProcessor.Config cfg = gateway.confirmAndAuthorize(fresh);
        assertNotNull(cfg);

        completeHandler = (prompt, r, o, sink) -> {
            assertFalse(sink.isCancelled());
            // Revoke ONLY recording scope consent mid-flight (even without global epoch change).
            store.consents.remove(AiExecutionGateway.ConsentScope.RECORDING_AI);
            assertTrue("Socket sink must observe scope-consent withdrawal for RECORDING_AI",
                    sink.isCancelled());
            return OpenAiCompatibleClient.Result.cancelled();
        };

        AtomicReference<String> gotText = new AtomicReference<>("sentinel");
        AtomicReference<String> gotError = new AtomicReference<>();
        gateway.run("Синтетический текст записи.", cfg, true, true, (t, e) -> {
            gotText.set(t);
            gotError.set(e);
        });
        assertNull(gotText.get());
        assertEquals("disabled", gotError.get());

        // Fail-closed when revocation commit failed on disk.
        store.consents.put(AiExecutionGateway.ConsentScope.NOTE_AI, store.getRecipientKey());
        store.revocationUnsettled = true;
        AiExecutionGateway.ConsentCheck blocked = gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.NOTE_AI, "Note: ${output}", 90_000, true);
        assertTrue(blocked.needsConsent());
        assertNull(gateway.confirmAndAuthorize(blocked));
    }

    @Test
    public void optionalFieldRejectionsFallbackStepwiseWhileUnrelated400StopsImmediately() {
        store.keyboardProcessingEnabled = true;
        store.consents.put(AiExecutionGateway.ConsentScope.KEYBOARD_STYLE, store.getRecipientKey());
        ModelParams mp = new ModelParams();
        mp.reasoning = ModelParams.REASONING_LOW;
        mp.temperature = "0.2";
        mp.maxTokens = "256";
        mp.extra = "top_p=0.9";
        store.modelParams = mp;
        PostProcessor.Config cfg = gateway.freezeKeyboardConfig(15_000, null, null, false);

        List<String> attempts = new ArrayList<>();
        completeHandler = (prompt, withReasoning, withOptional, sink) -> {
            attempts.add(withReasoning + ":" + withOptional);
            if (withReasoning) {
                return OpenAiCompatibleClient.Result.error("unknown field reasoning_effort", 400);
            }
            if (withOptional) {
                return OpenAiCompatibleClient.Result.error("unsupported parameter temperature", 422);
            }
            return OpenAiCompatibleClient.Result.ok("Аня, встреча 15 мая.");
        };

        AtomicReference<String> outText = new AtomicReference<>();
        AtomicReference<String> outErr = new AtomicReference<>();
        gateway.run("аня встреча 15 мая", cfg, true, true, (t, e) -> {
            outText.set(t);
            outErr.set(e);
        });

        assertEquals(Arrays.asList("true:true", "false:true", "false:false"), attempts);
        assertEquals("Аня, встреча 15 мая.", outText.get());
        assertNull(outErr.get());

        // Unrelated HTTP 400 (e.g. bad model) must NOT burn extra retries.
        attempts.clear();
        completeHandler = (prompt, withReasoning, withOptional, sink) -> {
            attempts.add(withReasoning + ":" + withOptional);
            return OpenAiCompatibleClient.Result.error("model not found", 400);
        };
        gateway.run("аня встреча 15 мая", cfg, true, true, (t, e) -> {
            outText.set(t);
            outErr.set(e);
        });
        assertEquals(1, attempts.size());
        assertEquals("model not found", outErr.get());
    }

    @Test
    public void translationChainingDegradesGracefullyWhenTranslationWithdrawnMidFlight() {
        store.keyboardProcessingEnabled = true;
        store.translationEnabled = true;
        store.selectedTranslationLanguage = TranslationSettings.ENGLISH;
        store.consents.put(AiExecutionGateway.ConsentScope.KEYBOARD_STYLE, store.getRecipientKey());
        store.consents.put(AiExecutionGateway.ConsentScope.KEYBOARD_TRANSLATION, store.getRecipientKey());
        PostProcessor.Config cfg = gateway.freezeKeyboardConfig(15_000, null, null, false);
        assertEquals(TranslationSettings.ENGLISH, cfg.targetLanguage);

        // Withdraw translation consent during the style call: second HTTP call must NEVER happen.
        completeHandler = (prompt, r, o, sink) -> {
            store.translationEnabled = false;
            store.translationEpoch++;
            return OpenAiCompatibleClient.Result.ok("Аня, не переноси встречу на 15 мая.");
        };

        AtomicReference<String> outText = new AtomicReference<>();
        AtomicReference<String> outErr = new AtomicReference<>("sentinel");
        gateway.run("аня не переноси встречу на 15 мая", cfg, false, true, (t, e) -> {
            outText.set(t);
            outErr.set(e);
        });

        assertEquals(1, completeCount.get());
        assertEquals("Аня, не переноси встречу на 15 мая.", outText.get());
        assertNull("Withdrawn translation must cleanly return styled text without error", outErr.get());
    }

    @Test
    public void listModelsRespectsConsentRequirementAndExplicitUserTestBypass() {
        AtomicReference<List<String>> models = new AtomicReference<>();
        AtomicReference<String> err = new AtomicReference<>();

        // Keyboard-gated model list refuses when dictation processing is OFF.
        gateway.listModels(true, (m, e) -> {
            models.set(m);
            err.set(e);
        });
        assertNull(models.get());
        assertEquals("disabled", err.get());
        assertEquals(0, listModelsCount.get());

        // Explicit user connection test runs even while dictation processing is OFF and model is empty.
        store.model = "";
        gateway.listModels(false, (m, e) -> {
            models.set(m);
            err.set(e);
        });
        assertEquals(Arrays.asList("model-a", "model-b"), models.get());
        assertNull(err.get());
        assertEquals(1, listModelsCount.get());

        // Explicit user connection test must STILL fail closed when revocationUnsettled is true.
        store.revocationUnsettled = true;
        models.set(Arrays.asList("stale"));
        err.set(null);
        gateway.listModels(false, (m, e) -> {
            models.set(m);
            err.set(e);
        });
        assertNull(models.get());
        assertEquals("disabled", err.get());
        assertEquals("revocationUnsettled must block explicit listModels", 1, listModelsCount.get());

        // Mid-flight host change or global revocation epoch bump must also drop explicit listModels.
        store.revocationUnsettled = false;
        AiExecutionGateway midFlightGw = new AiExecutionGateway(
                new AiExecutionGateway.Transport() {
                    @Override public OpenAiCompatibleClient.Result complete(
                            String ep, String m, String k, String p, int t, ModelParams mp,
                            boolean r, boolean o, OpenAiCompatibleClient.ConnectionSink sink) {
                        return OpenAiCompatibleClient.Result.cancelled();
                    }
                    @Override public OpenAiCompatibleClient.Models listModels(
                            String ep, String k, int t, OpenAiCompatibleClient.ConnectionSink sink) {
                        assertFalse(sink.isCancelled());
                        store.globalRevocationEpoch++;
                        assertTrue("listModels sink must observe global revocation epoch change",
                                sink.isCancelled());
                        return OpenAiCompatibleClient.Models.cancelled();
                    }
                    @Override public void abortAsync(HttpURLConnection c) {}
                },
                store,
                Runnable::run,
                watchdog,
                Runnable::run,
                fakeClock::get);
        midFlightGw.listModels(false, (m, e) -> {
            models.set(m);
            err.set(e);
        });
        assertNull(models.get());
        assertEquals("disabled", err.get());

        // R2-02: listModels must NOT read the API key on the calling (main) thread;
        // it must defer Keystore/key access to the worker thread after authorization checks.
        List<Runnable> queued = new ArrayList<>();
        store.apiKeyReadCount = 0;
        AiExecutionGateway deferredGw = new AiExecutionGateway(
                new AiExecutionGateway.Transport() {
                    @Override public OpenAiCompatibleClient.Result complete(
                            String ep, String m, String k, String p, int t, ModelParams mp,
                            boolean r, boolean o, OpenAiCompatibleClient.ConnectionSink sink) {
                        return OpenAiCompatibleClient.Result.cancelled();
                    }
                    @Override public OpenAiCompatibleClient.Models listModels(
                            String ep, String k, int t, OpenAiCompatibleClient.ConnectionSink sink) {
                        return OpenAiCompatibleClient.Models.ok(Arrays.asList("model-a"));
                    }
                    @Override public void abortAsync(HttpURLConnection c) {}
                },
                store,
                queued::add,
                watchdog,
                Runnable::run,
                fakeClock::get);
        deferredGw.listModels(false, (m, e) -> {});
        assertEquals("API key must not be decrypted on calling thread", 0, store.apiKeyReadCount);
        assertEquals(1, queued.size());
        queued.remove(0).run();
        assertEquals("API key should be read once on worker thread", 1, store.apiKeyReadCount);
    }

    @Test
    public void forAppAndImeControllerStaySafeOnUnattachedContextWrapper() {
        // Simulates Service / InputMethodService field initialization before attachBaseContext().
        android.content.Context unattached = new android.content.ContextWrapper(null);
        AiExecutionGateway lazyGateway = AiExecutionGateway.forApp(unattached);
        assertNotNull(lazyGateway);
        ImePostProcessingController ctrl = ImePostProcessingController.forContext(unattached);
        assertNotNull(ctrl);
    }

    @Test
    public void watchdogTimeoutDeliversOnceAndSuppressesLateResponse() throws Exception {
        store.keyboardProcessingEnabled = true;
        store.consents.put(AiExecutionGateway.ConsentScope.KEYBOARD_STYLE, store.getRecipientKey());
        PostProcessor.Config cfg = gateway.freezeKeyboardConfig(60, null, null, false);

        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch delivered = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger callbackCount = new AtomicInteger(0);
        AtomicReference<String> outErr = new AtomicReference<>();

        java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            AiExecutionGateway asyncGateway = new AiExecutionGateway(
                    new AiExecutionGateway.Transport() {
                        @Override
                        public OpenAiCompatibleClient.Result complete(String endpoint, String model, String apiKey,
                                                                      String prompt, int timeoutMs, ModelParams params,
                                                                      boolean withReasoning, boolean withOptional,
                                                                      OpenAiCompatibleClient.ConnectionSink sink) {
                            entered.countDown();
                            try {
                                release.await(2, java.util.concurrent.TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            return OpenAiCompatibleClient.Result.ok("Late answer");
                        }

                        @Override
                        public OpenAiCompatibleClient.Models listModels(String endpoint, String apiKey,
                                                                        int timeoutMs,
                                                                        OpenAiCompatibleClient.ConnectionSink sink) {
                            return OpenAiCompatibleClient.Models.ok(Arrays.asList());
                        }

                        @Override
                        public void abortAsync(HttpURLConnection connection) {}
                    },
                    store,
                    worker,
                    watchdog,
                    Runnable::run,
                    System::currentTimeMillis);

            asyncGateway.run("проверка таймаута", cfg, true, true, (t, e) -> {
                callbackCount.incrementAndGet();
                outErr.set(e);
                delivered.countDown();
            });
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(delivered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            release.countDown();
            worker.shutdown();
            assertTrue(worker.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS));

            assertEquals("timeout", outErr.get());
            assertEquals("Watchdog timeout must deliver exactly once", 1, callbackCount.get());
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }
}
