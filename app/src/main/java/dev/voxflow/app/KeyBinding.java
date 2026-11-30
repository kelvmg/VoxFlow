package dev.voxflow.app;

/**
 * Packs the API key together with the host it belongs to into one value.
 *
 * <p>The pair is encrypted and written as a single blob, so a reader can never
 * see a new key with the old host (or the reverse). The host is a lower-case
 * host name without a port; a valid key may not contain control characters,
 * so the first newline is an unambiguous separator.
 *
 * <p>A value without a newline is a key stored before the binding existed:
 * {@link #split(String)} reports an empty host for it.
 */
final class KeyBinding {

    private KeyBinding() {
    }

    static String pack(String host, String key) {
        return (host == null ? "" : host) + "\n" + key;
    }

    /**
     * Returns {@code {host, key}}; for a value without a separator the host is
     * empty and the whole value is the key.
     */
    static String[] split(String packed) {
        if (packed == null) return new String[]{"", ""};
        int separator = packed.indexOf('\n');
        if (separator < 0) return new String[]{"", packed};
        return new String[]{
                packed.substring(0, separator),
                packed.substring(separator + 1)
        };
    }
}
