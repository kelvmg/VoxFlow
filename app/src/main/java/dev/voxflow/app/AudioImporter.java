package dev.voxflow.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.StatFs;
import android.provider.OpenableColumns;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * Safely imports external audio files selected via Android's document picker
 * into VoxFlow's internal {@code recordings/} directory.
 *
 * <p>Validates storage space, non-empty input, audio track presence, codec
 * availability (M4A/AAC, MP3, WAV/PCM, Ogg/Opus, FLAC), duration, and computes
 * compact waveform peaks using bounded streaming decoding.
 *
 * <p>Enforces the 0.40.0 first-candidate transcription ceiling for imported files
 * (15 minutes or 100 MB) while always allowing audio-only storage when disk
 * space is available. Does NOT limit the built-in recorder.
 */
final class AudioImporter {
    private static final String TAG = "VoxFlowAudioImporter";
    static final long MAX_IMPORT_TRANSCRIBE_MS = 15L * 60L * 1000L;
    static final long MAX_IMPORT_TRANSCRIBE_BYTES = 100L * 1024L * 1024L;
    private static final long MIN_FREE_HEADROOM_BYTES = 20L * 1024L * 1024L;
    private static final int PEAK_BUCKETS = 72;

    enum ErrorCode {
        NONE,
        EMPTY_FILE,
        NO_AUDIO_TRACK,
        UNSUPPORTED_FORMAT,
        CORRUPT_FILE,
        LOW_STORAGE,
        READ_ERROR
    }

    static final class ProbeResult {
        final boolean ok;
        final ErrorCode errorCode;
        final String displayName;
        final String extension;
        final String mimeType;
        final long sizeBytes;
        final long durationMs;
        final boolean exceedsTranscribeLimit;
        final File copiedFile;
        final String peaksJson;

        private ProbeResult(boolean ok, ErrorCode errorCode, String displayName,
                            String extension, String mimeType, long sizeBytes,
                            long durationMs, boolean exceedsTranscribeLimit,
                            @Nullable File copiedFile, String peaksJson) {
            this.ok = ok;
            this.errorCode = errorCode;
            this.displayName = displayName == null ? "" : displayName;
            this.extension = extension == null ? ".m4a" : extension;
            this.mimeType = mimeType == null ? "" : mimeType;
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.durationMs = Math.max(0L, durationMs);
            this.exceedsTranscribeLimit = exceedsTranscribeLimit;
            this.copiedFile = copiedFile;
            this.peaksJson = peaksJson == null ? "" : peaksJson;
        }

        static ProbeResult error(ErrorCode code, String displayName) {
            return new ProbeResult(false, code, displayName, "", "", 0L, 0L, false, null, "");
        }

        static ProbeResult success(String displayName, String ext, String mime,
                                   long sizeBytes, long durationMs, File copiedFile,
                                   String peaksJson) {
            boolean exceeds = isOverTranscribeLimit(durationMs, sizeBytes);
            return new ProbeResult(true, ErrorCode.NONE, displayName, ext, mime,
                    sizeBytes, durationMs, exceeds, copiedFile, peaksJson);
        }
    }

    private AudioImporter() {}

    static boolean isOverTranscribeLimit(long durationMs, long sizeBytes) {
        return durationMs > MAX_IMPORT_TRANSCRIBE_MS || sizeBytes > MAX_IMPORT_TRANSCRIBE_BYTES;
    }

    /** True when {@code file} was imported via SAF ({@code imp_*.ext}) rather than recorded live. */
    static boolean isImportedFile(@Nullable File file) {
        return file != null && file.getName().startsWith("imp_");
    }

    /**
     * Copies {@code sourceUri} into a temporary file under {@code recordings/},
     * probes its audio stream and codec, computes real peaks with bounded memory,
     * and returns a {@link ProbeResult}. On failure, any temporary copy is removed.
     */
    static ProbeResult copyAndProbe(Context context, Uri sourceUri) {
        if (context == null || sourceUri == null) {
            return ProbeResult.error(ErrorCode.READ_ERROR, "");
        }
        Context app = context.getApplicationContext();
        ContentResolver resolver = app.getContentResolver();
        String displayName = queryDisplayName(resolver, sourceUri);
        long declaredSize = queryDisplaySize(resolver, sourceUri);
        String ext = inferExtension(displayName, resolver.getType(sourceUri));

        File dir = JournalStore.get(app).recordingsDir();
        long availableBytes = availableDiskBytes(dir);
        if (declaredSize > 0 && availableBytes < declaredSize + MIN_FREE_HEADROOM_BYTES) {
            return ProbeResult.error(ErrorCode.LOW_STORAGE, displayName);
        }
        if (availableBytes < MIN_FREE_HEADROOM_BYTES) {
            return ProbeResult.error(ErrorCode.LOW_STORAGE, displayName);
        }

        File dest = new File(dir, "imp_" + System.currentTimeMillis() + ext);
        long copiedBytes = 0L;
        try (InputStream in = resolver.openInputStream(sourceUri);
             FileOutputStream out = new FileOutputStream(dest)) {
            if (in == null) {
                safeDelete(dest);
                return ProbeResult.error(ErrorCode.READ_ERROR, displayName);
            }
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                copiedBytes += n;
                if (copiedBytes > availableBytes - MIN_FREE_HEADROOM_BYTES) {
                    safeDelete(dest);
                    return ProbeResult.error(ErrorCode.LOW_STORAGE, displayName);
                }
                out.write(buf, 0, n);
            }
            out.flush();
        } catch (IOException | SecurityException e) {
            Log.w(TAG, "Audio import copy failed", e);
            safeDelete(dest);
            return ProbeResult.error(ErrorCode.READ_ERROR, displayName);
        }

