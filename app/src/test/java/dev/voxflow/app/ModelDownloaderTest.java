package dev.voxflow.app;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The parts of a download that can run without a server: the copy that hashes
 * the bytes, the size and checksum check, the free-space calculation and the
 * final rename. A damaged or truncated file has to be rejected and removed.
 */
public class ModelDownloaderTest {
    private static final byte[] BODY = "synthetic model bytes".getBytes(StandardCharsets.UTF_8);

    private static File tempDir() throws Exception {
        return Files.createTempDirectory("voxflow-download").toFile();
    }

    private static File partFile(File dir) throws Exception {
        File part = new File(dir, "model.gguf.part");
        Files.write(part.toPath(), BODY);
        return part;
    }

    @Test
    public void finishMovesVerifiedFileIntoPlace() throws Exception {
        File dir = tempDir();
        File part = partFile(dir);
        File dest = new File(dir, "model.gguf");

        ModelDownloader.Failure result = ModelDownloader.finish(part, dest,
                BODY.length, ModelDownloader.sha256Hex(BODY), BODY.length,
                ModelDownloader.sha256Hex(BODY));

        assertEquals(ModelDownloader.Failure.NONE, result);
        assertFalse(part.exists());
        assertTrue(dest.isFile());
        assertEquals(BODY.length, dest.length());
    }

    @Test
    public void checksumMismatchDeletesTheFile() throws Exception {
        File dir = tempDir();
        File part = partFile(dir);
        File dest = new File(dir, "model.gguf");
        String wrong = ModelDownloader.sha256Hex("other bytes".getBytes(StandardCharsets.UTF_8));

        ModelDownloader.Failure result = ModelDownloader.finish(part, dest,
                BODY.length, wrong, BODY.length, ModelDownloader.sha256Hex(BODY));

        assertEquals(ModelDownloader.Failure.CHECKSUM, result);
        assertFalse(part.exists());
        assertFalse(dest.exists());
    }

    /** The catalog stores lowercase hex; a file must still match in any case. */
    @Test
    public void checksumComparisonIgnoresCase() throws Exception {
        File dir = tempDir();
        File part = partFile(dir);
        File dest = new File(dir, "model.gguf");

        ModelDownloader.Failure result = ModelDownloader.finish(part, dest,
                BODY.length, ModelDownloader.sha256Hex(BODY).toUpperCase(),
                BODY.length, ModelDownloader.sha256Hex(BODY));

        assertEquals(ModelDownloader.Failure.NONE, result);
        assertTrue(dest.isFile());
    }

    @Test
    public void incompleteFileIsDeletedWithoutRename() throws Exception {
        File dir = tempDir();
        File part = partFile(dir);
        File dest = new File(dir, "model.gguf");

        ModelDownloader.Failure result = ModelDownloader.finish(part, dest,
                BODY.length - 1, ModelDownloader.sha256Hex(BODY), BODY.length,
                ModelDownloader.sha256Hex(BODY));

        assertEquals(ModelDownloader.Failure.SIZE, result);
        assertFalse(part.exists());
        assertFalse(dest.exists());
    }

    @Test
    public void failedRenameLeavesNoPartialFile() throws Exception {
        File dir = tempDir();
        File part = partFile(dir);
        File dest = new File(new File(dir, "missing"), "model.gguf");

        ModelDownloader.Failure result = ModelDownloader.finish(part, dest,
                BODY.length, ModelDownloader.sha256Hex(BODY), BODY.length,
                ModelDownloader.sha256Hex(BODY));

        assertEquals(ModelDownloader.Failure.SAVE, result);
        assertFalse(part.exists());
        assertFalse(dest.exists());
    }

    @Test
    public void onlyHttpsUrlsAreAccepted() throws Exception {
        // The scheme check runs before any network call, so no server is needed.
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        ModelDownloader.Result result = new ModelDownloader().download(
                "http://example.invalid/model.gguf", dest, new File(dir, "part"),
                BODY.length, ModelDownloader.sha256Hex(BODY), 0, (received, total) -> { });
        assertEquals(ModelDownloader.Failure.HTTP, result.failure);
    }

