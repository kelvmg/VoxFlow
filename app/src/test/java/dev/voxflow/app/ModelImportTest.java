package dev.voxflow.app;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ModelImportTest {

    private static boolean copy(byte[] data, long declaredSize) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        return ModelImport.copy(new ByteArrayInputStream(data), out, declaredSize, null);
    }

    @Test
    public void acceptsExactlyTheDeclaredSize() throws Exception {
        byte[] data = {1, 2, 3, 4};
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ModelImport.copy(new ByteArrayInputStream(data), out, 4, null));
        assertArrayEquals(data, out.toByteArray());
    }

    @Test
    public void rejectsShortDocumentWithDeclaredSize() throws Exception {
        // The provider promised ten bytes and ended after three: the old file
        // must survive, because an imported file has no checksum to catch this.
        assertFalse(copy(new byte[]{1, 2, 3}, 10));
    }

    @Test
    public void rejectsLongDocumentWithDeclaredSize() throws Exception {
        assertFalse(copy(new byte[]{1, 2, 3, 4}, 3));
    }

    @Test
    public void rejectsEmptyDocument() throws Exception {
        assertFalse(copy(new byte[0], 0));
        assertFalse(copy(new byte[0], 5));
    }

    @Test
    public void acceptsUnknownSizeWhenBytesArrive() throws Exception {
        assertTrue(copy(new byte[]{1, 2, 3}, -1));
    }

    @Test
    public void rejectsBytesWhenProviderDeclaredEmpty() throws Exception {
        // An explicit zero is a real size, not an unknown one: a provider that
        // reports an empty document must not publish three bytes.
        assertFalse(copy(new byte[]{1, 2, 3}, 0));
    }

    @Test
    public void rejectsProviderThatFailsWhileClosing() throws Exception {
        // The activity used to mark the import successful before the streams
        // closed. A close failure can mean a truncated document, so it must
        // throw instead of publishing the temporary file.
        InputStream body = new ByteArrayInputStream(new byte[]{1, 2, 3}) {
            @Override public void close() throws IOException {
                throw new IOException("provider failed while closing");
            }
        };
        File dir = Files.createTempDirectory("voxflow-import").toFile();
        File target = new File(dir, "model.gguf");
        try {
            ModelImport.importTo(() -> body, target, 3, null);
            fail("close failure was reported as success");
        } catch (IOException expected) {
            assertEquals("provider failed while closing", expected.getMessage());
        }
    }

    @Test
    public void rejectsProviderWithoutStream() throws Exception {
        File dir = Files.createTempDirectory("voxflow-import").toFile();
        File target = new File(dir, "model.gguf");
        try {
            ModelImport.importTo(() -> null, target, 3, null);
            fail("missing stream was reported as success");
        } catch (IOException expected) {
            assertEquals("document provider returned no stream", expected.getMessage());
        }
        assertFalse("no temporary file for a missing stream", target.exists());
    }

    @Test
    public void reportsCumulativeProgress() throws Exception {
        byte[] data = new byte[3 * 1024 * 1024 + 7];
        List<Long> seen = new ArrayList<>();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ModelImport.copy(new ByteArrayInputStream(data), out, data.length, seen::add));
        assertEquals((long) data.length, seen.get(seen.size() - 1).longValue());
        for (int i = 1; i < seen.size(); i++) {
            assertTrue("progress must not go back", seen.get(i) >= seen.get(i - 1));
        }
    }

    @Test
    public void propagatesReadFailure() {
        InputStream broken = new InputStream() {
            @Override public int read() throws IOException {
                throw new IOException("provider failed");
            }
        };
        try {
            ModelImport.copy(broken, new ByteArrayOutputStream(), 10, null);
            fail("read failure was swallowed");
        } catch (IOException expected) {
            assertEquals("provider failed", expected.getMessage());
        }
    }
}
