package dev.voxflow.app;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Direct JVM seam tests for {@link DialogueSession}, replacing private
 * reflection tests on {@link DialogueActivity}.
 */
public class DialogueSessionTest {

    private static final class FakeStore implements AiExecutionGateway.SettingsStore {
        String endpoint = "https://api.example.invalid/v1";
        String model = "synth-model";
        long revEpoch = 1L;
        final Map<AiExecutionGateway.ConsentScope, String> consents =
                new EnumMap<>(AiExecutionGateway.ConsentScope.class);

        @Override public boolean isConfigured() { return true; }
        @Override public String getEndpoint() { return endpoint; }
        @Override public String getModel() { return model; }
        @Override public String getDisplayHost() { return "api.example.invalid"; }
        @Override public String getRecipientKey() { return "api.example.invalid|" + model; }
        @Override public String getApiKeyFor(String ep) { return "k"; }
        @Override public int getTimeoutMs() { return 15_000; }
        @Override public ModelParams getModelParams(String ep, String m) { return new ModelParams(); }
        @Override public String getDefaultPrompt() { return "${output}"; }
        @Override public String getPromptForVariantIndex(int idx) { return "${output}"; }
        @Override public String getGlossaryPrefix() { return ""; }
        @Override public int getGlossaryCount() { return 0; }
        @Override public boolean isRevocationUnsettled() { return false; }
        @Override public long getGlobalRevocationEpoch() { return revEpoch; }
        @Override public long getConsentEpoch() { return 1L; }
        @Override public boolean isKeyboardProcessingEnabled() { return false; }
        @Override public boolean isTranslationFeatureEnabled() { return false; }
        @Override public long getTranslationEpoch() { return 1L; }
        @Override public String getSelectedTranslationLanguage() { return ""; }
        @Override public boolean hasScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
            return expectedRecipient.equals(getRecipientKey()) && expectedRecipient.equals(consents.get(scope));
        }
        @Override public boolean recordScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
            consents.put(scope, expectedRecipient);
            return true;
        }
    }

    private FakeStore store;
    private ScheduledExecutorService watchdog;
    private List<Runnable> pendingWork;
    private OpenAiCompatibleClient.Result nextTransportResult;
    private AtomicInteger transportCalls;
    private AiExecutionGateway gateway;
    private DialogueSession session;

    @Before
    public void setUp() {
        store = new FakeStore();
        watchdog = Executors.newSingleThreadScheduledExecutor();
        pendingWork = new ArrayList<>();
        nextTransportResult = OpenAiCompatibleClient.Result.ok("Hello");
        transportCalls = new AtomicInteger(0);

        gateway = new AiExecutionGateway(
                new AiExecutionGateway.Transport() {
                    @Override
                    public OpenAiCompatibleClient.Result complete(String endpoint, String model, String apiKey,
                                                                  String prompt, int timeoutMs, ModelParams params,
                                                                  boolean withReasoning, boolean withOptional,
                                                                  OpenAiCompatibleClient.ConnectionSink sink) {
                        transportCalls.incrementAndGet();
                        if (sink != null && sink.isCancelled()) {
                            return OpenAiCompatibleClient.Result.cancelled();
                        }
                        return nextTransportResult;
                    }

                    @Override
                    public OpenAiCompatibleClient.Models listModels(String endpoint, String apiKey,
                                                                    int timeoutMs,
                                                                    OpenAiCompatibleClient.ConnectionSink sink) {
                        return OpenAiCompatibleClient.Models.ok(Collections.emptyList());
                    }

                    @Override
                    public void abortAsync(HttpURLConnection connection) {}
                },
                store,
                pendingWork::add,
                watchdog,
                Runnable::run,
                System::currentTimeMillis);

        session = new DialogueSession();
        session.setLanguages("ru", "en");
    }

    @After
    public void tearDown() {
        watchdog.shutdownNow();
    }

    @Test
    public void cancelClearsTurnTranslatingAndBlocksRetryDuringActiveRecording() {
        DialogueTurn turn = session.addSyntheticTurn(true, "Привет", "", null, false);
        AiExecutionGateway.ConsentCheck check = session.prepareLiveTranslation(gateway, turn, "");
        PostProcessor.Config cfg = gateway.confirmAndAuthorize(check);
        assertNotNull(cfg);

        DialogueSession.TranslationListener noopListener = new DialogueSession.TranslationListener() {
            @Override public void onStateChanged(boolean rerenderTurns) {}
            @Override public void onTranslationSuccess(DialogueTurn t, boolean shouldAutoSpeak) {}
            @Override public void onTranslationFailed(DialogueTurn t, String rawError, int timeoutMs) {}
            @Override public void onConsentAborted() {}
        };

        // Start translation, verify in-flight state, then cancel (B-01).
        assertTrue(session.beginTranslation(turn, gateway, cfg, noopListener));
        assertTrue(session.isTranslating());
        assertTrue(turn.translating);
        assertTrue("cancelActiveSession must report turnsChanged", session.cancelActiveSession());
        assertFalse("cancelActiveSession must clear turn.translating", turn.translating);
        assertFalse(session.isTranslating());

        // Stale pending worker from cancelled translation must not apply.
        pendingWork.remove(0).run();
        assertFalse(turn.hasTranslation());

        // Start recording on Side B, then attempt retry on Side A turn (B-03).
        int capId = session.beginRecording(false, false);
        assertTrue(capId > 0);
        assertFalse(session.isActiveSideA());
        assertFalse("Retry must be rejected while recording",
                session.beginTranslation(turn, gateway, cfg, noopListener));
        assertFalse("activeSideA must remain Side B", session.isActiveSideA());
        assertFalse("translating must stay false while recording", session.isTranslating());
        assertTrue(pendingWork.isEmpty());
    }

    @Test
    public void streamingDeltasUpdateInPlaceAndIgnoreStaleCaptureIds() {
        int cap1 = session.beginRecording(true, true);
        DialogueSession.StreamingOutcome first = session.onStreamingResult(cap1, "Начало", false, false);
        assertEquals(DialogueSession.StreamingAction.DELTA_ADDED_NEW_TURN, first.action);
        assertEquals(1, session.getTurns().size());

        DialogueSession.StreamingOutcome second = session.onStreamingResult(cap1, "Начало и конец", false, false);
        assertEquals(DialogueSession.StreamingAction.DELTA_UPDATED_IN_PLACE, second.action);
        assertEquals(1, session.getTurns().size());
        assertEquals("Начало и конец", session.getTurns().get(0).originalText);

        // Stale capture ID is ignored cleanly.
        DialogueSession.StreamingOutcome stale = session.onStreamingResult(cap1 - 1, "Шум", true, false);
        assertEquals(DialogueSession.StreamingAction.IGNORED, stale.action);

        DialogueSession.StreamingOutcome fin = session.onStreamingResult(cap1, "Не переноси встречу.", true, false);
        assertEquals(DialogueSession.StreamingAction.FINAL_NEEDS_TRANSLATION, fin.action);
        assertFalse("Updating an existing streaming turn must keep createdNewTurn=false", fin.createdNewTurn);
        assertNotNull(fin.turn);
        assertEquals("Не переноси встречу.", fin.turn.originalText);
        assertFalse(session.isRecording());
        assertNull(session.getLiveStreamingTurn());

        // Duplicate final result or late delta with the finished captureId must be ignored.
        DialogueSession.StreamingOutcome dupFinal = session.onStreamingResult(cap1, "Дубль", true, false);
        assertEquals(DialogueSession.StreamingAction.IGNORED, dupFinal.action);
        DialogueSession.StreamingOutcome lateDelta = session.onStreamingResult(cap1, "Поздний текст", false, false);
        assertEquals(DialogueSession.StreamingAction.IGNORED, lateDelta.action);
        assertEquals(1, session.getTurns().size());

        // Single-shot final streaming result with no prior delta reports createdNewTurn=true.
        int cap2 = session.beginRecording(false, true);
        DialogueSession.StreamingOutcome immediateFinal = session.onStreamingResult(cap2, "Сразу финал.", true, false);
        assertEquals(DialogueSession.StreamingAction.FINAL_NEEDS_TRANSLATION, immediateFinal.action);
        assertTrue(immediateFinal.createdNewTurn);
        assertEquals(2, session.getTurns().size());
        assertEquals("Сразу финал.", immediateFinal.turn.originalText);

        // Offline transcribed captureId is also invalidated after terminal delivery.
        int cap3 = session.beginRecording(true, false);
        assertEquals(DialogueSession.TranscribedAction.NEEDS_TRANSLATION,
                session.onOfflineTranscribed(cap3, "Офлайн реплика").action);
        assertEquals(DialogueSession.TranscribedAction.IGNORED,
                session.onOfflineTranscribed(cap3, "Повтор").action);
        assertEquals(3, session.getTurns().size());
    }

    @Test
    public void preBoundaryHistoryRequiresOneShotAndMidFlightRevocationDropsTranslation() {
        DialogueTurn oldTurn = session.addSyntheticTurn(true, "Старая фраза", "", "Timeout", false);
        // Language change advances networkContextStartTurnId past oldTurn.
        assertTrue(session.applyLanguagePair("ru", "zh"));
        assertTrue("Old turn must sit before network context boundary", session.isPreBoundaryTurn(oldTurn));

        // Grant live consent; single-shot retry helper must still require explicit confirmation.
        DialogueTurn newTurn = session.addSyntheticTurn(true, "Новая фраза", "", null, false);
        assertFalse(session.isPreBoundaryTurn(newTurn));
        assertNotNull(gateway.confirmAndAuthorize(session.prepareLiveTranslation(gateway, newTurn, "")));

        AiExecutionGateway.ConsentCheck preBoundaryCheck =
                DialogueSession.prepareSingleShotRetry(gateway, oldTurn, "");
        assertTrue(preBoundaryCheck.needsConsent());
        assertNull(gateway.authorizeExisting(preBoundaryCheck));

        // Live turn translation cancelled by mid-flight consent revocation must not speak or mutate text.
        AiExecutionGateway.ConsentCheck liveCheck = session.prepareLiveTranslation(gateway, newTurn, "");
        PostProcessor.Config liveCfg = gateway.authorizeExisting(liveCheck);
        assertNotNull(liveCfg);
        session.setSessionAutoSpeak(true);

        AtomicBoolean spoke = new AtomicBoolean(false);
        assertTrue(session.beginTranslation(newTurn, gateway, liveCfg, new DialogueSession.TranslationListener() {
            @Override public void onStateChanged(boolean rerenderTurns) {}
            @Override public void onTranslationSuccess(DialogueTurn t, boolean shouldAutoSpeak) {
                if (shouldAutoSpeak) spoke.set(true);
            }
            @Override public void onTranslationFailed(DialogueTurn t, String rawError, int timeoutMs) {}
            @Override public void onConsentAborted() {}
        }));

        // Revoke consent before worker executes.
        store.revEpoch++;
        store.consents.clear();
        pendingWork.remove(0).run();

        assertFalse("Revoked translation must not mutate turn text", newTurn.hasTranslation());
        assertFalse("Revoked translation must never trigger TTS", spoke.get());
        assertFalse(newTurn.translating);
        assertEquals(0, transportCalls.get());
    }

    @Test
    public void splitViewProjectionAndSaveDirtyTrackingWorkCorrectly() {
        assertFalse(session.hasUnsavedChanges());
        DialogueTurn a1 = session.addSyntheticTurn(true, "A1", "A1-en", null, false);
        DialogueTurn b1 = session.addSyntheticTurn(false, "B1", "B1-ru", null, false);
        DialogueTurn a2 = session.addSyntheticTurn(true, "A2", "A2-en", null, false);

        assertEquals(a2.id, session.latestTurnForSide(true).id);
        assertEquals(b1.id, session.latestTurnForSide(false).id);
        assertTrue(session.hasUnsavedChanges());

        session.markSaved(42L, 1, "RU - EN");
        assertFalse(session.hasUnsavedChanges());
        assertTrue(session.isSavedUpToDate());

        session.addSyntheticTurn(false, "B2", "", null, true);
        assertTrue(session.hasUnsavedChanges());
        assertEquals(a1.id, session.findTurnById(a1.id).id);

        session.clearAll();
        assertTrue(session.isEmpty());
        assertEquals(-1L, session.getSavedEntryId());
        assertFalse(session.hasUnsavedChanges());
    }
}
