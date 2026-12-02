package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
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
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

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
        return isolated;
    }

    private static String reply(ServerSocket server, int status, String json) throws Exception {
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
