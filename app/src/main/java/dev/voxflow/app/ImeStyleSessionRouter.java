package dev.voxflow.app;

import android.view.inputmethod.EditorInfo;

/**
 * Resolves effective per-editor processing mode and style index for the IME,
 * enforcing precedence:
 * <ol>
 *   <li>Password editors always force local-only mode.</li>
 *   <li>Manual per-field M2 override (scoped to the current editor target/session).</li>
 *   <li>Saved per-app rule ({@link AppStyleRules.Rule}).</li>
 *   <li>Global user settings.</li>
 * </ol>
 */
final class ImeStyleSessionRouter {
    private String currentEditorPackage = "";
    private AppStyleRules.Rule activeAppRule = null;
    private boolean manualOverrideActive = false;
    private boolean overrideLocal = false;
    private int overrideStyleIndex = -1;
    private EditorTarget overrideTarget = null;

    String currentEditorPackage() {
        return currentEditorPackage;
    }

    AppStyleRules.Rule activeAppRule() {
        return activeAppRule;
    }

    boolean hasActiveAppRule() {
        return activeAppRule != null;
    }

    boolean hasManualOverride() {
        return manualOverrideActive;
    }

    void setActiveAppRule(AppStyleRules.Rule rule) {
        this.activeAppRule = rule;
    }

    void setManualOverride(boolean local, int styleIndex, EditorTarget target) {
        manualOverrideActive = true;
        overrideLocal = local;
        overrideStyleIndex = local ? -1 : styleIndex;
        overrideTarget = target;
    }

    void clearManualOverride() {
        manualOverrideActive = false;
        overrideLocal = false;
        overrideStyleIndex = -1;
        overrideTarget = null;
    }

    /**
     * Updates active package/rule on {@code onStartInput} and clears any
     * temporary per-field override when switching packages or moving to a
     * different editor (even within the rotation grace window).
     *
     * @return {@code true} if the editor package changed.
     */
    boolean onEditorStarted(String pkg, EditorInfo attribute, boolean isEditor,
                            boolean inRotation, boolean restarting,
                            AppStyleRules.Rule ruleForPackage) {
        return onEditorTargetStarted(
                pkg, EditorTarget.from(attribute), isEditor, inRotation, restarting, ruleForPackage);
    }

    boolean onEditorTargetStarted(String pkg, EditorTarget nextTarget, boolean isEditor,
                                  boolean inRotation, boolean restarting,
                                  AppStyleRules.Rule ruleForPackage) {
        String safePkg = pkg == null ? "" : pkg;
        boolean pkgChanged = !safePkg.equals(currentEditorPackage);
        if (pkgChanged) {
            currentEditorPackage = safePkg;
            clearManualOverride();
        }
        activeAppRule = ruleForPackage;
        boolean overrideTargetChanged = overrideTarget != null
                && !overrideTarget.matchesTarget(nextTarget);
        if (manualOverrideActive && !pkgChanged && isEditor
                && (overrideTargetChanged || (!inRotation && !restarting))) {
            clearManualOverride();
        }
        return pkgChanged;
    }

    AppStyleRules.Rule effectiveRule(boolean passwordEditor) {
        if (passwordEditor) {
            return new AppStyleRules.Rule(currentEditorPackage, currentEditorPackage,
                    AppStyleRules.MODE_LOCAL, 0);
        }
        if (manualOverrideActive) {
            if (overrideLocal) {
                return new AppStyleRules.Rule(currentEditorPackage, currentEditorPackage,
                        AppStyleRules.MODE_LOCAL, 0);
            }
            if (overrideStyleIndex >= 0) {
                return new AppStyleRules.Rule(currentEditorPackage, currentEditorPackage,
                        AppStyleRules.MODE_STYLE, overrideStyleIndex);
            }
            return null;
        }
        return activeAppRule;
    }

    boolean effectiveProcessingEnabled(boolean passwordEditor, boolean globalEnabled) {
        if (passwordEditor || !globalEnabled) return false;
        AppStyleRules.Rule rule = effectiveRule(false);
        return rule == null || !rule.isLocal();
    }

    int effectiveStyleIndex(boolean passwordEditor, int globalSelectedStyle) {
        AppStyleRules.Rule rule = effectiveRule(passwordEditor);
        if (rule != null && !rule.isLocal()) {
            return rule.variantIndex;
        }
        return globalSelectedStyle;
    }

    /**
     * Resolves which style index to pin in a temporary override when enabling
     * server processing on an app that has an active rule: preserves the app
     * rule's own style unless an explicit style was requested.
     */
    int resolveOverrideStyleForServer(int requestedStyleIndex, int fallbackGlobalStyle) {
        if (requestedStyleIndex >= 0) {
            return requestedStyleIndex;
        }
        if (activeAppRule != null && !activeAppRule.isLocal()) {
            return activeAppRule.variantIndex;
        }
        return fallbackGlobalStyle;
    }
}
