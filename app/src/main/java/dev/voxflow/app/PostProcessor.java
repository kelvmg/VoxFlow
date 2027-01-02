package dev.voxflow.app;

import android.content.Context;

import androidx.annotation.Nullable;

import java.net.HttpURLConnection;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Frozen request configuration, cancellation handle, and static entry points
 * backed by the deep {@link AiExecutionGateway} module.
 *
 * <p>All scoped consent enforcement, 400/422 optional-field fallback retries,
 * translation chaining, watchdogs, and transport/settings seams live inside
 * {@link AiExecutionGateway}.
 */
final class PostProcessor {

    interface Callback {
        /** Runs on the main thread. A translation failure returns the styled text with TRANSLATION_FAILED. */
        void onResult(String text, String error);
    }

    interface ModelsCallback {
        /** {@code models} is null when {@code error} is set. Runs on the main thread. */
        void onResult(java.util.List<String> models, String error);
    }

    static final String TRANSLATION_FAILED = "translation failed";

    private PostProcessor() {
    }

    /**
     * Runs with a configuration captured earlier. A caller that shows the
     * result later uses this so a change made in the meantime cannot mix an
     * address saved now with a key saved before.
     */
    static Task run(String transcript, Config config, Callback callback) {
        return run(transcript, config, false, callback);
    }

    /**
     * @param reportSkipped when true, a request skipped because consent was
     *     withdrawn reports error {@code disabled} instead of returning the
     *     input unchanged. Screens that claim to show a processed result need
     *     this; dictation keeps the raw text so the user never loses it.
     */
    static Task run(String transcript, Config config, boolean reportSkipped,
                    Callback callback) {
        return run(transcript, config, reportSkipped, true, callback);
    }

    /** Sends the final streaming transcript once and reports withdrawn consent. */
    static Task runOnce(String transcript, Config config, Callback callback) {
        return run(transcript, config, true, false, callback);
    }

    /**
     * Runs only the translation step on already-styled text, without repeating
     * post-processing. Checks consent, server match and translation epoch before
     * opening a connection and at the socket boundary.
     */
    static Task runTranslationOnly(String styledText, Config config, Callback callback) {
        return gatewayFor(config).runTranslationOnly(styledText, config, callback);
    }

    static String buildTranslationPrompt(String targetLanguage, String styledText) {
        return PostProcessingLogic.buildTranslationPrompt(targetLanguage, styledText);
    }

    private static Task run(String transcript, Config config, boolean reportSkipped,
                            boolean retryRejectedFields, Callback callback) {
        return gatewayFor(config).run(transcript, config, reportSkipped, retryRejectedFields, callback);
    }

    /**
     * True when consent or recipient authorization is no longer valid for this
     * frozen configuration (switch off, consent epoch changed, consents reset,
     * host/model changed, or saved recipient consent missing).
     */
    static boolean isConsentWithdrawn(Config config) {
        if (!config.enabled) return true;
        if (config.app == null) return false;
        return AiExecutionGateway.forApp(config.app).isConsentWithdrawn(config);
    }

    /**
     * Fetches the server's model list off the main thread.
     *
     * <p>Same cancellation and timeout contract as {@link #run}: a late answer
     * after a timeout or a screen exit is dropped. No dictation text is sent.
     */
    static Task listModels(Context context, ModelsCallback callback) {
        return AiExecutionGateway.forApp(context).listModels(true, callback);
    }

    /**
     * Explicit user-initiated connection check from ConnectionActivity. Runs
     * even while automatic dictation processing is switched off, so users can
     * verify their server and load models before turning processing on.
     */
    static Task listModelsForUserTest(Context context, ModelsCallback callback) {
        return AiExecutionGateway.forApp(context).listModels(false, callback);
    }

    private static AiExecutionGateway gatewayFor(Config config) {
        if (config.app == null) {
            throw new IllegalStateException("PostProcessor static entry requires an Android Context");
        }
        return AiExecutionGateway.forApp(config.app);
    }

    /**
     * One immutable copy of the settings a request runs with. Endpoint, model
     * and key are otherwise read separately, so a save that fails half way
     * could pair a new address with an old key.
     */
    static final class Config {
        /** Application context, used only when routed through static compatibility calls. */
        @Nullable final Context app;
        final boolean enabled;
        final String endpoint;
        final String model;
        /** Normalized "host|model" pair this request was authorized for. */
        final String recipientKey;
        final String apiKey;
        final String prompt;
        final String glossaryPrefix;
        final int timeoutMs;
        /** Reasoning, sampling and custom fields for this endpoint and model. */
        final ModelParams params;
        /** Consent period at the moment the settings were frozen. */
        final long consentEpoch;
        /** Global revocation epoch (bumped on consent reset or host/model change). */
        final long revocationEpoch;
        final long translationEpoch;
        final String targetLanguage;
        /** Consent scope enforced by {@link AiExecutionGateway}. */
        final AiExecutionGateway.ConsentScope scope;
        /** True for background dictation requests requiring keyboard consent. */
        final boolean requiresKeyboardConsent;
        /** Optional per-app style/local rule captured at dictation start. */
        @Nullable final AppStyleRules.Rule appRule;
        /** Single-use execution permit for {@link AiExecutionGateway.ConsentScope#DIALOGUE_SINGLE_SHOT}. */
        @Nullable private final AtomicBoolean singleShotConsumed;

