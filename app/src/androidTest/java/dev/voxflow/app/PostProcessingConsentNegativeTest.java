package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Negative security/consent tests using a real local loopback HTTP server with
 * an exact incoming request counter. Proves that zero HTTP requests leave the
 * device when consent is absent, refused, reset, or invalidated by a host or
 * model change, and that late answers after revocation never mutate text or
 * trigger TTS.
 */
@RunWith(AndroidJUnit4.class)
public class PostProcessingConsentNegativeTest {

    private static final String SYNTHETIC_RAW = "аня не переноси встречу на 15 мая";
    private static final String SYNTHETIC_STYLED = "Аня, пожалуйста, не переноси встречу на 15 мая.";
    private static final String SYNTHETIC_TRANSLATED = "Anya, please do not move the meeting to May 15.";

    @Test
    public void firstEnableWithoutConsentSendsZeroHttpRequests() throws Exception {
        try (CountingServer server = new CountingServer()) {
            Context ctx = isolatedContext(server, "synthetic-model");

            // Attempting to turn on processing or translation directly without explicit consent must fail.
            PostProcessingSettings.setEnabled(ctx, true);
            TranslationSettings.setEnabled(ctx, true);
            assertFalse(PostProcessingSettings.isEnabled(ctx));
            assertFalse(TranslationSettings.featureEnabled(ctx));
            assertFalse(TranslationSettings.available(ctx));

            PostProcessor.Config cfg = PostProcessor.Config.freeze(ctx);
            assertFalse(cfg.enabled);
            assertEquals("", cfg.targetLanguage);

            LinkedBlockingQueue<String[]> out = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(SYNTHETIC_RAW, cfg, (t, e) -> out.add(new String[]{t, e}));
            String[] res = out.poll(5, TimeUnit.SECONDS);
            assertNotNull(res);
            assertNull(res[0]);
            assertEquals("disabled", res[1]);

            // Dictation mode (reportSkipped = false) keeps raw local text unchanged.
            LinkedBlockingQueue<String[]> outRaw = new LinkedBlockingQueue<>();
            PostProcessor.run(SYNTHETIC_RAW, cfg, (t, e) -> outRaw.add(new String[]{t, e}));
            String[] resRaw = outRaw.poll(5, TimeUnit.SECONDS);
            assertNotNull(resRaw);
            assertEquals(SYNTHETIC_RAW, resRaw[0]);
            assertNull(resRaw[1]);

            Thread.sleep(200);
            assertEquals("Expected zero HTTP requests without consent", 0, server.requestCount());
        }
    }

    @Test
    public void resetDuringInFlightRequestDropsLateAnswerAndBlocksNextInputAndRetry() throws Exception {
        CountDownLatch requestArrived = new CountDownLatch(1);
        CountDownLatch allowReply = new CountDownLatch(1);
        try (CountingServer server = new CountingServer(requestArrived, allowReply)) {
            Context ctx = isolatedContext(server, "synthetic-model");
            String recipient = PostProcessingSettings.recipientKey(ctx);
            assertTrue(PostProcessingSettings.enableProcessingMode(ctx, recipient));

            PostProcessor.Config inFlightCfg = PostProcessor.Config.freeze(ctx);
            assertTrue(inFlightCfg.enabled);

            LinkedBlockingQueue<String[]> inFlightRes = new LinkedBlockingQueue<>();
            PostProcessor.Task task = PostProcessor.run(SYNTHETIC_RAW, inFlightCfg,
                    (t, e) -> inFlightRes.add(new String[]{t, e}));

            // Wait until the single consented request reaches the local server.
            assertTrue("In-flight request did not reach local server",
                    requestArrived.await(5, TimeUnit.SECONDS));
            assertEquals(1, server.requestCount());

            // Simulate user pressing "Reset consents" in DataTransferActivity while request is in flight.
            PostProcessingSettings.RevocationReport report =
                    PostProcessingSettings.revokeConsentsAndDisable(ctx);
            assertTrue(report.processingDisabled);
            assertTrue(report.clearedConsents >= 1);
            assertFalse(PostProcessingSettings.isEnabled(ctx));
            assertFalse(PostProcessingSettings.hasProcessingConsent(ctx));

            // Allow the server to send a late HTTP 200 processed answer.
            allowReply.countDown();

            String[] lateOutcome = inFlightRes.poll(5, TimeUnit.SECONDS);
            assertNotNull(lateOutcome);
            // Late processed answer must NEVER replace the raw local text.
            assertEquals(SYNTHETIC_RAW, lateOutcome[0]);
            assertNull(lateOutcome[1]);
            task.cancel();

            // Next dictation after reset must send ZERO new HTTP requests.
            PostProcessor.Config nextCfg = PostProcessor.Config.freeze(ctx);
            assertFalse(nextCfg.enabled);
            LinkedBlockingQueue<String[]> nextOut = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(SYNTHETIC_RAW, nextCfg, (t, e) -> nextOut.add(new String[]{t, e}));
            String[] nextRes = nextOut.poll(5, TimeUnit.SECONDS);
            assertNotNull(nextRes);
            assertEquals("disabled", nextRes[1]);

            // Retry using either old config or forRetry() must also send ZERO new HTTP requests.
            LinkedBlockingQueue<String[]> retryOut = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(SYNTHETIC_RAW, inFlightCfg.forRetry(),
                    (t, e) -> retryOut.add(new String[]{t, e}));
            assertEquals("disabled", retryOut.poll(5, TimeUnit.SECONDS)[1]);

            LinkedBlockingQueue<String[]> staleOut = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(SYNTHETIC_RAW, inFlightCfg,
                    (t, e) -> staleOut.add(new String[]{t, e}));
            assertEquals("disabled", staleOut.poll(5, TimeUnit.SECONDS)[1]);

            Thread.sleep(200);
            assertEquals("No new HTTP requests allowed after reset", 1, server.requestCount());
        }
    }

