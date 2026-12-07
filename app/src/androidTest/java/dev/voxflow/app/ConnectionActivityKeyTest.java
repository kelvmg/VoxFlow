package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.widget.EditText;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.google.android.material.textfield.TextInputLayout;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.security.KeyStore;

/** Regression tests for ConnectionActivity key debouncing and Keystore recovery on ART. */
@RunWith(AndroidJUnit4.class)
public class ConnectionActivityKeyTest {

    private final Context context = ApplicationProvider.getApplicationContext();
    private String prevEndpoint;
    private boolean prevEnabled;

    @Before
    public void saveState() {
        prevEndpoint = PostProcessingSettings.getEndpoint(context);
        prevEnabled = PostProcessingSettings.isEnabled(context);
        SecretStore.clear(context);
    }

    @After
    public void restoreState() {
        SecretStore.clear(context);
        PostProcessingSettings.setEndpoint(context, prevEndpoint);
        PostProcessingSettings.setEnabled(context, prevEnabled);
    }

    @Test
    public void failedKeyEditIsKeptWhenEditingPathOnSameHost() {
        String endpoint = "https://api.example.test/v1";
        assertTrue(PostProcessingSettings.setEndpoint(context, endpoint));
        assertEquals(PostProcessingSettings.KEY_SAVED,
                PostProcessingSettings.setApiKeyForEndpoint(context, endpoint, "sk-synthetic-valid"));

        try (ActivityScenario<ConnectionActivity> scenario =
                     ActivityScenario.launch(ConnectionActivity.class)) {
            scenario.onActivity(activity -> {
                EditText keyInput = activity.findViewById(R.id.input_key);
                EditText endpointInput = activity.findViewById(R.id.input_endpoint);
                TextInputLayout keyLayout = activity.findViewById(R.id.layout_key);

                assertEquals("sk-synthetic-valid", keyInput.getText().toString());
                keyInput.setText("bad\nkey");
                endpointInput.setText("https://api.example.test/v2");

                assertEquals("bad\nkey", keyInput.getText().toString());
                assertNotNull(keyLayout.getError());
            });
        }
    }

    @Test
    public void keyDeletionIsNotRevertedWhenEditingPathOnSameHost() {
        String endpoint = "https://api.example.test/v1";
        assertTrue(PostProcessingSettings.setEndpoint(context, endpoint));
        assertEquals(PostProcessingSettings.KEY_SAVED,
                PostProcessingSettings.setApiKeyForEndpoint(context, endpoint, "sk-synthetic-valid"));

        try (ActivityScenario<ConnectionActivity> scenario =
                     ActivityScenario.launch(ConnectionActivity.class)) {
            scenario.onActivity(activity -> {
                EditText keyInput = activity.findViewById(R.id.input_key);
                EditText endpointInput = activity.findViewById(R.id.input_endpoint);

                keyInput.setText("");
                endpointInput.setText("https://api.example.test/v2");

                assertEquals("", keyInput.getText().toString());
                assertEquals("", PostProcessingSettings.getApiKeyFor(context, "https://api.example.test/v2"));
            });
        }
    }

    @Test
    public void missingAliasDoesNotWipeCiphertextAndRecoversWhileScreenStaysOpen() throws Exception {
        String endpoint = "https://api.example.test/v1";
        assertTrue(PostProcessingSettings.setEndpoint(context, endpoint));
        assertEquals(PostProcessingSettings.KEY_SAVED,
                PostProcessingSettings.setApiKeyForEndpoint(context, endpoint, "sk-synthetic-initial"));

        // Simulate missing Keystore alias while ciphertext stays in preferences.
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        ks.deleteEntry("voxflow_post_processing_key_v1");

        SecretStore.ReadResult duringOutage = SecretStore.readBound(context);
        assertTrue(duringOutage.isTemporaryError());
        // Overwriting while ciphertext exists and alias is unavailable must fail without creating a new alias,
        // even if a prior write left key_removal_unsettled marked on disk.
        assertFalse(SecretStore.putBound(context, "api.example.test", "sk-synthetic-new"));
        context.getSharedPreferences("post_processing_secrets", Context.MODE_PRIVATE)
                .edit().putBoolean("key_removal_unsettled", true).commit();
        assertFalse(SecretStore.putBound(context, "api.example.test", "sk-synthetic-new"));
        assertFalse(ks.containsAlias("voxflow_post_processing_key_v1"));
        context.getSharedPreferences("post_processing_secrets", Context.MODE_PRIVATE)
                .edit().remove("key_removal_unsettled").commit();
        assertFalse(PostProcessingSettings.setEndpoint(context, "https://other.example.test/v1"));

        try (ActivityScenario<ConnectionActivity> scenario =
                     ActivityScenario.launch(ConnectionActivity.class)) {
            scenario.onActivity(activity -> {
                EditText keyInput = activity.findViewById(R.id.input_key);
                TextInputLayout keyLayout = activity.findViewById(R.id.layout_key);
                assertEquals("", keyInput.getText().toString());
                assertNotNull(keyLayout.getError());

                // Simulate Keystore recovery with an inherited 0.5.0 unbound key
                // (no key_host stored in preferences) while the screen stays open.
                assertEquals(PostProcessingSettings.KEY_SAVED,
                        PostProcessingSettings.setApiKeyForEndpoint(context, endpoint, ""));
                assertTrue(SecretStore.putBound(context, "", "sk-synthetic-recovered"));
            });
            // Moving to PAUSED calls onPause -> saveFields(), which must recover and bind the legacy key.
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED);
            assertEquals("sk-synthetic-recovered",
                    PostProcessingSettings.getApiKeyFor(context, endpoint));
        }
    }
}