        Config(@Nullable Context app, boolean enabled, String endpoint, String model,
               String apiKey, String prompt, int timeoutMs, @Nullable ModelParams params,
               long consentEpoch, long revocationEpoch, long translationEpoch,
               String targetLanguage, String glossaryPrefix,
               AiExecutionGateway.ConsentScope scope,
               @Nullable AppStyleRules.Rule appRule) {
            this(app, enabled, endpoint, model, apiKey, prompt, timeoutMs, params,
                    consentEpoch, revocationEpoch, translationEpoch, targetLanguage,
                    glossaryPrefix, scope, appRule,
                    scope == AiExecutionGateway.ConsentScope.DIALOGUE_SINGLE_SHOT);
        }

        Config(@Nullable Context app, boolean enabled, String endpoint, String model,
               String apiKey, String prompt, int timeoutMs, @Nullable ModelParams params,
               long consentEpoch, long revocationEpoch, long translationEpoch,
               String targetLanguage, String glossaryPrefix,
               AiExecutionGateway.ConsentScope scope,
               @Nullable AppStyleRules.Rule appRule,
               boolean issueSingleShotPermit) {
            this.app = app;
            this.enabled = enabled;
            this.consentEpoch = consentEpoch;
            this.revocationEpoch = revocationEpoch;
            this.translationEpoch = translationEpoch;
            this.targetLanguage = targetLanguage == null ? "" : targetLanguage;
            this.endpoint = endpoint == null ? "" : endpoint;
            this.model = model == null ? "" : model;
            this.recipientKey = PostProcessingSettings.recipientKeyFor(this.endpoint, this.model);
            this.apiKey = apiKey == null ? "" : apiKey;
            this.prompt = prompt == null ? "" : prompt;
            this.glossaryPrefix = glossaryPrefix == null ? "" : glossaryPrefix;
            this.timeoutMs = timeoutMs;
            this.params = params == null ? new ModelParams() : params.copy();
            this.scope = scope == null ? AiExecutionGateway.ConsentScope.SETTINGS_EXPLICIT : scope;
            this.requiresKeyboardConsent = this.scope.isKeyboard();
            this.appRule = appRule;
            this.singleShotConsumed = issueSingleShotPermit ? new AtomicBoolean(false) : null;
        }

        boolean hasSingleShotPermit() {
            return singleShotConsumed != null;
        }

        boolean consumeSingleShotPermit() {
            return singleShotConsumed != null && singleShotConsumed.compareAndSet(false, true);
        }

        Config withSingleShotPermit() {
            return new Config(app, enabled, endpoint, model, apiKey, prompt, timeoutMs, params,
                    consentEpoch, revocationEpoch, translationEpoch, targetLanguage,
                    glossaryPrefix, scope, appRule, true);
        }

        /** True when the capture holds enough to send a request. */
        boolean isConfigured() {
            return !PostProcessingSettings.hostOf(endpoint).isEmpty()
                    && !model.isEmpty();
        }

        /** Retry the same dictation with its original language and current connection settings. */
        Config forRetry() {
            return AiExecutionGateway.forApp(app).buildProcessingRetryConfig(this);
        }

        /**
         * Builds a translation-only retry config for the exact same server,
         * model, consent period, and target language. Returns {@code null} if
         * any of those changed since the dictation started.
         */
        @Nullable
        Config forTranslationRetry() {
            if (app == null) return null;
            return AiExecutionGateway.forApp(app).buildTranslationRetryConfig(this);
        }

        boolean matchesCurrentServer() {
            if (app == null) return true;
            return endpoint.equals(PostProcessingSettings.getEndpoint(app))
                    && model.equals(PostProcessingSettings.getModel(app))
                    && recipientKey.equals(PostProcessingSettings.recipientKey(app));
        }

        /**
         * Explicit user-initiated test on a synthetic sample phrase from Settings.
         */
        static Config forUserTest(Context context, String promptOverride, boolean includeTranslation) {
            return AiExecutionGateway.forApp(context)
                    .buildExplicitTestConfig(promptOverride, includeTranslation);
        }

        /**
         * Explicit one-shot dialogue translation config. Aborts on revocation or
         * recipient change in flight.
         */
        static Config forDialogue(Context context, String promptTemplate) {
            Context app = context.getApplicationContext();
            String endpoint = PostProcessingSettings.getEndpoint(app);
            String model = PostProcessingSettings.getModel(app);
            long revocationEpoch = PostProcessingSettings.getGlobalRevocationEpoch(app);
            return new Config(
                    app,
                    true,
                    endpoint,
                    model,
                    PostProcessingSettings.getApiKeyFor(app, endpoint),
                    promptTemplate,
                    PostProcessingSettings.getTimeoutMs(app),
                    ModelParams.load(app, endpoint, model),
                    0L, revocationEpoch, 0L, TranslationSettings.ORIGINAL, "",
                    AiExecutionGateway.ConsentScope.DIALOGUE_SINGLE_SHOT, null);
        }

