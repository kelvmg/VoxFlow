package dev.voxflow.app;

import android.os.Bundle;

import java.util.ArrayList;
import java.util.List;

/**
 * One spoken turn in an ephemeral in-memory dialogue session.
 *
 * <p>Kept strictly in memory (plus {@link Bundle} across configuration changes
 * like rotation) and never written to disk, so personal conversations stay
 * private.
 */
final class DialogueTurn {
    final int id;
    final boolean fromSideA;
    final String sourceLang;
    final String targetLang;
    String originalText;
    String translatedText;
    String translationError;
    boolean translating;
    /** Recorded while dialogue offline-only mode was active; never sent as server context. */
    boolean localOnly;

    DialogueTurn(int id, boolean fromSideA, String sourceLang, String targetLang, String originalText) {
        this.id = id;
        this.fromSideA = fromSideA;
        this.sourceLang = sourceLang;
        this.targetLang = targetLang;
        this.originalText = originalText == null ? "" : originalText;
        this.translatedText = "";
        this.translationError = null;
        this.translating = false;
    }

    boolean hasTranslation() {
        return translatedText != null && !translatedText.trim().isEmpty();
    }

    Bundle toBundle() {
        Bundle b = new Bundle();
        b.putInt("id", id);
        b.putBoolean("fromSideA", fromSideA);
        b.putString("sourceLang", sourceLang);
        b.putString("targetLang", targetLang);
        b.putString("originalText", originalText);
        b.putString("translatedText", translatedText);
        b.putString("translationError", translationError);
        b.putBoolean("translating", translating);
        b.putBoolean("localOnly", localOnly);
        return b;
    }

    static DialogueTurn fromBundle(Bundle b) {
        DialogueTurn turn = new DialogueTurn(
                b.getInt("id", 0),
                b.getBoolean("fromSideA", true),
                b.getString("sourceLang", DialogueSettings.DEFAULT_LANG_A),
                b.getString("targetLang", DialogueSettings.DEFAULT_LANG_B),
                b.getString("originalText", ""));
        turn.translatedText = b.getString("translatedText", "");
        turn.translationError = b.getString("translationError", null);
        // Any in-flight request is restarted or left retryable after recreation.
        turn.translating = false;
        turn.localOnly = b.getBoolean("localOnly", false);
        return turn;
    }

    static ArrayList<Bundle> packList(List<DialogueTurn> turns) {
        ArrayList<Bundle> out = new ArrayList<>(turns.size());
        for (DialogueTurn turn : turns) {
            out.add(turn.toBundle());
        }
        return out;
    }

    static List<DialogueTurn> unpackList(ArrayList<Bundle> bundles) {
        List<DialogueTurn> out = new ArrayList<>();
        if (bundles == null) return out;
        for (Bundle b : bundles) {
            if (b != null) out.add(fromBundle(b));
        }
        return out;
    }
}
