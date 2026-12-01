package dev.voxflow.app;

import java.io.File;
import java.io.FileOutputStream;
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

    /** Opens the picked document; tests replace it with memory streams. */
    interface Source {
        InputStream open() throws IOException;
    }

    /**
     * Copies the document into {@code target} and closes both streams. The
     * answer is true only when the whole document arrived, its size matched a
     * declared size, and both streams closed without an error. A provider that
     * fails while closing may have delivered a truncated document, so that
     * failure is thrown as {@link IOException}: the caller keeps the installed
     * model instead of publishing the temporary file.
     */
    static boolean importTo(Source source, File target, long declaredSize, Progress progress)
            throws IOException {
        InputStream in = source.open();
        // A provider may return null after an internal failure. An empty
        // temporary file must never replace the installed model.
        if (in == null) throw new IOException("document provider returned no stream");
        try (InputStream closeIn = in;
             OutputStream out = new FileOutputStream(target)) {
            return copy(closeIn, out, declaredSize, progress);
        }
    }

    /**
     * Copies the whole stream and reports whether the result can be published.
     * A declared size must match exactly. Only a negative size means the
     * provider did not know the length: zero is a real, empty document and
     * cannot accept any bytes.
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
        return copied > 0 && (declaredSize < 0 || copied == declaredSize);
    }
}
