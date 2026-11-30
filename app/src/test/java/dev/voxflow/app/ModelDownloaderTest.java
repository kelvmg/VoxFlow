package dev.voxflow.app;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The last step of a download: size, SHA-256 and the rename. The network part
 * needs a live server, but this is where a damaged or truncated file has to be
 * rejected and removed.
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
        ModelDownloader.Result result = new ModelDownloader().download(
                "http://example.invalid/model.gguf", new File(dir, "model.gguf"),
                BODY.length, ModelDownloader.sha256Hex(BODY), 0, (received, total) -> { });
        assertEquals(ModelDownloader.Failure.HTTP, result.failure);
    }
}
