package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages the optional on-device speaker diarization bundle (~32.7 MB total):
 * <ul>
 *   <li>{@code pyannote-segmentation-3-0.onnx} (5.7 MB, FP32, MIT)</li>
 *   <li>{@code 3dspeaker-campplus-16k.onnx} (27.0 MB, Apache 2.0, 192-dim voiceprints)</li>
 * </ul>
 * Both files are verified by exact byte length and SHA-256 before activation.
 */
final class DiarizationModels {
    static final String LEGACY_SEG_FILE = "pyannote-segmentation-3-0-int8.onnx";
    static final String SEG_FILE = "pyannote-segmentation-3-0.onnx";
    static final long SEG_BYTES = 5_992_913L;
    static final String SEG_SHA256 = "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079";
    static final String SEG_URL =
            "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/"
                    + "9403a6902bb58e3d5ae8c7e77c3422de279db2e0/model.onnx";

    static final String EMB_FILE = "3dspeaker-campplus-16k.onnx";
    static final long EMB_BYTES = 28_281_165L;
    static final String EMB_SHA256 = "53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b";
    static final String EMB_URL =
            "https://huggingface.co/csukuangfj/speaker-embedding-models/resolve/"
                    + "7829dca2f727a909e19d85983779c16db91a8f98/"
                    + "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx";

    static final long TOTAL_BYTES = SEG_BYTES + EMB_BYTES;

    private static final String PREFS = "voxflow_diarization";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_AUTO_MATCH = "auto_match_voices";
    private static final String KEY_SPEAKER_HINT = "speaker_count_hint";

