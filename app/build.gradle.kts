plugins {
    id("com.android.application")
}

// ABIs to build native code for. Releases ship arm64 only; pass e.g.
// -PtargetAbis=x86_64 (comma-separated) to run on an x86_64 emulator.
val targetAbis = (project.findProperty("targetAbis") as String? ?: "arm64-v8a")
    .split(",").map { it.trim() }.filter { it.isNotEmpty() }

android {
    namespace = "dev.voxflow.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.voxflow.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 94
        versionName = "0.41.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += targetAbis
        }
    }

    signingConfigs {
        create("release") {
            val ksFile = rootProject.file("release.keystore")
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("STORE_PASS") ?: "password"
                keyAlias = System.getenv("KEY_ALIAS") ?: "release"
                keyPassword = System.getenv("KEY_PASS") ?: "password"
            }
        }
    }

    buildTypes {
        debug {
            // Installs next to the original app; the label and the package
            // also make it clear which keyboard is the test build.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // R8 drops the unused parts of Material/AppCompat. Native code
            // calls back into Java by name; proguard-rules.pro keeps those.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // A real release uses release.keystore. The explicit property lets a
            // local check build a minified APK with the debug key when that file
            // is absent; it must never be used for distribution.
            val debugSignedRelease =
                providers.gradleProperty("releaseWithDebugKey").orNull == "true"
            val signingName = if (debugSignedRelease) "debug" else "release"
            signingConfig = signingConfigs.getByName(signingName)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    androidResources {
        localeFilters += listOf("en", "ru")
    }

    lint {
        abortOnError = true
        // RustInputMethodService inflates shared layouts inside a non-AppCompat
        // Service where framework ImageView/ImageButton ignore app:tint, while
        // android:tint works natively across both Activity and IME on minSdk 26+.
        disable += "UseAppTint"
    }

    // Source sets — the Rust-built .so files land in jniLibs via cargo-ndk
    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }

    packaging {
        jniLibs {
            excludes += "**/libonnxruntime4j_jni.so"
            useLegacyPackaging = false          // extractNativeLibs=false (16KB safe)
            // Already stripped of debug info by cargoNdkBuild; AGP's stripping
            // would also remove the function names native crash traces show.
            keepDebugSymbols += "**/*.so"
        }
    }

}

dependencies {
    // VoxFlow uses the native C API through Rust.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    // Material Components (Material 3 / Material You). Pulls in AppCompat.
    implementation("com.google.android.material:material:1.12.0")

    // Native Markdown rendering (CommonMark + GFM tables, strikethrough, task lists)
    // directly into Android TextView Spannables without WebView.
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-tasklist:4.6.2")

    // Storage Access Framework helper for mirroring .md files into a user-picked folder.
    implementation("androidx.documentfile:documentfile:1.0.1")

    // Material/AppCompat transitively pull the legacy kotlin-stdlib-jdk7/jdk8:1.6.21
    // (via kotlinx-coroutines-android), whose classes were folded into
    // kotlin-stdlib in Kotlin 1.8 — causing duplicate-class build failures.
    // Align them with the resolved kotlin-stdlib (1.8.22), where they are empty
    // stubs. See https://kotlinlang.org/docs/whatsnew18.html#kotlin-stdlib
    constraints {
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.22")
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22")
    }

    // JVM tests for the pure post-processing logic and HTTP client. The real
    // org.json replaces Android's stub, which throws in local unit tests.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    // On-device smoke tests. Only test code depends on these; the app APK
    // gains nothing and the feature itself still uses HttpURLConnection and
    // org.json without new runtime dependencies.
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
}

// Markwon transitively pulls legacy org.jetbrains:annotations-java5:15.0 which
// duplicates classes already present in org.jetbrains:annotations.
configurations.configureEach {
    exclude(group = "org.jetbrains", module = "annotations-java5")
}

// ---------------------------------------------------------------------------
// Rust / cargo-ndk build task
// ---------------------------------------------------------------------------

