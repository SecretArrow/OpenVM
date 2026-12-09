import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// OpenVM Android application module. All toolchain pins come from SPEC.md section 2.

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.openvm.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.openvm.app"
        minSdk = 26
        targetSdk = 35
        // CI contract (SPEC.md section 2): the release workflow injects the version via
        // -Popenvm.versionCode=<run number> -Popenvm.versionName=<version>; local/CI
        // builds without the properties fall back to the defaults below.
        versionCode = (findProperty("openvm.versionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (findProperty("openvm.versionName") as String?) ?: "0.1.0"
    }

    signingConfigs {
        // CI contract (SPEC.md section 2): CI decodes the release keystore to a temp file
        // and exports KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD. The
        // "release" signing config is only created when KEYSTORE_FILE is set, so the
        // buildTypes.release block below can fall back to debug signing otherwise.
        if (!System.getenv("KEYSTORE_FILE").isNullOrBlank()) {
            create("release") {
                storeFile = file(requireNotNull(System.getenv("KEYSTORE_FILE")))
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (signingConfigs.findByName("release") != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    // CI contract (SPEC.md section 2, revised): the app ships no native libraries, so
    // AGP emits the universal split only (per-ABI splits would be identical); the signed
    // artifacts are android/app/build/outputs/apk/universal/release/app-universal-release.apk
    // plus the base app-release.apk. reset() MUST come before isEnable (it resets enable).
    splits {
        abi {
            reset()
            isEnable = true
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = true
        }
    }

    // WebAppHost.serveRange() reads the distro image through AssetFileDescriptor,
    // which only works for STORED (uncompressed) APK entries: a DEFLATE-compressed
    // erofs/wasm entry makes assets.openFd() throw FileNotFoundException, so every
    // Range request falls through to the plain AssetsPathHandler (HTTP 200, no
    // Content-Range) and unkernel's disk reader hard-fails with "server does not
    // support Range requests" — the VM never boots on device.
    androidResources {
        noCompress += listOf("erofs", "wasm")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            // Robolectric needs the merged resources; the engine bridge tests rely on
            // JVM-friendly behavior of android.jar stubs (see SPEC.md section 3).
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            all { test ->
                // CI diagnostics: show exactly which test class hangs (e.g. a silent
                // Robolectric android-all fetch) instead of 45 min of dead air.
                test.testLogging {
                    events("started", "passed", "failed", "skipped")
                    setExceptionFormat("full")
                }
            }
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        abortOnError = true
        disable += "GradleDependency"
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    // Compose (versions managed by the BOM pinned in SPEC.md section 2).
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material3:material3")

    // Activity / platform glue.
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    // viewModel() composable + AndroidViewModel CreationExtras factory (settings).
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    // WebViewAssetLoader host for the bundled terminal web UI (used by the web host agent).
    implementation("androidx.webkit:webkit:1.12.1")

    // Settings persistence (mirrors the engine config keys in SPEC.md section 2).
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Coroutines for the engine bridge StateFlow/SharedFlow contract.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // JVM unit tests (SPEC.md section 3: no emulator on CI; Robolectric only for the
    // notification channel test).
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    // Robolectric fetches android-all-instrumented at RUNTIME from Maven Central;
    // when Central is rate-limiting (HTTP 429) the fetch crashes every test. Adding
    // the artifact as a normal Gradle dependency makes the Gradle resolution (with
    // its own retry + the shared CI cache) supply the jar through the classpath
    // instead of Robolectric's own one-shot HttpURLConnection fetch.
    // Version pin: NotificationsChannelsTest runs @Config(sdk = [34]) → Robolectric
    // 4.14.1 maps SDK 34 to android-all-instrumented 14-robolectric-10818077-i7.
    testImplementation("org.robolectric:android-all-instrumented:14-robolectric-10818077-i7")
}
