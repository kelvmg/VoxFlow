package dev.voxflow.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.net.HttpURLConnection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Styles a transcript and optionally translates the styled text off the main thread.
 *
 * <p>Callers get a {@link Task} handle. Cancelling it disconnects the request
 * and suppresses the callback, so a cancelled or replaced dictation can never
 * insert a late result. A watchdog enforces a single bounded wait: the request
 * is disconnected after the configured timeout even if the server trickles
 * bytes.
 *
 * <p>Only the recognised text is passed in. The class never touches audio and
 * never logs the text or the API key.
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
    private static final String TAG = "VoxFlow";

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2, daemonFactory("post-processing"));
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(daemonFactory("post-processing-watchdog"));
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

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
        Task task = new Task();
        task.app = config.app;
        EXECUTOR.execute(() -> executeTranslationOnly(task, config, styledText, callback));
        return task;
    }

    static String buildTranslationPrompt(String targetLanguage, String styledText) {
        return PostProcessingLogic.buildTranslationPrompt(targetLanguage, styledText);
    }

    private static void executeTranslationOnly(Task task, Config config, String styledText,
                                               Callback callback) {
        if (task.isUserCancelled()) return;
        task.bind(config);
        task.styledText = styledText == null ? "" : styledText;

        if (!config.isConfigured() || config.targetLanguage == null || config.targetLanguage.isEmpty()) {
            deliver(task, callback, config, true, styledText, null, TRANSLATION_FAILED);
            return;
        }
        if (isConsentWithdrawn(config) || task.translationWithdrawn()) {
            deliverSkipped(task, callback, true, styledText);
            return;
        }

        int timeoutMs = config.timeoutMs;
        long deadlineMs = System.currentTimeMillis() + timeoutMs;
        ScheduledFuture<?> watchdog = WATCHDOG.schedule(() -> {
            task.timedOut = true;
            deliver(task, callback, config, true, styledText, null, TRANSLATION_FAILED);
            task.disconnect();
        }, timeoutMs, TimeUnit.MILLISECONDS);
        task.watchdog = watchdog;

        OpenAiCompatibleClient.Result result;
        try {
            String translationPrompt = buildTranslationPrompt(config.targetLanguage, styledText);
            result = completeWithFallback(
                    task, config.endpoint, config.model, config.apiKey,
                    translationPrompt, deadlineMs, config.params, true);
        } catch (RuntimeException e) {
            Log.w(TAG, "Translation-only retry failed unexpectedly");
            result = OpenAiCompatibleClient.Result.error(TRANSLATION_FAILED);
        } finally {
            watchdog.cancel(false);
        }

        if (task.isUserCancelled()) return;
        if (task.timedOut) {
            deliver(task, callback, config, true, styledText, null, TRANSLATION_FAILED);
            return;
        }
        if (result.cancelled || isConsentWithdrawn(config) || task.translationWithdrawn()) {
            deliverSkipped(task, callback, true, styledText);
            return;
        }
        if (result.error != null || !usable(result.text)) {
            deliver(task, callback, config, true, styledText, null, TRANSLATION_FAILED);
            return;
        }
        deliver(task, callback, config, true, styledText, result.text, null);
    }

    private static Task run(String transcript, Config config, boolean reportSkipped,
                            boolean retryRejectedFields, Callback callback) {
        Task task = new Task();
        task.app = config.app;
        EXECUTOR.execute(() -> execute(task, config, transcript, callback, reportSkipped,
                retryRejectedFields));
        return task;
    }

    private static void execute(Task task, Config config, String transcript,
                                Callback callback, boolean reportSkipped,
                                boolean retryRejectedFields) {
        if (task.isUserCancelled()) return;
        task.bind(config);

        String endpoint = config.endpoint;
        String model = config.model;
        String apiKey = config.apiKey;
        String prompt = config.glossaryPrefix + PostProcessingLogic.fillPrompt(config.prompt, transcript);
        int timeoutMs = config.timeoutMs;
        ModelParams params = config.params;

        if (!config.isConfigured()) {
            deliver(task, callback, config, reportSkipped, transcript,
                    null, "not configured");
            return;
        }
        // Consent is checked once more on the worker, right before the socket
        // opens: the switch may have been turned off while this task waited in
        // the queue. Returning the transcript unchanged inserts the raw text
        // and never sends a request.
        if (isConsentWithdrawn(config)) {
            deliverSkipped(task, callback, reportSkipped, transcript);
            return;
        }

        long deadlineMs = System.currentTimeMillis() + timeoutMs;
        ScheduledFuture<?> watchdog = WATCHDOG.schedule(() -> {
            task.timedOut = true;
            // The blocked socket may not notice the disconnect promptly.
            // Report the timeout here so the caller never waits forever.
            deliver(task, callback, config, reportSkipped, transcript,
                    null, "timeout");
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
                // Commit the intermediate result before opening the second request.
                // The watchdog can now keep the styled text even if translation stalls.
                task.styledText = result.text;
                if (!task.isCancelled() && !task.translationWithdrawn() && !isConsentWithdrawn(config)) {
                    String translationPrompt = buildTranslationPrompt(config.targetLanguage, result.text);
                    result = completeWithFallback(task, endpoint, model, apiKey, translationPrompt,
                            deadlineMs, params, retryRejectedFields);
                } else if (task.translationWithdrawn() && !isConsentWithdrawn(config)) {
                    // Translation consent was withdrawn before the second request: return styled text
                    // without sending a translation request.
                    result = OpenAiCompatibleClient.Result.cancelled();
                }
            }
        } catch (RuntimeException e) {
            // The exception text is not logged: it can echo a header value,
            // and the key must never reach the journal.
            Log.w(TAG, "Post-processing failed unexpectedly");
            result = OpenAiCompatibleClient.Result.error("request failed");
        } finally {
            watchdog.cancel(false);
        }

        if (task.isUserCancelled()) return;

        if (task.timedOut) {
            deliver(task, callback, config, reportSkipped, transcript,
                    null, "timeout");
            return;
        }
        if (result.cancelled) {
            if (task.consentRevoked) {
                deliverSkipped(task, callback, reportSkipped, transcript);
            } else if (task.styledText != null) {
                deliver(task, callback, config, reportSkipped, transcript, task.styledText, null);
            }
            return;
        }
        // The switch can be turned off while the answer is on its way. A result
        // nobody asks for any more must not reach the dictation: the raw
        // transcript goes in instead, and a screen that shows a processed
        // result is told the request was skipped. This is checked before the
        // error, so a failed request after withdrawal is not offered as a
        // result to keep either.
        if (isConsentWithdrawn(config)) {
            deliverSkipped(task, callback, reportSkipped, transcript);
            return;
        }
        deliver(task, callback, config, reportSkipped, transcript,
                result.text, result.error);
    }

    private static boolean usable(String text) {
        return text != null && !text.trim().isEmpty() && !PostProcessingLogic.isFillerOnly(text);
    }

    /**
     * Sends the request, dropping optional fields one group at a time when
     * the server names one it does not accept.
     *
     * <p>Local servers and gateways disagree about {@code reasoning_effort},
     * so a default of "no reasoning" must not turn into a failed dictation on
     * a server that has never heard of the field. A rejected field costs one
     * fast 400 and then the request goes out without it. The second attempt
     * keeps sampling and custom fields; only the third one drops everything.
     */
    private static OpenAiCompatibleClient.Result completeWithFallback(
            Task task, String endpoint, String model, String apiKey,
            String prompt, long deadlineMs, ModelParams params,
            boolean retryRejectedFields) {
        int remaining = remainingTimeoutMs(deadlineMs);
        if (remaining <= 0) return OpenAiCompatibleClient.Result.error("timeout");
        boolean reasoning = params != null;
        boolean optional = params != null;
        OpenAiCompatibleClient.Result result = OpenAiCompatibleClient.complete(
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
            result = OpenAiCompatibleClient.complete(
                    endpoint, model, apiKey, prompt, remaining,
                    params, reasoning, optional, task);
        }
        return result;
    }

    private static int remainingTimeoutMs(long deadlineMs) {
        long left = deadlineMs - System.currentTimeMillis();
        if (left <= 0) return 0;
        return left > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) left;
    }

    /**
     * True when a 400 or 422 most likely complains about a field we added.
     * A wrong model name also returns 400, and retrying it three times would
     * only add delay, so the server's text must mention the field or name no
     * field at all.
     */
    private static boolean mayBeFieldRejection(OpenAiCompatibleClient.Result result,
                                               ModelParams params,
                                               boolean withReasoning,
                                               boolean withOptional) {
        if (result.status != 400 && result.status != 422) return false;
        String detail = result.error == null
                ? "" : result.error.toLowerCase(java.util.Locale.ROOT);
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
                    if (detail.contains(param.name.toLowerCase(java.util.Locale.ROOT))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * True when consent or recipient authorization is no longer valid for this
     * frozen configuration (switch off, consent epoch changed, consents reset,
     * host/model changed, or saved recipient consent missing).
     */
    static boolean isConsentWithdrawn(Config config) {
        if (!config.enabled) return true;
        if (config.app == null) return false;
        if (PostProcessingSettings.getGlobalRevocationEpoch(config.app) != config.revocationEpoch) {
            return true;
        }
        if (config.recipientKey.isEmpty()
                || !config.recipientKey.equals(PostProcessingSettings.recipientKey(config.app))) {
            return true;
        }
        if (config.requiresKeyboardConsent) {
            if (!PostProcessingSettings.isConsentCurrent(config.app, config.consentEpoch)) {
                return true;
            }
            if (!PostProcessingSettings.hasProcessingConsentFor(config.app, config.recipientKey)) {
                return true;
            }
        }
        return false;
    }

    private static void deliverSkipped(Task task, Callback callback,
                                       boolean reportSkipped, String transcript) {
        deliver(task, callback, null, reportSkipped, transcript,
                reportSkipped ? null : transcript,
                reportSkipped ? "disabled" : null);
    }

    /**
     * Hands one result to the main thread.
     *
     * <p>Consent is checked again inside the posted runnable: the switch can
     * be turned off between the worker's check and the moment the callback
     * runs, and a processed answer must not be inserted after that.
     */
    private static void deliver(Task task, Callback callback, Config config,
                                boolean reportSkipped, String transcript,
                                String text, String error) {
        // One result per task: a late answer after a timeout or cancel is dropped.
        if (!task.delivered.compareAndSet(false, true)) return;
        MAIN.post(() -> {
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
                    callback.onResult(styled, TRANSLATION_FAILED);
                    return;
                }
            }
            callback.onResult(text, error);
        });
    }

    /**
     * Fetches the server's model list off the main thread.
     *
     * <p>Same cancellation and timeout contract as {@link #run}: a late answer
     * after a timeout or a screen exit is dropped. No dictation text is sent.
     */
    static Task listModels(Context context, ModelsCallback callback) {
        return listModelsInternal(context, true, callback);
    }

    /**
     * Explicit user-initiated connection check from ConnectionActivity. Runs
     * even while automatic dictation processing is switched off, so users can
     * verify their server and load models before turning processing on.
     */
    static Task listModelsForUserTest(Context context, ModelsCallback callback) {
        return listModelsInternal(context, false, callback);
    }

    private static Task listModelsInternal(Context context, boolean requireConsent,
                                           ModelsCallback callback) {
        Context app = context.getApplicationContext();
        Task task = new Task();
        task.app = requireConsent ? app : null;
        task.consentEpoch = requireConsent ? PostProcessingSettings.getConsentEpoch(app) : 0L;
        EXECUTOR.execute(() -> {
            if (task.isUserCancelled()) return;

            if (requireConsent && !PostProcessingSettings.isConsentCurrent(app, task.consentEpoch)) {
                deliverModels(task, callback, null, "disabled");
                return;
            }

            String endpoint = PostProcessingSettings.getEndpoint(app);
            // Resolve the key for this exact address, not for whatever the
            // settings point at by the time the key is read.
            String apiKey = PostProcessingSettings.getApiKeyFor(app, endpoint);
            int timeoutMs = PostProcessingSettings.getTimeoutMs(app);

            if (PostProcessingSettings.hostOf(endpoint).isEmpty()) {
                deliverModels(task, callback, null, "not configured");
                return;
            }

            ScheduledFuture<?> watchdog = WATCHDOG.schedule(() -> {
                task.timedOut = true;
                deliverModels(task, callback, null, "timeout");
                task.disconnect();
            }, timeoutMs, TimeUnit.MILLISECONDS);
            task.watchdog = watchdog;

            OpenAiCompatibleClient.Models result;
            try {
                result = OpenAiCompatibleClient.listModels(endpoint, apiKey, timeoutMs, task);
            } catch (RuntimeException e) {
                // The exception text is not logged: it can echo a header value.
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
                if (task.consentRevoked) {
                    deliverModels(task, callback, null, "disabled");
                }
                return;
            }
            if (result.error != null) {
                deliverModels(task, callback, null, result.error);
                return;
            }
            if (requireConsent && !PostProcessingSettings.isConsentCurrent(app, task.consentEpoch)) {
                deliverModels(task, callback, null, "disabled");
                return;
            }
            deliverModels(task, callback, result.ids, null);
        });
        return task;
    }

    private static void deliverModels(Task task, ModelsCallback callback,
                                      java.util.List<String> models, String error) {
        if (!task.delivered.compareAndSet(false, true)) return;
        MAIN.post(() -> {
            if (task.isUserCancelled()) return;
            // Consent can change between the worker's check and this runnable:
            // do not apply a list fetched in a consent period that has ended.
            if (task.app != null
                    && !PostProcessingSettings.isConsentCurrent(task.app, task.consentEpoch)) {
                callback.onResult(null, "disabled");
                return;
            }
            callback.onResult(models, error);
        });
    }

    private static ThreadFactory daemonFactory(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * One immutable copy of the settings a request runs with. Endpoint, model
     * and key are otherwise read separately, so a save that fails half way
     * could pair a new address with an old key.
     */
    static final class Config {
        /** Application context, used only to re-check consent on the worker. */
        final Context app;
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
        /** True for background dictation requests requiring keyboard consent. */
        final boolean requiresKeyboardConsent;
        /** Optional per-app style/local rule captured at dictation start. */
        final AppStyleRules.Rule appRule;

        private Config(Context app, boolean enabled, String endpoint, String model,
                       String apiKey, String prompt, int timeoutMs, ModelParams params,
                       long consentEpoch, long revocationEpoch, long translationEpoch,
                       String targetLanguage, String glossaryPrefix,
                       boolean requiresKeyboardConsent) {
            this(app, enabled, endpoint, model, apiKey, prompt, timeoutMs, params,
                    consentEpoch, revocationEpoch, translationEpoch, targetLanguage,
                    glossaryPrefix, requiresKeyboardConsent, null);
        }

        private Config(Context app, boolean enabled, String endpoint, String model,
                       String apiKey, String prompt, int timeoutMs, ModelParams params,
                       long consentEpoch, long revocationEpoch, long translationEpoch,
                       String targetLanguage, String glossaryPrefix,
                       boolean requiresKeyboardConsent, AppStyleRules.Rule appRule) {
            this.app = app;
            this.enabled = enabled;
            this.consentEpoch = consentEpoch;
            this.revocationEpoch = revocationEpoch;
            this.translationEpoch = translationEpoch;
            this.targetLanguage = targetLanguage;
            this.endpoint = endpoint;
            this.model = model;
            this.recipientKey = PostProcessingSettings.recipientKeyFor(endpoint, model);
            this.apiKey = apiKey == null ? "" : apiKey;
            this.prompt = prompt;
            this.glossaryPrefix = glossaryPrefix;
            this.timeoutMs = timeoutMs;
            this.params = params == null ? new ModelParams() : params.copy();
            this.requiresKeyboardConsent = requiresKeyboardConsent;
            this.appRule = appRule;
        }

        /** True when the capture holds enough to send a request. */
        boolean isConfigured() {
            return !PostProcessingSettings.hostOf(endpoint).isEmpty()
                    && !model.isEmpty();
        }

        /** Retry the same dictation with its original language and current connection settings. */
        Config forRetry() {
            return freeze(app, PostProcessingSettings.getTimeoutMs(app), this, this.appRule);
        }

        /**
         * Builds a translation-only retry config for the exact same server,
         * model, consent period, and target language. Returns {@code null} if
         * any of those changed since the dictation started.
         */
        Config forTranslationRetry() {
            if (app == null || !enabled || targetLanguage == null || targetLanguage.isEmpty()) {
                return null;
            }
            if (PostProcessingSettings.getGlobalRevocationEpoch(app) != revocationEpoch) return null;
            if (!PostProcessingSettings.isConsentedTranslationActive(
                    app, consentEpoch, translationEpoch, recipientKey)) {
                return null;
            }
            String curEndpoint = PostProcessingSettings.getEndpoint(app);
            String curModel = PostProcessingSettings.getModel(app);
            if (!endpoint.equals(curEndpoint) || !model.equals(curModel)) return null;
            Config next = new Config(
                    app,
                    true,
                    curEndpoint,
                    curModel,
                    PostProcessingSettings.getApiKeyFor(app, curEndpoint),
                    "",
                    PostProcessingSettings.getTimeoutMs(app),
                    ModelParams.load(app, curEndpoint, curModel),
                    consentEpoch,
                    revocationEpoch,
                    translationEpoch,
                    targetLanguage,
                    "",
                    true);
            return next.isConfigured() ? next : null;
        }

        boolean matchesCurrentServer() {
            if (app == null) return true;
            return endpoint.equals(PostProcessingSettings.getEndpoint(app))
                    && model.equals(PostProcessingSettings.getModel(app))
                    && recipientKey.equals(PostProcessingSettings.recipientKey(app));
        }

        /**
         * Explicit user-initiated test on a synthetic sample phrase from Settings
         * (ProcessingActivity or VariantEditActivity draft test). Does not require
         * background dictation processing to be switched on, but still aborts if
         * consents are reset or the server/model changes in flight.
         */
        static Config forUserTest(Context context, String promptOverride, boolean includeTranslation) {
            Context app = context.getApplicationContext();
            String endpoint = PostProcessingSettings.getEndpoint(app);
            String model = PostProcessingSettings.getModel(app);
            long revocationEpoch = PostProcessingSettings.getGlobalRevocationEpoch(app);
            String language = (includeTranslation && TranslationSettings.available(app))
                    ? TranslationSettings.selected(app) : TranslationSettings.ORIGINAL;
            String prompt = promptOverride != null ? promptOverride : PostProcessingSettings.getPrompt(app);
            return new Config(
                    app,
                    true,
                    endpoint,
                    model,
                    PostProcessingSettings.getApiKeyFor(app, endpoint),
                    prompt,
                    PostProcessingSettings.getTimeoutMs(app),
                    ModelParams.load(app, endpoint, model),
                    0L, revocationEpoch, 0L, language, VariantStore.glossaryPrefix(app), false);
        }

        /**
         * Explicit user-initiated translation inside DialogueActivity. Uses the
         * configured OpenAI-compatible server even when background keyboard
         * post-processing is turned off, and aborts if consents are reset or
         * the recipient changes in flight.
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
                    0L, revocationEpoch, 0L, TranslationSettings.ORIGINAL, "", false);
        }

        /**
         * Explicit user-initiated AI summary / note cleanup inside the local
         * journal (recordings and notes). Uses the configured OpenAI-compatible
         * server even when background keyboard post-processing is turned off,
         * allows a longer timeout for long meeting transcripts, and aborts if
         * consents are reset or the recipient changes in flight.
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
                    VariantStore.glossaryPrefix(app), false);
        }

        static Config freeze(Context context) {
            return freeze(context, PostProcessingSettings.getTimeoutMs(context));
        }

        static Config freeze(Context context, int timeoutMs) {
            return freeze(context, timeoutMs, null, null);
        }

        static Config freeze(Context context, AppStyleRules.Rule appRule) {
            return freeze(context, PostProcessingSettings.getTimeoutMs(context), null, appRule, false);
        }

        static Config freeze(Context context, AppStyleRules.Rule appRule, boolean forceLocal) {
            return freeze(context, PostProcessingSettings.getTimeoutMs(context), null, appRule, forceLocal);
        }

        private static Config freeze(Context context, int timeoutMs, Config retry) {
            return freeze(context, timeoutMs, retry, null, false);
        }

        private static Config freeze(Context context, int timeoutMs, Config retry, AppStyleRules.Rule appRule) {
            return freeze(context, timeoutMs, retry, appRule, false);
        }

        private static Config freeze(Context context, int timeoutMs, Config retry,
                                     AppStyleRules.Rule appRule, boolean forceLocal) {
            Context app = context.getApplicationContext();
            String endpoint = PostProcessingSettings.getEndpoint(app);
            String model = PostProcessingSettings.getModel(app);
            String recipient = PostProcessingSettings.recipientKeyFor(endpoint, model);
            // Read the epochs before the switches: if a toggle, reset, or
            // host/model change occurs in between, the captured epochs are
            // older than current and the request is treated as withdrawn.
            long consentEpoch = PostProcessingSettings.getConsentEpoch(app);
            long revocationEpoch = PostProcessingSettings.getGlobalRevocationEpoch(app);
            boolean enabled = PostProcessingSettings.isEnabled(app)
                    && PostProcessingSettings.hasProcessingConsentFor(app, recipient);
            if (forceLocal || (appRule != null && appRule.isLocal())) {
                enabled = false;
            }
            long translationEpoch = TranslationSettings.epoch(app);
            String language = TranslationSettings.ORIGINAL;
            if (enabled && TranslationSettings.featureEnabled(app)
                    && PostProcessingSettings.hasTranslationConsentFor(app, recipient)) {
                if (retry == null) {
                    language = TranslationSettings.selected(app);
                } else if (translationEpoch == retry.translationEpoch
                        && revocationEpoch == retry.revocationEpoch
                        && recipient.equals(retry.recipientKey)) {
                    language = retry.targetLanguage;
                }
            }
            String prompt = (appRule != null && !appRule.isLocal())
                    ? VariantStore.getPromptForIndex(app, appRule.variantIndex)
                    : PostProcessingSettings.getPrompt(app);
            return new Config(
                    app,
                    enabled,
                    endpoint,
                    model,
                    PostProcessingSettings.getApiKeyFor(app, endpoint),
                    prompt,
                    timeoutMs,
                    ModelParams.load(app, endpoint, model),
                    consentEpoch, revocationEpoch, translationEpoch, language,
                    VariantStore.glossaryPrefix(app), true, appRule);
        }
    }

    static final class Task implements OpenAiCompatibleClient.ConnectionSink {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean delivered = new AtomicBoolean(false);
        private volatile HttpURLConnection connection;
        private volatile ScheduledFuture<?> watchdog;
        private volatile boolean timedOut;
        /** Consent was withdrawn after the queue check, before the body went out. */
        private volatile boolean consentRevoked;
        /** Application context used to re-check consent at the socket boundary. */
        volatile Context app;
        /** Consent period the task belongs to; a later toggle revokes it. */
        volatile long consentEpoch;
        private volatile Config boundConfig;
        private long translationEpoch;
        /** Published only when the style request succeeded and translation is requested. */
        private volatile String styledText;

        void bind(Config config) {
            this.boundConfig = config;
            this.app = config.app;
            this.consentEpoch = config.consentEpoch;
            this.translationEpoch = config.translationEpoch;
        }

        private boolean translationWithdrawn() {
            if (styledText == null || app == null) return false;
            Config cfg = boundConfig;
            if (cfg != null && !cfg.requiresKeyboardConsent) {
                return false;
            }
            String recipient = cfg != null ? cfg.recipientKey : "";
            return !TranslationSettings.featureEnabled(app)
                    || TranslationSettings.epoch(app) != translationEpoch
                    || !PostProcessingSettings.hasTranslationConsentFor(app, recipient);
        }

        @Override
        public void onOpen(HttpURLConnection opened) {
            connection = opened;
            // Last point before the request body is written: the switch can be
            // turned off and back on while the settings are read or the key is
            // decrypted, so compare the consent period and recipient.
            if (isCancelled()) disconnect();
        }

        @Override
        public boolean isCancelled() {
            // Also true after a timeout: the request must stop, but the caller
            // still gets a timeout callback.
            if (cancelled.get() || timedOut || consentRevoked) return true;
            // Consent can be withdrawn after onOpen and before the body or the
            // response: re-read it at every point the client asks whether it
            // may continue. A toggle off/on, reset, or recipient change ends it.
            Config cfg = boundConfig;
            if (cfg != null) {
                if (isConsentWithdrawn(cfg)) {
                    consentRevoked = true;
                    return true;
                }
            } else if (app != null && !PostProcessingSettings.isConsentCurrent(app, consentEpoch)) {
                consentRevoked = true;
                return true;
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

        private void disconnect() {
            HttpURLConnection c = connection;
            if (c != null) {
                OpenAiCompatibleClient.abortAsync(c);
            }
        }
    }
}
