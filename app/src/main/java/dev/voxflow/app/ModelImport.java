package dev.voxflow.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Copies a model document picked through a document provider. The provider can
 * report a full size and still end the stream early, so the copied byte count
 * is compared with the declared size. A short file must not replace a working
 * model: the checksum of an imported file is not verified, and a truncated
 * model would only fail later, during recognition.
 */
final class ModelImport {
    private ModelImport() {}

    interface Progress {
        void onProgress(long copied);
    }

    /**
     * Copies the whole stream and reports whether the result can be published.
     * A known size must match exactly. An unknown size (zero or negative) is
     * accepted when at least one byte arrived.
     */
    static boolean copy(InputStream in, OutputStream out, long declaredSize, Progress progress)
            throws IOException {
        byte[] buf = new byte[1024 * 1024];
        long copied = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            out.write(buf, 0, read);
            copied += read;
            if (declaredSize > 0 && progress != null) progress.onProgress(copied);
        }
        return copied > 0 && (declaredSize <= 0 || copied == declaredSize);
    }
}
