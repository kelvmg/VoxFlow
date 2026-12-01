package dev.voxflow.app;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A download and an import must not publish to one file at the same time. The
 * lock has to cover two spellings of the same path, otherwise the later rename
 * replaces bytes the other operation verified and its checksum marker becomes
 * meaningless.
 */
public class ModelStoreTargetTest {

    @Test
    public void secondClaimOfTheSameFileIsRefused() throws Exception {
        File dir = Files.createTempDirectory("voxflow-targets").toFile();
        File dest = new File(dir, "model.gguf");

        assertTrue(ModelStore.claimTarget(dest));
        try {
            assertFalse("same file claimed twice", ModelStore.claimTarget(dest));
            assertFalse("alternate spelling of one file claimed",
                    ModelStore.claimTarget(new File(dir, "." + File.separator + "model.gguf")));
        } finally {
            ModelStore.releaseTarget(dest);
        }

        assertTrue("release must free the target", ModelStore.claimTarget(dest));
        ModelStore.releaseTarget(dest);
    }

    @Test
    public void differentFilesKeepSeparateLocks() throws Exception {
        File dir = Files.createTempDirectory("voxflow-targets").toFile();
        File first = new File(dir, "first.gguf");
        File second = new File(dir, "second.gguf");

        assertTrue(ModelStore.claimTarget(first));
        try {
            assertTrue(ModelStore.claimTarget(second));
            ModelStore.releaseTarget(second);
        } finally {
            ModelStore.releaseTarget(first);
        }
    }
}
