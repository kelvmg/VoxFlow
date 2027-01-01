package dev.voxflow.app;

import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;

import java.util.Objects;

/**
 * Best-effort identity of the text field a dictation started in.
 *
 * <p>Used to refuse inserting a late result into a different field. Editors do
 * not expose a stable instance id to keyboards, so this compares the package,
 * the view id the app assigned, the input type, the field name and the hint.
 * When any of them changed, the result is dropped instead of being pasted into
 * whatever happens to be focused now.
 */
final class EditorTarget {

    final String packageName;
    final int fieldId;
    final int inputType;
    final String fieldName;
    final String hint;

    private EditorTarget(String packageName, int fieldId, int inputType,
                         String fieldName, String hint) {
        this.packageName = packageName;
        this.fieldId = fieldId;
        this.inputType = inputType;
        this.fieldName = fieldName;
        this.hint = hint;
    }

    static EditorTarget of(String packageName, int fieldId, int inputType,
                           String fieldName, String hint) {
        return new EditorTarget(
                packageName == null ? "" : packageName,
                fieldId,
                inputType,
                fieldName == null ? "" : fieldName,
                hint == null ? "" : hint);
    }

    static EditorTarget from(EditorInfo info) {
        if (info == null) return null;
        CharSequence hintText = info.hintText;
        return new EditorTarget(
                info.packageName == null ? "" : info.packageName.toString(),
                info.fieldId,
                info.inputType,
                info.fieldName == null ? "" : info.fieldName,
                hintText == null ? "" : hintText.toString());
    }

    /**
     * True when the editor exposes an identifier that is stable per field.
     * Package and input type alone are shared by every field in an app, so two
     * different fields can look identical when an app assigns no view id and
     * no field name. Without such an identifier the caller must also require
     * an unchanged input session.
     */
    boolean hasStrongIdentity() {
        if (!fieldName.isEmpty()) return true;
        if (isWebInputType(inputType)) return false;
        return isStrongFieldId(fieldId);
    }

    /**
     * WebView and browser inputs often share the container's Android view id
     * across separate HTML inputs, so a view id alone is not a reliable field
     * identity without an explicit field name.
     */
    static boolean isWebInputType(int inputType) {
        if ((inputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) {
            return false;
        }
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        return variation == InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT
                || variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
                || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
    }

    static boolean isPasswordInputType(int inputType) {
        int cls = inputType & InputType.TYPE_MASK_CLASS;
        int var = inputType & InputType.TYPE_MASK_VARIATION;
        if (cls == InputType.TYPE_CLASS_TEXT) {
            return var == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || var == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || var == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
        }
        if (cls == InputType.TYPE_CLASS_NUMBER) {
            return var == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        }
        return false;
    }

    static boolean isPasswordEditor(EditorInfo info) {
        return info != null && isPasswordInputType(info.inputType);
    }

    static boolean isNoPersonalizedLearning(EditorInfo info) {
        return info != null
                && (info.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0;
    }

    static boolean isDictationLearningAllowed(EditorInfo info) {
        return !isPasswordEditor(info) && !isNoPersonalizedLearning(info);
    }

    /**
     * {@link View#NO_ID} and 0 both mean "no view id", so neither may count as
     * a stable field identity. Kept separate and static so it is testable
     * without an Android runtime.
     */
    static boolean isStrongFieldId(int fieldId) {
        return fieldId != 0 && fieldId != View.NO_ID;
    }

    boolean matches(EditorInfo info) {
        return matchesTarget(from(info));
    }

    boolean matchesTarget(EditorTarget other) {
        if (other == null) return false;
        if (!Objects.equals(packageName, other.packageName)
                || fieldId != other.fieldId
                || inputType != other.inputType
                || !Objects.equals(fieldName, other.fieldName)) {
            return false;
        }
        // Some apps clear the hint as soon as the field has text, which would
        // make the same field look different. Compare hints only when both are
        // present; an absent hint carries no evidence either way.
        if (!hint.isEmpty() && !other.hint.isEmpty()) {
            return Objects.equals(hint, other.hint);
        }
        return true;
    }
}