    private static final ExecutorService DOWNLOAD_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-diar-dl");
        t.setDaemon(true);
        return t;
    });

    interface DownloadListener {
        void onProgress(long downloadedBytes, long totalBytes);
        void onCompleted();
        void onCancelled();
        void onError(String message);
    }

    static final class Handle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        void cancel() { cancelled.set(true); }
        boolean isCancelled() { return cancelled.get(); }
    }

    private DiarizationModels() {}

    static File directory(Context context) {
        File dir = new File(new File(context.getApplicationContext().getFilesDir(), "models"), "diarization");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    static File segFile(Context context) {
        return new File(directory(context), SEG_FILE);
    }

    static File embFile(Context context) {
        return new File(directory(context), EMB_FILE);
    }

    static boolean isInstalled(Context context) {
        File seg = segFile(context);
        File emb = embFile(context);
        return seg.isFile() && seg.length() == SEG_BYTES
                && emb.isFile() && emb.length() == EMB_BYTES;
    }

    /** True when the 27 MB CAM++ file is already on disk and only the FP32 pyannote upgrade is needed. */
    static boolean needsSegmentationUpgrade(Context context) {
        File seg = segFile(context);
        File emb = embFile(context);
        return !(seg.isFile() && seg.length() == SEG_BYTES)
                && emb.isFile() && emb.length() == EMB_BYTES;
    }

    static long pendingDownloadBytes(Context context) {
        File seg = segFile(context);
        File emb = embFile(context);
        long needed = 0L;
        if (!(seg.isFile() && seg.length() == SEG_BYTES)) needed += SEG_BYTES;
        if (!(emb.isFile() && emb.length() == EMB_BYTES)) needed += EMB_BYTES;
        return needed > 0L ? needed : TOTAL_BYTES;
    }

    static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, true);
    }

    static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    /** Whether high-confidence voice matches (>=74%) auto-fill speaker names (otherwise suggestions only). */
    static boolean isAutoMatchEnabled(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_MATCH, true);
    }

    static void setAutoMatchEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_AUTO_MATCH, enabled).apply();
    }

    /** 0 = Auto, 2..4 = fixed speaker count hint. */
    static int getSpeakerCountHint(Context context) {
        int val = prefs(context).getInt(KEY_SPEAKER_HINT, 0);
        return val < 0 || val > 8 ? 0 : val;
    }

    static void setSpeakerCountHint(Context context, int count) {
        int clamped = Math.max(0, Math.min(8, count));
        prefs(context).edit().putInt(KEY_SPEAKER_HINT, clamped).apply();
    }

    static boolean shouldDiarize(Context context) {
        return isInstalled(context) && isEnabled(context);
    }

    static void delete(Context context) {
        File dir = directory(context);
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    static Handle downloadAsync(Context context, DownloadListener listener) {
        Handle handle = new Handle();
        Context app = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());

        DOWNLOAD_EXECUTOR.execute(() -> {
            try {
                File dir = directory(app);
                File segTarget = new File(dir, SEG_FILE);
                File embTarget = new File(dir, EMB_FILE);
                boolean needSeg = !(segTarget.isFile() && segTarget.length() == SEG_BYTES);
                boolean needEmb = !(embTarget.isFile() && embTarget.length() == EMB_BYTES);
                long expectedTotal = (needSeg ? SEG_BYTES : 0L) + (needEmb ? EMB_BYTES : 0L);
                if (expectedTotal <= 0L) expectedTotal = TOTAL_BYTES;
                long baseOffset = 0L;

                if (needSeg) {
                    downloadOne(SEG_URL, segTarget, SEG_BYTES, SEG_SHA256, 0L, expectedTotal, handle, main, listener);
                    if (handle.isCancelled()) {
                        main.post(listener::onCancelled);
                        return;
                    }
                    File legacySeg = new File(dir, LEGACY_SEG_FILE);
                    if (legacySeg.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        legacySeg.delete();
                    }
                    baseOffset += SEG_BYTES;
                    final long afterSeg = baseOffset;
                    final long totalSnap = expectedTotal;
                    main.post(() -> listener.onProgress(afterSeg, totalSnap));
                }

                if (needEmb) {
                    downloadOne(EMB_URL, embTarget, EMB_BYTES, EMB_SHA256, baseOffset, expectedTotal, handle, main, listener);
                    if (handle.isCancelled()) {
                        main.post(listener::onCancelled);
                        return;
                    }
                }
                setEnabled(app, true);
                main.post(listener::onCompleted);
            } catch (Exception e) {
                if (handle.isCancelled()) {
                    main.post(listener::onCancelled);
                } else {
                    String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    main.post(() -> listener.onError(msg));
                }
            }
        });
        return handle;
    }

    private static void downloadOne(
            String urlString,
            File target,
            long expectedBytes,
            String expectedSha256,
            long baseOffset,
            long totalBytes,
            Handle handle,
            Handler main,
            DownloadListener listener) throws Exception {
        File part = new File(target.getParentFile(), target.getName() + ".part");
        HttpURLConnection conn = null;
        try {
            conn = openFollowingRedirects(urlString);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long written = 0L;
            long lastNotify = 0L;
            byte[] buf = new byte[32_768];
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (handle.isCancelled()) {
                        //noinspection ResultOfMethodCallIgnored
                        part.delete();
                        return;
                    }
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                    written += n;
                    long now = System.currentTimeMillis();
                    if (now - lastNotify >= 150L) {
                        lastNotify = now;
                        final long progress = baseOffset + written;
                        main.post(() -> listener.onProgress(progress, totalBytes));
                    }
                }
                out.flush();
            }
            if (written != expectedBytes) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                throw new IOException("Unexpected size: " + written + " (expected " + expectedBytes + ")");
            }
            String actualSha = hex(md.digest());
            if (!expectedSha256.equalsIgnoreCase(actualSha)) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                throw new IOException("SHA-256 mismatch for " + target.getName());
            }
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            if (!part.renameTo(target)) {
                throw new IOException("Cannot finalize " + target.getName());
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpURLConnection openFollowingRedirects(String urlStr) throws IOException {
        String current = urlStr;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("User-Agent", "VoxFlow");
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect without Location");
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