        /**
         * Explicit one-shot journal analysis config. Aborts on revocation or
         * recipient change in flight.
         */
        static Config forJournalAnalysis(Context context, String promptTemplate) {
            Context app = context.getApplicationContext();
            String endpoint = PostProcessingSettings.getEndpoint(app);
            String model = PostProcessingSettings.getModel(app);
            long revocationEpoch = PostProcessingSettings.getGlobalRevocationEpoch(app);
            int timeoutMs = Math.max(PostProcessingSettings.getTimeoutMs(app), 90_000);
            return new Config(
                    app,
                    true,
                    endpoint,
                    model,
                    PostProcessingSettings.getApiKeyFor(app, endpoint),
                    promptTemplate,
                    timeoutMs,
                    ModelParams.load(app, endpoint, model),
                    0L, revocationEpoch, 0L, TranslationSettings.ORIGINAL,
                    VariantStore.glossaryPrefix(app),
                    AiExecutionGateway.ConsentScope.SETTINGS_EXPLICIT, null);
        }

        static Config freeze(Context context) {
            return freeze(context, PostProcessingSettings.getTimeoutMs(context));
        }

        static Config freeze(Context context, int timeoutMs) {
            return AiExecutionGateway.forApp(context)
                    .freezeKeyboardConfig(timeoutMs, null, null, false);
        }

        static Config freeze(Context context, AppStyleRules.Rule appRule) {
            return AiExecutionGateway.forApp(context)
                    .freezeKeyboardConfig(PostProcessingSettings.getTimeoutMs(context), null, appRule, false);
        }

        static Config freeze(Context context, AppStyleRules.Rule appRule, boolean forceLocal) {
            return AiExecutionGateway.forApp(context)
                    .freezeKeyboardConfig(PostProcessingSettings.getTimeoutMs(context), null, appRule, forceLocal);
        }
    }

    static final class Task implements OpenAiCompatibleClient.ConnectionSink {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean delivered = new AtomicBoolean(false);
        private volatile HttpURLConnection connection;
        volatile ScheduledFuture<?> watchdog;
        volatile boolean timedOut;
        /** Consent was withdrawn after the queue check, before the body went out. */
        volatile boolean consentRevoked;
        /** Application context kept for compatibility with callers inspecting task metadata. */
        @Nullable volatile Context app;
        /** Gateway governing authorization checks and socket abort. */
        @Nullable volatile AiExecutionGateway gateway;
        volatile boolean requiresConsentForModels;
        /** Consent period the task belongs to; a later toggle revokes it. */
        volatile long consentEpoch;
        /** Global revocation epoch pinned for listModels requests. */
        volatile long modelsRevocationEpoch;
        /** Normalized endpoint host pinned for listModels requests. */
        @Nullable volatile String modelsExpectedHost;
        private volatile Config boundConfig;
        /** Published only when the style request succeeded and translation is requested. */
        volatile String styledText;

        void bind(AiExecutionGateway gateway, Config config) {
            this.gateway = gateway;
            this.boundConfig = config;
            this.app = config.app;
            this.consentEpoch = config.consentEpoch;
        }

        boolean markDelivered() {
            return delivered.compareAndSet(false, true);
        }

        boolean translationWithdrawn() {
            if (styledText == null) return false;
            Config cfg = boundConfig;
            AiExecutionGateway gw = gateway;
            if (cfg == null || gw == null) return false;
            return gw.isTranslationWithdrawn(cfg);
        }

        @Override
        public void onOpen(HttpURLConnection opened) {
            connection = opened;
            if (isCancelled()) disconnect();
        }

        @Override
        public boolean isCancelled() {
            if (cancelled.get() || timedOut || consentRevoked) return true;
            AiExecutionGateway gw = gateway;
            Config cfg = boundConfig;
            if (gw != null) {
                if (cfg != null) {
                    if (gw.isConsentWithdrawn(cfg)) {
                        consentRevoked = true;
                        return true;
                    }
                } else if (modelsExpectedHost != null
                        && gw.isModelListAuthorizationWithdrawn(
                                requiresConsentForModels,
                                consentEpoch,
                                modelsRevocationEpoch,
                                modelsExpectedHost)) {
                    consentRevoked = true;
                    return true;
                }
            }
            return translationWithdrawn();
        }

        boolean isUserCancelled() {
            return cancelled.get();
        }

        void cancel() {
            cancelled.set(true);
            ScheduledFuture<?> w = watchdog;
            if (w != null) w.cancel(false);
            disconnect();
        }

        void disconnect() {
            HttpURLConnection c = connection;
            if (c != null) {
                AiExecutionGateway gw = gateway;
                if (gw != null) {
                    gw.abortConnection(c);
                } else {
                    OpenAiCompatibleClient.abortAsync(c);
                }
            }
        }
    }
}
