package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PersistableBundle;

import androidx.annotation.Nullable;

import org.json.JSONArray;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Local, privacy-safe clipboard history for the IME tools sheet.
 *
 * <p>Privacy rules:
 * <ul>
 *   <li>Recent clips live strictly in RAM and expire automatically after 1 hour.</li>
 *   <li>Only clips explicitly pinned by the user (while still active) are persisted locally in
 *       {@code SharedPreferences("voxflow_clipboard_pins")}.</li>
 *   <li>Clips marked sensitive ({@code EXTRA_IS_SENSITIVE}) are always ignored.</li>
 *   <li>Capture starts blocked until an allowed non-private editor focuses, and is blocked
 *       again in password or {@code IME_FLAG_NO_PERSONALIZED_LEARNING} fields.</li>
 *   <li>An opaque clip key ({@code ts:<timestamp>} or salted SHA-256 {@code h:<hex>}, never
 *       plaintext) is persisted so service restarts, delayed callbacks, deletions, clears,
 *       and TTL expiry never re-import a handled or suppressed clip.</li>
 *   <li>Never reads ContentProvider URIs on the main thread (uses {@link ClipData.Item#getText()}
 *       with length check before {@code toString()}).</li>
 *   <li>Never transmits clipboard contents over the network.</li>
 * </ul>
 */
final class ImeClipboardStore {
    static final String PREFS_NAME = "voxflow_clipboard_pins";
    static final String KEY_PINS_JSON = "pinned_clips_json";
    static final String KEY_LAST_HANDLED_KEY = "last_handled_clip_key";
    static final String KEY_CLIP_SALT = "clip_key_salt";
    static final String UNKNOWN_PRIVATE_CLIP_KEY = "unknown";
    static final String EXTRA_IS_SENSITIVE_COMPAT = "android.content.extra.IS_SENSITIVE";
    static final int MAX_RECENT = 8;
    static final int MAX_PINNED = 8;
    static final int MAX_CLIP_CHARS = 2000;
    static final long RECENT_TTL_MS = 60L * 60L * 1000L;

    static final class Entry {
        final String text;
        final long timestampMs;
        final boolean pinned;

        Entry(String text, long timestampMs, boolean pinned) {
            this.text = text;
            this.timestampMs = timestampMs;
            this.pinned = pinned;
        }
    }

    /** Pure-Java core state testable on the JVM without Android ClipboardManager stubs. */
    static final class Core {
        private final LongSupplier clockMs;
        @Nullable
        private final Consumer<List<String>> persistPins;
        @Nullable
        private final Consumer<String> persistLastHandledKey;
        private final List<Entry> recent = new ArrayList<>();
        private final List<Entry> pinned = new ArrayList<>();
        // Fail-closed until an explicitly allowed editor unblocks capture.
        private boolean captureBlocked = true;
        @Nullable
        private String lastHandledClipKey;

        Core(LongSupplier clockMs, @Nullable Consumer<List<String>> persistPins, List<String> initialPins) {
            this(clockMs, persistPins, initialPins, null, null);
        }

        Core(LongSupplier clockMs,
             @Nullable Consumer<List<String>> persistPins,
             List<String> initialPins,
             @Nullable String initialLastHandledKey,
             @Nullable Consumer<String> persistLastHandledKey) {
            this.clockMs = clockMs;
            this.persistPins = persistPins;
            this.persistLastHandledKey = persistLastHandledKey;
            this.lastHandledClipKey = (initialLastHandledKey == null || initialLastHandledKey.isEmpty())
                    ? null : initialLastHandledKey;
            if (initialPins != null) {
                long now = clockMs.getAsLong();
                for (String p : initialPins) {
                    if (isAcceptableText(p) && pinned.size() < MAX_PINNED && !containsText(pinned, p)) {
                        pinned.add(new Entry(p, now, true));
                    }
                }
            }
        }

        synchronized void setCaptureBlocked(boolean blocked) {
            captureBlocked = blocked;
        }

        synchronized boolean isCaptureBlocked() {
            return captureBlocked;
        }

        @Nullable
        synchronized String getLastHandledClipKey() {
            return lastHandledClipKey;
        }

        /**
         * Marks a clip observed during a blocked/private editor window as suppressed so
         * returning to a normal field, delayed callbacks, or service restarts will not
         * retroactively import it. When {@code clipKey} is unavailable (e.g. clipboard
         * read failed), persists {@link #UNKNOWN_PRIVATE_CLIP_KEY} so the next observed
         * clip is conservatively absorbed until a confirmed distinct clip replaces it.
         */
        synchronized void suppressSystemClip(@Nullable String clipKey) {
            if (clipKey != null && !clipKey.isEmpty()) {
                setLastHandledKeyLocked(clipKey);
            } else {
                setLastHandledKeyLocked(UNKNOWN_PRIVATE_CLIP_KEY);
            }
        }

        /**
         * Observes the current system clip with opaque-key deduplication.
         *
         * @param clipKey opaque system clip identifier ({@code "ts:<timestamp>"} or salted
         *     SHA-256 {@code "h:<hex>"}). When equal to {@code lastHandledClipKey}, the clip
         *     is always skipped (including on delayed change callbacks) so suppressed, deleted,
         *     cleared, or expired clips are never re-imported and TTL is never extended.
         * @param rawText direct text from {@link ClipData.Item#getText()} (never coerced URI).
         * @param isSensitive true when {@code EXTRA_IS_SENSITIVE} is set.
         * @param fromChangeEvent true when invoked from {@code onPrimaryClipChanged}, false from
         *     passive {@code refreshFromSystem()}.
         */
        synchronized boolean observeSystemClip(@Nullable String clipKey,
                                               @Nullable CharSequence rawText,
                                               boolean isSensitive,
                                               boolean fromChangeEvent) {
            pruneExpiredLocked();
            if (captureBlocked) {
                suppressSystemClip(clipKey);
                return false;
            }
            if (UNKNOWN_PRIVATE_CLIP_KEY.equals(lastHandledClipKey)) {
                // Previous private clip's identity could not be read; absorb the first
                // readable clip key (whether passive refresh, delayed callback, or after
                // service restart) and require a confirmed subsequent distinct clip.
                if (clipKey != null && !clipKey.isEmpty()) {
                    setLastHandledKeyLocked(clipKey);
                }
                return false;
            }
            if (clipKey != null && clipKey.equals(lastHandledClipKey)) {
                return false;
            }
            if (clipKey != null && !clipKey.isEmpty()) {
                setLastHandledKeyLocked(clipKey);
            }
            if (isSensitive || rawText == null) return false;
            if (rawText.length() == 0 || rawText.length() > MAX_CLIP_CHARS) return false;
            String text = rawText.toString();
            if (!isAcceptableText(text)) return false;

            long now = clockMs.getAsLong();
            // If already pinned, keep it in pinned without duplicating in recent.
            for (int i = 0; i < pinned.size(); i++) {
                if (pinned.get(i).text.equals(text)) {
                    pinned.set(i, new Entry(text, now, true));
                    return true;
                }
            }
            removeByText(recent, text);
            recent.add(0, new Entry(text, now, false));
            while (recent.size() > MAX_RECENT) {
                recent.remove(recent.size() - 1);
            }
            return true;
        }

        synchronized boolean togglePin(String text) {
            pruneExpiredLocked();
            if (!isAcceptableText(text)) return false;
            for (int i = 0; i < pinned.size(); i++) {
                if (pinned.get(i).text.equals(text)) {
                    pinned.remove(i);
                    removeByText(recent, text);
                    recent.add(0, new Entry(text, clockMs.getAsLong(), false));
                    while (recent.size() > MAX_RECENT) {
                        recent.remove(recent.size() - 1);
                    }
                    savePinsLocked();
                    return false;
                }
            }
            // Only allow pinning an entry that is still active in recent (guards against stale UI after TTL expiry).
            if (!containsText(recent, text) || pinned.size() >= MAX_PINNED) {
                return false;
            }
            removeByText(recent, text);
            pinned.add(0, new Entry(text, clockMs.getAsLong(), true));
            savePinsLocked();
            return true;
        }

        synchronized void remove(String text) {
            if (text == null) return;
            removeByText(recent, text);
            if (removeByText(pinned, text)) {
                savePinsLocked();
            }
        }

        synchronized void clearUnpinned() {
            recent.clear();
        }

        synchronized boolean containsActive(@Nullable String text) {
            pruneExpiredLocked();
            if (text == null) return false;
            return containsText(pinned, text) || containsText(recent, text);
        }

        synchronized List<Entry> listAll() {
            pruneExpiredLocked();
            List<Entry> out = new ArrayList<>(pinned.size() + recent.size());
            out.addAll(pinned);
            out.addAll(recent);
            return out;
        }

        synchronized int totalCount() {
            pruneExpiredLocked();
            return pinned.size() + recent.size();
        }

        private void setLastHandledKeyLocked(String key) {
            if (key.equals(lastHandledClipKey)) return;
            lastHandledClipKey = key;
            if (persistLastHandledKey != null) {
                persistLastHandledKey.accept(key);
            }
        }

        private void pruneExpiredLocked() {
            long cutoff = clockMs.getAsLong() - RECENT_TTL_MS;
            for (int i = recent.size() - 1; i >= 0; i--) {
                if (recent.get(i).timestampMs < cutoff) {
                    recent.remove(i);
                }
            }
        }

        private void savePinsLocked() {
            if (persistPins == null) return;
            List<String> out = new ArrayList<>(pinned.size());
            for (Entry e : pinned) {
                out.add(e.text);
            }
            persistPins.accept(out);
        }

        private static boolean isAcceptableText(String s) {
            if (s == null || s.length() > MAX_CLIP_CHARS) return false;
            return !s.trim().isEmpty();
        }

        private static boolean containsText(List<Entry> list, String text) {
            for (Entry e : list) {
                if (e.text.equals(text)) return true;
            }
            return false;
        }

        private static boolean removeByText(List<Entry> list, String text) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).text.equals(text)) {
                    list.remove(i);
                    return true;
                }
            }
            return false;
        }
    }

    private final Context appContext;
    private final String clipKeySalt;
    private final Core core;
    @Nullable
    private ClipboardManager clipboardManager;
    @Nullable
    private ClipboardManager.OnPrimaryClipChangedListener clipListener;

    ImeClipboardStore(Context context) {
        this.appContext = context.getApplicationContext();
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.clipKeySalt = loadOrCreateSalt(prefs);
        String savedLastKey = prefs.getString(KEY_LAST_HANDLED_KEY, "");
        this.core = new Core(
                System::currentTimeMillis,
                pins -> writePins(prefs, pins),
                readPins(prefs),
                savedLastKey,
                key -> prefs.edit().putString(KEY_LAST_HANDLED_KEY, key).apply());
    }

    void startListening() {
        if (clipListener != null) return;
        try {
            clipboardManager = (ClipboardManager) appContext.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboardManager == null) return;
            clipListener = () -> capturePrimaryClip(true);
            clipboardManager.addPrimaryClipChangedListener(clipListener);
        } catch (RuntimeException ignored) {
        }
    }

    void stopListening() {
        if (clipboardManager != null && clipListener != null) {
            try {
                clipboardManager.removePrimaryClipChangedListener(clipListener);
            } catch (RuntimeException ignored) {
            }
        }
        clipListener = null;
    }

    private boolean hadBlockedEditor = false;

    void setCaptureBlocked(boolean blocked) {
        if (blocked) {
            hadBlockedEditor = true;
            core.setCaptureBlocked(true);
            suppressCurrentSystemClip(false);
        } else {
            if (core.isCaptureBlocked() && hadBlockedEditor) {
                suppressCurrentSystemClip(false);
            }
            hadBlockedEditor = false;
            core.setCaptureBlocked(false);
        }
    }

    void refreshFromSystem() {
        if (core.isCaptureBlocked()) return;
        capturePrimaryClip(false);
    }

    boolean containsActive(@Nullable String text) {
        return core.containsActive(text);
    }

    List<Entry> listEntries() {
        return core.listAll();
    }

    int count() {
        return core.totalCount();
    }

    void togglePin(String text) {
        core.togglePin(text);
    }

    void remove(String text) {
        core.remove(text);
    }

    void clearUnpinned() {
        core.clearUnpinned();
    }

    /**
     * Pure-Java helper used by {@link #capturePrimaryClip(boolean)} so blocked-mode
     * exception handling (always persisting {@link #UNKNOWN_PRIVATE_CLIP_KEY}) is
     * directly verifiable on the JVM.
     */
    static boolean handleIfCaptureBlocked(Core core,
                                          boolean fromChangeEvent,
                                          Supplier<String> opaqueKeyReader) {
        if (!core.isCaptureBlocked()) {
            return false;
        }
        try {
            String key = opaqueKeyReader.get();
            if (key != null && !key.isEmpty()) {
                core.suppressSystemClip(key);
            } else if (fromChangeEvent) {
                core.suppressSystemClip(null);
            }
        } catch (RuntimeException ignored) {
            core.suppressSystemClip(null);
        }
        return true;
    }

    private void suppressCurrentSystemClip(boolean fromChangeEvent) {
        handleIfCaptureBlocked(core, fromChangeEvent, this::readCurrentOpaqueClipKeyOrNull);
    }

    @Nullable
    private String readCurrentOpaqueClipKeyOrNull() {
        if (clipboardManager == null) return null;
        if (!clipboardManager.hasPrimaryClip()) return null;
        ClipDescription desc = clipboardManager.getPrimaryClipDescription();
        long ts = desc != null ? desc.getTimestamp() : 0L;
        if (ts > 0L) {
            return "ts:" + ts;
        }
        ClipData clip = clipboardManager.getPrimaryClip();
        if (clip != null && clip.getItemCount() > 0) {
            CharSequence raw = clip.getItemAt(0).getText();
            if (raw != null && raw.length() > 0 && raw.length() <= MAX_CLIP_CHARS) {
                return hashClipKey(clipKeySalt, raw);
            }
        }
        return UNKNOWN_PRIVATE_CLIP_KEY;
    }

    private void capturePrimaryClip(boolean fromChangeEvent) {
        // Check captureBlocked BEFORE touching ClipboardManager so any SecurityException or
        // RuntimeException during a private clip notification always persists UNKNOWN_PRIVATE_CLIP_KEY.
        if (handleIfCaptureBlocked(core, fromChangeEvent, this::readCurrentOpaqueClipKeyOrNull)) {
            return;
        }
        if (clipboardManager == null) return;
        try {
            if (!clipboardManager.hasPrimaryClip()) return;
            ClipDescription desc = clipboardManager.getPrimaryClipDescription();
            long ts = desc != null ? desc.getTimestamp() : 0L;
            String tsKey = ts > 0L ? ("ts:" + ts) : null;
            if (isSensitiveDescription(desc)) {
                core.suppressSystemClip(tsKey);
                return;
            }
            ClipData clip = clipboardManager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            ClipDescription fullDesc = clip.getDescription();
            long fullTs = fullDesc != null ? fullDesc.getTimestamp() : ts;
            String resolvedTsKey = fullTs > 0L ? ("ts:" + fullTs) : tsKey;
            if (isSensitiveDescription(fullDesc)) {
                core.suppressSystemClip(resolvedTsKey);
                return;
            }
            // Use getText() directly so ContentProvider URIs are never opened/read on the main thread.
            CharSequence raw = clip.getItemAt(0).getText();
            if (raw == null || raw.length() == 0 || raw.length() > MAX_CLIP_CHARS) {
                if (resolvedTsKey != null) {
                    core.suppressSystemClip(resolvedTsKey);
                }
                return;
            }
            String clipKey = resolvedTsKey != null ? resolvedTsKey : hashClipKey(clipKeySalt, raw);
            core.observeSystemClip(clipKey, raw, false, fromChangeEvent);
        } catch (RuntimeException ignored) {
        }
    }

    /** Produces an opaque, non-reversible clip key ({@code "h:<sha256>"}) when timestamp is absent. */
    static String hashClipKey(String salt, CharSequence raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((salt == null ? "" : salt).getBytes(StandardCharsets.UTF_8));
            md.update((byte) ':');
            md.update(raw.toString().getBytes(StandardCharsets.UTF_8));
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(2 + digest.length * 2);
            sb.append("h:");
            for (byte b : digest) {
                int v = b & 0xff;
                if (v < 0x10) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return "h:" + Integer.toHexString((salt + ":" + raw).hashCode());
        }
    }

    private static String loadOrCreateSalt(SharedPreferences prefs) {
        String existing = prefs.getString(KEY_CLIP_SALT, "");
        if (existing != null && !existing.isEmpty()) {
            return existing;
        }
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            int v = b & 0xff;
            if (v < 0x10) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        String salt = sb.toString();
        prefs.edit().putString(KEY_CLIP_SALT, salt).apply();
        return salt;
    }

    static boolean isSensitiveDescription(@Nullable ClipDescription desc) {
        if (desc == null) return false;
        PersistableBundle extras = desc.getExtras();
        if (extras == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) {
                return true;
            }
        }
        return extras.getBoolean(EXTRA_IS_SENSITIVE_COMPAT, false);
    }

    static List<String> decodePinsJson(@Nullable String json) {
        if (json == null || json.isEmpty()) return Collections.emptyList();
        try {
            JSONArray arr = new JSONArray(json);
            List<String> out = new ArrayList<>(Math.min(arr.length(), MAX_PINNED));
            for (int i = 0; i < arr.length() && out.size() < MAX_PINNED; i++) {
                String s = arr.optString(i, "");
                if (!s.trim().isEmpty() && s.length() <= MAX_CLIP_CHARS) {
                    out.add(s);
                }
            }
            return out;
        } catch (Exception ignored) {
            return Collections.emptyList();
        }
    }

    static String encodePinsJson(List<String> pins) {
        JSONArray arr = new JSONArray();
        if (pins != null) {
            for (int i = 0; i < pins.size() && i < MAX_PINNED; i++) {
                arr.put(pins.get(i));
            }
        }
        return arr.toString();
    }

    private static List<String> readPins(SharedPreferences prefs) {
        return decodePinsJson(prefs.getString(KEY_PINS_JSON, ""));
    }

    private static void writePins(SharedPreferences prefs, List<String> pins) {
        prefs.edit().putString(KEY_PINS_JSON, encodePinsJson(pins)).apply();
    }
}
