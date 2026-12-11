// AGP 9 compiles Kotlin itself (built-in Kotlin), so the kotlin-android plugin is not applied.
// The Compose compiler plugin also brings the Kotlin Gradle plugin at the catalog's `kotlin`
// version, which takes precedence over the older one AGP depends on.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.roborazzi)
}

val sherpaAar = file("libs/sherpa-onnx.aar")
if (!sherpaAar.exists()) {
    logger.warn("app/libs/sherpa-onnx.aar is missing: run scripts/fetch-sherpa-onnx.sh before building the app.")
}

// Stable signing (issue #15). Android only installs an update when it is signed with the same key
// as the installed app, so CI signs every build (debug and release) with one long-lived key.
// Each value is read from a Gradle property or, failing that, an environment variable of the same
// name. Use an absolute path for the keystore. See CONTRIBUTING.md, "Signing".
val signingKeys = listOf(
    "TRAVELGUIDE_KEYSTORE_FILE",
    "TRAVELGUIDE_KEYSTORE_PASSWORD",
    "TRAVELGUIDE_KEY_ALIAS",
    "TRAVELGUIDE_KEY_PASSWORD",
)
val signing: Map<String, String> = signingKeys.mapNotNull { key ->
    (providers.gradleProperty(key).orNull ?: providers.environmentVariable(key).orNull)
        ?.takeIf { it.isNotBlank() }
        ?.let { key to it }
}.toMap()
val hasStableSigning = signing.size == signingKeys.size
if (!hasStableSigning) {
    logger.warn(
        "No stable signing key (TRAVELGUIDE_KEYSTORE_FILE etc.): debug builds use the default debug key " +
            "and release builds are unsigned. Builds signed with different keys don't install over each other.",
    )
}

android {
    namespace = "io.github.atrejoe.travelguide"
    compileSdk = 37
    // Compose 1.13 (BOM 2026.12) compiles against Android 37.1 or later. Only what the app is
    // compiled against: targetSdk, the runtime behaviour it opts in to, stays 37.
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "io.github.atrejoe.travelguide"
        minSdk = 26
        targetSdk = 37
        // CI passes a time-based versionCode (minutes since 2026-01-01 UTC) so it only ever goes up:
        // Android refuses to install a lower versionCode over a higher one.
        versionCode = (findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        // The base version lives in gradle.properties (appVersion); CI adds a -prN.run / -dev.run suffix.
        versionName = (findProperty("versionName") as String?) ?: (findProperty("appVersion") as String?) ?: "0.0.0"

        // Opt-in crash reports (issue #56): the project's Sentry DSN, the same for every user. Without
        // it (forks, local builds) the app never reports. A Gradle property or environment variable.
        val sentryDsn = (providers.gradleProperty("SENTRY_DSN").orNull ?: providers.environmentVariable("SENTRY_DSN").orNull).orEmpty().trim()
        buildConfigField("String", "SENTRY_DSN", "\"$sentryDsn\"")

        ndk {
            // Keeps the APK small: virtually all current phones are arm64; x86_64 is for emulators.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        // The on-device storyteller (issue #51): llama.cpp, phones only.
        externalNativeBuild {
            cmake {
                abiFilters("arm64-v8a")
                // Optimised, with debug info for readable native crash reports (issue #56); the APK
                // itself gets the stripped libraries.
                arguments += "-DCMAKE_BUILD_TYPE=RelWithDebInfo"
            }
        }
    }

    signingConfigs {
        if (hasStableSigning) {
            create("stable") {
                storeFile = file(signing.getValue("TRAVELGUIDE_KEYSTORE_FILE"))
                storePassword = signing.getValue("TRAVELGUIDE_KEYSTORE_PASSWORD")
                keyAlias = signing.getValue("TRAVELGUIDE_KEY_ALIAS")
                keyPassword = signing.getValue("TRAVELGUIDE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        if (hasStableSigning) {
            getByName("debug") {
                signingConfig = signingConfigs.getByName("stable")
            }
        }
        release {
            if (hasStableSigning) {
                signingConfig = signingConfigs.getByName("stable")
            }
            isMinifyEnabled = false
            // Google Play shows native crashes (llama.cpp) with function names from these symbols,
            // which the app bundle carries; the APKs Play delivers leave them out.
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    // Built-in Kotlin takes its JVM target from targetCompatibility.
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // llama.cpp loads the best of its CPU variants from files at runtime, so they must be
        // unpacked on install.
        jniLibs.useLegacyPackaging = true
    }

    testOptions {
        // Robolectric needs the merged resources and manifest for the screenshot tests.
        unitTests.isIncludeAndroidResources = true
    }

    // The app switches its language at runtime (issue #92), so a bundle must carry every language.
    bundle {
        language {
            enableSplit = false
        }
    }

    lint {
        // CI runs lintDebug on every app change; no need to repeat it for release builds.
        checkReleaseBuilds = false
        // Print findings in the build log so they are visible without downloading the report.
        textReport = true
        textOutput = File("stdout")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(files("libs/sherpa-onnx.aar"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.media)
    // Only to know when Android Auto is connected (issue #94).
    implementation(libs.androidx.car.app)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.osmdroid)
    implementation(libs.mlkit.genai.prompt)
    implementation(libs.mlkit.translate)
    implementation(libs.sentry.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    debugImplementation(libs.compose.ui.tooling)

    // Screenshots of the main screens, rendered on the JVM: ./gradlew :app:recordRoborazziDebug
    testImplementation(libs.junit4)
    testImplementation(libs.androidx.test.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}
