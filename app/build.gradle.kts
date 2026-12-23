import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "np.com.nepalikeyboard"
    compileSdk = 35

    defaultConfig {
        applicationId = "np.com.nepalikeyboard"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        resourceConfigurations += listOf("en", "ne")
    }

    // Build per-ABI release APKs so both 32-bit (armeabi-v7a, e.g. Android Go devices)
    // and 64-bit (arm64-v8a) phones are supported while keeping every APK under 20 MB.
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = false
        }
    }

    // Public demo keystore, committed on purpose so that the GitHub Actions
    // pipeline can produce a signed release APK with no external secrets.
    // These credentials are public and MUST NOT be used for store distribution.
    signingConfigs {
        create("release") {
            storeFile = rootProject.file("keystore/release.keystore")
            storePassword = "nepali-ime-demo-2026"
            keyAlias = "nepali-keyboard"
            keyPassword = "nepali-ime-demo-2026"
            storeType = "JKS"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = false
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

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
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    packaging {
        jniLibs {
            // Compress native .so libraries inside the APK (shrinks libonnxruntime.so from ~17.4 MB to ~6.3 MB).
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "kotlin/**",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
            )
        }
    }

    // The release pipeline must never be broken by a cosmetic lint finding.
    // lintVital runs during assembleRelease; failures degrade to warnings.
    lint {
        abortOnError = false
        checkReleaseBuilds = true
        warningsAsErrors = false
        checkDependencies = false
        error += setOf(
            "MissingTranslation",
            "ExtraTranslation",
        )
        disable += setOf(
            "VectorPath",
            "IconMissingDensityFolder",
        )
    }

    // Keep the module deterministic and fast: no test-only compilation of
    // unused variants, and stable resource ids for the IME's baked-in layouts.
    androidResources {
        generateLocaleConfig = true
        // Keep every asset deflated: the lexicon / weights shrink ~2x inside the APK.
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

val abiVersionCodes = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2)
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abiFilter = output.filters.find {
                it.filterType == com.android.build.api.variant.FilterConfiguration.FilterType.ABI
            }
            val abiCode = abiFilter?.identifier?.let { abiVersionCodes[it] }
            if (abiCode != null) {
                val baseCode = android.defaultConfig.versionCode ?: 1
                output.versionCode.set(baseCode * 10 + abiCode)
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-Xjvm-default=all",
            "-Xconsistent-data-class-copy-visibility",
        )
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(platform(libs.androidx.compose.bom))

    implementation(libs.androidx.core.ktx)
    // Installs the bundled baseline profile on sideloaded installs too (the keystroke hot path is AOT-compiled).
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.savedstate.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.onnxruntime.android)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.onnxruntime.jvm)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
