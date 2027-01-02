package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * User settings for the optional text post-processing.
 *
 * <p>The API key is not stored here: it goes through {@link SecretStore}.
 * Defaults are deliberately empty (no server, no model, no key); the app must
 * never ship someone else's infrastructure.
 */
final class PostProcessingSettings {

    static final int DEFAULT_TIMEOUT_MS = 60_000;

    private static final String PREFS = "post_processing";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_ENDPOINT = "endpoint";
    private static final String KEY_MODEL = "model";
    private static final String KEY_PROVIDER = "provider";
    /** The host the stored key was entered for; a key never moves to another host. */
    private static final String KEY_KEY_HOST = "key_host";
    /** Bumped on every change of the processing switch, consent reset, or recipient change. */
    private static final String KEY_CONSENT_EPOCH = "consent_epoch";
    /** Bumped on explicit consent reset or recipient change (also revokes in-flight dialogue/journal tasks). */
    private static final String KEY_GLOBAL_REVOCATION_EPOCH = "global_revocation_epoch";
    /** Recipient ("host|model") explicitly approved for text processing from the keyboard. */
    private static final String KEY_CONSENTED_PROCESSING_RECIPIENT = "consented_processing_recipient";
    /** Recipient ("host|model") explicitly approved for dictation translation from the keyboard. */
    private static final String KEY_CONSENTED_TRANSLATION_RECIPIENT = "consented_translation_recipient";
    /** Recipient ("host|model") explicitly approved for Dialogue Translator turns. */
    private static final String KEY_CONSENTED_DIALOGUE_RECIPIENT = "consented_dialogue_recipient";

    /** Summary of what a consent reset actually disabled and cleared. */
    static final class RevocationReport {
        final boolean processingDisabled;
        final boolean translationDisabled;
        final int clearedConsents;
        final long revocationEpoch;
        final boolean persisted;

        RevocationReport(boolean processingDisabled, boolean translationDisabled,
                         int clearedConsents, long revocationEpoch, boolean persisted) {
            this.processingDisabled = processingDisabled;
            this.translationDisabled = translationDisabled;
            this.clearedConsents = clearedConsents;
            this.revocationEpoch = revocationEpoch;
            this.persisted = persisted;
        }
    }

    /**
     * When a consent revocation fails to commit to disk, keep automatic
     * processing and translation locked off in memory (fail-closed) until a
     * subsequent revocation commits cleanly.
     */
    private static volatile boolean revocationUnsettled;

    /**
     * A failed removal leaves the in-memory value gone while the disk may
     * still hold the key. {@link SecretStore} records that on disk; this flag
     * covers the same process when even that record could not be written.
     */
    private static volatile boolean keyRemovalUnsettled;

    private PostProcessingSettings() {
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context context) {
        return !revocationUnsettled
                && prefs(context).getBoolean(KEY_ENABLED, false)
                && hasProcessingConsent(context);
    }

    static void setEnabled(Context context, boolean enabled) {
        if (enabled && (revocationUnsettled || !hasProcessingConsent(context))) {
            return;
        }
        SharedPreferences prefs = prefs(context);
        boolean wasEnabled = prefs.getBoolean(KEY_ENABLED, false);
        SharedPreferences.Editor editor = prefs.edit().putBoolean(KEY_ENABLED, enabled);
        // Every change of the switch starts a new consent period, including
        // off and back on. A request that began in the previous period must
        // not deliver its answer, otherwise a quick toggle would hide the
        // withdrawal from a check that only reads the current value.
        if (wasEnabled != enabled || !enabled) {
            editor.putLong(KEY_CONSENT_EPOCH,
                    prefs.getLong(KEY_CONSENT_EPOCH, 0L) + 1L);
        }
        editor.commit();
        if (!enabled) {
            TranslationSettings.revokeAndDisable(context);
        }
    }

    /** The consent period this switch change belongs to. */
    static long getConsentEpoch(Context context) {
        return prefs(context).getLong(KEY_CONSENT_EPOCH, 0L);
    }

