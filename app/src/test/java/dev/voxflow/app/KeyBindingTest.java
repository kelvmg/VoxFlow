package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

/**
 * The host and the key are encrypted as one value, so a reader can never see a
 * new key with the previous host. These checks cover the packing itself and the
 * rule that makes the first newline a safe separator.
 */
public class KeyBindingTest {

    @Test
    public void roundTripsTheHostAndKey() {
        String[] parts = KeyBinding.split(KeyBinding.pack("api.openai.com", "sample-value"));
        assertEquals("api.openai.com", parts[0]);
        assertEquals("sample-value", parts[1]);
    }

    @Test
    public void keepsAnEmptyHostForAClearedBinding() {
        String[] parts = KeyBinding.split(KeyBinding.pack("", "sample-value"));
        assertEquals("", parts[0]);
        assertEquals("sample-value", parts[1]);
    }

    @Test
    public void readsAValueStoredBeforeTheBindingAsLegacyKey() {
        String[] parts = KeyBinding.split("legacy-value");
        assertEquals("", parts[0]);
        assertEquals("legacy-value", parts[1]);
    }

    @Test
    public void handlesAnEmptyValue() {
        String[] parts = KeyBinding.split(KeyBinding.pack("api.openai.com", ""));
        assertEquals("api.openai.com", parts[0]);
        assertEquals("", parts[1]);
        assertEquals("", KeyBinding.split(null)[1]);
    }

    @Test
    public void aValidKeyCannotContainTheSeparator() {
        // The separator is a newline; header values reject every control
        // character, so a key can never be mistaken for a host.
        assertFalse(PostProcessingLogic.isValidHeaderValue("one\nvalue-two"));
        assertEquals(true, PostProcessingLogic.isValidHeaderValue("one value-two"));
    }
}