    /** Serves bytes from memory while still presenting an https URL. */
    private static final class FakeConnection extends HttpURLConnection {
        private final InputStream body;
        private final long declared;
        private final boolean failOnDisconnect;

        FakeConnection(URL url, byte[] body, long declared) {
            this(url, new ByteArrayInputStream(body), declared, false);
        }

        FakeConnection(URL url, byte[] body, long declared, boolean failOnDisconnect) {
            this(url, new ByteArrayInputStream(body), declared, failOnDisconnect);
        }

        FakeConnection(URL url, InputStream body, long declared) {
            this(url, body, declared, false);
        }

        FakeConnection(URL url, InputStream body, long declared, boolean failOnDisconnect) {
            super(url);
            this.body = body;
            this.declared = declared;
            this.failOnDisconnect = failOnDisconnect;
        }

        @Override public void disconnect() {
            if (failOnDisconnect) throw new IllegalStateException("disconnect failed");
        }

        @Override public boolean usingProxy() { return false; }

        @Override public void connect() { }

        @Override public int getResponseCode() { return HTTP_OK; }

        @Override public long getContentLengthLong() { return declared; }

        @Override public InputStream getInputStream() { return body; }
    }

    /**
     * Serves the body in small chunks and fails on the first read after the
     * declared limit was exceeded. A download that stops at the limit never
     * reaches that read; one that keeps copying does.
     */
    private static final class LimitedChunkStream extends InputStream {
        private final byte[] body;
        private final int chunk;
        private final int maxBytes;
        private int position;

        LimitedChunkStream(byte[] body, int chunk, int maxBytes) {
            this.body = body;
            this.chunk = chunk;
            this.maxBytes = maxBytes;
        }