    /** Epoch bumped on explicit consent reset or recipient (host/model) change. */
    static long getGlobalRevocationEpoch(Context context) {
        return prefs(context).getLong(KEY_GLOBAL_REVOCATION_EPOCH, 0L);
    }

    /**
     * True while processing is on, recipient consent is still valid, and the
     * switch has not been changed since {@code epoch}. A toggle off and back on
     * counts as a change: the user withdrew consent for work already in flight.
     */
    static boolean isConsentCurrent(Context context, long epoch) {
        return isEnabled(context) && getConsentEpoch(context) == epoch;
    }

    /** Stable recipient identity ("host|model") without keys, credentials, path, or query. */
    static String recipientKey(Context context) {
        return recipientKeyFor(getEndpoint(context), getModel(context));
    }

    static String recipientKeyFor(String endpoint, String model) {
        String host = hostOf(endpoint);
        String cleanModel = model == null ? "" : model.trim();
        if (host.isEmpty() || cleanModel.isEmpty()) return "";
        return host + "|" + cleanModel;
    }

    /** Clean host name for UI disclosure, never exposing credentials, paths, or keys. */
    static String displayHost(Context context) {
        return hostOf(getEndpoint(context));
    }

    static boolean hasProcessingConsent(Context context) {
        if (revocationUnsettled) return false;
        String key = recipientKey(context);
        if (key.isEmpty()) return false;
        return key.equals(prefs(context).getString(KEY_CONSENTED_PROCESSING_RECIPIENT, ""));
    }

    static boolean hasProcessingConsentFor(Context context, String expectedRecipient) {
        if (revocationUnsettled) return false;
        if (expectedRecipient == null || expectedRecipient.isEmpty()) return false;
        return expectedRecipient.equals(recipientKey(context))
                && expectedRecipient.equals(prefs(context).getString(KEY_CONSENTED_PROCESSING_RECIPIENT, ""));
    }

    static boolean hasTranslationConsent(Context context) {
        if (revocationUnsettled) return false;
        String key = recipientKey(context);
        if (key.isEmpty()) return false;
        return key.equals(prefs(context).getString(KEY_CONSENTED_TRANSLATION_RECIPIENT, ""));
    }

    static boolean hasTranslationConsentFor(Context context, String expectedRecipient) {
        if (revocationUnsettled) return false;
        if (expectedRecipient == null || expectedRecipient.isEmpty()) return false;
        return expectedRecipient.equals(recipientKey(context))
                && expectedRecipient.equals(prefs(context).getString(KEY_CONSENTED_TRANSLATION_RECIPIENT, ""));
    }

    static boolean hasDialogueConsent(Context context) {
        if (revocationUnsettled) return false;
        String key = recipientKey(context);
        if (key.isEmpty()) return false;
        return key.equals(prefs(context).getString(KEY_CONSENTED_DIALOGUE_RECIPIENT, ""));
    }

    static boolean hasDialogueConsentFor(Context context, String expectedRecipient) {
        if (revocationUnsettled) return false;
        if (expectedRecipient == null || expectedRecipient.isEmpty()) return false;
        return expectedRecipient.equals(recipientKey(context))
                && expectedRecipient.equals(prefs(context).getString(KEY_CONSENTED_DIALOGUE_RECIPIENT, ""));
    }

    static boolean isConsentedProcessingActive(Context context, long consentEpoch, String expectedRecipient) {
        return isConsentCurrent(context, consentEpoch)
                && hasProcessingConsentFor(context, expectedRecipient);
    }

    static boolean isConsentedTranslationActive(Context context, long consentEpoch,
                                                long translationEpoch, String expectedRecipient) {
        return isConsentedProcessingActive(context, consentEpoch, expectedRecipient)
                && TranslationSettings.featureEnabled(context)
                && TranslationSettings.epoch(context) == translationEpoch
                && hasTranslationConsentFor(context, expectedRecipient);
    }

