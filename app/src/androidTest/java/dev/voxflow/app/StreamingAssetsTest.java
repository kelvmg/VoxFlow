package dev.voxflow.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Collections;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@RunWith(AndroidJUnit4.class)
public class StreamingAssetsTest {
    @Test
    public void installsOnlyTheCatalogFilesAndRecoversAfterCancellation() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        byte[] expected = {1, 2, 3};
        String part = "rnnt_320ms_e2e_tokenizer.model";
        String revision = UUID.randomUUID().toString();
        ModelCatalog.Entry model = new ModelCatalog.Entry("fixture", "Fixture", "fixture.zip",
                1L, revision, "", "", "", "", "", Collections.singletonMap(part, 3L));
        File directory = new File(context.getNoBackupFilesDir(), "stream-320-int8-" + revision);
        File installed = new File(directory, part);
        File unexpected = new File(context.getNoBackupFilesDir(), "unexpected-" + revision);
        File archive = File.createTempFile("voxflow-stream-fixture", ".zip", context.getCacheDir());
        try {
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive.toPath()))) {
                zip.putNextEntry(new ZipEntry(part));
                zip.write(expected);
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry(unexpected.getName()));
                zip.write(99);
                zip.closeEntry();
            }
            try {
                StreamingSettings.installVerifiedArchive(context, model, archive, () -> true);
                fail("Cancelled installation was accepted");
            } catch (IOException expectedCancellation) {
                assertFalse(directory.exists());
                assertFalse(new File(directory.getPath() + ".part").exists());
            }
            StreamingSettings.installVerifiedArchive(context, model, archive, () -> false);
            assertTrue(directory.isDirectory());
            assertArrayEquals(expected, Files.readAllBytes(installed.toPath()));
            assertFalse(unexpected.exists());

            StreamingSettings.installVerifiedArchive(context, model, archive, () -> true);
            assertArrayEquals(expected, Files.readAllBytes(installed.toPath()));
        } finally {
            Files.deleteIfExists(installed.toPath());
            Files.deleteIfExists(directory.toPath());
            Files.deleteIfExists(archive.toPath());
        }
    }
}
