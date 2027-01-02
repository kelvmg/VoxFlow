package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.res.Configuration;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.InputConnection;

import androidx.annotation.Nullable;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Direct-seam JVM tests for the deep {@link ImeDictationSession} module.
 *
 * <p>Exercises the real dictation lifecycle, sequence invalidation, password
 * tainting, field/selection guards, deferred commits, warmup auto-start,
 * stop-on-hide + rotation grace, and post-processing retry through narrow fake
 * adapters and a real in-memory {@link InputConnection} proxy.
 */
public class ImeDictationSessionTest {

    private ScheduledExecutorService watchdog;

    @Before
    public void setUp() {
        watchdog = Executors.newSingleThreadScheduledExecutor();
    }

    @After
    public void tearDown() {
        watchdog.shutdownNow();
    }

    /** Pure-JVM in-memory editor backing a dynamic {@link InputConnection} proxy. */
    private static final class FakeEditorBuffer {
        final StringBuilder text = new StringBuilder();
        int selStart = 0;
        int selEnd = 0;
        int composingStart = -1;
        int composingEnd = -1;
        boolean acceptCommit = true;

        FakeEditorBuffer(String initial) {
            text.append(initial);
            selStart = initial.length();
            selEnd = initial.length();
        }

        void moveCursor(int pos) {
            selStart = pos;
            selEnd = pos;
        }

        InputConnection asConnection() {
            return (InputConnection) Proxy.newProxyInstance(
                    InputConnection.class.getClassLoader(),
                    new Class<?>[] { InputConnection.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("beginBatchEdit".equals(name) || "endBatchEdit".equals(name)) {
                            return true;
                        }
                        if ("commitText".equals(name)) {
                            if (!acceptCommit) return false;
                            String inserted = args[0] == null ? "" : args[0].toString();
                            int rStart = composingStart >= 0 ? composingStart : selStart;
                            int rEnd = composingEnd >= 0 ? composingEnd : selEnd;
                            text.replace(rStart, rEnd, inserted);
                            selStart = rStart + inserted.length();
                            selEnd = selStart;
                            composingStart = -1;
                            composingEnd = -1;
                            return true;
                        }
                        if ("setComposingText".equals(name)) {
                            String draft = args[0] == null ? "" : args[0].toString();
                            int rStart = composingStart >= 0 ? composingStart : selStart;
                            int rEnd = composingEnd >= 0 ? composingEnd : selEnd;
                            text.replace(rStart, rEnd, draft);
                            composingStart = rStart;
                            composingEnd = rStart + draft.length();
                            selStart = composingEnd;
                            selEnd = composingEnd;
                            return true;
                        }
                        if ("setComposingRegion".equals(name)) {
                            int s = (Integer) args[0];
                            int e = (Integer) args[1];
                            if (s < 0 || e < s || e > text.length()) return false;
                            composingStart = s;
                            composingEnd = e;
                            return true;
                        }
                        if ("finishComposingText".equals(name)) {
                            composingStart = -1;
                            composingEnd = -1;
                            return true;
                        }
                        if ("getTextBeforeCursor".equals(name)) {
                            int n = (Integer) args[0];
                            int start = Math.max(0, selStart - n);
                            return text.substring(start, selStart);
                        }
                        if ("getTextAfterCursor".equals(name)) {
                            int n = (Integer) args[0];
                            int end = Math.min(text.length(), selEnd + n);
                            return text.substring(selEnd, end);
                        }
                        if ("getSelectedText".equals(name)) {
                            return selStart == selEnd ? null : text.substring(selStart, selEnd);
                        }
                        if ("setSelection".equals(name)) {
                            int s = (Integer) args[0];
                            int e = (Integer) args[1];
                            if (s < 0 || e < s || e > text.length()) return false;
                            selStart = s;
                            selEnd = e;
                            return true;
                        }
                        if ("getExtractedText".equals(name)) {
                            ExtractedText et = new ExtractedText();
                            et.text = text.toString();
                            et.startOffset = 0;
                            et.selectionStart = selStart;
                            et.selectionEnd = selEnd;
                            return et;
                        }
                        Class<?> ret = method.getReturnType();
                        if (ret == boolean.class) return false;
                        if (ret == int.class) return 0;
                        return null;
                    });
        }
    }