    static void recordProcessingConsent(Context context, String recipient) {
        if (recipient == null || recipient.isEmpty()) return;
        prefs(context).edit().putString(KEY_CONSENTED_PROCESSING_RECIPIENT, recipient).commit();
    }

    static void recordTranslationConsent(Context context, String recipient) {
        if (recipient == null || recipient.isEmpty()) return;
        prefs(context).edit().putString(KEY_CONSENTED_TRANSLATION_RECIPIENT, recipient).commit();
    }

    static void recordDialogueConsent(Context context, String recipient) {
        if (revocationUnsettled || recipient == null || recipient.isEmpty()) return;
        if (recipient.equals(recipientKey(context))) {
            prefs(context).edit().putString(KEY_CONSENTED_DIALOGUE_RECIPIENT, recipient).commit();
        }
    }

    /** Unified transition to local-only mode (no server processing, no dictation translation). */
    static void setLocalMode(Context context) {
        setEnabled(context, false);
    }

    /**
     * Unified transition to "Style" mode after explicit consent for {@code expectedRecipient}.
     * Disables dictation translation so only text styling stays active.
     */
    static boolean enableProcessingMode(Context context, String expectedRecipient) {
        String current = recipientKey(context);
        if (current.isEmpty() || !current.equals(expectedRecipient)) return false;
        recordProcessingConsent(context, current);
        setEnabled(context, true);
        if (TranslationSettings.featureEnabled(context)) {
            TranslationSettings.revokeAndDisable(context);
        }
        return isEnabled(context);
    }

    /**
     * Unified transition to "Translate" mode after explicit consent for {@code expectedRecipient}
     * and an explicitly selected target language.
     */
    static boolean enableTranslationMode(Context context, String expectedRecipient, String language) {
        String current = recipientKey(context);
        if (current.isEmpty() || !current.equals(expectedRecipient)) return false;
        if (!TranslationSettings.ENGLISH.equals(language)
                && !TranslationSettings.CHINESE.equals(language)) {
            return false;
        }
        recordProcessingConsent(context, current);
        recordTranslationConsent(context, current);
        setEnabled(context, true);
        TranslationSettings.setEnabled(context, true);
        TranslationSettings.select(context, language);
        return TranslationSettings.available(context) && language.equals(TranslationSettings.selected(context));
    }

    /**
     * Revokes all saved server consents, turns off automatic text processing and
     * dictation translation, and unconditionally bumps both consent and global
     * revocation epochs so any in-flight request is disconnected and its late
     * answer is dropped.
     */
    static RevocationReport revokeConsentsAndDisable(Context context) {
        SharedPreferences p = prefs(context);
        boolean wasProcessing = p.getBoolean(KEY_ENABLED, false);
        boolean wasTranslation = TranslationSettings.featureEnabled(context);
        int cleared = 0;
        if (!p.getString(KEY_CONSENTED_PROCESSING_RECIPIENT, "").isEmpty()) cleared++;
        if (!p.getString(KEY_CONSENTED_TRANSLATION_RECIPIENT, "").isEmpty()) cleared++;
        if (!p.getString(KEY_CONSENTED_DIALOGUE_RECIPIENT, "").isEmpty()) cleared++;
        if (!p.getString(KEY_NOTE_AI_CONFIRMED_TARGET, "").isEmpty()) cleared++;
        if (!p.getString(KEY_RECORDING_AI_CONFIRMED_TARGET, "").isEmpty()) cleared++;
        long nextConsentEpoch = p.getLong(KEY_CONSENT_EPOCH, 0L) + 1L;
        long nextRevocationEpoch = p.getLong(KEY_GLOBAL_REVOCATION_EPOCH, 0L) + 1L;
        boolean prefsOk = p.edit()
                .remove(KEY_CONSENTED_PROCESSING_RECIPIENT)
                .remove(KEY_CONSENTED_TRANSLATION_RECIPIENT)
                .remove(KEY_CONSENTED_DIALOGUE_RECIPIENT)
                .remove(KEY_NOTE_AI_CONFIRMED_TARGET)
                .remove(KEY_LEGACY_NOTE_AI_CONFIRMED_TARGET)
                .remove(KEY_RECORDING_AI_CONFIRMED_TARGET)
                .putBoolean(KEY_ENABLED, false)
                .putLong(KEY_CONSENT_EPOCH, nextConsentEpoch)
                .putLong(KEY_GLOBAL_REVOCATION_EPOCH, nextRevocationEpoch)
                .commit();
        boolean trOk = TranslationSettings.revokeAndDisable(context);
        boolean persisted = prefsOk && trOk;
        revocationUnsettled = !persisted;
        return new RevocationReport(wasProcessing, wasTranslation, cleared, nextRevocationEpoch, persisted);
    }

