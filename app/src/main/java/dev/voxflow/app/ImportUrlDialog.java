package dev.voxflow.app;

import android.content.Context;
import android.net.Uri;
import android.text.InputType;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.InputStream;

/**
 * Shared SAF URI reader and HTTPS URL prompt dialog for glossary and profile imports.
 */
final class ImportUrlDialog {

    interface UrlListener {
        void onValidUrl(String httpsUrl);
    }

    private ImportUrlDialog() {
    }

    static HttpsTextFetcher.Result readUri(Context context, Uri uri) {
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            return HttpsTextFetcher.readUtf8Stream(in);
        } catch (Exception e) {
            return HttpsTextFetcher.Result.error("io");
        }
    }

    static void show(Context context, int titleRes, int hintRes, UrlListener listener) {
        TextInputLayout til = new TextInputLayout(context);
        float d = context.getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);
        til.setPadding(pad, Math.round(12 * d), pad, 0);
        til.setHint(context.getString(hintRes));
        TextInputEditText input = new TextInputEditText(til.getContext());
        input.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(true);
        til.addView(input);

        AlertDialog dlg = new MaterialAlertDialogBuilder(context)
                .setTitle(titleRes)
                .setView(til)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.glossary_url_load, null)
                .create();
        dlg.setOnShowListener(s -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String url = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!HttpsTextFetcher.isValidHttpsUrl(url)) {
                        til.setError(context.getString(R.string.glossary_url_invalid));
                        return;
                    }
                    til.setError(null);
                    dlg.dismiss();
                    listener.onValidUrl(url);
                }));
        dlg.show();
    }
}
