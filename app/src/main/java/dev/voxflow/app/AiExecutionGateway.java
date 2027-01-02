package dev.voxflow.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.net.HttpURLConnection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Deep module owning scoped server-consent policy, recipient/epoch verification,
 * request freezing, 400/422 optional-field fallback retries, style-to-translation
 * chaining, timeout watchdogs, and model listing behind two narrow adapters:
 * {@link Transport} and {@link SettingsStore}.
 *
 * <p>Privacy invariants enforced uniformly at pre-flight, socket open/body write,
 * and pre-delivery:
 * <ul>
 *   <li>Every request is pinned to a normalized {@code host|model} recipient and
 *       global revocation epoch.</li>
 *   <li>Persistent consent scopes ({@link ConsentScope#KEYBOARD_STYLE},
 *       {@link ConsentScope#KEYBOARD_TRANSLATION}, {@link ConsentScope#DIALOGUE_LIVE},
 *       {@link ConsentScope#NOTE_AI}, {@link ConsentScope#RECORDING_AI}) re-verify
 *       scope consent at every checkpoint.</li>
 *   <li>{@link ConsentScope#DIALOGUE_SINGLE_SHOT} never reads or writes persistent
 *       consent and always requires explicit confirmation per click.</li>
 *   <li>A failed revocation commit ({@code isRevocationUnsettled}) fails closed
 *       across all scopes.</li>
 * </ul>
 */
final class AiExecutionGateway {

    private static final String TAG = "VoxFlow";

    enum ConsentScope {
        KEYBOARD_STYLE(true, true),
        KEYBOARD_TRANSLATION(true, true),
        DIALOGUE_LIVE(true, true),
        DIALOGUE_SINGLE_SHOT(false, false),
        NOTE_AI(true, true),
        RECORDING_AI(true, true),
        SETTINGS_EXPLICIT(false, false);

        private final boolean persistent;
        private final boolean requiresScopeConsent;

        ConsentScope(boolean persistent, boolean requiresScopeConsent) {
            this.persistent = persistent;
            this.requiresScopeConsent = requiresScopeConsent;
        }

        boolean remembersConsent() {
            return persistent;
        }

        boolean requiresScopeConsent() {
            return requiresScopeConsent;
        }

        boolean isKeyboard() {
            return this == KEYBOARD_STYLE || this == KEYBOARD_TRANSLATION;
        }
    }

    interface Transport {
        OpenAiCompatibleClient.Result complete(String endpoint,
                                               String model,
                                               String apiKey,
                                               String prompt,
                                               int timeoutMs,
                                               @Nullable ModelParams params,
                                               boolean withReasoning,
                                               boolean withOptional,
                                               OpenAiCompatibleClient.ConnectionSink sink);

        OpenAiCompatibleClient.Models listModels(String endpoint,
                                                 String apiKey,
                                                 int timeoutMs,
                                                 OpenAiCompatibleClient.ConnectionSink sink);

        void abortAsync(HttpURLConnection connection);
    }

    interface SettingsStore {
        boolean isConfigured();
        String getEndpoint();
        String getModel();
        String getDisplayHost();
        String getRecipientKey();
        String getApiKeyFor(String endpoint);
        int getTimeoutMs();
        ModelParams getModelParams(String endpoint, String model);
        String getDefaultPrompt();
        String getPromptForVariantIndex(int variantIndex);
        String getGlossaryPrefix();
        int getGlossaryCount();
        boolean isRevocationUnsettled();
        long getGlobalRevocationEpoch();
        long getConsentEpoch();
        boolean isKeyboardProcessingEnabled();
        boolean isTranslationFeatureEnabled();
        long getTranslationEpoch();
        String getSelectedTranslationLanguage();
        boolean hasScopeConsent(ConsentScope scope, String expectedRecipient);
        boolean recordScopeConsent(ConsentScope scope, String expectedRecipient);
    }

    interface Clock {
        long nowMs();
    }

    /**
     * Opaque single-use execution permit minted exclusively by
     * {@link #confirmAndAuthorize(ConsentCheck)} for
     * {@link ConsentScope#DIALOGUE_SINGLE_SHOT}. No other class in the package
     * can instantiate or clone a permit.
     */
    static final class SingleShotPermit {
        private final java.util.concurrent.atomic.AtomicBoolean consumed =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        private SingleShotPermit() {}

        boolean consumeOnce() {
            return consumed.compareAndSet(false, true);
        }
    }

    static final class ConsentCheck {
        enum Status {
            NOT_CONFIGURED,
            AUTHORIZED,
            NEEDS_CONSENT
        }

        final Status status;
        final ConsentScope scope;
        final String recipientKey;
        final String displayHost;
        final String model;
        final int glossaryCount;
        final long revocationEpoch;
        @Nullable private final PostProcessor.Config frozenConfig;
        private final java.util.concurrent.atomic.AtomicBoolean confirmationConsumed =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        private ConsentCheck(Status status,
                             ConsentScope scope,
                             String recipientKey,
                             String displayHost,
                             String model,
                             int glossaryCount,
                             long revocationEpoch,
                             @Nullable PostProcessor.Config frozenConfig) {
            this.status = status;
            this.scope = scope;
            this.recipientKey = recipientKey;
            this.displayHost = displayHost;
            this.model = model;
            this.glossaryCount = glossaryCount;
            this.revocationEpoch = revocationEpoch;
            this.frozenConfig = frozenConfig;
        }

        boolean isNotConfigured() {
            return status == Status.NOT_CONFIGURED;
        }

        boolean isAuthorized() {
            return status == Status.AUTHORIZED;
        }

        boolean needsConsent() {
            return status == Status.NEEDS_CONSENT;
        }

        int timeoutMs() {
            return frozenConfig != null ? frozenConfig.timeoutMs : PostProcessingSettings.DEFAULT_TIMEOUT_MS;
        }

        String destinationSummary() {
            if (displayHost.isEmpty()) return model;
            if (model.isEmpty()) return displayHost;
            return displayHost + " · " + model;
        }
    }

    private static final Transport HTTP_TRANSPORT = new Transport() {
        @Override
        public OpenAiCompatibleClient.Result complete(String endpoint,
                                                      String model,
                                                      String apiKey,
                                                      String prompt,
                                                      int timeoutMs,
                                                      @Nullable ModelParams params,
                                                      boolean withReasoning,
                                                      boolean withOptional,
                                                      OpenAiCompatibleClient.ConnectionSink sink) {
            return OpenAiCompatibleClient.complete(
                    endpoint, model, apiKey, prompt, timeoutMs,
                    params, withReasoning, withOptional, sink);
        }

        @Override
        public OpenAiCompatibleClient.Models listModels(String endpoint,
                                                        String apiKey,
                                                        int timeoutMs,
                                                        OpenAiCompatibleClient.ConnectionSink sink) {
            return OpenAiCompatibleClient.listModels(endpoint, apiKey, timeoutMs, sink);
        }

        @Override
        public void abortAsync(HttpURLConnection connection) {
            OpenAiCompatibleClient.abortAsync(connection);
        }
    };

    private static final ExecutorService DEFAULT_EXECUTOR =
            Executors.newFixedThreadPool(2, daemonFactory("post-processing"));
    private static final ScheduledExecutorService DEFAULT_WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(daemonFactory("post-processing-watchdog"));
    private static volatile Handler defaultMainHandler;
    private static final Executor DEFAULT_MAIN_EXECUTOR = runnable -> {
        Handler handler = defaultMainHandler;
        if (handler == null) {
            handler = new Handler(Looper.getMainLooper());
            defaultMainHandler = handler;
        }
        handler.post(runnable);
    };

    private final Transport transport;
    private final SettingsStore store;
    private final Executor workerExecutor;
    private final ScheduledExecutorService watchdogExecutor;
    private final Executor deliveryExecutor;
    private final Clock clock;
    @Nullable private final Context rawContext;

    AiExecutionGateway(@NonNull Transport transport,
                       @NonNull SettingsStore store,
                       @NonNull Executor workerExecutor,
                       @NonNull ScheduledExecutorService watchdogExecutor,
                       @NonNull Executor deliveryExecutor,
                       @NonNull Clock clock) {
        this(transport, store, workerExecutor, watchdogExecutor, deliveryExecutor, clock, null);
    }

    private AiExecutionGateway(@NonNull Transport transport,
                               @NonNull SettingsStore store,
                               @NonNull Executor workerExecutor,
                               @NonNull ScheduledExecutorService watchdogExecutor,
                               @NonNull Executor deliveryExecutor,
                               @NonNull Clock clock,
                               @Nullable Context rawContext) {
        this.transport = transport;
        this.store = store;
        this.workerExecutor = workerExecutor;
        this.watchdogExecutor = watchdogExecutor;
        this.deliveryExecutor = deliveryExecutor;
        this.clock = clock;
        this.rawContext = rawContext;
    }

    /**
     * Builds a production gateway bound lazily to {@code context}. Safe to call
     * during {@link android.app.Service} or {@link android.app.Activity} field
     * initialization before {@code attachBaseContext()} has run.
     */
    static AiExecutionGateway forApp(@NonNull Context context) {
        return new AiExecutionGateway(
                HTTP_TRANSPORT,
                new AndroidSettingsStore(context),
                DEFAULT_EXECUTOR,
                DEFAULT_WATCHDOG,
                DEFAULT_MAIN_EXECUTOR,
                System::currentTimeMillis,
                context);
    }

    @Nullable
    private Context resolveAppContext() {
        return safeAppContext(rawContext);
    }

    @Nullable
    static Context safeAppContext(@Nullable Context context) {
        if (context == null) return null;
        try {
            Context app = context.getApplicationContext();
            return app != null ? app : context;
        } catch (NullPointerException ignored) {
            return context;
        }
    }

    private static ThreadFactory daemonFactory(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    boolean isConfigured() {
        return store.isConfigured();
    }

    String currentRecipientKey() {
        return store.getRecipientKey();
    }

    long currentGlobalRevocationEpoch() {
        return store.getGlobalRevocationEpoch();
    }

    int currentTimeoutMs() {
        return store.getTimeoutMs();
    }

    /**
     * Captures a frozen recipient/epoch snapshot and determines whether the
     * caller may execute immediately or must present a disclosure dialog first.
     */
    ConsentCheck prepareConsent(@NonNull ConsentScope scope,
                                @Nullable String promptTemplate,
                                int minTimeoutMs,
                                boolean includeGlossary) {
        if (!store.isConfigured()) {
            return new ConsentCheck(ConsentCheck.Status.NOT_CONFIGURED, scope,
                    "", store.getDisplayHost(), store.getModel(),
                    store.getGlossaryCount(), store.getGlobalRevocationEpoch(), null);
        }
        String endpoint = store.getEndpoint();
        String model = store.getModel();
        String host = store.getDisplayHost();
        String recipient = PostProcessingSettings.recipientKeyFor(endpoint, model);
        long revEpoch = store.getGlobalRevocationEpoch();
        int timeoutMs = Math.max(store.getTimeoutMs(), minTimeoutMs);
        String glossaryPrefix = includeGlossary ? store.getGlossaryPrefix() : "";
        int glossaryCount = store.getGlossaryCount();
        String prompt = promptTemplate != null ? promptTemplate : store.getDefaultPrompt();
        PostProcessor.Config config = new PostProcessor.Config(
                resolveAppContext(),
                true,
                endpoint,
                model,
                store.getApiKeyFor(endpoint),
                prompt,
                timeoutMs,
                store.getModelParams(endpoint, model),
                0L,
                revEpoch,
                0L,
                TranslationSettings.ORIGINAL,
                glossaryPrefix,
                scope,
                null,
                null);

        boolean authorized;
        if (scope == ConsentScope.DIALOGUE_SINGLE_SHOT) {
            // Saved pre-boundary history turns are NEVER auto-authorized by persistent consent.
            authorized = false;
        } else if (scope == ConsentScope.SETTINGS_EXPLICIT) {
            authorized = !store.isRevocationUnsettled();
        } else {
            authorized = !store.isRevocationUnsettled()
                    && !recipient.isEmpty()
                    && store.hasScopeConsent(scope, recipient);
        }
        return new ConsentCheck(
                authorized ? ConsentCheck.Status.AUTHORIZED : ConsentCheck.Status.NEEDS_CONSENT,
                scope,
                recipient,
                host,
                model,
                glossaryCount,
                revEpoch,
                config);
    }

    /**
     * Re-verifies an already-authorized {@link ConsentCheck} right before
     * launching the request. Returns {@code null} (fail-closed) if recipient,
     * revocation epoch, or scope consent changed in the meantime, or if the
     * check was not authorized (including any {@link ConsentScope#DIALOGUE_SINGLE_SHOT}).
     */
    @Nullable
    PostProcessor.Config authorizeExisting(@Nullable ConsentCheck check) {
        if (check == null || !check.isAuthorized() || check.frozenConfig == null) {
            return null;
        }
        if (check.scope == ConsentScope.DIALOGUE_SINGLE_SHOT) {
            return null;
        }
        if (!matchesLiveRecipientAndEpoch(check.recipientKey, check.revocationEpoch)) {
            return null;
        }
        if (check.scope.requiresScopeConsent()
                && !store.hasScopeConsent(check.scope, check.recipientKey)) {
            return null;
        }
        return check.frozenConfig;
    }

    /**
     * Finalizes explicit user approval from a disclosure dialog. Re-verifies
     * recipient and revocation epoch, records consent only for persistent
     * scopes (never for {@link ConsentScope#DIALOGUE_SINGLE_SHOT}), and fails
     * closed if the recipient changed or persistence failed.
     *
     * <p>For {@link ConsentScope#DIALOGUE_SINGLE_SHOT}, issues a fresh single-use
     * authorization token consumed atomically on the first {@link #run} call.
     */
    @Nullable
    PostProcessor.Config confirmAndAuthorize(@Nullable ConsentCheck check) {
        if (check == null || check.isNotConfigured() || check.frozenConfig == null) {
            return null;
        }
        if (!matchesLiveRecipientAndEpoch(check.recipientKey, check.revocationEpoch)) {
            return null;
        }
        if (check.scope.remembersConsent()) {
            if (!store.recordScopeConsent(check.scope, check.recipientKey)
                    || !store.hasScopeConsent(check.scope, check.recipientKey)) {
                return null;
            }
            return check.frozenConfig;
        }
        if (check.scope == ConsentScope.DIALOGUE_SINGLE_SHOT) {
            if (!check.confirmationConsumed.compareAndSet(false, true)) {
                return null;
            }
            PostProcessor.Config src = check.frozenConfig;
            return new PostProcessor.Config(
                    src.app, src.enabled, src.endpoint, src.model, src.apiKey,
                    src.prompt, src.timeoutMs, src.params,
                    src.consentEpoch, src.revocationEpoch, src.translationEpoch,
                    src.targetLanguage, src.glossaryPrefix,
                    src.scope, src.appRule, new SingleShotPermit());
        }
        return check.frozenConfig;
    }

    private boolean matchesLiveRecipientAndEpoch(String expectedRecipient, long expectedRevEpoch) {
        if (store.isRevocationUnsettled()) return false;
        if (expectedRecipient == null || expectedRecipient.isEmpty()) return false;
        return expectedRecipient.equals(store.getRecipientKey())
                && expectedRevEpoch == store.getGlobalRevocationEpoch();
    }

    PostProcessor.Config buildExplicitTestConfig(@Nullable String promptOverride,
                                                 boolean includeTranslation) {
        String endpoint = store.getEndpoint();
        String model = store.getModel();
        long revocationEpoch = store.getGlobalRevocationEpoch();
        boolean trAvailable = includeTranslation
                && !store.isRevocationUnsettled()
                && store.isKeyboardProcessingEnabled()
                && store.hasScopeConsent(ConsentScope.KEYBOARD_STYLE, store.getRecipientKey())
                && store.isTranslationFeatureEnabled()
                && store.hasScopeConsent(ConsentScope.KEYBOARD_TRANSLATION, store.getRecipientKey());
        String language = trAvailable ? store.getSelectedTranslationLanguage() : TranslationSettings.ORIGINAL;
        String prompt = promptOverride != null ? promptOverride : store.getDefaultPrompt();
        return new PostProcessor.Config(
                resolveAppContext(),
                true,
                endpoint,
                model,
                store.getApiKeyFor(endpoint),
                prompt,
                store.getTimeoutMs(),
                store.getModelParams(endpoint, model),
                0L,
                revocationEpoch,
                0L,
                language,
                store.getGlossaryPrefix(),
                ConsentScope.SETTINGS_EXPLICIT,
                null);
    }

    PostProcessor.Config freezeKeyboardConfig(int timeoutMs,
                                              @Nullable PostProcessor.Config retry,
                                              @Nullable AppStyleRules.Rule appRule,
                                              boolean forceLocal) {
        String endpoint = store.getEndpoint();
        String model = store.getModel();
        String recipient = PostProcessingSettings.recipientKeyFor(endpoint, model);
        long consentEpoch = store.getConsentEpoch();
        long revocationEpoch = store.getGlobalRevocationEpoch();
        boolean enabled = !store.isRevocationUnsettled()
                && store.isKeyboardProcessingEnabled()
                && store.hasScopeConsent(ConsentScope.KEYBOARD_STYLE, recipient);
        if (forceLocal || (appRule != null && appRule.isLocal())) {
            enabled = false;
        }
        long translationEpoch = store.getTranslationEpoch();
        String language = TranslationSettings.ORIGINAL;
        if (enabled && store.isTranslationFeatureEnabled()
                && store.hasScopeConsent(ConsentScope.KEYBOARD_TRANSLATION, recipient)) {
            if (retry == null) {
                language = store.getSelectedTranslationLanguage();
            } else if (translationEpoch == retry.translationEpoch
                    && revocationEpoch == retry.revocationEpoch
                    && recipient.equals(retry.recipientKey)) {
                language = retry.targetLanguage;
            }
        }
        String prompt = (appRule != null && !appRule.isLocal())
                ? store.getPromptForVariantIndex(appRule.variantIndex)
                : store.getDefaultPrompt();
        return new PostProcessor.Config(
                resolveAppContext(),
                enabled,
                endpoint,
                model,
                store.getApiKeyFor(endpoint),
                prompt,
                timeoutMs,
                store.getModelParams(endpoint, model),
                consentEpoch,
                revocationEpoch,
                translationEpoch,
                language,
                store.getGlossaryPrefix(),
                ConsentScope.KEYBOARD_STYLE,
                appRule);
    }

    @Nullable
    PostProcessor.Config buildTranslationRetryConfig(@Nullable PostProcessor.Config base) {
        if (base == null || !base.enabled || base.targetLanguage == null || base.targetLanguage.isEmpty()) {
            return null;
        }
        if (isConsentWithdrawn(base) || isTranslationWithdrawn(base)) {
            return null;
        }
        String curEndpoint = store.getEndpoint();
        String curModel = store.getModel();
        if (!base.endpoint.equals(curEndpoint) || !base.model.equals(curModel)) {
            return null;
        }
        PostProcessor.Config next = new PostProcessor.Config(
                resolveAppContext(),
                true,
                curEndpoint,
                curModel,
                store.getApiKeyFor(curEndpoint),
                "",
                store.getTimeoutMs(),
                store.getModelParams(curEndpoint, curModel),
                base.consentEpoch,
                base.revocationEpoch,
                base.translationEpoch,
                base.targetLanguage,
                "",
                ConsentScope.KEYBOARD_TRANSLATION,
                null);
        return next.isConfigured() ? next : null;
    }

    boolean isKeyboardRetryAllowed(@Nullable PostProcessor.Config base) {
        if (base == null || !base.enabled) return false;
        if (!store.isConfigured()) return false;
        if (isConsentWithdrawn(base)) return false;
        return base.endpoint.equals(store.getEndpoint())
                && base.model.equals(store.getModel())
                && base.recipientKey.equals(store.getRecipientKey());
    }

    PostProcessor.Config buildProcessingRetryConfig(@NonNull PostProcessor.Config base) {
        return freezeKeyboardConfig(store.getTimeoutMs(), base, base.appRule, false);
    }

    /**
     * True when authorization for this frozen configuration is no longer valid
     * (disabled, fail-closed unsettled revocation, global revocation epoch
     * changed, recipient changed, or scope consent missing/revoked).
     */
    boolean isConsentWithdrawn(@NonNull PostProcessor.Config config) {
        if (!config.enabled) return true;
        if (store.isRevocationUnsettled()) return true;
        if (store.getGlobalRevocationEpoch() != config.revocationEpoch) return true;
        if (config.recipientKey.isEmpty() || !config.recipientKey.equals(store.getRecipientKey())) {
            return true;
        }
        ConsentScope scope = config.scope;
        if (scope == ConsentScope.KEYBOARD_STYLE || scope == ConsentScope.KEYBOARD_TRANSLATION) {
            if (!store.isKeyboardProcessingEnabled()
                    || store.getConsentEpoch() != config.consentEpoch
                    || !store.hasScopeConsent(ConsentScope.KEYBOARD_STYLE, config.recipientKey)) {
                return true;
            }
            if (scope == ConsentScope.KEYBOARD_TRANSLATION) {
                return !store.isTranslationFeatureEnabled()
                        || store.getTranslationEpoch() != config.translationEpoch
                        || !store.hasScopeConsent(ConsentScope.KEYBOARD_TRANSLATION, config.recipientKey);
            }
            return false;
        }
        if (scope == ConsentScope.DIALOGUE_SINGLE_SHOT && !config.hasSingleShotPermit()) {
            return true;
        }
        if (scope.requiresScopeConsent()) {
            return !store.hasScopeConsent(scope, config.recipientKey);
        }
        return false;
    }

    boolean isModelListAuthorizationWithdrawn(boolean requireConsent,
                                              long consentEpoch,
                                              long revocationEpoch,
                                              String expectedHost) {
        if (store.isRevocationUnsettled()) return true;
        if (store.getGlobalRevocationEpoch() != revocationEpoch) return true;
        if (expectedHost == null || expectedHost.isEmpty()
                || !expectedHost.equals(PostProcessingSettings.hostOf(store.getEndpoint()))) {
            return true;
        }
        if (requireConsent && !isKeyboardConsentCurrent(consentEpoch)) {
            return true;
        }
        return false;
    }

    boolean isTranslationWithdrawn(@NonNull PostProcessor.Config config) {
        if (!config.scope.isKeyboard()) {
            return false;
        }
        return store.isRevocationUnsettled()
                || !store.isTranslationFeatureEnabled()
                || store.getTranslationEpoch() != config.translationEpoch
                || !store.hasScopeConsent(ConsentScope.KEYBOARD_TRANSLATION, config.recipientKey);
    }

    boolean isKeyboardConsentCurrent(long consentEpoch) {
        if (store.isRevocationUnsettled()) return false;
        String recipient = store.getRecipientKey();
        return !recipient.isEmpty()
                && store.isKeyboardProcessingEnabled()
                && store.getConsentEpoch() == consentEpoch
                && store.hasScopeConsent(ConsentScope.KEYBOARD_STYLE, recipient);
    }

    void abortConnection(HttpURLConnection connection) {
        transport.abortAsync(connection);
    }

    PostProcessor.Task run(String transcript,
                           PostProcessor.Config config,
                           boolean reportSkipped,
                           boolean retryRejectedFields,
                           PostProcessor.Callback callback) {
        PostProcessor.Task task = new PostProcessor.Task();
        task.app = config.app;
        task.gateway = this;
        // Single-shot permits are consumed atomically once per logical request
        // (internal HTTP 400/422 retries stay within this single run()).
        final boolean singleShotPermitted = config.scope != ConsentScope.DIALOGUE_SINGLE_SHOT
                || config.consumeSingleShotPermit();
        workerExecutor.execute(() -> {
            if (!singleShotPermitted) {
                deliverSkipped(task, callback, reportSkipped, transcript);
                return;
            }
            execute(task, config, transcript, callback, reportSkipped, retryRejectedFields);
        });
        return task;
    }

    PostProcessor.Task runOnce(String transcript,
                               PostProcessor.Config config,
                               PostProcessor.Callback callback) {
        return run(transcript, config, true, false, callback);
    }

    PostProcessor.Task runTranslationOnly(String styledText,
                                          PostProcessor.Config config,
                                          PostProcessor.Callback callback) {
        PostProcessor.Task task = new PostProcessor.Task();
        task.app = config.app;
        task.gateway = this;
        workerExecutor.execute(() -> executeTranslationOnly(task, config, styledText, callback));
        return task;
    }

    PostProcessor.Task listModels(boolean requireConsent, PostProcessor.ModelsCallback callback) {
        String endpoint = store.getEndpoint();
        String expectedHost = PostProcessingSettings.hostOf(endpoint);
        int timeoutMs = store.getTimeoutMs();
        long revEpoch = store.getGlobalRevocationEpoch();
        long consentEpoch = requireConsent ? store.getConsentEpoch() : 0L;

        PostProcessor.Task task = new PostProcessor.Task();
        task.app = requireConsent ? resolveAppContext() : null;
        task.gateway = this;
        task.requiresConsentForModels = requireConsent;
        task.consentEpoch = consentEpoch;
        task.modelsRevocationEpoch = revEpoch;
        task.modelsExpectedHost = expectedHost;
        workerExecutor.execute(() -> executeListModels(
                task, requireConsent, endpoint, expectedHost, timeoutMs, revEpoch, callback));
        return task;
    }

    private void executeTranslationOnly(PostProcessor.Task task,
                                        PostProcessor.Config config,
                                        String styledText,
                                        PostProcessor.Callback callback) {
        if (task.isUserCancelled()) return;
        task.bind(this, config);
        task.styledText = styledText == null ? "" : styledText;

        if (!config.isConfigured() || config.targetLanguage == null || config.targetLanguage.isEmpty()) {
            deliver(task, callback, config, true, styledText, null, PostProcessor.TRANSLATION_FAILED);
            return;
        }
        if (isConsentWithdrawn(config) || task.translationWithdrawn()) {
            deliverSkipped(task, callback, true, styledText);
            return;
        }

        int timeoutMs = config.timeoutMs;
        long deadlineMs = clock.nowMs() + timeoutMs;
        ScheduledFuture<?> watchdog = watchdogExecutor.schedule(() -> {
            task.timedOut = true;
            deliver(task, callback, config, true, styledText, null, PostProcessor.TRANSLATION_FAILED);
            task.disconnect();
        }, timeoutMs, TimeUnit.MILLISECONDS);
        task.watchdog = watchdog;

        OpenAiCompatibleClient.Result result;
        try {
            String translationPrompt = PostProcessingLogic.buildTranslationPrompt(
                    config.targetLanguage, styledText);
            result = completeWithFallback(
                    task, config.endpoint, config.model, config.apiKey,
                    translationPrompt, deadlineMs, config.params, true);
        } catch (RuntimeException e) {
            Log.w(TAG, "Translation-only retry failed unexpectedly");
            result = OpenAiCompatibleClient.Result.error(PostProcessor.TRANSLATION_FAILED);
        } finally {
            watchdog.cancel(false);
        }

        if (task.isUserCancelled()) return;
        if (task.timedOut) {
            deliver(task, callback, config, true, styledText, null, PostProcessor.TRANSLATION_FAILED);
            return;
        }
        if (result.cancelled || isConsentWithdrawn(config) || task.translationWithdrawn()) {
            deliverSkipped(task, callback, true, styledText);
            return;
        }
        if (result.error != null || !usable(result.text)) {
            deliver(task, callback, config, true, styledText, null, PostProcessor.TRANSLATION_FAILED);
            return;
        }
        deliver(task, callback, config, true, styledText, result.text, null);
    }

    private void execute(PostProcessor.Task task,
                         PostProcessor.Config config,
                         String transcript,
                         PostProcessor.Callback callback,
                         boolean reportSkipped,
                         boolean retryRejectedFields) {
        if (task.isUserCancelled()) return;
        task.bind(this, config);

        String endpoint = config.endpoint;
        String model = config.model;
        String apiKey = config.apiKey;
        String prompt = config.glossaryPrefix + PostProcessingLogic.fillPrompt(config.prompt, transcript);
        int timeoutMs = config.timeoutMs;
        ModelParams params = config.params;

        if (!config.isConfigured()) {
            deliver(task, callback, config, reportSkipped, transcript, null, "not configured");
            return;
        }
        if (isConsentWithdrawn(config)) {
            deliverSkipped(task, callback, reportSkipped, transcript);
            return;
        }

        long deadlineMs = clock.nowMs() + timeoutMs;
        ScheduledFuture<?> watchdog = watchdogExecutor.schedule(() -> {
            task.timedOut = true;
            deliver(task, callback, config, reportSkipped, transcript, null, "timeout");
            task.disconnect();
        }, timeoutMs, TimeUnit.MILLISECONDS);
        task.watchdog = watchdog;

        OpenAiCompatibleClient.Result result;
        try {
            result = completeWithFallback(
                    task, endpoint, model, apiKey, prompt, deadlineMs,
                    params, retryRejectedFields);
            if (!config.targetLanguage.isEmpty() && result.error == null
                    && usable(result.text) && !task.isCancelled()) {
                task.styledText = result.text;
                if (!task.isCancelled() && !task.translationWithdrawn() && !isConsentWithdrawn(config)) {
                    String translationPrompt = PostProcessingLogic.buildTranslationPrompt(
                            config.targetLanguage, result.text);
                    result = completeWithFallback(task, endpoint, model, apiKey, translationPrompt,
                            deadlineMs, params, retryRejectedFields);
                } else if (task.translationWithdrawn() && !isConsentWithdrawn(config)) {
                    result = OpenAiCompatibleClient.Result.cancelled();
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Post-processing failed unexpectedly");
            result = OpenAiCompatibleClient.Result.error("request failed");
        } finally {
            watchdog.cancel(false);
        }

        if (task.isUserCancelled()) return;
        if (task.timedOut) {
            deliver(task, callback, config, reportSkipped, transcript, null, "timeout");
            return;
        }
        if (result.cancelled) {
            if (task.consentRevoked || isConsentWithdrawn(config)) {
                deliverSkipped(task, callback, reportSkipped, transcript);
            } else if (task.styledText != null) {
                deliver(task, callback, config, reportSkipped, transcript, task.styledText, null);
            }
            return;
        }
        if (isConsentWithdrawn(config)) {
            deliverSkipped(task, callback, reportSkipped, transcript);
            return;
        }
        deliver(task, callback, config, reportSkipped, transcript, result.text, result.error);
    }

    private void executeListModels(PostProcessor.Task task,
                                   boolean requireConsent,
                                   String endpoint,
                                   String expectedHost,
                                   int timeoutMs,
                                   long revocationEpoch,
                                   PostProcessor.ModelsCallback callback) {
        if (task.isUserCancelled()) return;
        if (expectedHost.isEmpty()) {
            deliverModels(task, callback, null, "not configured");
            return;
        }
        if (isModelListAuthorizationWithdrawn(requireConsent, task.consentEpoch, revocationEpoch, expectedHost)) {
            deliverModels(task, callback, null, "disabled");
            return;
        }
        // Decrypt API key on the worker thread for the pinned endpoint so the main thread
        // never blocks on Android Keystore I/O.
        String apiKey = store.getApiKeyFor(endpoint);
        if (isModelListAuthorizationWithdrawn(requireConsent, task.consentEpoch, revocationEpoch, expectedHost)) {
            deliverModels(task, callback, null, "disabled");
            return;
        }

        ScheduledFuture<?> watchdog = watchdogExecutor.schedule(() -> {
            task.timedOut = true;
            deliverModels(task, callback, null, "timeout");
            task.disconnect();
        }, timeoutMs, TimeUnit.MILLISECONDS);
        task.watchdog = watchdog;

        OpenAiCompatibleClient.Models result;
        try {
            result = transport.listModels(endpoint, apiKey, timeoutMs, task);
        } catch (RuntimeException e) {
            Log.w(TAG, "Model list failed unexpectedly");
            result = OpenAiCompatibleClient.Models.error("request failed");
        } finally {
            watchdog.cancel(false);
        }

        if (task.isUserCancelled()) return;
        if (task.timedOut) {
            deliverModels(task, callback, null, "timeout");
            return;
        }
        if (result.cancelled) {
            if (task.consentRevoked
                    || isModelListAuthorizationWithdrawn(
                            requireConsent, task.consentEpoch, revocationEpoch, expectedHost)) {
                deliverModels(task, callback, null, "disabled");
            }
            return;
        }
        if (isModelListAuthorizationWithdrawn(requireConsent, task.consentEpoch, revocationEpoch, expectedHost)) {
            deliverModels(task, callback, null, "disabled");
            return;
        }
        if (result.error != null) {
            deliverModels(task, callback, null, result.error);
            return;
        }
        deliverModels(task, callback, result.ids, null);
    }

    private OpenAiCompatibleClient.Result completeWithFallback(PostProcessor.Task task,
                                                               String endpoint,
                                                               String model,
                                                               String apiKey,
                                                               String prompt,
                                                               long deadlineMs,
                                                               ModelParams params,
                                                               boolean retryRejectedFields) {
        int remaining = remainingTimeoutMs(deadlineMs);
        if (remaining <= 0) return OpenAiCompatibleClient.Result.error("timeout");
        boolean reasoning = params != null;
        boolean optional = params != null;
        OpenAiCompatibleClient.Result result = transport.complete(
                endpoint, model, apiKey, prompt, remaining,
                params, reasoning, optional, task);
        while (retryRejectedFields && (reasoning || optional)
                && mayBeFieldRejection(result, params, reasoning, optional)) {
            if (task.isCancelled()) return result;
            remaining = remainingTimeoutMs(deadlineMs);
            if (remaining <= 0) return OpenAiCompatibleClient.Result.error("timeout");
            if (reasoning) {
                reasoning = false;
            } else {
                optional = false;
            }
            result = transport.complete(
                    endpoint, model, apiKey, prompt, remaining,
                    params, reasoning, optional, task);
        }
        return result;
    }

    private int remainingTimeoutMs(long deadlineMs) {
        long left = deadlineMs - clock.nowMs();
        if (left <= 0) return 0;
        return left > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) left;
    }

    private static boolean mayBeFieldRejection(OpenAiCompatibleClient.Result result,
                                               ModelParams params,
                                               boolean withReasoning,
                                               boolean withOptional) {
        if (result.status != 400 && result.status != 422) return false;
        String detail = result.error == null ? "" : result.error.toLowerCase(Locale.ROOT);
        if (detail.equals("http 400") || detail.equals("http 422")) return true;
        if (withReasoning && detail.contains("reasoning")) return true;
        if (withOptional) {
            if (detail.contains("temperature") || detail.contains("max_tokens")
                    || detail.contains("max tokens")) {
                return true;
            }
            if (params != null) {
                for (PostProcessingLogic.RequestParam param
                        : PostProcessingLogic.parseExtraParams(params.extra)) {
                    if (detail.contains(param.name.toLowerCase(Locale.ROOT))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean usable(String text) {
        return text != null && !text.trim().isEmpty() && !PostProcessingLogic.isFillerOnly(text);
    }

    private void deliverSkipped(PostProcessor.Task task,
                                PostProcessor.Callback callback,
                                boolean reportSkipped,
                                String transcript) {
        deliver(task, callback, null, reportSkipped, transcript,
                reportSkipped ? null : transcript,
                reportSkipped ? "disabled" : null);
    }

    private void deliver(PostProcessor.Task task,
                         PostProcessor.Callback callback,
                         @Nullable PostProcessor.Config config,
                         boolean reportSkipped,
                         String transcript,
                         @Nullable String text,
                         @Nullable String error) {
        if (!task.markDelivered()) return;
        deliveryExecutor.execute(() -> {
            if (task.isUserCancelled()) return;
            if (config != null && isConsentWithdrawn(config)) {
                callback.onResult(reportSkipped ? null : transcript,
                        reportSkipped ? "disabled" : null);
                return;
            }
            String styled = task.styledText;
            if (config != null && styled != null) {
                if (task.translationWithdrawn()) {
                    callback.onResult(styled, null);
                    return;
                }
                if (error != null || !usable(text)) {
                    callback.onResult(styled, PostProcessor.TRANSLATION_FAILED);
                    return;
                }
            }
            callback.onResult(text, error);
        });
    }

    private void deliverModels(PostProcessor.Task task,
                               PostProcessor.ModelsCallback callback,
                               @Nullable List<String> models,
                               @Nullable String error) {
        if (!task.markDelivered()) return;
        deliveryExecutor.execute(() -> {
            if (task.isUserCancelled()) return;
            if (!"not configured".equals(error)
                    && isModelListAuthorizationWithdrawn(
                            task.requiresConsentForModels,
                            task.consentEpoch,
                            task.modelsRevocationEpoch,
                            task.modelsExpectedHost)) {
                callback.onResult(null, "disabled");
                return;
            }
            callback.onResult(models, error);
        });
    }

    /**
     * Production adapter over the existing Android {@link PostProcessingSettings},
     * {@link TranslationSettings}, {@link ModelParams}, and {@link VariantStore}
     * storage layout. Preserves 100% of on-disk SharedPreferences keys for
     * seamless upgrades from v0.41.3.
     */
    static final class AndroidSettingsStore implements SettingsStore {
        private final Context context;

        AndroidSettingsStore(@NonNull Context context) {
            this.context = context;
        }

        private Context app() {
            return safeAppContext(context);
        }

        @Override public boolean isConfigured() { return PostProcessingSettings.isConfigured(app()); }
        @Override public String getEndpoint() { return PostProcessingSettings.getEndpoint(app()); }
        @Override public String getModel() { return PostProcessingSettings.getModel(app()); }
        @Override public String getDisplayHost() { return PostProcessingSettings.displayHost(app()); }
        @Override public String getRecipientKey() { return PostProcessingSettings.recipientKey(app()); }
        @Override public String getApiKeyFor(String endpoint) { return PostProcessingSettings.getApiKeyFor(app(), endpoint); }
        @Override public int getTimeoutMs() { return PostProcessingSettings.getTimeoutMs(app()); }
        @Override public ModelParams getModelParams(String endpoint, String model) { return ModelParams.load(app(), endpoint, model); }
        @Override public String getDefaultPrompt() { return PostProcessingSettings.getPrompt(app()); }
        @Override public String getPromptForVariantIndex(int idx) { return VariantStore.getPromptForIndex(app(), idx); }
        @Override public String getGlossaryPrefix() { return VariantStore.glossaryPrefix(app()); }
        @Override public int getGlossaryCount() { return VariantStore.glossaryCount(app()); }
        @Override public boolean isRevocationUnsettled() { return PostProcessingSettings.isRevocationUnsettled(); }
        @Override public long getGlobalRevocationEpoch() { return PostProcessingSettings.getGlobalRevocationEpoch(app()); }
        @Override public long getConsentEpoch() { return PostProcessingSettings.getConsentEpoch(app()); }
        @Override public boolean isKeyboardProcessingEnabled() { return PostProcessingSettings.isEnabled(app()); }
        @Override public boolean isTranslationFeatureEnabled() { return TranslationSettings.featureEnabled(app()); }
        @Override public long getTranslationEpoch() { return TranslationSettings.epoch(app()); }
        @Override public String getSelectedTranslationLanguage() { return TranslationSettings.selected(app()); }

        @Override
        public boolean hasScopeConsent(ConsentScope scope, String expectedRecipient) {
            return PostProcessingSettings.hasScopeConsentFor(app(), scope, expectedRecipient);
        }

        @Override
        public boolean recordScopeConsent(ConsentScope scope, String expectedRecipient) {
            return PostProcessingSettings.recordScopeConsentFor(app(), scope, expectedRecipient);
        }
    }
}
