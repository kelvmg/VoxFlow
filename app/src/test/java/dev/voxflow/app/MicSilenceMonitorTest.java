package dev.voxflow.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.media.MediaRecorder;

import org.junit.Test;

public class MicSilenceMonitorTest {

    @Test
    public void silencedMatchingStreamWithoutActiveStreamIsBlocked() {
        assertTrue(MicSilenceMonitor.decideSilenced(true, false));
        assertFalse(MicSilenceMonitor.decideSilenced(true, true));
        assertFalse(MicSilenceMonitor.decideSilenced(false, true));
        assertFalse(MicSilenceMonitor.decideSilenced(false, false));
    }

    @Test
    public void onlyVoiceRecognitionSourceMatchesVoxFlowInput() {
        assertTrue(MicSilenceMonitor.isVoxFlowInput(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, null));
        assertFalse(MicSilenceMonitor.isVoxFlowInput(
                MediaRecorder.AudioSource.MIC, null));
        assertFalse(MicSilenceMonitor.isVoxFlowInput(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, null));
    }

    @Test
    public void silencedCaptureWithZeroAudioReportsBlockedEvenAfterStop() {
        MicSilenceMonitor monitor = new MicSilenceMonitor();
        monitor.applySilencedState(true);
        monitor.onAudioLevel(0.0f);
        assertTrue(monitor.isCurrentlySilenced());
        assertTrue(monitor.wasBlockedByOtherApp());

        monitor.stop();
        assertFalse(monitor.isCurrentlySilenced());
        assertTrue(monitor.wasBlockedByOtherApp());

        monitor.resetCapture();
        assertFalse(monitor.wasBlockedByOtherApp());
    }

    @Test
    public void realAudioClearsSilencedAndPreventsFalseMicBusyNotice() {
        MicSilenceMonitor monitor = new MicSilenceMonitor();
        monitor.applySilencedState(true);
        assertTrue(monitor.isCurrentlySilenced());

        monitor.onAudioLevel(0.15f);
        assertFalse(monitor.isCurrentlySilenced());
        assertFalse(monitor.wasBlockedByOtherApp());
    }
}
