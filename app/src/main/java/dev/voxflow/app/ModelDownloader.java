package dev.voxflow.app;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Downloads one model file into {@code files/models/} and verifies it before
 * it becomes visible as a model.
 *
 * <p>The caller supplies a unique temporary file (see
 * {@link ModelStore#newPartFile(File)}) so an import and a download never write
 * to the same path. The SHA-256 is computed on the fly. Only a complete file
 * with the expected size and digest is renamed to its final name; every other
 * outcome removes the partial file, and a file system that refuses the delete
 * leaves it behind without hiding the result. There is no resume: a broken
 * connection starts over, which keeps the published model either absent or
 * valid. A temporary file can remain when the delete is refused or the process
 * is killed, and the next cleanup only tries to remove it again.
 *
 * <p>Runs on a worker thread. {@link #cancel()} may be called from any thread.
 */
public final class ModelDownloader {
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final long REPORT_INTERVAL_NS = 100_000_000L;
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int SHA_PREFIX = 12;

    public enum Failure { NONE, CANCELLED, SPACE, NETWORK, HTTP, SIZE, CHECKSUM, SAVE }

    public static final class Result {
        public final Failure failure;
        /** Short technical detail for the message, or "" when there is none. */
        public final String detail;
        /** Missing bytes found before the transfer; 0 when the cause is unknown. */
        public final long shortfall;
        /** Bytes actually received, for a size mismatch. */
        public final long received;
        /** Bytes the catalog expects, for a size mismatch. */
        public final long expected;

        Result(Failure failure, String detail) {
            this(failure, detail, 0, 0, 0);
        }

        private Result(Failure failure, String detail, long shortfall,
                       long received, long expected) {
            this.failure = failure;
            this.detail = detail == null ? "" : detail;
            this.shortfall = shortfall;
            this.received = received;
            this.expected = expected;
        }

        /** A pre-flight check that knows exactly how many bytes are missing. */
        static Result space(long shortfall) {
            return new Result(Failure.SPACE, "", shortfall, 0, 0);
        }

        /** The body length differs from the catalog. */
        static Result size(long received, long expected) {
            return new Result(Failure.SIZE, "", 0, received, expected);
        }
    }

    public interface Listener {
        /** Called on the worker thread, at most about ten times per second. */
        void onProgress(long received, long total);
    }

    /** Lets the transfer stop between any two buffers. */
    public interface CancelCheck {
        boolean isCancelled();
    }

    static final class CopyResult {
        final long bytes;
        final String sha256;

        CopyResult(long bytes, String sha256) {
            this.bytes = bytes;
            this.sha256 = sha256;
        }
    }

    /** A failure detected while copying bytes, carrying the user-facing kind. */
    static final class TransferException extends Exception {
        final Result result;
        final Failure failure;

        TransferException(Result result) {
            this.result = result;
            this.failure = result.failure;
        }
    }

    /** Creates the connection; tests replace it to serve bytes without a server. */
    interface ConnectionOpener {
        HttpURLConnection open(URL url) throws IOException;
    }

    private final Object commitLock = new Object();
    private volatile boolean cancelled;
    private volatile HttpURLConnection connection;

    public boolean isCancelled() {
        return cancelled;
    }

    /**
     * Stops the transfer. The flag shares a lock with the final rename, so a
     * cancel either prevents the file from appearing or arrives after a fully
     * verified model was published. It never leaves a model the user cancelled.
     */
    public void cancel() {
        synchronized (commitLock) {
            cancelled = true;
        }
        HttpURLConnection c = connection;
        if (c != null) {
            try {
                c.disconnect();
            } catch (RuntimeException e) {
                // The transfer still sees the cancel flag. A broken connection
                // must not escape into the screen that asked for the cancel.
            }
        }
    }

    /** The archive is verified already; publishing its contents shares cancellation's lock. */
    void publishInstallation(Path staging, Path destination) throws IOException {
        synchronized (commitLock) {
            if (cancelled) throw new InterruptedIOException();
            Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    /**
     * Downloads {@code url} into {@code part} and moves it to {@code dest}
     * after checking it against {@code expectedBytes} and
     * {@code expectedSha256}. {@code freeSpaceMargin} is extra room kept free
     * beyond the file itself.
     */
    public Result download(String url, File dest, File part, long expectedBytes,
                           String expectedSha256, long freeSpaceMargin,
                           Listener listener) {
        return download(url, parsed -> (HttpURLConnection) parsed.openConnection(),
                dest, part, expectedBytes, expectedSha256, freeSpaceMargin, listener);
    }

    /** The same transfer with an injectable connection, used by the tests. */
    Result download(String url, ConnectionOpener opener, File dest, File part,
                    long expectedBytes, String expectedSha256, long freeSpaceMargin,
                    Listener listener) {
        File dir = dest.getParentFile();
        if (dir == null) {
            return new Result(Failure.SAVE, "no parent directory");
        }
        deleteQuietly(part);

        long required = requiredFreeSpace(expectedBytes, freeSpaceMargin);
        long usable = dir.getUsableSpace();
        if (usable < required) {
            return Result.space(required - usable);
        }

        Result result = new Result(Failure.SAVE, "download did not finish");
        HttpURLConnection c = null;
        try {
            URL parsed = new URL(url);
            if (!"https".equals(parsed.getProtocol())) {
                throw new DownloadException(new Result(Failure.HTTP, parsed.getProtocol()));
            }
            c = opener.open(parsed);
            connection = c;
            if (cancelled) throw new DownloadException(new Result(Failure.CANCELLED, ""));
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "VoxFlow model download");

            int code = c.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new DownloadException(new Result(Failure.HTTP, "HTTP " + code));
            }
            // Android follows redirects within HTTPS but not across protocols,
            // so a redirect to plain HTTP never reaches the body on its own.
            // This check is the second guard: whatever connection we end up
            // with must be HTTPS before any of the body is read.
            if (!"https".equals(c.getURL().getProtocol())) {
                throw new DownloadException(new Result(Failure.HTTP,
                        "redirected to " + c.getURL().getProtocol()));
            }

            long total = c.getContentLengthLong();
            if (total <= 0) total = expectedBytes;

            CopyResult copy;
            try (InputStream in = c.getInputStream()) {
                OutputStream out;
                try {
                    out = new FileOutputStream(part);
                } catch (IOException e) {
                    throw new DownloadException(new Result(Failure.SPACE,
                            String.valueOf(e.getMessage())));
                }
                try (OutputStream closeOut = out) {
                    copy = copyHashing(in, closeOut, total, expectedBytes, listener, this::isCancelled);
                }
            } catch (TransferException e) {
                throw new DownloadException(e.result);
            }
            if (listener != null) listener.onProgress(copy.bytes, total);
            // Size first: a truncated body then reports both numbers instead of
            // a checksum mismatch that hides them.
            if (copy.bytes != expectedBytes) {
                throw new DownloadException(Result.size(copy.bytes, expectedBytes));
            }
            if (!copy.sha256.equalsIgnoreCase(expectedSha256)) {
                throw new DownloadException(new Result(Failure.CHECKSUM,
                        checksumDetail(expectedSha256, copy.sha256)));
            }
            synchronized (commitLock) {
                // A cancel may arrive after the last buffer was read. Do not
                // publish a file the user asked to abandon.
                if (cancelled) throw new DownloadException(new Result(Failure.CANCELLED, ""));
                Failure outcome = finish(part, dest, copy.bytes, copy.sha256,
                        expectedBytes, expectedSha256);
                if (outcome == Failure.SIZE) {
                    throw new DownloadException(Result.size(copy.bytes, expectedBytes));
                }
                if (outcome != Failure.NONE) {
                    throw new DownloadException(new Result(outcome, ""));
                }
            }
            result = new Result(Failure.NONE, "");
        } catch (DownloadException e) {
            result = e.result;
        } catch (IOException e) {
            result = cancelled ? new Result(Failure.CANCELLED, "")
                    : new Result(Failure.NETWORK, String.valueOf(e.getMessage()));
        } catch (Exception e) {
            result = new Result(Failure.SAVE, String.valueOf(e.getMessage()));
        } finally {
            connection = null;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (RuntimeException e) {
                    // A failing connection must not hide the outcome or skip
                    // the cleanup below.
                }
            }
            if (result.failure != Failure.NONE) {
                deleteQuietly(part);
            }
        }
        return result;
    }

    /**
     * Removes a partial file without letting a file-system refusal replace the
     * outcome the caller has to show. A model is either published whole or not
     * at all, but a delete that throws must not skip the result and the
     * remaining cleanup.
     */
    static void deleteQuietly(File file) {
        try {
            file.delete();
        } catch (RuntimeException e) {
            // Best effort: the caller still reports the transfer result.
        }
    }

    /**
     * Copies the stream while hashing it and stops on cancel or when the body
     * grows past {@code maxBytes}. A write error is reported as {@link
     * Failure#SPACE}: the network delivered the bytes, the disk could not keep
     * them. The returned digest is computed from the bytes actually read, so
     * the caller never compares an expected value with itself.
     */
    static CopyResult copyHashing(InputStream in, OutputStream out,
                                  long totalForProgress, long maxBytes,
                                  Listener listener, CancelCheck cancel)
            throws IOException, TransferException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is unavailable", e);
        }
        long received = 0;
        long lastReport = System.nanoTime();
        byte[] buf = new byte[BUFFER_BYTES];
        int read;
        while ((read = in.read(buf)) != -1) {
            if (cancel != null && cancel.isCancelled()) {
                throw new TransferException(new Result(Failure.CANCELLED, ""));
            }
            if (received + read > maxBytes) {
                throw new TransferException(Result.size(received + read, maxBytes));
            }
            try {
                out.write(buf, 0, read);
            } catch (IOException e) {
                throw new TransferException(new Result(Failure.SPACE,
                        String.valueOf(e.getMessage())));
            }
            digest.update(buf, 0, read);
            received += read;
            long now = System.nanoTime();
            if (listener != null && now - lastReport >= REPORT_INTERVAL_NS) {
                lastReport = now;
                listener.onProgress(received, totalForProgress);
            }
        }
        return new CopyResult(received, hex(digest.digest()));
    }

    /** Finishes a downloaded file: size, digest, then the rename. Removes the
     *  partial file on any mismatch, so a model is either absent or valid. A
     *  refused delete leaves the partial file, but the failure is still
     *  reported. An existing file is never replaced: another download or an
     *  import may have published it first. */
    static Failure finish(File part, File dest, long received, String actualSha256,
                          long expectedBytes, String expectedSha256) {
        if (received != expectedBytes) {
            deleteQuietly(part);
            return Failure.SIZE;
        }
        if (!actualSha256.equalsIgnoreCase(expectedSha256)) {
            deleteQuietly(part);
            return Failure.CHECKSUM;
        }
        if (dest.exists()) {
            deleteQuietly(part);
            return Failure.SAVE;
        }
        if (!part.renameTo(dest)) {
            deleteQuietly(part);
            return Failure.SAVE;
        }
        return Failure.NONE;
    }

    /** Free space the download needs: the file plus the safety margin. */
    static long requiredFreeSpace(long expectedBytes, long freeSpaceMargin) {
        return expectedBytes + freeSpaceMargin;
    }

    /** How much more space the user has to free, or zero when it fits. */
    static long freeSpaceShortfall(long usable, long expectedBytes, long freeSpaceMargin) {
        return Math.max(0, requiredFreeSpace(expectedBytes, freeSpaceMargin) - usable);
    }

    /** Start of the expected and received digests, for the error message. */
    static String checksumDetail(String expected, String actual) {
        return shaPrefix(expected) + " != " + shaPrefix(actual);
    }

    private static String shaPrefix(String value) {
        if (value == null) return "?";
        return value.length() > SHA_PREFIX ? value.substring(0, SHA_PREFIX) : value;
    }

    /** Lowercase hex, the form used by the catalog and by SHA-256 tools. */
    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    /** Small helper used by the unit tests; the download streams its digest. */
    static String sha256Hex(byte[] data) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static final class DownloadException extends Exception {
        final Result result;

        DownloadException(Result result) {
            this.result = result;
        }
    }
}