    static void clearKeyboardConsents(Context context) {
        revokeConsentsAndDisable(context);
    }

    static String getEndpoint(Context context) {
        return prefs(context).getString(KEY_ENDPOINT, "").trim();
    }

    /**
     * Saves the address. Returns false when a key inherited from 0.5.0 could
     * not be settled and the new address was therefore not stored: writing it
     * would let a key that may reappear after restart follow another server.
     */
    static boolean setEndpoint(Context context, String endpoint) {
        String next = endpoint == null ? "" : endpoint.trim();
        String previousHost = hostOf(getEndpoint(context));
        String nextHost = hostOf(next);
        boolean hostChanged = !nextHost.equals(previousHost);
        // A key inherited from 0.5.0 has no host. Settle it before the new
        // address is stored, so a failed save cannot leave the key unbound
        // while the app already points at another server. Every screen that
        // changes the address goes through this method.
        if (hostChanged) {
            // A removal that may not have reached the disk would block this
            // change forever: retry it first, then move the address.
            if (!retryKeyRemoval(context)) return false;
            if (!settleInheritedKey(context, previousHost)) return false;
        }
        prefs(context).edit().putString(KEY_ENDPOINT, next).commit();
        if (hostChanged) {
            revokeConsentsAndDisable(context);
        }
        return true;
    }

    static String getModel(Context context) {
        return prefs(context).getString(KEY_MODEL, "").trim();
    }

    static String getProvider(Context context) {
        return prefs(context).getString(KEY_PROVIDER, "");
    }

    static void setProvider(Context context, String provider) {
        prefs(context).edit().putString(KEY_PROVIDER,
                provider == null ? "" : provider).apply();
    }

    static void setModel(Context context, String model) {
        String next = model == null ? "" : model.trim();
        String prev = getModel(context);
        boolean changed = !next.equals(prev);
        prefs(context).edit().putString(KEY_MODEL, next).commit();
        if (changed) {
            revokeConsentsAndDisable(context);
        }
    }

    /**
     * The stored key, but only while the endpoint still points at the host the
     * key was entered for. A provider change must never carry the key to a
     * different server.
     */
    static String getApiKey(Context context) {
        String endpoint = getEndpoint(context);
        String bound = getApiKeyFor(context, endpoint);
        if (!bound.isEmpty()) return bound;
        // A key inherited from 0.5.0 has no host inside the secret. Show it on
        // the settings screen so the user can save it once for this address,
        // but never hand it to a request before it is bound.
        if (hasUnsettledKeyRemoval(context)) return "";
        String[] pair = SecretStore.getBound(context);
        if (pair == null || !pair[0].isEmpty()) return "";
        return hostOf(endpoint).isEmpty() ? "" : (pair[1] == null ? "" : pair[1]);
    }

    /**
     * The key that belongs to {@code endpoint}. A request freezes its address
     * before the call, so it must get the key for that address even if the
     * settings now point at another host.
     *
     * <p>Only a key stored together with its host is ever returned. A key
     * inherited from 0.5.0 has no host, so it is not used for requests: it is
     * bound when the user saves the settings screen, and until then the app
     * asks for the key instead of guessing which server it belongs to.
     */
    static String getApiKeyFor(Context context, String endpoint) {
        // One decryption gives both halves of the pair, so a save cannot make
        // a reader pair the previous key with the new host.
        return keyFor(endpoint, SecretStore.getBound(context));
    }