val cargoNdkBuild by tasks.registering(Exec::class) {
    description = "Build Rust native code via cargo-ndk"
    group = "build"

    workingDir = rootProject.projectDir   // Cargo.toml lives at project root

    // Detect NDK path from local.properties or env
    val ndkDir = project.findProperty("ndk.dir")?.toString()
        ?: System.getenv("ANDROID_NDK_HOME")
        ?: System.getenv("ANDROID_NDK")
        ?: android.ndkDirectory.absolutePath

    environment("ANDROID_NDK_HOME", ndkDir)
    // transcribe-cpp-sys builds its C++ core through CMake, whose Android
    // platform detection needs one of these (ANDROID_NDK_HOME is not enough).
    environment("ANDROID_NDK_ROOT", ndkDir)
    environment("ANDROID_NDK", ndkDir)
    // ggml cannot autodetect the CPU when cross-compiling and falls back to
    // baseline armv8-a, losing the dotprod/fp16 kernels its quantized matmuls
    // rely on (several times slower). armv8.2-a+dotprod+fp16 is supported by
    // arm64 phones from ~2018 on; the engine refuses older CPUs with a clear
    // error at load (see check_cpu_features in src/engine.rs) instead of
    // crashing mid-inference.
    if ("arm64-v8a" in targetAbis) {
        environment("TRANSCRIBE_CMAKE_ARGS", "-DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16")
    }

    val jniLibsDir = project.file("src/main/jniLibs")

    commandLine(
        listOf("cargo", "ndk") +
            targetAbis.flatMap { listOf("-t", it) } +
            listOf("-o", jniLibsDir.absolutePath, "build", "--release")
    )

    // Copy libc++_shared.so from NDK (needed because Rust links against it
    // dynamically), then drop the debug info from both libraries: the NDK's
    // libc++ alone carries 7.5 MB of it. The symbol tables stay, so native crash
    // traces keep their function names. Stripped here with the NDK's own tool,
    // not by AGP, whose stripping quietly does nothing when it doesn't find the
    // NDK it expects; builds must come out the same everywhere.
    doLast {
        val ndkPath = environment["ANDROID_NDK_HOME"] as String
        val triples = mapOf("arm64-v8a" to "aarch64-linux-android", "x86_64" to "x86_64-linux-android")
        // The NDK names its prebuilt folder after the build host. Releases are
        // built on Linux; a macOS checkout has darwin-x86_64
        // even on Apple Silicon. Pick whichever exists instead of hardcoding.
        val prebuiltHost = listOf("linux-x86_64", "darwin-x86_64", "darwin-aarch64")
            .firstOrNull { file("$ndkPath/toolchains/llvm/prebuilt/$it").isDirectory }
            ?: throw GradleException("No NDK prebuilt toolchain under: $ndkPath/toolchains/llvm/prebuilt")
        val llvmStrip = file("$ndkPath/toolchains/llvm/prebuilt/$prebuiltHost/bin/llvm-strip")
        if (!llvmStrip.exists()) {
            throw GradleException("llvm-strip not found in NDK at: ${llvmStrip.absolutePath}")
        }
        targetAbis.forEach { abi ->
            val triple = triples[abi] ?: throw GradleException("Unsupported ABI: $abi")
            val libcpp = file("$ndkPath/toolchains/llvm/prebuilt/$prebuiltHost/sysroot/usr/lib/$triple/libc++_shared.so")
            if (!libcpp.exists()) {
                throw GradleException("libc++_shared.so not found in NDK at: ${libcpp.absolutePath}")
            }
            val destDir = File(jniLibsDir, abi)
            destDir.mkdirs()
            libcpp.copyTo(File(destDir, "libc++_shared.so"), overwrite = true)
            println("Copied libc++_shared.so ($abi) from NDK")

            destDir.listFiles { f -> f.name.endsWith(".so") }!!.forEach { lib ->
                val exitCode = ProcessBuilder(llvmStrip.absolutePath, "--strip-debug", lib.absolutePath)
                    .inheritIO()
                    .start()
                    .waitFor()
                if (exitCode != 0) {
                    throw GradleException("llvm-strip failed on ${lib.name} (exit code $exitCode)")
                }
            }
        }
    }

    outputs.dir(jniLibsDir)
    // Always let Cargo check freshness (including CARGO_PROFILE_*, RUSTFLAGS
    // and toolchain changes); wiring to merge*JniLibFolders keeps pure JVM
    // unit tests and lint free of native builds, while a single Gradle
    // invocation like `:app:assembleRelease :app:bundleRelease` runs this once.
    outputs.upToDateWhen { false }
}

// Wire the cargo-ndk build into JNI packaging tasks so pure JVM unit tests and
// lint do not pay for a native rebuild, while every APK/AAB build stays fresh.
tasks.matching {
    it.name == "mergeDebugJniLibFolders" || it.name == "mergeReleaseJniLibFolders"
}.configureEach {
    dependsOn(cargoNdkBuild)
}
