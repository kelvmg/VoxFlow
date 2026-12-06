package dev.voxflow.app;

import android.Manifest;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.speech.RecognizerIntent;
import android.view.View;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Lifecycle regression for the external voice window with the emulator's ordinary model. */
public class RecognizeRestartTest {
    @Test public void discardedNativeEventsCannotStopOrFinishTheNextCapture() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        assumeTrue("Requires the emulator's virtual microphone", Build.HARDWARE.contains("ranchu")
                || Build.HARDWARE.contains("goldfish"));
        assumeTrue(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED);
        assumeTrue(ModelStore.ordinaryModelName(context) != null);

        boolean processing = PostProcessingSettings.isEnabled(context);
        boolean translation = TranslationSettings.featureEnabled(context);
        String selected = TranslationSettings.selected(context);
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .setClass(context, RecognizeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        RecognizeActivity activity = (RecognizeActivity) instrumentation.startActivitySync(intent);
        try {
            instrumentation.runOnMainSync(() -> {
                RecognizeActivity.Capture first = activity.capture;
                assertNotNull(first);
                View cross = activity.findViewById(R.id.btn_close);
                View mic = activity.findViewById(R.id.record_container);
                cross.performClick();
                assertNull(activity.capture);
                assertFalse(activity.isFinishing());
                assertEquals(activity.getString(R.string.ime_tap_to_record), mic.getContentDescription());

                PostProcessingSettings.setEnabled(context, true);
                TranslationSettings.setEnabled(context, true);
                String nextLanguage = TranslationSettings.CHINESE.equals(first.config.targetLanguage)
                        ? TranslationSettings.ENGLISH : TranslationSettings.CHINESE;
                View trigger = activity.findViewById(R.id.translation_trigger);
                trigger.performClick();
                View choices = activity.findViewById(R.id.translation_choices);
                assertEquals(View.VISIBLE, choices.getVisibility());
                choices.findViewWithTag(nextLanguage).performClick();
                mic.performClick();
                assertNotNull(activity.capture);
                assertEquals(nextLanguage, activity.capture.config.targetLanguage);
                assertFalse(trigger.isEnabled());
                assertNotSame(first, activity.capture);
                first.onAutoStop();
                first.onTextTranscribed("Discarded synthetic phrase", 0);
                first.onTranscriptionFinished(0);
                first.onStatusUpdate("Error: discarded synthetic attempt");
            });
            instrumentation.runOnMainSync(() -> {
                assertNotNull(activity.capture);
                assertFalse(activity.isFinishing());
                assertEquals(activity.getString(R.string.ime_tap_to_stop),
                        activity.findViewById(R.id.record_container).getContentDescription());
                View cross = activity.findViewById(R.id.btn_close);
                cross.performClick();
                assertFalse(activity.isFinishing());
                cross.performClick();
                assertTrue(activity.isFinishing());
            });
        } finally {
            instrumentation.runOnMainSync(() -> {
                activity.finish();
                PostProcessingSettings.setEnabled(context, true);
                TranslationSettings.setEnabled(context, translation);
                if (translation) TranslationSettings.select(context, selected);
                PostProcessingSettings.setEnabled(context, processing);
            });
        }
    }
}