    private static EditorInfo textEditor(String pkg, int fieldId, int inputType) {
        EditorInfo info = new EditorInfo();
        info.packageName = pkg;
        info.fieldId = fieldId;
        info.inputType = inputType;
        return info;
    }

    private final class Harness {
        FakeEditorBuffer editorBuffer = new FakeEditorBuffer("");
        @Nullable InputConnection currentIc = editorBuffer.asConnection();
        @Nullable EditorInfo currentInfo = textEditor("org.example.chat", 0, InputType.TYPE_CLASS_TEXT);

        final List<String> nativeLog = new ArrayList<>();
        final List<String> uiLog = new ArrayList<>();
        final List<Runnable> delayedQueue = new ArrayList<>();
        final List<Runnable> gatewayWork = new ArrayList<>();

        long nowUptimeMs = 10_000L;
        boolean hasMicPermission = true;
        boolean streamingEnabled = false;
        boolean hasAnyOfflineModel = true;
        boolean pauseAudioEnabled = true;
        boolean stopOnHideEnabled = false;
        boolean autoRecordEnabled = false;
        boolean micHeld = false;
        boolean audioPaused = false;
        boolean lettersOpen = false;
        boolean processingEnabled = false;
        boolean consentedProcessingActive = true;
        boolean consentedTranslationActive = true;
        long consentEpoch = 1L;
        long translationEpoch = 1L;
        long globalRevocationEpoch = 1L;
        String recipientKey = "example.invalid|model";
        boolean fixApplied = false;
        int fixAnchorRecords = 0;
        int fixFlushes = 0;
        int transportCalls = 0;
        OpenAiCompatibleClient.Result nextStyleResult = OpenAiCompatibleClient.Result.ok("Очищенный текст");

        final ImeDictationSession session;

