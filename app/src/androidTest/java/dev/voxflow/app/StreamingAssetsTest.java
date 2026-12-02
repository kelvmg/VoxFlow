package dev.voxflow.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;

@RunWith(AndroidJUnit4.class)
public class StreamingAssetsTest {
    @Test
    public void preparationReplacesAnIncompleteCopy() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        assumeTrue(ModelStore.hasBuiltinModel(context));
        assertTrue(StreamingSettings.available(context));
        File directory = StreamingSettings.modelDirectory(context);
        Files.createDirectories(directory.toPath());
        File tokenizer = new File(directory, "rnnt_320ms_e2e_tokenizer.model");
        File partial = new File(directory, tokenizer.getName() + ".part");
        Files.write(tokenizer.toPath(), new byte[] {0});
        Files.write(partial.toPath(), new byte[] {0});
        boolean previousMarker = MarkerPrefs.isEnabled(context, MarkerPrefs.STREAMING_MODE, false);
        MarkerPrefs.setEnabled(context, MarkerPrefs.STREAMING_MODE, false, true);
        try {
            assertFalse(StreamingSettings.hasModel(context));
            assertFalse(StreamingSettings.enabled(context));

            StreamingSettings.prepare(context);
            assertTrue(StreamingSettings.hasModel(context));
            assertTrue(StreamingSettings.enabled(context));
            assertFalse(partial.exists());

            StreamingSettings.prepare(context);
            assertTrue(StreamingSettings.hasModel(context));
        } finally {
            MarkerPrefs.setEnabled(context, MarkerPrefs.STREAMING_MODE, false, previousMarker);
        }
    }
}