        @Override public int read() {
            byte[] one = new byte[1];
            int read = read(one, 0, 1);
            return read < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] target, int offset, int length) {
            if (position > maxBytes) {
                throw new IllegalStateException("read past the declared size limit");
            }
            if (position >= body.length) return -1;
            int count = Math.min(chunk, Math.min(length, body.length - position));
            System.arraycopy(body, position, target, offset, count);
            position += count;
            return count;
        }
    }

    /**
     * The whole download path, not finish() alone: a body of the expected size
     * with a wrong digest must be rejected. A regression that compares the
     * expected digest with itself, or skips hashing in the working path, would
     * pass the finish-only test but fail this one.
     */
    @Test
    public void downloadRejectsWrongChecksumAndLeavesNoFiles() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        File part = new File(dir, "model.gguf.part");
        String wrong = ModelDownloader.sha256Hex("other bytes".getBytes(StandardCharsets.UTF_8));

        ModelDownloader.Result result = new ModelDownloader().download(
                "https://example.invalid/model.gguf",
                url -> new FakeConnection(url, BODY, BODY.length),
                dest, part, BODY.length, wrong, 0, (received, total) -> { });

        assertEquals(ModelDownloader.Failure.CHECKSUM, result.failure);
        assertFalse(part.exists());
        assertFalse(dest.exists());
    }

    @Test
    public void downloadAcceptsVerifiedBodyAndPublishesIt() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        File part = new File(dir, "model.gguf.part");

        ModelDownloader.Result result = new ModelDownloader().download(
                "https://example.invalid/model.gguf",
                url -> new FakeConnection(url, BODY, BODY.length),
                dest, part, BODY.length, ModelDownloader.sha256Hex(BODY), 0,
                (received, total) -> { });

        assertEquals(ModelDownloader.Failure.NONE, result.failure);
        assertFalse(part.exists());
        assertTrue(dest.isFile());
        assertEquals(BODY.length, dest.length());
    }

    /** A truncated body reports both sizes instead of a checksum mismatch. */
    @Test
    public void downloadReportsTruncatedBodyWithBothSizes() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        File part = new File(dir, "model.gguf.part");
        byte[] shortBody = Arrays.copyOf(BODY, BODY.length - 3);

        ModelDownloader.Result result = new ModelDownloader().download(
                "https://example.invalid/model.gguf",
                url -> new FakeConnection(url, shortBody, BODY.length),
                dest, part, BODY.length, ModelDownloader.sha256Hex(BODY), 0,
                (received, total) -> { });

        assertEquals(ModelDownloader.Failure.SIZE, result.failure);
        assertEquals(shortBody.length, result.received);
        assertEquals(BODY.length, result.expected);
        assertFalse(part.exists());
        assertFalse(dest.exists());
    }

    /**
     * Closing the connection happens in a finally block. A connection that
     * throws there must not hide the size failure or keep the partial file.
     */
    @Test
    public void disconnectFailureKeepsTheSizeFailureAndDeletesThePart() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        File part = new File(dir, "model.gguf.part");
        byte[] shortBody = Arrays.copyOf(BODY, BODY.length - 3);

        ModelDownloader.Result result = new ModelDownloader().download(
                "https://example.invalid/model.gguf",
                url -> new FakeConnection(url, shortBody, BODY.length, true),
                dest, part, BODY.length, ModelDownloader.sha256Hex(BODY), 0,
                (received, total) -> { });

        assertEquals(ModelDownloader.Failure.SIZE, result.failure);
        assertEquals(shortBody.length, result.received);
        assertFalse(part.exists());
        assertFalse(dest.exists());
    }

    /**
     * The same for a finished download: the file is already renamed and the
     * caller still needs the result to record the checksum marker.
     */
    @Test
    public void disconnectFailureAfterPublishStillReturnsSuccess() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        File part = new File(dir, "model.gguf.part");

        ModelDownloader.Result result = new ModelDownloader().download(
                "https://example.invalid/model.gguf",
                url -> new FakeConnection(url, BODY, BODY.length, true),
                dest, part, BODY.length, ModelDownloader.sha256Hex(BODY), 0,
                (received, total) -> { });

        assertEquals(ModelDownloader.Failure.NONE, result.failure);
        assertTrue(dest.isFile());
        assertEquals(BODY.length, dest.length());
        assertFalse(part.exists());
    }

    /**
     * The whole download path rejects a body larger than the catalog says, not
     * only the copy helper, and stops copying at the first chunk past the
     * limit. The stream fails any read that starts past the limit, so a
     * download whose size check is disabled cannot quietly consume the rest of
     * the body: the copy would throw instead. Without this the test stayed
     * green when the limit was replaced by {@code Long.MAX_VALUE}.
     */
    @Test
    public void downloadStopsAtTheFirstChunkPastTheDeclaredSize() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        File part = new File(dir, "model.gguf.part");
        byte[] oversized = Arrays.copyOf(BODY, BODY.length + 8);
        int chunk = 4;

        ModelDownloader.Result result = new ModelDownloader().download(
                "https://example.invalid/model.gguf",
                url -> new FakeConnection(url,
                        new LimitedChunkStream(oversized, chunk, BODY.length), BODY.length),
                dest, part, BODY.length, ModelDownloader.sha256Hex(BODY), 0,
                (received, total) -> { });

        assertEquals(ModelDownloader.Failure.SIZE, result.failure);
        assertTrue("the copy went past the declared size",
                result.received > BODY.length);
        assertTrue("the copy read more than the first chunk past the limit",
                result.received < oversized.length);
        assertEquals(BODY.length, result.expected);
        assertFalse(part.exists());
        assertFalse(dest.exists());
    }

    @Test
    public void cancelledDownloadPublishesNothing() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        File part = new File(dir, "model.gguf.part");
        ModelDownloader downloader = new ModelDownloader();
        downloader.cancel();

        ModelDownloader.Result result = downloader.download(
                "https://example.invalid/model.gguf",
                url -> new FakeConnection(url, BODY, BODY.length),
                dest, part, BODY.length, ModelDownloader.sha256Hex(BODY), 0,
                (received, total) -> { });

        assertEquals(ModelDownloader.Failure.CANCELLED, result.failure);
        assertFalse(part.exists());
        assertFalse(dest.exists());
    }
    /** An existing model, for example an import, must not be replaced. */
    @Test
    public void finishDoesNotReplaceAnExistingModel() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        byte[] imported = "imported bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(dest.toPath(), imported);
        File part = partFile(dir);

        ModelDownloader.Failure result = ModelDownloader.finish(part, dest,
                BODY.length, ModelDownloader.sha256Hex(BODY), BODY.length,
                ModelDownloader.sha256Hex(BODY));

        assertEquals(ModelDownloader.Failure.SAVE, result);
        assertFalse(part.exists());
        assertEquals(new String(imported, StandardCharsets.UTF_8),
                new String(Files.readAllBytes(dest.toPath()), StandardCharsets.UTF_8));
    }

    /**
     * The digest must come from the bytes actually copied, not from a value the
     * caller passes in. This is the regression a finish-only test cannot catch.
     */
    @Test
    public void copyHashingReturnsDigestOfReadBytes() throws Exception {
        ByteArrayInputStream in = new ByteArrayInputStream(BODY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        ModelDownloader.CopyResult copy = ModelDownloader.copyHashing(
                in, out, BODY.length, BODY.length, null, () -> false);

        assertEquals(BODY.length, copy.bytes);
        assertEquals(ModelDownloader.sha256Hex(BODY), copy.sha256);
        assertEquals(new String(BODY, StandardCharsets.UTF_8),
                new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    /** A body larger than the catalog says must stop before it fills the disk. */
    @Test
    public void copyHashingRejectsBodyLargerThanExpected() throws Exception {
        ByteArrayInputStream in = new ByteArrayInputStream(BODY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ModelDownloader.copyHashing(in, out, BODY.length, BODY.length - 1,
                    null, () -> false);
            fail("accepted oversized body");
        } catch (ModelDownloader.TransferException expected) {
            assertEquals(ModelDownloader.Failure.SIZE, expected.failure);
        }
    }

    @Test
    public void copyHashingStopsOnCancel() throws Exception {
        ByteArrayInputStream in = new ByteArrayInputStream(BODY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ModelDownloader.copyHashing(in, out, BODY.length, BODY.length,
                    null, () -> true);
            fail("ignored cancel");
        } catch (ModelDownloader.TransferException expected) {
            assertEquals(ModelDownloader.Failure.CANCELLED, expected.failure);
        }
    }

    @Test
    public void freeSpaceShortfallCountsOnlyTheMissingBytes() {
        assertEquals(0, ModelDownloader.freeSpaceShortfall(1_000, 400, 600));
        assertEquals(500, ModelDownloader.freeSpaceShortfall(500, 400, 600));
        assertEquals(1_000, ModelDownloader.requiredFreeSpace(400, 600));
    }

    /**
     * A refused delete of an old partial file must not abort the transfer
     * before the result reaches the screen; the new file is still published.
     */
    @Test
    public void refusedDeleteOfOldPartDoesNotStopTheDownload() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        File part = new UndeletableFile(dir, "model.gguf.part");

        ModelDownloader.Result result = new ModelDownloader().download(
                "https://example.invalid/model.gguf",
                url -> new FakeConnection(url, BODY, BODY.length),
                dest, part, BODY.length, ModelDownloader.sha256Hex(BODY), 0,
                (received, total) -> { });

        assertEquals(ModelDownloader.Failure.NONE, result.failure);
        assertTrue(dest.isFile());
        assertEquals(BODY.length, dest.length());
    }

    /** The same refusal must not replace the size failure in finish(). */
    @Test
    public void refusedDeleteKeepsTheSizeFailure() throws Exception {
        File dir = tempDir();
        File dest = new File(dir, "model.gguf");
        File part = new UndeletableFile(dir, "model.gguf.part");
        Files.write(part.toPath(), BODY);

        ModelDownloader.Failure result = ModelDownloader.finish(part, dest,
                BODY.length - 1, ModelDownloader.sha256Hex(BODY), BODY.length,
                ModelDownloader.sha256Hex(BODY));

        assertEquals(ModelDownloader.Failure.SIZE, result);
        assertFalse(dest.exists());
    }

    /** A partial file whose deletion the file system refuses. */
    private static final class UndeletableFile extends File {
        UndeletableFile(File dir, String name) {
            super(dir, name);
        }

        @Override
        public boolean delete() {
            throw new SecurityException("delete refused");
        }
    }
}
