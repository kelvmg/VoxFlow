package dev.voxflow.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal, dependency-light client for an OpenAI-compatible
 * {@code /chat/completions} endpoint.
 *
 * <p>Only the recognised text is sent. There is no audio parameter anywhere in
 * this class, and neither the text nor the API key is logged. Plain HTTP is
 * allowed because local inference servers commonly use it; the settings screen
 * warns about it.
 */
final class OpenAiCompatibleClient {

    /** Lets the caller cancel the request by disconnecting the socket. */
    interface ConnectionSink {
        void onOpen(HttpURLConnection connection);

        boolean isCancelled();
    }

    static final class Result {
        final String text;
        final String error;
        final boolean cancelled;
        /** HTTP status when the server answered; 0 otherwise. */
        final int status;

        private Result(String text, String error, boolean cancelled, int status) {
            this.text = text;
            this.error = error;
            this.cancelled = cancelled;
            this.status = status;
        }

        static Result ok(String text) {
            return new Result(text, null, false, 0);
        }

        static Result error(String error) {
            return new Result(null, error, false, 0);
        }

        static Result error(String error, int status) {
            return new Result(null, error, false, status);
        }

        static Result cancelled() {
            return new Result(null, "cancelled", true, 0);
        }
    }

    /** Outcome of a model-list request. {@code ids} is null when {@code error} is set. */
    static final class Models {
        final List<String> ids;
        final String error;
        final boolean cancelled;

        private Models(List<String> ids, String error, boolean cancelled) {
            this.ids = ids;
            this.error = error;
            this.cancelled = cancelled;
        }

        static Models ok(List<String> ids) {
            return new Models(ids, null, false);
        }

        static Models error(String error) {
            return new Models(null, error, false);
        }

