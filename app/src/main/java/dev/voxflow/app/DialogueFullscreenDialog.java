package dev.voxflow.app;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;

/**
 * High-contrast fullscreen card for showing a translated phrase to another
 * person at arm's length (taxi, counter, restaurant), with 1-tap Android TTS
 * voice output, 180-degree rotation, and copy.
 */
public class DialogueFullscreenDialog extends DialogFragment {
    static final String TAG = "dialogue_fullscreen";
    private static final String ARG_ORIGINAL = "original";
    private static final String ARG_TRANSLATED = "translated";
    private static final String ARG_SPEAK_LANG = "speak_lang";
    private static final String ARG_TURN_ID = "turn_id";
    private static final String STATE_FLIPPED = "flipped";

    interface SpeakHost {
        void onToggleSpeakTurn(String text, String langTag, int turnId);
    }

    private boolean flipped = false;

    static DialogueFullscreenDialog create(String original, String translated,
                                           String speakLang, int turnId) {
        DialogueFullscreenDialog dialog = new DialogueFullscreenDialog();
        Bundle args = new Bundle();
        args.putString(ARG_ORIGINAL, original == null ? "" : original);
        args.putString(ARG_TRANSLATED, translated == null ? "" : translated);
        args.putString(ARG_SPEAK_LANG, speakLang == null ? "" : speakLang);
        args.putInt(ARG_TURN_ID, turnId);
        dialog.setArguments(args);
        return dialog;
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setStyle(STYLE_NORMAL, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen);
        if (savedInstanceState != null) {
            flipped = savedInstanceState.getBoolean(STATE_FLIPPED, false);
        }
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        Dialog dialog = new Dialog(requireContext(), R.style.AppTheme);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
        }
        return dialog;
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.dialog_dialogue_fullscreen, container, false);
        Bundle args = getArguments();
        String original = args != null ? args.getString(ARG_ORIGINAL, "") : "";
        String translated = args != null ? args.getString(ARG_TRANSLATED, "") : "";
        String speakLang = args != null ? args.getString(ARG_SPEAK_LANG, "") : "";
        int turnId = args != null ? args.getInt(ARG_TURN_ID, DialogueTts.TURN_NONE) : DialogueTts.TURN_NONE;
        String displayPrimary = translated.trim().isEmpty() ? original : translated;

        TextView originalView = view.findViewById(R.id.fullscreen_original);
        TextView translatedView = view.findViewById(R.id.fullscreen_translated);
        View textContainer = view.findViewById(R.id.fullscreen_text_container);

        originalView.setText(original);
        originalView.setVisibility(original.trim().isEmpty() ? View.GONE : View.VISIBLE);
        translatedView.setText(displayPrimary);
        textContainer.setRotation(flipped ? 180f : 0f);

        View speakBtn = view.findViewById(R.id.btn_fullscreen_speak);
        speakBtn.setVisibility(displayPrimary.trim().isEmpty() ? View.GONE : View.VISIBLE);
        speakBtn.setOnClickListener(v -> {
            if (getActivity() instanceof SpeakHost) {
                ((SpeakHost) getActivity()).onToggleSpeakTurn(displayPrimary, speakLang, turnId);
            }
        });

        view.findViewById(R.id.btn_fullscreen_close).setOnClickListener(v -> dismissAllowingStateLoss());
        view.findViewById(R.id.btn_fullscreen_flip).setOnClickListener(v -> {
            flipped = !flipped;
            textContainer.animate().rotation(flipped ? 180f : 0f).setDuration(220L).start();
        });
        view.findViewById(R.id.btn_fullscreen_copy).setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("VoxFlow translation", displayPrimary));
                Toast.makeText(requireContext(), R.string.dialogue_copied, Toast.LENGTH_SHORT).show();
            }
        });
        return view;
    }

    @Override
    public void onStart() {
        super.onStart();
        Dialog dialog = getDialog();
        if (dialog != null && dialog.getWindow() != null) {
            dialog.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_FLIPPED, flipped);
    }
}