    @Test
    public void hostChangeModelChangeAndReturnToPreviousRecipientRequireFreshConsent() throws Exception {
        try (CountingServer server = new CountingServer()) {
            Context ctx = isolatedContext(server, "model-a");
            String origUrl = PostProcessingSettings.getEndpoint(ctx);
            String origRecipient = PostProcessingSettings.recipientKey(ctx);
            assertTrue(PostProcessingSettings.enableTranslationMode(
                    ctx, origRecipient, TranslationSettings.ENGLISH));
            assertTrue(PostProcessingSettings.isEnabled(ctx));
            assertTrue(TranslationSettings.available(ctx));

            PostProcessor.Config beforeChange = PostProcessor.Config.freeze(ctx);
            assertTrue(beforeChange.enabled);
            assertEquals(TranslationSettings.ENGLISH, beforeChange.targetLanguage);

            // 1. Change model -> disables processing & translation, clears consents, bumps epochs.
            PostProcessingSettings.setModel(ctx, "model-b");
            assertFalse(PostProcessingSettings.isEnabled(ctx));
            assertFalse(TranslationSettings.featureEnabled(ctx));
            assertFalse(PostProcessingSettings.hasProcessingConsent(ctx));
            assertFalse(PostProcessingSettings.hasTranslationConsent(ctx));
            assertNull(beforeChange.forTranslationRetry());
            assertFalse(beforeChange.forRetry().enabled);

            // 2. Return to previous model without re-consenting -> still disabled, ZERO requests.
            PostProcessingSettings.setModel(ctx, "model-a");
            assertFalse(PostProcessingSettings.isEnabled(ctx));
            assertFalse(PostProcessingSettings.hasProcessingConsent(ctx));
            runExpectDisabled(SYNTHETIC_RAW, PostProcessor.Config.freeze(ctx));

            // Re-consent to original recipient, then change host and return to original host.
            assertTrue(PostProcessingSettings.enableTranslationMode(
                    ctx, PostProcessingSettings.recipientKey(ctx), TranslationSettings.CHINESE));
            assertTrue(PostProcessingSettings.setEndpoint(ctx, "http://localhost:" + server.port()));
            assertFalse(PostProcessingSettings.isEnabled(ctx));
            assertFalse(TranslationSettings.featureEnabled(ctx));
            assertFalse(PostProcessingSettings.hasProcessingConsent(ctx));

            // Return to original host without re-consenting -> still disabled, ZERO requests.
            assertTrue(PostProcessingSettings.setEndpoint(ctx, origUrl));
            assertFalse(PostProcessingSettings.isEnabled(ctx));
            assertFalse(PostProcessingSettings.hasProcessingConsent(ctx));
            assertFalse(PostProcessingSettings.hasTranslationConsent(ctx));
            runExpectDisabled(SYNTHETIC_RAW, PostProcessor.Config.freeze(ctx));
            runExpectDisabled(SYNTHETIC_RAW, beforeChange);

            Thread.sleep(200);
            assertEquals("Expected zero HTTP requests across model/host changes and return",
                    0, server.requestCount());
        }
    }