        static Models cancelled() {
            return new Models(null, "cancelled", true);
        }
    }

    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    /** Small enough that a consent change is noticed during the body write. */
    private static final int BODY_CHUNK_BYTES = 4096;
    private static final int MAX_ERROR_CHARS = 300;
    /**
     * A blocking socket call cannot notice the switch by itself. A watcher
     * drops the request soon after consent is withdrawn, so a wait for
     * response headers or for body data does not outlive the switch.
     */
    private static final long CONSENT_POLL_MS = 100;
    private static final ScheduledExecutorService CONSENT_WATCH =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "consent-watch");
                thread.setDaemon(true);
                return thread;
            });
    private static final ExecutorService RESPONSE_READERS =
            boundedDaemonPool("response-reader", 4);
    /** Dropping a socket can wait for a blocked reader, so it runs apart. */
    private static final ExecutorService ABORTS =
            boundedDaemonPool("request-abort", 4);

    private static ExecutorService boundedDaemonPool(String name, int maxThreads) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                maxThreads, maxThreads, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread thread = new Thread(r, name);
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private OpenAiCompatibleClient() {
    }

    static Result complete(String endpoint,
                           String model,
                           String apiKey,
                           String transcript,
                           String promptTemplate,
                           int timeoutMs,
                           ConnectionSink sink) {
        return complete(endpoint, model, apiKey, PostProcessingLogic.fillPrompt(promptTemplate, transcript),
                timeoutMs, null, false, false, sink);
    }

    /**
     * Runs one chat completion. The two flags decide which optional fields go
     * out: a server that rejects them gets a second attempt without them.
     */
    static Result complete(String endpoint,
                           String model,
                           String apiKey,
                           String prompt,
                           int timeoutMs,
                           ModelParams params,
                           boolean withReasoning,
                           boolean withOptional,
                           ConnectionSink sink) {
        final String url;
        final String body;
        try {
            url = PostProcessingLogic.buildChatCompletionsUrl(endpoint);
            body = PostProcessingLogic.buildRequestJson(
                    model, prompt, params, withReasoning, withOptional);
        } catch (RuntimeException e) {
            return Result.error("invalid settings");
        }

        HttpURLConnection connection = null;
        ScheduledFuture<?> watch = null;
        // Written by the request thread, read by the watcher and the abort
        // task, so the hand-off must be safe across threads.
        AtomicReference<InputStream> responseStream = new AtomicReference<>();
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(Math.max(1000, Math.min(10000, timeoutMs)));
            connection.setReadTimeout(Math.max(1000, timeoutMs));
            connection.setDoOutput(true);
            connection.setUseCaches(false);
            // A redirect must not carry the API key to another host.
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Accept", "application/json");
            if (!applyAuthorization(connection, apiKey)) {
                return Result.error("invalid API key");
            }
            watch = watchConsent(connection, sink, responseStream);
            if (sink != null) {
                sink.onOpen(connection);
                if (sink.isCancelled()) {
                    // Cancellation may already have disconnected the socket in
                    // onOpen; do not open the request body or send the text.
                    return Result.cancelled();
                }
            }

            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(payload.length);
            // getOutputStream() may already open the connection. Re-read
            // consent right before it so a withdrawal between onOpen and this
            // point does not even start the request.
            if (sink != null && sink.isCancelled()) {
                return Result.cancelled();
            }
            try (OutputStream out = connection.getOutputStream()) {
                if (!writeBody(out, payload, sink)) {
                    // Drop the socket before the buffered stream is closed:
                    // closing alone could still flush the rest of the body.
                    connection.disconnect();
                    return Result.cancelled();
                }
            }

            if (sink != null && sink.isCancelled()) {
                return Result.cancelled();
            }

            long deadline = System.currentTimeMillis()
                    + Math.max(1000, timeoutMs);
            int status = connection.getResponseCode();
            // Consent may have been withdrawn while the client waited for the
            // response. Do not read the body in that case.
            if (sink != null && sink.isCancelled()) {
                return Result.cancelled();
            }
            InputStream stream = status >= 200 && status < 300
                    ? connection.getInputStream()
                    : connection.getErrorStream();
            responseStream.set(stream);
            String response = readLimited(stream, sink, connection, deadline);
            if (sink != null && sink.isCancelled()) {
                return Result.cancelled();
            }
            if (response == null) {
                return Result.error("response too large");
            }

            if (status < 200 || status >= 300) {
                return Result.error(httpError(connection, status, response), status);
            }

            PostProcessingLogic.Response parsed = PostProcessingLogic.parseResponse(response);
            if (parsed.truncated) {
                // A cut-off answer would silently drop the end of a dictation.
                return Result.error("response truncated by the model");
            }
            return Result.ok(PostProcessingLogic.sanitizeOutput(parsed.content));
        } catch (SocketTimeoutException e) {
            return Result.error("timeout");
        } catch (PostProcessingLogic.ApiException e) {
            return Result.error(PostProcessingLogic.shortError(e.getMessage()));
        } catch (IllegalArgumentException e) {
            // The message of such an exception can repeat a header value or a
            // URL, so it is neither returned nor logged: fixed text only.
            return Result.error("invalid settings");
        } catch (IOException e) {
            if (sink != null && sink.isCancelled()) {
                return Result.cancelled();
            }
            return Result.error("network error");
        } finally {
            if (watch != null) watch.cancel(false);
            if (connection != null) {
                if (sink != null && sink.isCancelled()) {
                    abort(connection, responseStream.get());
                } else {
                    // A close can throw while a helper thread is still
                    // reading. The request is finished at this point, so the
                    // call must not escape and stop the app.
                    try {
                        connection.disconnect();
                    } catch (RuntimeException ignored) {
                        // The connection is being dropped anyway.
                    }
                }
            }
        }
    }

    /**
     * Fetches the model identifiers the server reports for this key.
     *
     * <p>A GET with no request body. Only the key is sent; no dictation text
     * reaches this method. Redirects stay disabled so the key cannot follow a
     * 30x answer to another host.
     */
    static Models listModels(String endpoint,
                             String apiKey,
                             int timeoutMs,
                             ConnectionSink sink) {
        final String url;
        try {
            url = PostProcessingLogic.buildModelsUrl(endpoint);
        } catch (RuntimeException e) {
            return Models.error("invalid settings");
        }

        HttpURLConnection connection = null;
        ScheduledFuture<?> watch = null;
        // Written by the request thread, read by the watcher and the abort
        // task, so the hand-off must be safe across threads.
        AtomicReference<InputStream> responseStream = new AtomicReference<>();
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(Math.max(1000, Math.min(10000, timeoutMs)));
            connection.setReadTimeout(Math.max(1000, timeoutMs));
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            if (!applyAuthorization(connection, apiKey)) {
                return Models.error("invalid API key");
            }
            watch = watchConsent(connection, sink, responseStream);
            if (sink != null) {
                sink.onOpen(connection);
                if (sink.isCancelled()) {
                    return Models.cancelled();
                }
            }

            long deadline = System.currentTimeMillis()
                    + Math.max(1000, timeoutMs);
            int status = connection.getResponseCode();
            // Consent may have been withdrawn while the client waited for the
            // response. Do not read the body in that case.
            if (sink != null && sink.isCancelled()) {
                return Models.cancelled();
            }
            InputStream stream = status >= 200 && status < 300
                    ? connection.getInputStream()
                    : connection.getErrorStream();
            responseStream.set(stream);
            String response = readLimited(stream, sink, connection, deadline);
            if (sink != null && sink.isCancelled()) {
                return Models.cancelled();
            }
            if (response == null) {
                return Models.error("response too large");
            }
            if (status < 200 || status >= 300) {
                return Models.error(httpError(connection, status, response));
            }
            if (sink != null && sink.isCancelled()) {
                return Models.cancelled();
            }
            try {
                return Models.ok(PostProcessingLogic.parseModelIds(response));
            } catch (IllegalArgumentException e) {
                return Models.error("unexpected response");
            }
        } catch (SocketTimeoutException e) {
            return Models.error("timeout");
        } catch (IOException e) {
            if (sink != null && sink.isCancelled()) {
                return Models.cancelled();
            }
            return Models.error("network error");
        } finally {
            if (watch != null) watch.cancel(false);
            if (connection != null) {
                if (sink != null && sink.isCancelled()) {
                    abort(connection, responseStream.get());
                } else {
                    // A close can throw while a helper thread is still
                    // reading. The request is finished at this point, so the
                    // call must not escape and stop the app.
                    try {
                        connection.disconnect();
                    } catch (RuntimeException ignored) {
                        // The connection is being dropped anyway.
                    }
                }
            }
        }
    }

    /**
     * Applies the bearer header. Returns false for a value that must not reach
     * the HTTP layer, whose exception repeats the header value.
     */
    private static boolean applyAuthorization(HttpURLConnection connection, String apiKey) {
        // Validate the raw value first: trim() would silently strip a leading
        // or trailing control character (including NUL), and such a key would
        // then be sent as if it were valid.
        String rawKey = apiKey == null ? "" : apiKey;
        if (!rawKey.isEmpty() && !PostProcessingLogic.isValidHeaderValue(rawKey)) {
            // Reject before setRequestProperty: its exception repeats the
            // header value, which here is the key itself.
            return false;
        }
        String key = rawKey.trim();
        if (!key.isEmpty()) {
            connection.setRequestProperty("Authorization", "Bearer " + key);
        }
        return true;
    }

    private static String httpError(HttpURLConnection connection, int status, String body) {
        String detail = PostProcessingLogic.errorMessageOrNull(body);
        if (detail == null) detail = "";
        detail = detail.trim().replace('\n', ' ');
        if (detail.length() > MAX_ERROR_CHARS) {
            detail = detail.substring(0, MAX_ERROR_CHARS) + "...";
        }
        if (!detail.isEmpty()) {
            return "HTTP " + status + ": " + detail;
        }
        // A 401 body is often unreadable to HttpURLConnection: it reserves
        // authentication failures for itself and exposes no error stream.
        if (status == 401) return "HTTP 401: authentication failed";
        if (status == 403) return "HTTP 403: access denied";
        try {
            String reason = connection.getResponseMessage();
            if (reason != null && !reason.trim().isEmpty()
                    && !"ok".equalsIgnoreCase(reason.trim())) {
                return "HTTP " + status + ": " + reason.trim();
            }
        } catch (IOException ignored) {
            // Fall through to the bare status.
        }
        return "HTTP " + status;
    }

    /**
     * Disconnects the request as soon as the sink reports a withdrawn
     * consent. A blocking read or a wait for response headers would otherwise
     * keep the connection open until data arrives or the timeout expires.
     */
    private static ScheduledFuture<?> watchConsent(HttpURLConnection connection,
                                                   ConnectionSink sink,
                                                   AtomicReference<InputStream> responseStream) {
        if (sink == null) return null;
        AtomicBoolean aborted = new AtomicBoolean(false);
        return CONSENT_WATCH.scheduleWithFixedDelay(() -> {
            if (sink.isCancelled() && aborted.compareAndSet(false, true)) {
                abort(connection, responseStream.get());
            }
        }, CONSENT_POLL_MS, CONSENT_POLL_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Writes the body in small parts and stops between them when consent is
     * withdrawn. The text is small, but a single large write could already be
     * in flight when the switch changes.
     */
    private static boolean writeBody(OutputStream out, byte[] payload,
                                     ConnectionSink sink) throws IOException {
        int offset = 0;
        while (offset < payload.length) {
            if (sink != null && sink.isCancelled()) return false;
            int chunk = Math.min(BODY_CHUNK_BYTES, payload.length - offset);
            out.write(payload, offset, chunk);
            offset += chunk;
        }
        return true;
    }

    /**
     * Reads the answer and returns as soon as consent is withdrawn, so a
     * server that sends headers and then trickles the body cannot keep the
     * request alive after the switch was turned off. A null result also means
     * the answer exceeded the size limit; the caller distinguishes the two by
     * asking {@link ConnectionSink#isCancelled()} again. The read itself runs
     * on a helper thread: a read already waiting for data cannot be
     * interrupted on every runtime, so the caller stops waiting and drops the
     * connection instead of holding the request until the timeout.
     */
    private static String readLimited(InputStream stream, ConnectionSink sink,
                                      HttpURLConnection connection, long deadline)
            throws IOException {
        if (stream == null) return "";
        Future<String> reader = RESPONSE_READERS.submit(() -> readAll(stream, sink));
        while (true) {
            try {
                return reader.get(CONSENT_POLL_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (sink != null && sink.isCancelled()) {
                    stopRead(reader, stream, connection);
                    return null;
                }
                if (System.currentTimeMillis() >= deadline) {
                    stopRead(reader, stream, connection);
                    throw new SocketTimeoutException("read timed out");
                }
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException) throw (IOException) cause;
                // A runtime failure of the reader (for example a body that
                // refuses to close) is a failed request, not a reason to take
                // the caller's thread down.
                throw new IOException("read failed");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        }
    }

    private static void stopRead(Future<String> reader, InputStream stream,
                                 HttpURLConnection connection) {
        reader.cancel(true);
        abort(connection, stream);
    }

    /**
     * Drops the socket on a helper thread. The call must not be held by a
     * reader that is already waiting for data, and it must never take the
     * process down: a closing body can throw while another thread is reading
     * it, and an uncaught exception on a pool thread stops the app on Android.
     */
    /** Disconnects an active connection asynchronously on the bounded abort pool. */
    static void abortAsync(HttpURLConnection connection) {
        if (connection != null) {
            abort(connection, null);
        }
    }

    private static void abort(HttpURLConnection connection, InputStream stream) {
        ABORTS.execute(() -> {
            try {
                // The socket goes first: it interrupts a blocked read without
                // touching the body from this thread. The reader closes its
                // own stream when the read fails.
                connection.disconnect();
            } catch (RuntimeException ignored) {
                // The connection is being dropped anyway.
            }
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException | RuntimeException ignored) {
                    // A body read by another thread may refuse to close.
                }
            }
        });
    }

    /** A read stopped because consent was withdrawn during the answer. */
    private static final class ConsentWithdrawnException extends IOException {
        ConsentWithdrawnException() {
            super("consent withdrawn");
        }
    }

    /**
     * Reads until end of stream, refusing an oversized answer. Consent is
     * read again before every single read, so no further bytes are copied
     * once the switch is off; the caller's poll ends the wait even when a
     * read is already blocked.
     */
    private static String readAll(InputStream stream, ConnectionSink sink)
            throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while (true) {
                if (sink != null && sink.isCancelled()) {
                    throw new ConsentWithdrawnException();
                }
                read = stream.read(buffer);
                if (read == -1) break;
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    return null;
                }
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } finally {
            // The abort path may close the same body from another thread. A
            // failed close there must not become an uncaught exception that
            // stops the app: the request is over either way.
            try {
                stream.close();
            } catch (IOException | RuntimeException ignored) {
                // Nothing is read after this point.
            }
        }
    }
}