    /**
     * The key to use for {@code endpoint} out of one decrypted pair
     * {@code {host, key}}. A pair without a host (a key inherited from 0.5.0)
     * yields no key at all: the request must not guess which server the key
     * belongs to.
     */
    static String keyFor(String endpoint, String[] bound) {
        if (bound == null || bound.length < 2) return "";
        String boundHost = bound[0] == null ? "" : bound[0];
        String key = bound[1] == null ? "" : bound[1];
        if (boundHost.isEmpty() || key.isEmpty()) return "";
        return hostMatches(endpoint, boundHost) ? key : "";
    }

    static SecretStore.ReadResult readBoundKey(Context context) {
        return SecretStore.readBound(context);
    }

    /**
     * Settles a key inherited from 0.5.0 when the address moves away from the
     * one the settings screen was opened with. A usable original host binds
     * the key there: it stays available for that server and is never offered
     * for the new one, also not after the screen is opened again. Without a
     * usable original host the app cannot tell which server the key belongs
     * to, so the unbound key is dropped instead of following the new address.
     */
    static boolean settleInheritedKey(Context context, String originalHost) {
        if (hasUnsettledKeyRemoval(context)) {
            // A failed removal may have left the key on disk although it is
            // gone from memory. Nothing is deleted here: the state on disk is
            // unknown, so the address stays as stored until a confirmed write
            // of a new key settles it.
            return false;
        }
        SecretStore.ReadResult read = SecretStore.readBound(context);
        if (read.isTemporaryError()) {
            // Keystore is temporarily unreadable: refuse to move the endpoint
            // so a preserved unbound key cannot later attach to a new host.
            return false;
        }
        String[] pair = read.pair;
        if (pair == null || pair.length < 2) return true;
        if (!pair[0].isEmpty() || pair[1] == null || pair[1].isEmpty()) return true;
        if (originalHost == null || originalHost.isEmpty()) {
            return dropUnboundKey(context);
        }
        if (SecretStore.putBound(context, originalHost, pair[1])) {
            keyRemovalUnsettled = false;
            prefs(context).edit().putString(KEY_KEY_HOST, originalHost).apply();
            return true;
        }
        // The key cannot be stored for its original server. Leaving it
        // unbound would let a later save attach it to whatever address is in
        // the field then, so drop it instead.
        return dropUnboundKey(context);
    }

    /**
     * True while a removal may not have reached the disk. Nothing is deleted
     * for this state: an empty stored value is simply not proof that the key
     * is gone. Only a later confirmed write, which replaces the value and the
     * mark together, settles it.
     */
    static boolean hasUnsettledKeyRemoval(Context context) {
        return keyRemovalUnsettled || SecretStore.isRemovalUnsettled(context);
    }

    /**
     * Retries a removal that may not have reached the disk. The address stays
     * as stored: the retry clears the key that belongs to it, so a later
     * address change is no longer blocked by the old mark.
     */
    static boolean retryKeyRemoval(Context context) {
        if (!hasUnsettledKeyRemoval(context)) return true;
        if (!SecretStore.clear(context)) {
            keyRemovalUnsettled = true;
            return false;
        }
        keyRemovalUnsettled = false;
        prefs(context).edit().remove(KEY_KEY_HOST).apply();
        return true;
    }

    /** Removes an unbound key and reports whether the removal is durable. */
    private static boolean dropUnboundKey(Context context) {
        if (!SecretStore.clear(context)) {
            // The store records the failed removal on disk as well, so a
            // restart does not turn the still present key into a usable one.
            keyRemovalUnsettled = true;
            return false;
        }
        keyRemovalUnsettled = false;
        prefs(context).edit().remove(KEY_KEY_HOST).apply();
        return true;
    }

    /** True when the endpoint points at exactly the bound host. */
    static boolean hostMatches(String endpoint, String bound) {
        String host = hostOf(endpoint);
        return !bound.isEmpty() && !host.isEmpty() && host.equals(bound);
    }

