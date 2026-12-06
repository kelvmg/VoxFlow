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
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.util.Collections;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@RunWith(AndroidJUnit4.class)
public class StreamingAssetsTest {
    @Test
    public void cancellationPreventsPublishingAfterExtraction() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File parent = Files.createTempDirectory(context.getCacheDir().toPath(), "publish-").toFile();
        File staging = new File(parent, "staging");
        File destination = new File(parent, "installed");
        try {
            Files.createDirectory(staging.toPath());
            ModelDownloader downloader = new ModelDownloader();
            downloader.cancel();
            try {
                downloader.publishInstallation(staging.toPath(), destination.toPath());
                fail("Cancelled installation was published");
            } catch (InterruptedIOException expected) {
                assertTrue(staging.isDirectory());
                assertFalse(destination.exists());
            }
        } finally {
            ModelStore.deleteDirectory(parent);
        }
    }

    @Test
    public void installsOnlyTheCatalogFilesAndRecoversAfterCancellation() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        byte[] expected = {1, 2, 3};
        String part = "rnnt_320ms_e2e_tokenizer.model";
        String revision = UUID.randomUUID().toString();
        ModelCatalog.Entry model = new ModelCatalog.Entry("fixture", "Fixture", "fixture.zip",
                1L, revision, "", "", "", "", "", true, false, Collections.singletonMap(part, 3L), Collections.emptyList());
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
            ModelDownloader cancelled = new ModelDownloader();
            cancelled.cancel();
            try {
                StreamingSettings.installVerifiedArchive(context, model, archive, cancelled);
                fail("Cancelled installation was accepted");
            } catch (IOException expectedCancellation) {
                assertFalse(directory.exists());
                assertFalse(new File(directory.getPath() + ".part").exists());
            }
            StreamingSettings.installVerifiedArchive(context, model, archive, new ModelDownloader());
            assertTrue(directory.isDirectory());
            assertArrayEquals(expected, Files.readAllBytes(installed.toPath()));
            assertFalse(unexpected.exists());

            StreamingSettings.installVerifiedArchive(context, model, archive, cancelled);
            assertArrayEquals(expected, Files.readAllBytes(installed.toPath()));
        } finally {
            Files.deleteIfExists(installed.toPath());
            Files.deleteIfExists(directory.toPath());
            Files.deleteIfExists(archive.toPath());
        }
    }
}
