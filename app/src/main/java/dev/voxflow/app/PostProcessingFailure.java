package dev.voxflow.app;

import android.content.Context;

/**
 * Names a failed clean-up request in the same words everywhere.
 *
 * <p>The keyboard shows the phrase in its status row, the voice panel shows it
 * as a toast because it closes right after delivering the raw transcript. The
 * wording must not drift apart: both paths send the same request and must
 * explain its failure the same way.
 *
 * <p>The server answer is never shown or logged: it may repeat the request.
 */
final class PostProcessingFailure {

    private PostProcessingFailure() {
    }

    static String describe(Context context, String error, int timeoutMs) {
        switch (PostProcessingLogic.failureCode(error)) {
            case "timeout":
                return context.getString(R.string.ime_failed_timeout,
                        Math.max(1, timeoutMs / 1000));
            case "network":
                return context.getString(R.string.ime_failed_network);
            case "auth":
                return context.getString(R.string.ime_failed_auth);
            case "settings":
                return context.getString(R.string.ime_failed_settings);
            case "too-large":
                return context.getString(R.string.ime_failed_too_large);
            case "truncated":
                return context.getString(R.string.ime_failed_truncated);
            case "http":
                return context.getString(R.string.ime_failed_http,
                        PostProcessingLogic.httpStatus(error));
            default:
                return context.getString(R.string.ime_failed);
        }
    }
}
