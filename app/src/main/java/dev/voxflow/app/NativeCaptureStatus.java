package dev.voxflow.app;

/**
 * Typed capture-scoped status codes emitted by {@code src/voice_session.rs}
 * via {@code onCaptureStatus(int captureId, int statusCode, String detail)}.
 *
 * <p>Values must match {@code CAPTURE_STATUS_*} constants in
 * {@code src/voice_session.rs}.
 */
final class NativeCaptureStatus {
    static final int LISTENING = 1;
    static final int TRANSCRIBING = 2;
    static final int READY = 3;
    static final int CANCELED = 4;
    static final int ERROR_NO_AUDIO = 5;
    static final int ERROR_MODEL_LOAD = 6;
    static final int ERROR_TRANSCRIBE = 7;
    static final int BUFFER_LIMIT_REACHED = 8;

    private NativeCaptureStatus() {}

    static boolean isError(int statusCode) {
        return statusCode == ERROR_NO_AUDIO
                || statusCode == ERROR_MODEL_LOAD
                || statusCode == ERROR_TRANSCRIBE;
    }

    static String toLegacyLabel(int statusCode) {
        switch (statusCode) {
            case LISTENING:
                return "Listening...";
            case TRANSCRIBING:
                return "Transcribing...";
            case READY:
                return "Ready";
            case CANCELED:
                return "Canceled";
            case ERROR_NO_AUDIO:
                return "Error: no audio recorded";
            case ERROR_MODEL_LOAD:
                return "Error: model load failed";
            case ERROR_TRANSCRIBE:
                return "Error: transcription failed";
            case BUFFER_LIMIT_REACHED:
                return "Buffer limit reached";
            default:
                return "";
        }
    }
}