        Harness() {
            ImeDictationSession.NativeBridge nativeBridge = new ImeDictationSession.NativeBridge() {
                @Override public void startRecording(int captureId) { nativeLog.add("startRec:" + captureId); }
                @Override public void stopRecording() { nativeLog.add("stopRec"); }
                @Override public void cancelRecording() { nativeLog.add("cancelRec"); }
                @Override public void startStreaming(int captureId, String dir, String rt) {
                    nativeLog.add("startStream:" + captureId);
                }
            };

            ImeDictationSession.EditorAdapter editorAdapter = new ImeDictationSession.EditorAdapter() {
                @Override public InputConnection getInputConnection() { return currentIc; }
                @Override public EditorInfo getEditorInfo() { return currentInfo; }
                @Override public boolean isSelectTranscriptionEnabled() { return false; }
                @Override public String applyDictationFixes(String text) {
                    fixApplied = true;
                    return text;
                }
                @Override public void recordFixAnchor(InputConnection ic, EditorInfo info,
                                                      String committed, int session, boolean sensitive) {
                    fixAnchorRecords++;
                }
                @Override public void flushFixObservation() { fixFlushes++; }
                @Override public void clearFixObservation() {}
            };

            ImeDictationSession.SystemAdapter sys = new ImeDictationSession.SystemAdapter() {
                @Override public long uptimeMs() { return nowUptimeMs; }
                @Override public void post(Runnable action) { action.run(); }
                @Override public void postDelayed(Runnable action, long delayMs) { delayedQueue.add(action); }
                @Override public void removeCallbacks(Runnable action) { delayedQueue.remove(action); }
                @Override public boolean hasMicPermission() { return hasMicPermission; }
                @Override public boolean isStreamingEnabled() { return streamingEnabled; }
                @Override public File streamingModelDirectory() { return null; }
                @Override public boolean hasStreamingModel() { return false; }
                @Override public String streamingRuntimePath() { return null; }
                @Override public boolean hasAnyOfflineModel() { return hasAnyOfflineModel; }
                @Override public boolean isPauseAudioEnabled() { return pauseAudioEnabled; }
                @Override public boolean isStopOnHideEnabled() { return stopOnHideEnabled; }
                @Override public boolean isAutoRecordEnabled() { return autoRecordEnabled; }
                @Override public MicrophoneArbiter.Conflict checkMicAvailability() {
                    return MicrophoneArbiter.Conflict.NONE;
                }
                @Override public boolean tryAcquireMic() { micHeld = true; return true; }
                @Override public void releaseMic() { micHeld = false; }
                @Override public String micConflictMessage(MicrophoneArbiter.Conflict conflict) { return null; }
                @Override public void requestAudioPause() { audioPaused = true; }
                @Override public void abandonAudioPause() { audioPaused = false; }
                @Override public void startMicSilenceMonitor(Runnable onSilencedChanged) {}
                @Override public void stopMicSilenceMonitor() {}
                @Override public void resetMicSilenceCapture() {}
                @Override public boolean isMicCurrentlySilenced() { return false; }
                @Override public boolean wasMicBlockedByOtherApp() { return false; }
                @Override public void onMicAudioLevel(float level) {}
                @Override public PostProcessor.Config freezeConfig(boolean sensitive) {
                    boolean enabled = processingEnabled && !sensitive;
                    return new PostProcessor.Config(
                            null, enabled, "https://example.invalid/v1/chat/completions", "model", "key",
                            "prompt ${output}", 15_000, null,
                            consentEpoch, globalRevocationEpoch, 0L, "", "",
                            AiExecutionGateway.ConsentScope.KEYBOARD_STYLE, null);
                }
                @Override public boolean isEffectiveProcessingEnabled() { return processingEnabled; }
                @Override public boolean isConsentedProcessingActive(long ce, String rk) {
                    return consentedProcessingActive && ce == consentEpoch && recipientKey.equals(rk);
                }
                @Override public boolean isConsentedTranslationActive(long ce, long te, String rk) {
                    return consentedTranslationActive && ce == consentEpoch && te == translationEpoch;
                }
                @Override public long getConsentEpoch() { return consentEpoch; }
                @Override public long getTranslationEpoch() { return translationEpoch; }
                @Override public String getRecipientKey() { return recipientKey; }
                @Override public long getGlobalRevocationEpoch() { return globalRevocationEpoch; }
                @Override public String describePostProcessingFailure(String error, int timeoutMs) {
                    return "err:" + error;
                }
                @Override public String message(ImeDictationSession.UiMessage msg) {
                    return msg.name();
                }
            };

            ImeDictationSession.UiCallbacks ui = new ImeDictationSession.UiCallbacks() {
                @Override public boolean isLettersSurfaceOpen() { return lettersOpen; }
                @Override public void onRecordingStateChanged(boolean rec, boolean wasRec) {
                    uiLog.add("rec:" + rec + ":" + wasRec);
                }
                @Override public void onUiStateChanged() {}
                @Override public void onStatusRowUpdated() {}
                @Override public void onCloseOverlaysForCapture() {}
                @Override public void onRecordHaptic(boolean start) {}
                @Override public void onAudioLevelVisual(float level) {}
                @Override public void onShowToast(String message) { uiLog.add("toast:" + message); }
                @Override public void onShowTranslationFailedBackgroundToast() { uiLog.add("bgToast"); }
                @Override public void onAnnounceNotice(String message) { uiLog.add("announce:" + message); }
                @Override public void onPresentIssue(ImeSheetController.SheetKind kind, String reason) {
                    uiLog.add("issue:" + kind.name());
                }
                @Override public void onCloseDeferredSheetIfOpen() { uiLog.add("closeDeferred"); }
                @Override public void onCloseRecoverySheetsIfOpen() { uiLog.add("closeRecovery"); }
                @Override public void onRefreshLetterCaseIfOpen() {}
            };

            AiExecutionGateway.SettingsStore gwStore = new AiExecutionGateway.SettingsStore() {
                @Override public boolean isConfigured() { return true; }
                @Override public String getEndpoint() { return "https://example.invalid/v1/chat/completions"; }
                @Override public String getModel() { return "model"; }
                @Override public String getDisplayHost() { return "example.invalid"; }
                @Override public String getRecipientKey() { return recipientKey; }
                @Override public String getApiKeyFor(String endpoint) { return "key"; }
                @Override public int getTimeoutMs() { return 15_000; }
                @Override public ModelParams getModelParams(String endpoint, String model) { return new ModelParams(); }
                @Override public String getDefaultPrompt() { return "prompt ${output}"; }
                @Override public String getPromptForVariantIndex(int variantIndex) { return "prompt ${output}"; }
                @Override public String getGlossaryPrefix() { return ""; }
                @Override public int getGlossaryCount() { return 0; }
                @Override public boolean isRevocationUnsettled() { return false; }
                @Override public long getGlobalRevocationEpoch() { return globalRevocationEpoch; }
                @Override public long getConsentEpoch() { return consentEpoch; }
                @Override public boolean isKeyboardProcessingEnabled() { return processingEnabled && consentedProcessingActive; }
                @Override public boolean isTranslationFeatureEnabled() { return false; }
                @Override public long getTranslationEpoch() { return translationEpoch; }
                @Override public String getSelectedTranslationLanguage() { return ""; }
                @Override public boolean hasScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
                    return consentedProcessingActive && recipientKey.equals(expectedRecipient);
                }
                @Override public boolean recordScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
                    return true;
                }
            };

