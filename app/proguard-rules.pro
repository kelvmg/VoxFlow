# The Rust code (src/*.rs) calls these methods back by name over JNI, which
# R8 can't see: they must be neither removed, renamed nor changed in
# signature. (Native methods and their classes are kept by the default rules.)
# Match on the name only: a changed argument list must not silently drop a
# callback the native layer still calls.
-keepclassmembers class dev.voxflow.app.** {
    void onStatusUpdate(...);
    void onAudioLevel(...);
    void onAutoStop(...);
    void onTextTranscribed(...);
    void onTranscriptionFinished(...);
    void onPartialText(...);
    void onStreamingResult(...);
    void onBenchmarkResult(...);
    void onSubtitleText(...);
    void onReadyForSpeech(...);
    void onBeginningOfSpeech(...);
    void onEndOfSpeech(...);
    void onRmsChanged(...);
    void onResults(...);
    void onError(...);
}

# Shrink and optimize, but keep class and method names, so stack traces in
# bug reports stay readable (obfuscating would save only about 50 KB). Exact
# line numbers need the build's mapping.txt; building the release tag again
# reproduces it.
-dontobfuscate

# The ordinary GigaAM v4 engine asks Java for the packaged ONNX Runtime path.
-keep class dev.voxflow.app.StreamingSettings {
    static java.lang.String runtimePath(android.content.Context);
}
