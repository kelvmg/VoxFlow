package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(AndroidJUnit4.class)
public class StreamingPostProcessingTest {
    private static final String RAW = "Позвони Марии в девять утра, встречу не отменяй.";
    private static final String CLEANED = "Позвони Марии в 9 утра. Встречу не отменяй.";

    @Test
    public void oneRequestContainsTheFinalTextAndReturnsTheProcessedAnswer() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            LinkedBlockingQueue<String[]> result = new LinkedBlockingQueue<>();
            PostProcessor.Task task = PostProcessor.runOnce(RAW, PostProcessor.Config.freeze(context),
                    (text, error) -> result.add(new String[] { text, error }));
            try {
                String body = reply(server, 200,
                        "{\"choices\":[{\"message\":{\"content\":\"" + CLEANED + "\"}}]}");
                assertTrue(body.contains(RAW));
                String[] response = result.poll(5, TimeUnit.SECONDS);
                assertNotNull(response);
                assertEquals(CLEANED, response[0]);
                assertNull(response[1]);
                assertNoRequest(server);
            } finally {
                task.cancel();
            }
        }
    }

    @Test
    public void translatesStyledTextWithTheLanguageChosenBeforeRecording() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            TranslationSettings.setEnabled(context, true);
            TranslationSettings.select(context, TranslationSettings.ENGLISH);
            PostProcessor.Config start = PostProcessor.Config.freeze(context);
            TranslationSettings.select(context, TranslationSettings.CHINESE);
            assertEquals(TranslationSettings.ENGLISH, start.forRetry().targetLanguage);
            assertEquals(TranslationSettings.CHINESE, PostProcessor.Config.freeze(context).targetLanguage);

            LinkedBlockingQueue<String[]> results = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(RAW, start, (text, error) -> results.add(new String[]{text, error}));
            assertTrue(reply(server, 200, answer(CLEANED)).contains(RAW));
            String expected = "Call Maria at 9. Do not cancel the meeting.";
            String second = reply(server, 200, answer(expected));
            assertTrue(second.contains("English"));
            assertTrue(second.contains(CLEANED));
            assertFalse(second.contains(RAW));
            assertFalse(second.contains("GraphRAG"));
            String[] result = results.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals(expected, result[0]);
            assertNull(result[1]);
            assertNoRequest(server);
        }
    }

    @Test
    public void choosingTranslationAfterStartKeepsCurrentDictationInOriginalLanguage() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            TranslationSettings.setEnabled(context, true);
            TranslationSettings.select(context, TranslationSettings.ORIGINAL);
            PostProcessor.Config start = PostProcessor.Config.freeze(context);
            TranslationSettings.select(context, TranslationSettings.CHINESE);

            LinkedBlockingQueue<String[]> results = new LinkedBlockingQueue<>();
            PostProcessor.run(RAW, start, (text, error) -> results.add(new String[]{text, error}));
            assertTrue(reply(server, 200, answer(CLEANED)).contains(RAW));
            String[] result = results.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals(CLEANED, result[0]);
            assertNull(result[1]);
            assertNoRequest(server);
        }
    }

    @Test
    public void translationFailurePreservesStyleAndReportsWarning() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            TranslationSettings.setEnabled(context, true);
            TranslationSettings.select(context, TranslationSettings.CHINESE);
            LinkedBlockingQueue<String[]> results = new LinkedBlockingQueue<>();
            PostProcessor.run(RAW, PostProcessor.Config.freeze(context),
                    (text, error) -> results.add(new String[]{text, error}));

            reply(server, 200, answer(CLEANED));
            assertTrue(reply(server, 503, "{}").contains("Simplified Chinese"));
            String[] result = results.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals(CLEANED, result[0]);
            assertEquals(PostProcessor.TRANSLATION_FAILED, result[1]);
        }
    }

    @Test
    public void withdrawingOnlyTranslationWhileStylingKeepsTheStyledText() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            TranslationSettings.setEnabled(context, true);
            TranslationSettings.select(context, TranslationSettings.CHINESE);
            LinkedBlockingQueue<String[]> results = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(RAW, PostProcessor.Config.freeze(context),
                    (text, error) -> results.add(new String[]{text, error}));
            reply(server, 200, answer(CLEANED), () -> {
                TranslationSettings.setEnabled(context, false);
                TranslationSettings.setEnabled(context, true);
                TranslationSettings.select(context, TranslationSettings.CHINESE);
            });
            String[] result = results.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals(CLEANED, result[0]);
            assertNull(result[1]);
            assertNoRequest(server);
        }
    }

    @Test
    public void timingOutDuringTranslationReturnsStyledTextOnce() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            TranslationSettings.setEnabled(context, true);
            TranslationSettings.select(context, TranslationSettings.ENGLISH);
            LinkedBlockingQueue<String[]> results = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(RAW, PostProcessor.Config.freeze(context, 2_000),
                    (text, error) -> results.add(new String[]{text, error}));
            reply(server, 200, answer(CLEANED));
            try (Socket second = server.accept()) {
                String[] result = results.poll(5, TimeUnit.SECONDS);
                assertNotNull(result);
                assertEquals(CLEANED, result[0]);
                assertEquals(PostProcessor.TRANSLATION_FAILED, result[1]);
            }
            assertNull(results.poll(500, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    public void withdrawingAllProcessingDuringTranslationDiscardsBothAnswers() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            TranslationSettings.setEnabled(context, true);
            TranslationSettings.select(context, TranslationSettings.ENGLISH);
            LinkedBlockingQueue<String[]> results = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(RAW, PostProcessor.Config.freeze(context),
                    (text, error) -> results.add(new String[]{text, error}));
            reply(server, 200, answer(CLEANED));
            try (Socket second = server.accept()) {
                PostProcessingSettings.setEnabled(context, false);
            }
            String[] result = results.poll(5, TimeUnit.SECONDS);
            assertNotNull(result);
            assertNull(result[0]);
            assertEquals("disabled", result[1]);
        }
    }

    @Test
    public void cancellingTranslationSuppressesLateCallback() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            TranslationSettings.setEnabled(context, true);
            TranslationSettings.select(context, TranslationSettings.ENGLISH);
            LinkedBlockingQueue<String[]> results = new LinkedBlockingQueue<>();
            PostProcessor.Task task = PostProcessor.runOnce(RAW, PostProcessor.Config.freeze(context),
                    (text, error) -> results.add(new String[]{text, error}));
            reply(server, 200, answer(CLEANED));
            try (Socket second = server.accept()) {
                task.cancel();
            }
            assertNull(results.poll(750, TimeUnit.MILLISECONDS));
        }
    }

    private static String answer(String text) {
        return "{\"choices\":[{\"message\":{\"content\":" + org.json.JSONObject.quote(text) + "}}]}";
    }

    @Test
    public void renamedFactoryStyleInheritsRulesWhileCustomLegacyStyleStaysExact() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            SharedPreferences old = context.getSharedPreferences("processing_variants", Context.MODE_PRIVATE);
            String factory = VariantStore.getSelectedPrompt(context);
            String custom = "  Previous full template: ${output}  ";
            old.edit().putString("0_prompt", factory).putString("0_name", "Team")
                    .putString("1_prompt", custom).apply();

            VariantStore.saveCommonRules(context, "Shared A");
            assertNull(VariantStore.legacyPrompt(context, 0));
            assertEquals("Team", VariantStore.getName(context, 0));
            assertTrue(VariantStore.getSelectedPrompt(context).contains("Shared A"));
            VariantStore.save(context, 0, "New label", null, VariantStore.styleTask(context, 0), false);
            assertFalse(old.contains("0_prompt"));
            assertFalse(old.contains("0_task"));
            VariantStore.save(context, 0, "New label", null, "Only this task", false);
            VariantStore.saveCommonRules(context, "Shared B");
            String composed = VariantStore.getSelectedPrompt(context);
            assertTrue(composed.startsWith("Only this task\n\nShared B"));
            assertFalse(composed.contains(context.getString(R.string.variant_example_1)));

            VariantStore.setSelected(context, 1);
            assertEquals(custom, VariantStore.getSelectedPrompt(context));
            VariantStore.save(context, 1, "Renamed legacy", null, custom, true);
            assertEquals(custom, VariantStore.getSelectedPrompt(context));
            VariantStore.save(context, 1, VariantStore.defaultName(context, 1), null,
                    VariantStore.defaultTask(context, 1), false);
            assertTrue(VariantStore.getSelectedPrompt(context).contains("Shared B"));
            VariantStore.saveCommonRules(context, "");
            assertEquals(context.getString(R.string.variant_rules), VariantStore.commonRules(context));
        }
    }

    @Test
    public void dictionaryIsSharedAcrossStylesAndFrozenBeforeSending() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            assertEquals("", VariantStore.getGlossary(context));
            PostProcessingSettings.setEnabled(context, true);
            for (int i = 0; i < VariantStore.COUNT; i++) {
                VariantStore.setSelected(context, i);
                VariantStore.save(context, i, "Style", null, "Style " + i, false);
                VariantStore.saveGlossary(context, "DemoTerm ${output}");
                PostProcessor.Config config = PostProcessor.Config.freeze(context);
                VariantStore.saveGlossary(context, "");
                PostProcessor.Task task = PostProcessor.runOnce(RAW, config, (text, error) -> {});
                try {
                    String body = reply(server, 200, "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}");
                    assertTrue(body.contains("DemoTerm ${output}"));
                    assertTrue(body.contains("Style " + i));
                    assertTrue(body.contains(RAW));
                    assertEquals(body.indexOf(RAW), body.lastIndexOf(RAW));
                } finally {
                    task.cancel();
                }
            }
            assertEquals("", PostProcessor.Config.freeze(context).glossaryPrefix);
        }
    }

    @Test
    public void aRejectedOptionDoesNotResendTheStreamingTranscript() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            LinkedBlockingQueue<String[]> result = new LinkedBlockingQueue<>();
            PostProcessor.Task task = PostProcessor.runOnce(RAW, PostProcessor.Config.freeze(context),
                    (text, error) -> result.add(new String[] { text, error }));
            try {
                assertTrue(reply(server, 400, "{\"error\":\"Unsupported reasoning_effort\"}").contains(RAW));
                assertNoRequest(server);
                String[] response = result.poll(5, TimeUnit.SECONDS);
                assertNotNull(response);
                assertNotNull(response[1]);
            } finally {
                task.cancel();
            }
        }
    }

    @Test
    public void sharedSwitchAndWithdrawnConsentPreventSending() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessor.Config off = PostProcessor.Config.freeze(context);
            assertFalse(off.enabled);
            PostProcessingSettings.setEnabled(context, true);
            PostProcessor.Config revoked = PostProcessor.Config.freeze(context);
            assertTrue(revoked.enabled);
            PostProcessingSettings.setEnabled(context, false);
            PostProcessingSettings.setEnabled(context, true);

            LinkedBlockingQueue<String> results = new LinkedBlockingQueue<>();
            for (PostProcessor.Config config : new PostProcessor.Config[] { off, revoked }) {
                PostProcessor.runOnce(RAW, config, (text, error) ->
                        results.add(error == null ? "" : error));
                assertEquals("disabled", results.poll(5, TimeUnit.SECONDS));
            }
            assertNoRequest(server);
        }
    }

    @Test
    public void retryShowsTheLanguageActuallyUsedAfterTranslationWasReset() throws Exception {
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            TranslationSettings.setEnabled(context, true);
            TranslationSettings.select(context, TranslationSettings.ENGLISH);
            PostProcessor.Config original = PostProcessor.Config.freeze(context);
            TranslationSettings.setEnabled(context, false);
            TranslationSettings.setEnabled(context, true);

            java.lang.reflect.Method retry = RustInputMethodService.class.getDeclaredMethod("onRetryRequested");
            retry.setAccessible(true);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                TestIme service = new TestIme(context);
                service.editor.commitText(RAW, 1);
                set(service, "mainHandler", new Handler(Looper.getMainLooper()));
                set(service, "inputActive", true);
                set(service, "targetInputSession", 0);
                set(service, "committedText", RAW);
                set(service, "committedGuard",
                        DictationRangeGuard.captureAfterCommit(0, service.editor, RAW, false));
                set(service, "dictationConfig", original);
                postProc(service).rememberRetry(RAW, null, 0, null, null);
                try {
                    retry.invoke(service);
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
                assertTrue(postProc(service).isActive());
                PostProcessor.Config shown = (PostProcessor.Config) get(service, "dictationConfig");
                assertEquals(TranslationSettings.ORIGINAL, shown.targetLanguage);
            });
            assertTrue(reply(server, 200, answer(CLEANED)).contains(RAW));
            assertNoRequest(server);
        }
    }

    @Test
    public void processingAfterManualEditsChangesOnlyTheNewDictation() throws Exception {
        String body = "{\"choices\":[{\"message\":{\"content\":\"" + CLEANED + "\"}}]}";
        checkAfterManualEdit(200, body, CLEANED);
    }

    @Test
    public void serverErrorPreservesManualEditsAndTheRawDictation() throws Exception {
        checkAfterManualEdit(500, "{\"error\":\"Test failure\"}", RAW);
    }

    @Test
    public void streamingDictationSurvivesPortraitLandscapePortraitRotationOnWeakIdField() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        instrumentation.runOnMainSync(() -> {
            TestIme service = new TestIme(context);
            service.info.packageName = "org.telegram.messenger";
            service.info.fieldId = 0; // Weak identity (common in chat/Compose/WebView fields)
            service.info.inputType = InputType.TYPE_CLASS_TEXT;
            set(service, "mainHandler", new Handler(Looper.getMainLooper()));
            set(service, "lastConfigOrientation", Configuration.ORIENTATION_PORTRAIT);
            set(service, "inputActive", true);
            set(service, "windowVisible", true);
            set(service, "isRecording", true);
            set(service, "dictationSeq", 1);
            set(service, "targetInputSession", 0);
            set(service, "targetEditor", EditorTarget.from(service.info));
            set(service, "streaming", new StreamingComposition(service.editor));
            set(service, "dictationConfig", PostProcessor.Config.freeze(context));

            assertFalse("Fullscreen landscape takeover must be disabled",
                    service.onEvaluateFullscreenMode());

            // 1. User speaks before tilting
            service.onStreamingResult("Привет мир", 1, false, false);
        });
        instrumentation.waitForIdleSync();

        // Drive full rotation cycle synchronously on main thread using direct lifecycle calls
        instrumentation.runOnMainSync(() -> {
            TestIme service = new TestIme(context);
            service.info.packageName = "org.telegram.messenger";
            service.info.fieldId = 0;
            service.info.inputType = InputType.TYPE_CLASS_TEXT;
            set(service, "mainHandler", new Handler(Looper.getMainLooper()));
            set(service, "lastConfigOrientation", Configuration.ORIENTATION_PORTRAIT);
            set(service, "inputActive", true);
            set(service, "windowVisible", true);
            set(service, "isRecording", true);
            set(service, "dictationSeq", 1);
            set(service, "targetInputSession", 0);
            set(service, "targetEditor", EditorTarget.from(service.info));
            set(service, "streaming", new StreamingComposition(service.editor));
            set(service, "dictationConfig", PostProcessor.Config.freeze(context));

            // Partial before rotation
            invokeApplyStreaming(service, "Привет мир", 1, false, false);
            assertEquals("Привет мир", service.editor.getEditable().toString());

            // Rotate Portrait -> Landscape: host tears down & recreates connection (keeping text)
            Configuration land = new Configuration(context.getResources().getConfiguration());
            land.orientation = Configuration.ORIENTATION_LANDSCAPE;
            service.onConfigurationChanged(land);
            service.onFinishInputView(false);
            service.onWindowHidden();
            service.onFinishInput();

            // Speech continues while rotating -> buffered instead of dropped
            invokeApplyStreaming(service, "Привет мир как дела", 1, false, false);
            assertNotNull("Streaming must stay alive during rotation", get(service, "streaming"));

            // Recreated editor in landscape (same text preserved before cursor, new InputConnection)
            service.editor = new StreamingCompositionTest.TestConnection("Привет мир");
            service.onStartInput(service.info, false);
            service.onStartInputView(service.info, false);
            service.onWindowShown();
            assertEquals("Привет мир как дела", service.editor.getEditable().toString());

            // Rotate Landscape -> Portrait: host recreates connection AND clears uncommitted composing draft
            Configuration port = new Configuration(land);
            port.orientation = Configuration.ORIENTATION_PORTRAIT;
            service.onConfigurationChanged(port);
            service.onFinishInputView(false);
            service.onWindowHidden();
            service.onFinishInput();

            service.editor = new StreamingCompositionTest.TestConnection("");
            service.onStartInput(service.info, false);
            service.onStartInputView(service.info, false);
            service.onWindowShown();

            // User stops recording -> final text arrives and commits cleanly once
            set(service, "isRecording", false);
            set(service, "awaitingTranscript", true);
            set(service, "pendingTranscriptSeq", 1);
            invokeApplyStreaming(service, "Привет мир как дела сегодня", 1, true, false);
            assertEquals("Привет мир как дела сегодня ", service.editor.getEditable().toString());
        });
    }

    @Test
    public void streamingRotationHoldCancelsImmediatelyWhenDifferentFieldFocused() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            TestIme service = new TestIme(context);
            service.info.packageName = "org.telegram.messenger";
            service.info.fieldId = 0;
            service.info.inputType = InputType.TYPE_CLASS_TEXT;
            set(service, "mainHandler", new Handler(Looper.getMainLooper()));
            set(service, "lastConfigOrientation", Configuration.ORIENTATION_PORTRAIT);
            set(service, "inputActive", true);
            set(service, "windowVisible", true);
            set(service, "isRecording", true);
            set(service, "dictationSeq", 2);
            set(service, "targetInputSession", 0);
            set(service, "targetEditor", EditorTarget.from(service.info));
            set(service, "streaming", new StreamingComposition(service.editor));
            set(service, "dictationConfig", PostProcessor.Config.freeze(context));

            Configuration land = new Configuration(context.getResources().getConfiguration());
            land.orientation = Configuration.ORIENTATION_LANDSCAPE;
            service.onConfigurationChanged(land);
            service.onFinishInputView(false);
            service.onWindowHidden();
            service.onFinishInput();

            invokeApplyStreaming(service, "Чужой текст", 2, false, false);

            // User actually switched to another app/field
            EditorInfo other = new EditorInfo();
            other.packageName = "com.android.chrome";
            other.fieldId = 42;
            other.inputType = InputType.TYPE_CLASS_TEXT;
            service.editor = new StreamingCompositionTest.TestConnection("");
            service.onStartInput(other, false);

            assertNull("Switching to a different field must cancel streaming", get(service, "streaming"));
            assertEquals("", service.editor.getEditable().toString());
        });
    }

    @Test
    public void offlineDictationOnWeakIdFieldDeliversTextAfterRotationCycle() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            TestIme service = new TestIme(context);
            service.info.packageName = "org.telegram.messenger";
            service.info.fieldId = 0; // Weak identity
            service.info.inputType = InputType.TYPE_CLASS_TEXT;
            set(service, "mainHandler", new Handler(Looper.getMainLooper()));
            set(service, "lastConfigOrientation", Configuration.ORIENTATION_PORTRAIT);
            set(service, "inputActive", true);
            set(service, "windowVisible", true);
            set(service, "isRecording", true);
            set(service, "dictationSeq", 3);
            set(service, "targetInputSession", 0);
            set(service, "targetEditor", EditorTarget.from(service.info));
            set(service, "dictationConfig", PostProcessor.Config.freeze(context));

            // Portrait -> Landscape -> Portrait increments inputSession twice
            Configuration land = new Configuration(context.getResources().getConfiguration());
            land.orientation = Configuration.ORIENTATION_LANDSCAPE;
            service.onConfigurationChanged(land);
            service.onFinishInput();
            service.editor = new StreamingCompositionTest.TestConnection("");
            service.onStartInput(service.info, false);

            Configuration port = new Configuration(land);
            port.orientation = Configuration.ORIENTATION_PORTRAIT;
            service.onConfigurationChanged(port);
            service.onFinishInput();
            service.editor = new StreamingCompositionTest.TestConnection("");
            service.onStartInput(service.info, false);
            service.onStartInputView(service.info, false);

            // Offline transcript arrives after rotation
            set(service, "isRecording", false);
            set(service, "awaitingTranscript", true);
            set(service, "pendingTranscriptSeq", 3);
            boolean ok = session(service).deliverDictationText(
                    "Тест после поворота", 3, (EditorTarget) get(service, "targetEditor"));
            assertTrue("Text must be delivered to the same field after rotation", ok);
            assertEquals("Тест после поворота ", service.editor.getEditable().toString());
        });
    }

    private static void invokeApplyStreaming(
            TestIme service, String text, int captureId, boolean finished, boolean failed) {
        session(service).applyStreamingResult(text, captureId, finished, failed);
    }

    private static void checkAfterManualEdit(int status, String body, String finalText)
            throws Exception {
        String typed = "Встреча в 18:30. ";
        try (ServerSocket server = openServer()) {
            Context context = settings(server);
            PostProcessingSettings.setEnabled(context, true);
            Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
            AtomicReference<TestIme> ime = new AtomicReference<>();
            instrumentation.runOnMainSync(() -> {
                TestIme service = new TestIme(context);
                ime.set(service);
                set(service, "mainHandler", new Handler(Looper.getMainLooper()));
                set(service, "inputActive", true);
                set(service, "targetInputSession", 0);
                set(service, "streaming", new StreamingComposition(service.editor));
                set(service, "dictationConfig", PostProcessor.Config.freeze(context));
                service.editor.commitText(typed, 1);
                set(service, "awaitingTranscript", true);
                set(service, "pendingTranscriptSeq", 0);
                service.onStreamingResult(RAW, 0, true, false);
            });
            TestIme service = ime.get();
            instrumentation.runOnMainSync(() -> {
                assertEquals(typed + RAW + " ", service.editor.getEditable().toString());
                assertTrue(postProc(service).isActive());
            });
            String request = reply(server, status, body);
            assertTrue(request.contains(RAW));
            assertFalse(request.contains(typed.trim()));
            AtomicReference<Boolean> pending = new AtomicReference<>(true);
            long deadline = SystemClock.uptimeMillis() + 5_000;
            do {
                instrumentation.runOnMainSync(() ->
                        pending.set(postProc(service).isActive()));
                if (pending.get()) Thread.sleep(20);
            } while (pending.get() && SystemClock.uptimeMillis() < deadline);
            assertFalse(pending.get());
            instrumentation.runOnMainSync(() -> {
                assertEquals(typed + finalText + " ", service.editor.getEditable().toString());
                assertFalse(postProc(service).isActive());
            });
            assertNoRequest(server);
        }
    }

    private static ImeDictationSession session(TestIme service) {
        try {
            Field f = RustInputMethodService.class.getDeclaredField("dictationSession");
            f.setAccessible(true);
            return (ImeDictationSession) f.get(service);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static ImePostProcessingController postProc(TestIme service) {
        return session(service).postProc;
    }

    private static void set(TestIme service, String name, Object value) {
        try {
            if ("mainHandler".equals(name)) {
                Field f = RustInputMethodService.class.getDeclaredField(name);
                f.setAccessible(true);
                f.set(service, value);
                return;
            }
            Field f = ImeDictationSession.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(session(service), value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Object get(TestIme service, String name) {
        try {
            if ("mainHandler".equals(name)) {
                Field f = RustInputMethodService.class.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(service);
            }
            Field f = ImeDictationSession.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(session(service));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static final class TestIme extends RustInputMethodService {
        StreamingCompositionTest.TestConnection editor =
                new StreamingCompositionTest.TestConnection("");
        final EditorInfo info = new EditorInfo();

        TestIme(Context context) {
            attachBaseContext(context);
            info.inputType = InputType.TYPE_CLASS_TEXT;
        }

        @Override
        public InputConnection getCurrentInputConnection() {
            return editor;
        }

        @Override
        public EditorInfo getCurrentInputEditorInfo() {
            return info;
        }

        @Override
        public Object getSystemService(String name) {
            return INPUT_METHOD_SERVICE.equals(name) ? null : super.getSystemService(name);
        }
    }

    private static ServerSocket openServer() throws Exception {
        ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        server.setSoTimeout(5_000);
        return server;
    }

    private static void assertNoRequest(ServerSocket server) throws Exception {
        server.setSoTimeout(750);
        assertThrows(SocketTimeoutException.class, () -> {
            try (Socket unexpected = server.accept()) {
                throw new AssertionError("Unexpected second request");
            }
        });
    }

    private static Context settings(ServerSocket server) {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String key = UUID.randomUUID().toString();
        Context isolated = new ContextWrapper(target) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(key + "-" + name, mode);
            }
        };
        assertTrue(PostProcessingSettings.setEndpoint(isolated,
                "http://127.0.0.1:" + server.getLocalPort()));
        PostProcessingSettings.setModel(isolated, "test-model");
        String recipient = PostProcessingSettings.recipientKey(isolated);
        PostProcessingSettings.recordProcessingConsent(isolated, recipient);
        PostProcessingSettings.recordTranslationConsent(isolated, recipient);
        return isolated;
    }

    private static String reply(ServerSocket server, int status, String json) throws Exception {
        return reply(server, status, json, () -> {});
    }

    private static String reply(ServerSocket server, int status, String json, Runnable beforeResponse)
            throws Exception {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(5_000);
            DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            assertTrue(readHeaderLine(input).startsWith("POST "));
            int length = -1;
            for (String line = readHeaderLine(input); !line.isEmpty(); line = readHeaderLine(input)) {
                if (line.regionMatches(true, 0, "Content-Length:", 0, "Content-Length:".length())) {
                    length = Integer.parseInt(line.substring("Content-Length:".length()).trim());
                }
            }
            assertTrue(length > 0);
            byte[] request = new byte[length];
            input.readFully(request);
            beforeResponse.run();

            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            String headers = "HTTP/1.1 " + status + " Test\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(body);
            socket.getOutputStream().flush();
            return new String(request, StandardCharsets.UTF_8);
        }
    }

    private static String readHeaderLine(DataInputStream input) throws IOException {
        StringBuilder line = new StringBuilder();
        byte value;
        while ((value = input.readByte()) != '\n') {
            if (value != '\r') line.append((char) value);
        }
        return line.toString();
    }
}
