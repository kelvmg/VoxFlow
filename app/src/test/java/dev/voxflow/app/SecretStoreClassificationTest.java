package dev.voxflow.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.KeyStoreException;
import java.security.UnrecoverableKeyException;

import javax.crypto.AEADBadTagException;
import javax.crypto.BadPaddingException;

public class SecretStoreClassificationTest {

    @Test
    public void marksCryptographicAndFormatErrorsAsPermanent() {
        assertTrue(SecretStore.isPermanentKeyFailure(new AEADBadTagException("tag")));
        assertTrue(SecretStore.isPermanentKeyFailure(new BadPaddingException("padding")));
        assertTrue(SecretStore.isPermanentKeyFailure(new InvalidAlgorithmParameterException("iv")));
        assertTrue(SecretStore.isPermanentKeyFailure(new IllegalArgumentException("base64")));
        assertTrue(SecretStore.isPermanentKeyFailure(
                new RuntimeException("wrapped", new AEADBadTagException("tag"))));
    }

    @Test
    public void keepsCiphertextOnTransientOrAmbiguousKeystoreFailures() {
        assertFalse(SecretStore.isPermanentKeyFailure(new UnrecoverableKeyException("service busy")));
        assertFalse(SecretStore.isPermanentKeyFailure(new InvalidKeyException("temporary")));
        assertFalse(SecretStore.isPermanentKeyFailure(new KeyStoreException("binder busy")));
        assertFalse(SecretStore.isPermanentKeyFailure(new IllegalStateException("keystore locked")));
        assertFalse(SecretStore.isPermanentKeyFailure(new RuntimeException("temporary ipc error")));
        assertFalse(SecretStore.isPermanentKeyFailure(
                new UnrecoverableKeyException("wrapped transient")));
    }
}
