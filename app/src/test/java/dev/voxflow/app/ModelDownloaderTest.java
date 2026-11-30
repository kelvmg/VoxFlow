package dev.voxflow.app;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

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
}