    /** True when a key is stored but belongs to another server. */
    static boolean isKeyBoundToOtherHost(Context context) {
        return isKeyBoundToOtherHost(context, SecretStore.getBound(context));
    }

    /** Same check using an already-decrypted pair, avoiding extra Keystore reads. */
    static boolean isKeyBoundToOtherHost(Context context, String[] bound) {
        if (bound == null || bound.length < 2 || bound[1] == null || bound[1].isEmpty()) {
            return false;
        }
        String boundHost = bound[0] == null || bound[0].isEmpty()
                ? getStoredKeyHost(context) : bound[0];
        if (boundHost.isEmpty()) return false;
        String host = hostOf(getEndpoint(context));
        return !host.isEmpty() && !host.equals(boundHost);
    }

    /** Host hint stored in preferences without touching Android Keystore. */
    static String getStoredKeyHost(Context context) {
        return hasUnsettledKeyRemoval(context) ? "" : prefs(context).getString(KEY_KEY_HOST, "");
    }

    /** Host part of an endpoint, lower case, without port, or empty. */
    static String hostOf(String endpoint) {
        if (endpoint == null) return "";
        String value = endpoint.trim();
        if (value.isEmpty()) return "";
        boolean hasScheme = false;
        String authority;
        // A scheme is only a scheme at the very start. A cut-off address such
        // as "https:/v1?next=https://example.org" has "://" only inside the
        // query, and must not be parsed as an address with a host.
        int schemeEnd = value.indexOf("://");
        if (schemeEnd > 0 && isSchemeToken(value.substring(0, schemeEnd))) {
            hasScheme = true;
            authority = value.substring(schemeEnd + 3);
            // The authority ends at the first path, query or fragment. Android
            // reads a backslash as the start of the path in the request URL,
            // so it ends the authority here too; otherwise the key check and
            // the connection could pick different hosts.
            int end = authority.length();
            for (char stop : new char[]{'/', '\\', '?', '#'}) {
                int at = authority.indexOf(stop);
                if (at >= 0 && at < end) end = at;
            }
            authority = authority.substring(0, end);
        } else {
            // Half-typed input without a scheme: host or host:port. Anything
            // that looks like a cut-off URL ("https:", "https:443") is
            // rejected instead of being treated as a host name. A query or
            // fragment also ends the authority, so "https:?contact=a@b" does
            // not take the part after "@" for a host.
            authority = value;
            int end = authority.length();
            for (char stop : new char[]{'/', '\\', '?', '#'}) {
                int at = authority.indexOf(stop);
                if (at >= 0 && at < end) end = at;
            }
            authority = authority.substring(0, end);
        }
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.isEmpty()) return "";

