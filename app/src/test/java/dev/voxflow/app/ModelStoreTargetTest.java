package dev.voxflow.app;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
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
            assertFalse("dot segment gives a second lock",
                    ModelStore.claimTarget(new File(dir, "." + File.separator + "model.gguf")));
            assertFalse("parent segment gives a second lock",
                    ModelStore.claimTarget(new File(dir,
                            "sub" + File.separator + ".." + File.separator + "model.gguf")));
        } finally {
            ModelStore.releaseTarget(dest);
        }

        assertTrue("release must free the target", ModelStore.claimTarget(dest));
        ModelStore.releaseTarget(dest);
    }

    /** Claim and release must use the same key even when the paths differ. */
    @Test
    public void releaseWithAnotherSpellingFreesTheTarget() throws Exception {
        File dir = Files.createTempDirectory("voxflow-targets").toFile();
        File dest = new File(dir, "model.gguf");
        File spelling = new File(dir, "." + File.separator + "model.gguf");

        assertTrue(ModelStore.claimTarget(dest));
        ModelStore.releaseTarget(spelling);

        assertTrue("released target can be claimed again", ModelStore.claimTarget(dest));
        ModelStore.releaseTarget(dest);
    }

    /**
     * The key must not depend on a filesystem call that can fail once. Claim
     * and release used to ask for the canonical path separately, so a single
     * IOException could give them different keys: the release then freed
     * another operation's lock and left its own taken. This File fails the
     * first canonicalization only, as a temporary error does.
     */
    @Test
    public void claimAndReleaseDoNotTouchTheFilesystem() throws Exception {
        File dir = Files.createTempDirectory("voxflow-targets").toFile();
        // The dot segment makes the absolute and the canonical spelling differ
        // even when the temporary directory is already canonical. Without it
        // the old implementation could pass on one machine and fail on another.
        File dest = new File(dir, "." + File.separator + "model.gguf") {
            private int canonicalCalls;

            @Override public String getCanonicalPath() throws IOException {
                if (canonicalCalls++ == 0) {
                    throw new IOException("temporary canonicalization failure");
                }
                return super.getCanonicalPath();
            }
        };

        assertTrue(ModelStore.claimTarget(dest));
        assertFalse("the same failing File still holds one key",
                ModelStore.claimTarget(dest));
        ModelStore.releaseTarget(dest);

        assertTrue("release used the claim key", ModelStore.claimTarget(dest));
        ModelStore.releaseTarget(dest);
    }

    /**
     * A document provider can return a name with a NUL byte. Java refuses to
     * turn it into a path, so the lock must answer "no" instead of throwing on
     * the interface thread.
     */
    @Test
    public void invalidPathIsRefusedInsteadOfThrown() throws Exception {
        File dir = Files.createTempDirectory("voxflow-targets").toFile();
        File dest = new File(dir, "model\u0000.gguf");

        assertFalse(ModelStore.claimTarget(dest));
        ModelStore.releaseTarget(dest);
        assertTrue("a valid neighbour still works",
                ModelStore.claimTarget(new File(dir, "model.gguf")));
        ModelStore.releaseTarget(new File(dir, "model.gguf"));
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