        if (copiedBytes == 0L || dest.length() == 0L) {
            safeDelete(dest);
            return ProbeResult.error(ErrorCode.EMPTY_FILE, displayName);
        }

        return probeFile(dest, displayName, ext, copiedBytes);
    }

    /** Probes an already-local audio file (also used for tests and cleanup). */
    static ProbeResult probeFile(File file, String displayName, String ext, long sizeBytes) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat audioFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    audioFormat = f;
                    break;
                }
            }
            if (trackIndex < 0 || audioFormat == null) {
                safeDelete(file);
                return ProbeResult.error(ErrorCode.NO_AUDIO_TRACK, displayName);
            }

            String mime = audioFormat.getString(MediaFormat.KEY_MIME);
            long durationUs = audioFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? audioFormat.getLong(MediaFormat.KEY_DURATION) : 0L;
            long durationMs = Math.max(0L, durationUs / 1000L);

            // Verify decoder availability without allocating full-file PCM.
            MediaCodec probeCodec = null;
            try {
                probeCodec = MediaCodec.createDecoderByType(mime);
                probeCodec.configure(audioFormat, null, null, 0);
            } catch (Exception codecEx) {
                Log.w(TAG, "Unsupported audio codec for mime " + mime, codecEx);
                safeDelete(file);
                return ProbeResult.error(ErrorCode.UNSUPPORTED_FORMAT, displayName);
            } finally {
                if (probeCodec != null) {
                    try {
                        probeCodec.release();
                    } catch (RuntimeException ignored) {
                    }
                }
            }

            String peaksJson = "";
            if (durationMs > 0L && durationMs <= MAX_IMPORT_TRANSCRIBE_MS) {
                peaksJson = extractPeaksBounded(file, durationMs);
            }

            return ProbeResult.success(displayName, ext, mime, sizeBytes, durationMs, file, peaksJson);
        } catch (IOException | IllegalArgumentException e) {
            Log.w(TAG, "Corrupt or unreadable audio file", e);
            safeDelete(file);
            return ProbeResult.error(ErrorCode.CORRUPT_FILE, displayName);
        } finally {
            extractor.release();
        }
    }

    /**
     * Streams decoded PCM in bounded chunks (never storing the whole audio array)
     * to compute {@link #PEAK_BUCKETS} normalized amplitude peaks for the timeline.
     */
    static String extractPeaksBounded(File file, long durationMs) {
        if (file == null || !file.exists() || durationMs <= 0L) return "";
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    format = f;
                    break;
                }
            }
            if (trackIndex < 0 || format == null) return "";
            extractor.selectTrack(trackIndex);
            String mime = format.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            float[] peaks = new float[PEAK_BUCKETS];
            long durationUs = Math.max(1_000L, durationMs * 1000L);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int safetyLoops = 0;

            while (!outputDone && safetyLoops++ < 250_000) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(5_000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.getSampleTime(), 0);
                                extractor.advance();
                            }
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 5_000L);
                if (outIdx >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        int bucket = (int) Math.min(PEAK_BUCKETS - 1,
                                Math.max(0L, (info.presentationTimeUs * PEAK_BUCKETS) / durationUs));
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        ByteBuffer le = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN);
                        int shorts = info.size / 2;
                        float localPeak = peaks[bucket];
                        // Stride by 8 samples for fast O(1) memory peak envelope.
                        for (int i = 0; i < shorts; i += 8) {
                            float amp = Math.abs(le.getShort(i * 2) / 32768f);
                            if (amp > localPeak) localPeak = amp;
                        }
                        peaks[bucket] = localPeak;
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }
            return JournalEntry.encodePeaks(peaks);
        } catch (Exception ignored) {
            return "";
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (RuntimeException ignored) {}
                try { codec.release(); } catch (RuntimeException ignored) {}
            }
            extractor.release();
        }
    }

    static void safeDelete(@Nullable File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    static String stripExtension(String name) {
        if (name == null) return "";
        String trimmed = name.trim();
        int dot = trimmed.lastIndexOf('.');
        if (dot > 0) return trimmed.substring(0, dot).trim();
        return trimmed;
    }

    static String inferExtension(@Nullable String displayName, @Nullable String mime) {
        if (displayName != null) {
            int dot = displayName.lastIndexOf('.');
            if (dot > 0 && dot < displayName.length() - 1) {
                String ext = displayName.substring(dot).toLowerCase(Locale.US);
                if (ext.equals(".m4a") || ext.equals(".aac") || ext.equals(".mp3")
                        || ext.equals(".wav") || ext.equals(".ogg") || ext.equals(".opus")
                        || ext.equals(".flac") || ext.equals(".mp4") || ext.equals(".3gp")) {
                    return ext;
                }
            }
        }
        if (mime != null) {
            String lower = mime.toLowerCase(Locale.US);
            if (lower.contains("mpeg") || lower.contains("mp3")) return ".mp3";
            if (lower.contains("wav") || lower.contains("x-wav")) return ".wav";
            if (lower.contains("ogg") || lower.contains("opus")) return ".ogg";
            if (lower.contains("flac")) return ".flac";
        }
        return ".m4a";
    }

    private static String queryDisplayName(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.trim().isEmpty()) return name.trim();
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "" : last;
    }

    private static long queryDisplaySize(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                return c.getLong(0);
            }
        } catch (Exception ignored) {
        }
        return -1L;
    }

    private static long availableDiskBytes(File dir) {
        try {
            StatFs stat = new StatFs(dir.getAbsolutePath());
            return stat.getAvailableBytes();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }
}