        String name;
        String port = "";
        if (authority.startsWith("[")) {
            // A bracketed IPv6 host keeps its colons; only the part after the
            // closing bracket can be a port.
            int close = authority.indexOf(']');
            if (close < 0) return "";
            name = authority.substring(0, close + 1);
            String rest = authority.substring(close + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":") || rest.length() == 1) return "";
                port = rest.substring(1);
            }
        } else {
            int colon = authority.lastIndexOf(':');
            if (colon >= 0) {
                name = authority.substring(0, colon);
                port = authority.substring(colon + 1);
                // A trailing colon means a port was started and not finished.
                if (port.isEmpty()) return "";
                // "https:443" has no authority part; "https" is the scheme,
                // not a host. A plain "localhost:8080" is unaffected.
                if (!hasScheme && isSchemeName(name)) return "";
            } else {
                name = authority;
            }
        }
        if (name.isEmpty()) return "";
        if (!port.isEmpty()) {
            if (!port.matches("\\d+")) return "";
            // URI accepts a port with leading zeros and reads it as the same
            // number. Keep that behaviour, but reject a value no server can
            // listen on.
            try {
                if (Integer.parseInt(port) > 65535) return "";
            } catch (NumberFormatException e) {
                return "";
            }
        }
        try {
            // The same parser the request uses decides whether the authority
            // names a host at all: it rejects "https:/", "https:///v1",
            // "[a]" and a name with an empty label such as "example..org".
            return normalizeHost(new java.net.URI(
                    "http://" + name + (port.isEmpty() ? "" : ":" + port) + "/").getHost());
        } catch (java.net.URISyntaxException e) {
            return "";
        }
    }

    private static final java.util.Set<String> SCHEMES = new java.util.HashSet<>(
            java.util.Arrays.asList("http", "https", "ws", "wss", "ftp", "ftps"));

    private static boolean isSchemeName(String name) {
        return SCHEMES.contains(name.trim().toLowerCase(java.util.Locale.ROOT));
    }

    /** True for the token before "://": a letter, then letters, digits, +, - or dot. */
    private static boolean isSchemeToken(String token) {
        if (token.isEmpty()) return false;
        char first = token.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z'))) {
            return false;
        }
        for (int i = 1; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    /** Rejects anything that cannot be a host name or a bracketed IPv6 host. */
    private static String normalizeHost(String host) {
        if (host == null) return "";
        String value = host.trim().toLowerCase(java.util.Locale.ROOT);
        if (value.isEmpty()) return "";
        if (value.startsWith("[") && value.endsWith("]")) {
            // URI has already validated the literal; require an address, not
            // a bare name in brackets.
            return value.indexOf(':') >= 0 ? value : "";
        }
        if (value.length() > 253) return "";
        // Letters, digits, dots and hyphens, in nonempty labels that start and
        // end with a letter or digit. URI has already refused empty labels,
        // but the per-label limit and the edges are still checked here.
        for (String label : value.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63) return "";
            if (!label.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?")) return "";
        }
        return value;
    }

    static final int KEY_SAVED = 0;
    static final int KEY_INVALID = 1;
    static final int KEY_STORE_FAILED = 2;
    /** A non-empty key without a host cannot be bound to a server. */
    static final int KEY_NO_HOST = 3;
    /** A removal may not have reached the disk, so no key is trusted. */
    static final int KEY_UNSETTLED = 4;

    /**
     * Stores the key for the host of {@code endpoint}, which may be the address
     * still being edited rather than the one already saved.
     *
     * <p>The raw value is validated before trimming: a key with a control
     * character anywhere (also at the edges, which {@link String#trim()} would
     * silently remove) is rejected instead of being quietly altered.
     * An empty or blank value clears the stored key.
     */
    static int setApiKeyForEndpoint(Context context, String endpoint, String apiKey) {
        String raw = apiKey == null ? "" : apiKey;
        if (!PostProcessingLogic.isValidHeaderValue(raw)) {
            return KEY_INVALID;
        }
        String key = raw.trim();
        String host = hostOf(endpoint);
        if (!key.isEmpty() && host.isEmpty()) return KEY_NO_HOST;
        if (!SecretStore.putBound(context, host, key)) return KEY_STORE_FAILED;
        // A confirmed write replaces the value and drops the removal mark in
        // the same commit.
        keyRemovalUnsettled = false;
        // Kept as a marker for a key stored before the host lived inside the
        // secret; new readers take the host from the encrypted value itself.
        // An empty key leaves no host behind.
        if (key.isEmpty()) {
            prefs(context).edit().remove(KEY_KEY_HOST).apply();
        } else {
            prefs(context).edit().putString(KEY_KEY_HOST, host).apply();
        }
        return KEY_SAVED;
    }

    /** The instruction of the selected variant, sent with the request. */
    static String getPrompt(Context context) {
        return VariantStore.getSelectedPrompt(context);
    }

    /**
     * Post-processing needs an endpoint and a model. A key is optional because
     * local servers often do not use one.
     */
    static boolean isConfigured(Context context) {
        // An address without a host ("https:/") names no server, so processing
        // is not configured yet even though the fields are not empty.
        return !hostOf(getEndpoint(context)).isEmpty() && !getModel(context).isEmpty();
    }

    static int getTimeoutMs(Context context) {
        return DEFAULT_TIMEOUT_MS;
    }

    private static final String KEY_LEGACY_NOTE_AI_CONFIRMED_TARGET = "note_ai_confirmed_target";
    private static final String KEY_NOTE_AI_CONFIRMED_TARGET = "note_ai_confirmed_target_v2";
    private static final String KEY_RECORDING_AI_CONFIRMED_TARGET = "recording_ai_confirmed_target";

    static String noteAiTargetKey(Context context) {
        String host = hostOf(getEndpoint(context));
        String model = getModel(context).trim();
        if (host.isEmpty() || model.isEmpty()) return "";
        return host + "|" + model;
    }

    static String noteAiDestinationSummary(Context context) {
        String host = hostOf(getEndpoint(context));
        String model = getModel(context).trim();
        if (host.isEmpty()) return model;
        if (model.isEmpty()) return host;
        return host + " · " + model;
    }

    /**
     * True only when the user already explicitly confirmed sending notes/recordings
     * to the exact current server host and model. Changing server, model, or
     * resetting consents clears this.
     */
    static boolean isNoteAiDestinationConfirmed(Context context) {
        if (revocationUnsettled) return false;
        String current = noteAiTargetKey(context);
        if (current.isEmpty()) return false;
        String confirmed = prefs(context).getString(KEY_NOTE_AI_CONFIRMED_TARGET, "");
        return current.equals(confirmed);
    }

    static boolean isNoteAiDestinationConfirmedFor(Context context, String expectedRecipient) {
        if (revocationUnsettled) return false;
        if (expectedRecipient == null || expectedRecipient.isEmpty()) return false;
        return expectedRecipient.equals(noteAiTargetKey(context))
                && expectedRecipient.equals(prefs(context).getString(KEY_NOTE_AI_CONFIRMED_TARGET, ""));
    }

    static void confirmNoteAiDestination(Context context) {
        if (revocationUnsettled) return;
        String current = noteAiTargetKey(context);
        if (!current.isEmpty()) {
            prefs(context).edit().putString(KEY_NOTE_AI_CONFIRMED_TARGET, current).commit();
        }
    }

    static void confirmNoteAiDestinationFor(Context context, String expectedRecipient) {
        if (revocationUnsettled || expectedRecipient == null || expectedRecipient.isEmpty()) return;
        if (expectedRecipient.equals(noteAiTargetKey(context))) {
            prefs(context).edit().putString(KEY_NOTE_AI_CONFIRMED_TARGET, expectedRecipient).commit();
        }
    }

    static boolean isRecordingAiDestinationConfirmed(Context context) {
        if (revocationUnsettled) return false;
        String current = noteAiTargetKey(context);
        if (current.isEmpty()) return false;
        String confirmed = prefs(context).getString(KEY_RECORDING_AI_CONFIRMED_TARGET, "");
        return current.equals(confirmed);
    }

    static boolean isRecordingAiDestinationConfirmedFor(Context context, String expectedRecipient) {
        if (revocationUnsettled) return false;
        if (expectedRecipient == null || expectedRecipient.isEmpty()) return false;
        return expectedRecipient.equals(noteAiTargetKey(context))
                && expectedRecipient.equals(prefs(context).getString(KEY_RECORDING_AI_CONFIRMED_TARGET, ""));
    }

    static void confirmRecordingAiDestinationFor(Context context, String expectedRecipient) {
        if (revocationUnsettled || expectedRecipient == null || expectedRecipient.isEmpty()) return;
        if (expectedRecipient.equals(noteAiTargetKey(context))) {
            prefs(context).edit().putString(KEY_RECORDING_AI_CONFIRMED_TARGET, expectedRecipient).commit();
        }
    }

    static void clearNoteAiConfirmation(Context context) {
        prefs(context).edit()
                .remove(KEY_NOTE_AI_CONFIRMED_TARGET)
                .remove(KEY_LEGACY_NOTE_AI_CONFIRMED_TARGET)
                .commit();
    }
}