    @Test
    public void translationWithoutTranslationConsentSendsZeroTranslationRequests() throws Exception {
        try (CountingServer server = new CountingServer()) {
            Context ctx = isolatedContext(server, "synthetic-model");
            String recipient = PostProcessingSettings.recipientKey(ctx);

            // Consent to styling only, NOT translation.
            assertTrue(PostProcessingSettings.enableProcessingMode(ctx, recipient));
            assertTrue(PostProcessingSettings.hasProcessingConsent(ctx));
            assertFalse(PostProcessingSettings.hasTranslationConsent(ctx));

            // Direct attempt to turn on translation without translation consent must be ignored.
            TranslationSettings.setEnabled(ctx, true);
            TranslationSettings.select(ctx, TranslationSettings.ENGLISH);
            assertFalse(TranslationSettings.featureEnabled(ctx));
            assertFalse(TranslationSettings.available(ctx));

            PostProcessor.Config cfg = PostProcessor.Config.freeze(ctx);
            assertTrue(cfg.enabled);
            assertEquals("", cfg.targetLanguage);
            assertNull(cfg.forTranslationRetry());

            // Even calling runTranslationOnly with a config must make zero HTTP requests and keep styled text.
            LinkedBlockingQueue<String[]> trOut = new LinkedBlockingQueue<>();
            PostProcessor.runTranslationOnly(SYNTHETIC_STYLED, cfg, (t, e) -> trOut.add(new String[]{t, e}));
            String[] trRes = trOut.poll(5, TimeUnit.SECONDS);
            assertNotNull(trRes);
            assertEquals(SYNTHETIC_STYLED, trRes[0]);
            assertNull(trRes[1]);

            Thread.sleep(200);
            assertEquals(0, server.requestCount());
        }
    }

    @Test
    public void oneShotDialogueAndUserTestWorkWhileDictationOffAndAbortOnRevocation() throws Exception {
        // Part A: Explicit one-shot user test / dialogue / journal work even when dictation is OFF.
        try (CountingServer server = new CountingServer()) {
            Context ctx = isolatedContext(server, "synthetic-model");
            assertFalse(PostProcessingSettings.isEnabled(ctx));

            PostProcessor.Config testCfg = PostProcessor.Config.forUserTest(ctx, null, false);
            LinkedBlockingQueue<String[]> testOut = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(SYNTHETIC_RAW, testCfg, (t, e) -> testOut.add(new String[]{t, e}));
            String[] testRes = testOut.poll(5, TimeUnit.SECONDS);
            assertNotNull(testRes);
            assertEquals(SYNTHETIC_STYLED, testRes[0]);
            assertNull(testRes[1]);
            assertEquals(1, server.requestCount());

            PostProcessor.Config journalCfg = PostProcessor.Config.forJournalAnalysis(ctx, "Summarize: ${output}");
            LinkedBlockingQueue<String[]> journalOut = new LinkedBlockingQueue<>();
            PostProcessor.runOnce(SYNTHETIC_RAW, journalCfg, (t, e) -> journalOut.add(new String[]{t, e}));
            String[] journalRes = journalOut.poll(5, TimeUnit.SECONDS);
            assertNotNull(journalRes);
            assertEquals(SYNTHETIC_STYLED, journalRes[0]);
            assertNull(journalRes[1]);
            assertEquals(2, server.requestCount());
        }

        // Part B: If consents are reset during an in-flight dialogue translation, late answer is dropped
        // and must never trigger UI update or TTS.
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch allowReply = new CountDownLatch(1);
        try (CountingServer server = new CountingServer(arrived, allowReply)) {
            Context ctx = isolatedContext(server, "synthetic-model");
            AiExecutionGateway gw = AiExecutionGateway.forApp(ctx);
            AiExecutionGateway.ConsentCheck dlgCheck = gw.prepareConsent(
                    AiExecutionGateway.ConsentScope.DIALOGUE_SINGLE_SHOT, "Translate: ${output}", 0, false);
            assertTrue(dlgCheck.needsConsent());
            PostProcessor.Config dlgCfg = gw.confirmAndAuthorize(dlgCheck);
            assertNotNull(dlgCfg);
            AtomicInteger ttsCalls = new AtomicInteger(0);
            LinkedBlockingQueue<String[]> dlgOut = new LinkedBlockingQueue<>();
            gw.run(SYNTHETIC_RAW, dlgCfg, true, true, (t, e) -> {
                if (e == null && t != null) {
                    ttsCalls.incrementAndGet();
                }
                dlgOut.add(new String[]{t, e});
            });

            assertTrue(arrived.await(5, TimeUnit.SECONDS));
            PostProcessingSettings.revokeConsentsAndDisable(ctx);
            allowReply.countDown();

            String[] res = dlgOut.poll(5, TimeUnit.SECONDS);
            assertNotNull(res);
            assertNull(res[0]);
            assertEquals("disabled", res[1]);
            assertEquals("Late dialogue answer after revocation must never trigger TTS", 0, ttsCalls.get());
        }
    }

