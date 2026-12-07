package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.InvalidAlgorithmParameterException;
import java.security.Key;
import java.security.KeyStore;
import java.security.KeyStoreException;

import javax.crypto.AEADBadTagException;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Stores the post-processing API key encrypted with a non-exportable key in
 * the Android Keystore. The ciphertext lives in the app's private preferences;
 * backups or file copies are useless without the hardware-backed key.
 */
final class SecretStore {

    private static final String TAG = "VoxFlow";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "voxflow_post_processing_key_v1";
    private static final String PREFS = "post_processing_secrets";
    private static final String KEY_CIPHERTEXT = "api_key_ciphertext";
    /**
     * Set when a removal may not have reached the disk. It lives in the same
     * preferences file as the ciphertext, so a later write of a key can drop
     * the mark in the same commit. While it is set the stored value is not
     * read at all: it may be the key the user asked to remove.
     */
    private static final String KEY_REMOVAL_UNSETTLED = "key_removal_unsettled";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;

    private SecretStore() {
    }

    /**
     * Stores the key and the host it belongs to as one encrypted value, so a
     * reader can never pair a new key with the previous host. The Keystore
     * requires the cipher to choose the GCM IV when randomized encryption is
     * on, so the IV must be read back from the cipher instead of being supplied
     * by us.
     */
    static synchronized boolean putBound(Context context, String host, String key) {
        if (key == null || key.isEmpty()) {
            return clear(context);
        }
        try {
            // Protect the existing Keystore alias whenever any ciphertext is
            // still stored on disk, even if a prior commit left KEY_REMOVAL_UNSETTLED.
            String existingCiphertext = prefs(context).getString(KEY_CIPHERTEXT, null);
            boolean hasExistingCiphertext =
                    existingCiphertext != null && !existingCiphertext.isEmpty();
            Cipher cipher = initEncryptCipher(!hasExistingCiphertext);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length == 0 || iv.length > 255) {
                Log.e(TAG, "Keystore returned an unusable GCM IV");
                return false;
            }
            byte[] encrypted = cipher.doFinal(
                    KeyBinding.pack(host, key).getBytes(StandardCharsets.UTF_8));

            byte[] packed = new byte[1 + iv.length + encrypted.length];
            packed[0] = (byte) iv.length;
            System.arraycopy(iv, 0, packed, 1, iv.length);
            System.arraycopy(encrypted, 0, packed, 1 + iv.length, encrypted.length);

            // The new value and the end of an earlier failed removal are one
            // commit: after a restart the stored key cannot be mistaken for an
            // old one that was meant to be gone.
            boolean stored = prefs(context).edit()
                    .putString(KEY_CIPHERTEXT, Base64.encodeToString(packed, Base64.NO_WRAP))
                    .remove(KEY_REMOVAL_UNSETTLED)
                    .commit();
            if (!stored) markUnsettled(context);
            return stored;
        } catch (Exception e) {
            // Never log the value itself, and not the exception text either:
            // it is produced while handling the value.
            Log.e(TAG, "Could not store the post-processing key ("
                    + e.getClass().getSimpleName() + ")");
            return false;
        }
    }

    /** Outcome of reading the encrypted key from preferences and Android Keystore. */
    static final class ReadResult {
        static final int STATUS_OK = 0;
        static final int STATUS_EMPTY = 1;
        static final int STATUS_TEMPORARY_ERROR = 2;

        final int status;
        final String[] pair;

        private ReadResult(int status, String[] pair) {
            this.status = status;
            this.pair = pair;
        }

        static ReadResult ok(String[] pair) {
            return new ReadResult(STATUS_OK, pair);
        }

        static ReadResult empty() {
            return new ReadResult(STATUS_EMPTY, null);
        }

        static ReadResult temporaryError() {
            return new ReadResult(STATUS_TEMPORARY_ERROR, null);
        }

        boolean isTemporaryError() {
            return status == STATUS_TEMPORARY_ERROR;
        }
    }

    /**
     * Returns {@code {host, key}} from one decryption, or null when no key is
     * stored or it cannot currently be decrypted. A key stored before the
     * binding existed has an empty host.
     */
    static synchronized String[] getBound(Context context) {
        return readBound(context).pair;
    }

    /**
     * Reads the stored key while distinguishing "no key stored" from a
     * temporary Keystore failure, so callers never mistake an unreadable
     * Keystore for an absent key or wipe it on save.
     */
    static synchronized ReadResult readBound(Context context) {
        if (isRemovalUnsettled(context)) return ReadResult.empty();
        String packedText = prefs(context).getString(KEY_CIPHERTEXT, null);
        if (packedText == null || packedText.isEmpty()) return ReadResult.empty();
        try {
            byte[] packed = Base64.decode(packedText, Base64.NO_WRAP);
            if (packed.length < 2) {
                clear(context);
                return ReadResult.empty();
            }
            int ivLength = packed[0] & 0xff;
            if (ivLength == 0 || packed.length <= 1 + ivLength) {
                clear(context);
                return ReadResult.empty();
            }
            byte[] iv = new byte[ivLength];
            System.arraycopy(packed, 1, iv, 0, ivLength);
            byte[] encrypted = new byte[packed.length - 1 - ivLength];
            System.arraycopy(packed, 1 + ivLength, encrypted, 0, encrypted.length);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, getExistingKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
            return ReadResult.ok(KeyBinding.split(
                    new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            if (isPermanentKeyFailure(e)) {
                // A reset lock screen, a corrupted ciphertext or an invalidated
                // key leaves an undecryptable blob. Drop it so the user can enter a new key.
                Log.w(TAG, "Stored post-processing key is unreadable ("
                        + e.getClass().getSimpleName() + "); clearing it");
                clear(context);
                return ReadResult.empty();
            }
            // Transient Keystore/IPC failure (including Android 16 Keystore2
            // errors wrapped in UnrecoverableKeyException): keep the ciphertext
            // intact and tell callers the key state is temporarily unknown.
            Log.w(TAG, "Temporary error reading post-processing key ("
                    + e.getClass().getSimpleName() + ")");
            return ReadResult.temporaryError();
        }
    }

    /**
     * Removes the stored key and reports whether the removal reached the disk.
     * Callers that then save another setting must not proceed on a removal
     * that may be lost on restart: the same key could reappear unbound.
     */
    static synchronized boolean clear(Context context) {
        // Mark the removal before touching the value. If the second commit
        // fails, the old value stays on disk but the mark also stays, so a
        // restart still refuses to read it. The reverse order could leave the
        // value without a mark when its own write fails.
        if (!markUnsettled(context)) {
            return false;
        }
        // One commit removes the value and drops the mark again: a confirmed
        // removal leaves nothing behind.
        return prefs(context).edit()
                .remove(KEY_CIPHERTEXT)
                .remove(KEY_REMOVAL_UNSETTLED)
                .commit();
    }

    /**
     * Records that the value on disk is no longer known to match the value in
     * memory. Reads stop until a later commit replaces both together.
     */
    private static boolean markUnsettled(Context context) {
        return prefs(context).edit().putBoolean(KEY_REMOVAL_UNSETTLED, true).commit();
    }

    /** True while a removed key may still be on disk. */
    static synchronized boolean isRemovalUnsettled(Context context) {
        return prefs(context).getBoolean(KEY_REMOVAL_UNSETTLED, false);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * Only cryptographic/format proof of permanent undecryptability justifies
     * deleting the stored ciphertext. Android 16 Keystore2 wraps transient
     * service errors in {@link java.security.UnrecoverableKeyException} and
     * {@link java.security.KeyStoreException}, so those are treated as temporary.
     */
    static boolean isPermanentKeyFailure(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof AEADBadTagException
                    || current instanceof BadPaddingException
                    || current instanceof KeyPermanentlyInvalidatedException
                    || current instanceof InvalidAlgorithmParameterException
                    || current instanceof IllegalArgumentException) {
                return true;
            }
        }
        return false;
    }

    private static Cipher initEncryptCipher(boolean allowCreateAlias) throws Exception {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        try {
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(allowCreateAlias));
            return cipher;
        } catch (KeyPermanentlyInvalidatedException e) {
            // Only delete and recreate the alias when Android explicitly marks
            // the key permanently invalidated (not on transient Keystore errors).
            KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
            keyStore.load(null);
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS);
            }
            cipher.init(Cipher.ENCRYPT_MODE, generateKey());
            return cipher;
        }
    }

    private static SecretKey getExistingKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
        keyStore.load(null);
        // AndroidKeyStoreSpi.containsAlias can return false on transient
        // metadata read failures, so report missing/unreadable entries as a
        // temporary KeyStoreException rather than deleting ciphertext.
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            throw new KeyStoreException("Keystore alias temporarily unavailable");
        }
        Key key = keyStore.getKey(KEY_ALIAS, null);
        if (!(key instanceof SecretKey)) {
            throw new KeyStoreException("Keystore entry temporarily unavailable");
        }
        return (SecretKey) key;
    }

    private static SecretKey getOrCreateKey(boolean allowCreateAlias) throws Exception {
        KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            Key key = keyStore.getKey(KEY_ALIAS, null);
            if (key instanceof SecretKey) {
                return (SecretKey) key;
            }
            throw new KeyStoreException("Keystore entry temporarily unavailable");
        }
        // When an encrypted key already exists on disk, a false containsAlias()
        // can be a transient Keystore2 metadata error. Generating a new key
        // under the same alias would destroy the real key before the new
        // ciphertext is committed, so fail safely instead.
        if (!allowCreateAlias) {
            throw new KeyStoreException("Existing Keystore alias temporarily unavailable");
        }
        return generateKey();
    }

    private static SecretKey generateKey() throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }
}
