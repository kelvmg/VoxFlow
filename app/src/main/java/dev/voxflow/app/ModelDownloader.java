package dev.voxflow.app;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Downloads one model file into {@code files/models/} and verifies it before
 * it becomes visible as a model.
 *
 * <p>The file is written as {@code <name>.part} while the SHA-256 is computed
 * on the fly. Only a complete file with the expected size and digest is
 * renamed to its final name; every other outcome deletes the partial file.
 * There is no resume: a broken connection starts over, which keeps the state
 * on disk either absent or valid.
 *
 * <p>Runs on a worker thread. {@link #cancel()} may be called from any thread.
 */
public final class ModelDownloader {
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final long REPORT_INTERVAL_NS = 100_000_000L;
    private static final int BUFFER_BYTES = 64 * 1024;

    public enum Failure { NONE, CANCELLED, SPACE, NETWORK, HTTP, SIZE, CHECKSUM, SAVE }

    public static final class Result {
        public final Failure failure;
        /** Short technical detail for the message, or "" when there is none. */
        public final String detail;

        Result(Failure failure, String detail) {
            this.failure = failure;
            this.detail = detail == null ? "" : detail;
        }
    }

    public interface Listener {
        /** Called on the worker thread, at most about ten times per second. */
        void onProgress(long received, long total);
    }

    private volatile boolean cancelled;
    private volatile HttpURLConnection connection;

    public boolean isCancelled() {
        return cancelled;
    }

    public void cancel() {
        cancelled = true;
        HttpURLConnection c = connection;
        if (c != null) c.disconnect();
    }

    /**
     * Downloads {@code url} to {@code dest} and checks it against
     * {@code expectedBytes} and {@code expectedSha256}. {@code freeSpaceMargin}
     * is extra room kept free beyond the file itself.
     */
    public Result download(String url, File dest, long expectedBytes,
                           String expectedSha256, long freeSpaceMargin,
                           Listener listener) {
        File dir = dest.getParentFile();
        File part = new File(dir, dest.getName() + ".part");
        part.delete();

        if (dir.getUsableSpace() < expectedBytes + freeSpaceMargin) {
            return new Result(Failure.SPACE, "");
        }

        Failure failure = Failure.NONE;
        String detail = "";
        HttpURLConnection c = null;
        try {
            URL parsed = new URL(url);
            if (!"https".equals(parsed.getProtocol())) {
                return new Result(Failure.HTTP, parsed.getProtocol());
            }
            c = (HttpURLConnection) parsed.openConnection();
            connection = c;
            if (cancelled) return new Result(Failure.CANCELLED, "");
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "VoxFlow model download");

            int code = c.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new DownloadException(Failure.HTTP, "HTTP " + code);
            }
            // Redirects are followed automatically, including a redirect to
            // plain HTTP. The checksum would still catch changed bytes, but
            // downloading over HTTP is not acceptable: stop before the body.
            if (!"https".equals(c.getURL().getProtocol())) {
                throw new DownloadException(Failure.HTTP,
                        "redirected to " + c.getURL().getProtocol());
            }

            long total = c.getContentLengthLong();
            if (total <= 0) total = expectedBytes;

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long received = 0;
            long lastReport = System.nanoTime();
            try (InputStream in = c.getInputStream();
                 OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[BUFFER_BYTES];
                int read;
                while ((read = in.read(buf)) != -1) {
                    if (cancelled) throw new DownloadException(Failure.CANCELLED, "");
                    out.write(buf, 0, read);
                    digest.update(buf, 0, read);
                    received += read;
                    long now = System.nanoTime();
                    if (now - lastReport >= REPORT_INTERVAL_NS) {
                        lastReport = now;
                        listener.onProgress(received, total);
                    }
                }
            }
            listener.onProgress(received, total);

            Failure outcome = finish(part, dest, received, hex(digest.digest()),
                    expectedBytes, expectedSha256);
            if (outcome == Failure.SIZE) {
                throw new DownloadException(Failure.SIZE, received + "/" + expectedBytes);
            }
            if (outcome != Failure.NONE) {
                throw new DownloadException(outcome, "");
            }
        } catch (DownloadException e) {
            failure = e.failure;
            detail = e.detail;
        } catch (IOException e) {
            failure = cancelled ? Failure.CANCELLED : Failure.NETWORK;
            detail = cancelled ? "" : String.valueOf(e.getMessage());
        } catch (Exception e) {
            failure = Failure.SAVE;
            detail = String.valueOf(e.getMessage());
        } finally {
            connection = null;
            if (c != null) c.disconnect();
            if (failure != Failure.NONE) part.delete();
        }
        return new Result(failure, detail);
    }

    /** Finishes a downloaded file: size, digest, then the rename. Deletes the
     *  partial file on any mismatch, so a model is either absent or valid. */
    static Failure finish(File part, File dest, long received, String actualSha256,
                          long expectedBytes, String expectedSha256) {
        if (received != expectedBytes) {
            part.delete();
            return Failure.SIZE;
        }
        if (!actualSha256.equalsIgnoreCase(expectedSha256)) {
            part.delete();
            return Failure.CHECKSUM;
        }
        if (!part.renameTo(dest)) {
            part.delete();
            return Failure.SAVE;
        }
        return Failure.NONE;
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
        final Failure failure;
        final String detail;

        DownloadException(Failure failure, String detail) {
            this.failure = failure;
            this.detail = detail;
        }
    }
}