            AiExecutionGateway.Transport transport = new AiExecutionGateway.Transport() {
                @Override
                public OpenAiCompatibleClient.Result complete(String endpoint, String model, String apiKey,
                                                              String prompt, int timeoutMs, ModelParams params,
                                                              boolean withReasoning, boolean withOptional,
                                                              OpenAiCompatibleClient.ConnectionSink sink) {
                    transportCalls++;
                    if (sink != null && sink.isCancelled()) {
                        return OpenAiCompatibleClient.Result.cancelled();
                    }
                    return nextStyleResult;
                }
                @Override
                public OpenAiCompatibleClient.Models listModels(String endpoint, String apiKey,
                                                                int timeoutMs,
                                                                OpenAiCompatibleClient.ConnectionSink sink) {
                    return OpenAiCompatibleClient.Models.ok(Collections.emptyList());
                }
                @Override
                public void abortAsync(java.net.HttpURLConnection connection) {}
            };

            AiExecutionGateway gateway = new AiExecutionGateway(
                    transport, gwStore, gatewayWork::add, watchdog, Runnable::run,
                    System::currentTimeMillis);

            this.session = new ImeDictationSession(nativeBridge, editorAdapter, sys, ui, gateway);
            this.session.initConfiguration(Configuration.ORIENTATION_PORTRAIT, 0, 411);
            this.session.onStatusUpdate("Ready");
            this.session.onStartInput(currentInfo, false);
            this.session.onStartInputViewBegin(currentInfo);
            this.session.onWindowShown(false);
        }

        void drainGatewayWork() {
            while (!gatewayWork.isEmpty()) {
                Runnable r = gatewayWork.remove(0);
                r.run();
            }
        }

        void fireDelayedTimers() {
            List<Runnable> copy = new ArrayList<>(delayedQueue);
            delayedQueue.clear();
            for (Runnable r : copy) r.run();
        }
    }

    @Test
    public void offlineCaptureHappyPathAndLateStaleResultIgnored() {
        Harness h = new Harness();
        h.session.startCapture();

        assertTrue(h.session.isRecording());
        assertTrue(h.micHeld);
        assertTrue(h.audioPaused);
        assertEquals(Collections.singletonList("startRec:1"), h.nativeLog);

        h.session.finishCapture();
        assertFalse(h.session.isRecording());
        assertTrue(h.session.isAwaitingTranscript());
        assertFalse(h.micHeld);
        assertFalse(h.audioPaused);

        // Stale result from another captureId must be completely ignored.
        h.session.onTextTranscribed("Чужой результат", 99);
        assertEquals("", h.editorBuffer.text.toString());
        assertTrue(h.session.isAwaitingTranscript());

        // Matching transcript commits once and clears awaiting state.
        h.session.onTextTranscribed("Привет мир", 1);
        assertEquals("Привет мир ", h.editorBuffer.text.toString());
        assertFalse(h.session.isAwaitingTranscript());
        assertEquals(1, h.fixAnchorRecords);

        // Duplicate late callback for the same captureId must not double-commit.
        h.session.onTextTranscribed("Повторный текст", 1);
        assertEquals("Привет мир ", h.editorBuffer.text.toString());
    }

    @Test
    public void passwordFieldStartOrMidDictationTaintBlocksServerAndFixes() {
        // Part A: starting in a password field skips server post-processing and dictation fixes.
        Harness h = new Harness();
        h.processingEnabled = true;
        h.currentInfo = textEditor("org.example.login", 10,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        h.session.onStartInput(h.currentInfo, false);

        h.session.startCapture();
        h.session.finishCapture();
        h.session.onTextTranscribed("секретный пароль", 1);
        h.drainGatewayWork();

        assertEquals(0, h.transportCalls);
        assertFalse("DictationFixStore must not run in password field", h.fixApplied);
        assertEquals("секретный пароль", h.editorBuffer.text.toString());

        // Part B: touching a password field mid-dictation taints the active session permanently
        // and cancels active server post-processing.
        Harness h2 = new Harness();
        h2.processingEnabled = true;
        EditorInfo normalField = textEditor("org.example.notes", 20, InputType.TYPE_CLASS_TEXT);
        EditorInfo pwdField = textEditor("org.example.notes", 21,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        h2.currentInfo = normalField;
        h2.session.onStartInput(normalField, false);

        h2.session.startCapture();
        h2.session.finishCapture();
        h2.session.onTextTranscribed("обычный текст", 1);
        assertTrue(h2.session.isPostProcessingActive());

        h2.currentInfo = pwdField;
        h2.session.onStartInput(pwdField, false);
        assertFalse("Active post-processing must cancel immediately on password field focus",
                h2.session.isPostProcessingActive());
    }

    @Test
    public void fieldChangeAndCursorMoveBlockMisroutedPaste() {
        // Part A: switching to another weak-id field blocks delivery and shows MOVED.
        Harness h = new Harness();
        h.session.startCapture();
        h.session.finishCapture();

        EditorInfo otherField = textEditor("com.android.browser", 0, InputType.TYPE_CLASS_TEXT);
        h.currentInfo = otherField;
        h.editorBuffer = new FakeEditorBuffer("уже написано");
        h.currentIc = h.editorBuffer.asConnection();
        h.session.onStartInput(otherField, false);

        h.session.onTextTranscribed("не должно вставиться", 1);
        assertEquals("уже написано", h.editorBuffer.text.toString());
        assertTrue(h.uiLog.contains("issue:MOVED"));

        // Part B: moving the cursor inside the same field before transcript arrives blocks paste.
        Harness h2 = new Harness();
        h2.editorBuffer = new FakeEditorBuffer("начало конец");
        h2.editorBuffer.moveCursor(12);
        h2.currentIc = h2.editorBuffer.asConnection();
        h2.session.startCapture();
        h2.session.finishCapture();

        h2.editorBuffer.moveCursor(0); // user tapped start of field
        h2.session.onTextTranscribed("после смещения курсора", 1);
        assertEquals("начало конец", h2.editorBuffer.text.toString());
        assertTrue(h2.uiLog.contains("issue:MOVED"));
    }

    @Test
    public void deferredCommitHoldsOnFocusLossAndDegradesToRawWhenConsentRevoked() {
        Harness h = new Harness();
        h.processingEnabled = true;
        EditorInfo strongField = textEditor("org.example.mail", 777, InputType.TYPE_CLASS_TEXT);
        h.currentInfo = strongField;
        h.editorBuffer = new FakeEditorBuffer("Тема");
        h.editorBuffer.moveCursor(4);
        h.currentIc = h.editorBuffer.asConnection();
        h.session.onStartInput(strongField, false);

        h.session.startCapture();
        h.session.finishCapture();
        h.session.onTextTranscribed("сырой текст", 1);
        assertTrue(h.session.isPostProcessingActive());

        // Focus lost before server replies
        h.session.onFinishInput();
        h.currentIc = null;
        h.drainGatewayWork();

        assertTrue("Strong-id field with known cursor must create deferred commit",
                h.session.hasPendingCommit());
        assertTrue(h.uiLog.contains("issue:DEFERRED"));

        // User withdraws server consent before returning to the field
        h.consentedProcessingActive = false;

        // Return to the exact same field with the exact same cursor position [4, 4]
        h.currentIc = h.editorBuffer.asConnection();
        h.session.onStartInput(strongField, false);
        h.session.onStartInputViewBegin(strongField);
        h.session.onStartInputViewReady();

        assertFalse(h.session.hasPendingCommit());
        assertTrue("Deferred commit must degrade to raw transcript after consent revocation",
                h.editorBuffer.text.toString().contains("сырой текст"));
        assertFalse(h.editorBuffer.text.toString().contains("Очищенный текст"));
        assertTrue(h.uiLog.contains("closeDeferred"));
        assertEquals(ImeDictationSession.NOTICE_SUCCESS, h.session.getNoticeKind());
    }

    @Test
    public void deferredCommitDroppedWhenCursorMovedBeforeReturn() {
        Harness h = new Harness();
        EditorInfo strongField = textEditor("org.example.mail", 888, InputType.TYPE_CLASS_TEXT);
        h.currentInfo = strongField;
        h.editorBuffer = new FakeEditorBuffer("abcd");
        h.editorBuffer.moveCursor(4);
        h.currentIc = h.editorBuffer.asConnection();
        h.session.onStartInput(strongField, false);

        h.session.startCapture();
        h.session.finishCapture();
        h.session.onFinishInput();
        h.currentIc = null;
        h.session.onTextTranscribed("отложенный", 1);
        assertTrue(h.session.hasPendingCommit());

        // Return to same field, but cursor moved from 4 to 1 -> must NOT paste!
        h.editorBuffer.moveCursor(1);
        h.currentIc = h.editorBuffer.asConnection();
        h.session.onStartInput(strongField, false);
        h.session.onStartInputViewBegin(strongField);
        h.session.onStartInputViewReady();

        assertFalse(h.session.hasPendingCommit());
        assertEquals("abcd", h.editorBuffer.text.toString());
        assertTrue(h.uiLog.contains("issue:MOVED"));
    }

    @Test
    public void modelWarmupAutoStartsOnlyOnSameFieldAndCancelsOnFieldSwitch() {
        // Case A: Ready on same field auto-starts capture
        Harness h = new Harness();
        h.session.onStatusUpdate("Loading model...");
        h.session.startCapture();
        assertTrue(h.session.isRecordPendingLoad());
        assertFalse(h.session.isRecording());
        assertTrue(h.nativeLog.isEmpty());

        h.session.onStatusUpdate("Ready");
        assertFalse(h.session.isRecordPendingLoad());
        assertTrue(h.session.isRecording());
        assertEquals(Collections.singletonList("startRec:1"), h.nativeLog);

        // Case B: switching fields while waiting clears recordPendingLoad so Ready never starts
        Harness h2 = new Harness();
        h2.session.onStatusUpdate("Loading model...");
        h2.session.startCapture();
        assertTrue(h2.session.isRecordPendingLoad());

        EditorInfo other = textEditor("org.other.app", 5, InputType.TYPE_CLASS_TEXT);
        h2.currentInfo = other;
        h2.session.onStartInput(other, false);
        assertFalse(h2.session.isRecordPendingLoad());

        h2.session.onStatusUpdate("Ready");
        assertFalse(h2.session.isRecording());
        assertTrue(h2.nativeLog.isEmpty());
    }

    @Test
    public void stopOnHideVsBackgroundRecordingAndRotationGrace() {
        // Case A: stopOnHide = false keeps recording running in background and preserves timer on return
        Harness hBg = new Harness();
        hBg.stopOnHideEnabled = false;
        hBg.session.startCapture();
        hBg.uiLog.clear();
        hBg.session.onWindowHidden();
        assertTrue(hBg.session.isRecording());
        assertTrue(hBg.micHeld);
        assertFalse(hBg.nativeLog.contains("cancelRec"));

        hBg.session.onWindowShown(false);
        assertTrue("Returning to active recording must report wasRecording=true so timer stays intact",
                hBg.uiLog.contains("rec:true:true"));

        // Case B: stopOnHide = true without rotation cancels immediately
        Harness hStop = new Harness();
        hStop.stopOnHideEnabled = true;
        hStop.session.startCapture();
        hStop.session.onWindowHidden();
        assertFalse(hStop.session.isRecording());
        assertFalse(hStop.micHeld);
        assertTrue(hStop.nativeLog.contains("cancelRec"));

        // Case C: stopOnHide = true during rotation grace holds until timeout; returning cancels timer
        Harness hRot = new Harness();
        hRot.stopOnHideEnabled = true;
        hRot.session.startCapture();
        hRot.session.onConfigurationChanged(Configuration.ORIENTATION_LANDSCAPE, 0, 411);
        hRot.session.onWindowHidden();
        assertTrue("Rotation grace must keep recording alive while activity recreates",
                hRot.session.isRecording());
        assertFalse(hRot.delayedQueue.isEmpty());

        // Timeout fires while still hidden -> cancels cleanly and releases mic
        hRot.fireDelayedTimers();
        assertFalse(hRot.session.isRecording());
        assertFalse(hRot.micHeld);
        assertTrue(hRot.nativeLog.contains("cancelRec"));
    }

    @Test
    public void captureStatusAndErrorsIgnoreStaleIdsAndHandleBufferLimit() {
        Harness h = new Harness();
        h.session.startCapture(); // seq = 1
        h.session.cancelCurrent(); // invalidates -> seq = 2, releases mic & audio focus
        assertFalse("Cancelling active recording must release mic immediately", h.micHeld);
        assertFalse("Cancelling active recording must abandon audio focus immediately", h.audioPaused);
        h.nativeLog.clear();
        h.uiLog.clear();

        h.session.startCapture(); // seq = 3
        int activeSeq = h.session.getDictationSeq();
        assertEquals(3, activeSeq);

        // Stale capture error and stale ERROR_NO_AUDIO for capture 1 must NOT touch active capture
        h.session.onCaptureError(1);
        h.session.onCaptureStatus(1, NativeCaptureStatus.ERROR_NO_AUDIO, "stale");
        assertTrue(h.session.isRecording());
        assertTrue(h.micHeld);
        assertFalse(h.uiLog.contains("issue:SPEECH"));

        // Buffer limit for active capture finishes capture cleanly
        h.session.onCaptureStatus(activeSeq, NativeCaptureStatus.BUFFER_LIMIT_REACHED, "");
        assertFalse(h.session.isRecording());
        assertTrue(h.session.isAwaitingTranscript());
        assertTrue(h.nativeLog.contains("stopRec"));

        // Active ERROR_NO_AUDIO for pending capture clears awaiting and shows SPEECH sheet
        h.session.onCaptureStatus(activeSeq, NativeCaptureStatus.ERROR_NO_AUDIO, "");
        assertFalse(h.session.isAwaitingTranscript());
        assertTrue(h.uiLog.contains("issue:SPEECH"));
    }

    @Test
    public void postProcessingFailureRetryReplacesInPlaceAndManualCursorMoveCancels() {
        // 1. Failed server request delivers raw text, arms retry, and retry replaces in place
        Harness h = new Harness();
        h.processingEnabled = true;
        h.nextStyleResult = OpenAiCompatibleClient.Result.error("http:503", 503);

        h.session.startCapture();
        h.session.finishCapture();
        h.session.onTextTranscribed("сырой вариант", 1);
        h.drainGatewayWork();

        assertEquals("сырой вариант ", h.editorBuffer.text.toString());
        assertTrue(h.session.isRetryAvailable());
        assertTrue(h.session.hasFieldRetryRecovery());
        assertTrue(h.uiLog.contains("issue:ERROR"));

        // Retry now succeeds -> replaces raw fragment in place
        h.nextStyleResult = OpenAiCompatibleClient.Result.ok("Исправленный вариант");
        h.session.onRetryRequested();
        assertTrue(h.session.isPostProcessingActive());
        h.drainGatewayWork();

        assertEquals("Исправленный вариант ", h.editorBuffer.text.toString());
        assertFalse(h.session.isRetryAvailable());
        assertEquals(ImeDictationSession.NOTICE_SUCCESS, h.session.getNoticeKind());

        // 2. Manual cursor move during active post-processing cancels it and drops late reply
        Harness h2 = new Harness();
        h2.processingEnabled = true;
        h2.editorBuffer = new FakeEditorBuffer("контекст");
        h2.editorBuffer.moveCursor(8);
        h2.currentIc = h2.editorBuffer.asConnection();

        h2.session.startCapture();
        h2.session.finishCapture();
        h2.session.onTextTranscribed("фраза", 1);
        assertTrue(h2.session.isPostProcessingActive());

        // User moves cursor manually while server request is still in flight
        h2.session.onUpdateSelection(8, 8, 2, 2, -1, -1, false);
        assertFalse(h2.session.isPostProcessingActive());
        assertTrue(h2.uiLog.contains("issue:MOVED"));

        // Late server reply arrives -> must NOT touch editor
        h2.drainGatewayWork();
        assertEquals("контекст", h2.editorBuffer.text.toString());
    }

    @Test
    public void consentRevocationMidDictationFallsBackToLocalDelivery() {
        Harness h = new Harness();
        h.processingEnabled = true;
        h.session.startCapture();
        h.session.finishCapture();

        // Global revocation epoch bumped while audio was transcribing locally
        h.globalRevocationEpoch = 2L;
        h.session.onTextTranscribed("локальный текст", 1);
        h.drainGatewayWork();

        assertEquals(0, h.transportCalls);
        assertEquals("локальный текст ", h.editorBuffer.text.toString());
        assertFalse(h.session.isPostProcessingActive());
    }

    @Test
    public void autoRecordFiresOnlyOnGenuineHiddenToShownTransition() {
        Harness h = new Harness();
        h.autoRecordEnabled = true;

        // Already visible -> second onWindowShown must NOT start capture
        h.session.onWindowShown(false);
        assertFalse(h.session.isRecording());

        // Hide -> show with letters open -> must NOT start capture
        h.session.onWindowHidden();
        h.session.onWindowShown(true);
        assertFalse(h.session.isRecording());

        // Hide -> genuine show on voice surface -> starts capture
        h.session.onWindowHidden();
        h.session.onWindowShown(false);
        assertTrue(h.session.isRecording());
    }
}