    @Test
    public void dialogueAndNoteAiConsentsPersistPerRecipientAndResetOnChangeOrRevocation() throws Exception {
        try (CountingServer server = new CountingServer()) {
            Context ctx = isolatedContext(server, "model-a");
            String origUrl = PostProcessingSettings.getEndpoint(ctx);
            String recipient = PostProcessingSettings.recipientKey(ctx);

            assertFalse(PostProcessingSettings.hasDialogueConsent(ctx));
            assertFalse(PostProcessingSettings.hasDialogueConsentFor(ctx, recipient));
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmedFor(ctx, recipient));
            assertFalse(PostProcessingSettings.isRecordingAiDestinationConfirmedFor(ctx, recipient));

            // Legacy v0.31.0 note_ai_confirmed_target key must NEVER grant consent after upgrade.
            PostProcessingSettings.prefs(ctx).edit()
                    .putString("note_ai_confirmed_target", recipient)
                    .commit();
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(ctx));
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmedFor(ctx, recipient));

            // Mismatched recipient must be rejected.
            PostProcessingSettings.recordDialogueConsent(ctx, "evil.invalid|model-a");
            PostProcessingSettings.confirmNoteAiDestinationFor(ctx, "evil.invalid|model-a");
            PostProcessingSettings.confirmRecordingAiDestinationFor(ctx, "evil.invalid|model-a");
            assertFalse(PostProcessingSettings.hasDialogueConsent(ctx));
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(ctx));
            assertFalse(PostProcessingSettings.isRecordingAiDestinationConfirmed(ctx));

            // Confirming Note AI must NOT silently authorize Recording AI (and vice versa).
            PostProcessingSettings.confirmNoteAiDestinationFor(ctx, recipient);
            assertTrue(PostProcessingSettings.isNoteAiDestinationConfirmedFor(ctx, recipient));
            assertFalse(PostProcessingSettings.isRecordingAiDestinationConfirmedFor(ctx, recipient));

            // Recording remaining consents for exact recipient persists independently.
            PostProcessingSettings.recordDialogueConsent(ctx, recipient);
            PostProcessingSettings.confirmRecordingAiDestinationFor(ctx, recipient);
            assertTrue(PostProcessingSettings.hasDialogueConsentFor(ctx, recipient));
            assertTrue(PostProcessingSettings.isRecordingAiDestinationConfirmedFor(ctx, recipient));

            // Switching to Style mode keeps keyboard translation consent intact for instant re-enable.
            assertTrue(PostProcessingSettings.enableTranslationMode(ctx, recipient, TranslationSettings.ENGLISH));
            assertTrue(PostProcessingSettings.enableProcessingMode(ctx, recipient));
            assertTrue(PostProcessingSettings.hasProcessingConsentFor(ctx, recipient));
            assertTrue(PostProcessingSettings.hasTranslationConsentFor(ctx, recipient));

            // Explicit reset clears ALL 5 consents atomically.
            PostProcessingSettings.RevocationReport report = PostProcessingSettings.revokeConsentsAndDisable(ctx);
            assertTrue(report.persisted);
            assertEquals(5, report.clearedConsents);
            assertFalse(PostProcessingSettings.hasProcessingConsent(ctx));
            assertFalse(PostProcessingSettings.hasTranslationConsent(ctx));
            assertFalse(PostProcessingSettings.hasDialogueConsent(ctx));
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(ctx));
            assertFalse(PostProcessingSettings.isRecordingAiDestinationConfirmed(ctx));

            // Model change clears dialogue, note AI, and recording AI consents and returning does not restore them.
            PostProcessingSettings.recordDialogueConsent(ctx, recipient);
            PostProcessingSettings.confirmNoteAiDestinationFor(ctx, recipient);
            PostProcessingSettings.confirmRecordingAiDestinationFor(ctx, recipient);
            PostProcessingSettings.setModel(ctx, "model-b");
            assertFalse(PostProcessingSettings.hasDialogueConsent(ctx));
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(ctx));
            assertFalse(PostProcessingSettings.isRecordingAiDestinationConfirmed(ctx));
            PostProcessingSettings.setModel(ctx, "model-a");
            assertFalse(PostProcessingSettings.hasDialogueConsent(ctx));
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(ctx));
            assertFalse(PostProcessingSettings.isRecordingAiDestinationConfirmed(ctx));

            // Host change also clears all consents and returning does not restore them.
            PostProcessingSettings.recordDialogueConsent(ctx, recipient);
            PostProcessingSettings.confirmNoteAiDestinationFor(ctx, recipient);
            PostProcessingSettings.confirmRecordingAiDestinationFor(ctx, recipient);
            assertTrue(PostProcessingSettings.setEndpoint(ctx, "http://localhost:" + server.port()));
            assertFalse(PostProcessingSettings.hasDialogueConsent(ctx));
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(ctx));
            assertFalse(PostProcessingSettings.isRecordingAiDestinationConfirmed(ctx));
            assertTrue(PostProcessingSettings.setEndpoint(ctx, origUrl));
            assertFalse(PostProcessingSettings.hasDialogueConsent(ctx));
            assertFalse(PostProcessingSettings.isNoteAiDestinationConfirmed(ctx));
            assertFalse(PostProcessingSettings.isRecordingAiDestinationConfirmed(ctx));
        }
    }

    private static void runExpectDisabled(String input, PostProcessor.Config cfg) throws Exception {
        LinkedBlockingQueue<String[]> out = new LinkedBlockingQueue<>();
        PostProcessor.runOnce(input, cfg, (t, e) -> out.add(new String[]{t, e}));
        String[] res = out.poll(5, TimeUnit.SECONDS);
        assertNotNull(res);
        assertEquals("disabled", res[1]);
    }

    private static Context isolatedContext(CountingServer server, String model) {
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
        assertTrue(PostProcessingSettings.setEndpoint(isolated, "http://127.0.0.1:" + server.port()));
        PostProcessingSettings.setModel(isolated, model);
        return isolated;
    }

    private static final class CountingServer implements AutoCloseable {
        private final ServerSocket socket;
        private final AtomicInteger count = new AtomicInteger(0);
        private final Thread thread;
        private volatile boolean closed;

        CountingServer() throws IOException {
            this(null, null);
        }

        CountingServer(CountDownLatch onFirstRequest, CountDownLatch releaseReply) throws IOException {
            this.socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            this.thread = new Thread(() -> {
                while (!closed) {
                    try (Socket client = socket.accept()) {
                        client.setSoTimeout(5_000);
                        DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                        String first = readLine(in);
                        if (first == null || !first.startsWith("POST ")) continue;
                        int len = 0;
                        String line;
                        while ((line = readLine(in)) != null && !line.isEmpty()) {
                            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                                len = Integer.parseInt(line.substring(15).trim());
                            }
                        }
                        if (len > 0) {
                            byte[] buf = new byte[len];
                            in.readFully(buf);
                        }
                        count.incrementAndGet();
                        if (onFirstRequest != null) onFirstRequest.countDown();
                        if (releaseReply != null) {
                            try {
                                releaseReply.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        byte[] body = ("{\"choices\":[{\"message\":{\"content\":\"" + SYNTHETIC_STYLED + "\"}}]}")
                                .getBytes(StandardCharsets.UTF_8);
                        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
                        client.getOutputStream().write(hdr.getBytes(StandardCharsets.US_ASCII));
                        client.getOutputStream().write(body);
                        client.getOutputStream().flush();
                    } catch (IOException ignored) {
                        if (closed) break;
                    }
                }
            }, "consent-negative-http-server");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        int requestCount() {
            return count.get();
        }

        private static String readLine(DataInputStream in) throws IOException {
            StringBuilder sb = new StringBuilder();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') return sb.toString();
                if (b != '\r') sb.append((char) b);
            }
            return sb.length() == 0 ? null : sb.toString();
        }

        @Override
        public void close() throws IOException {
            closed = true;
            socket.close();
        }
    }
}
