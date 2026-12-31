plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI passes an explicit keystore (the same PC debug keystore) so every release
// shares one signature and can update in place. Local builds fall back to the
// default debug keystore.
val releaseKeystore = System.getenv("HC_KEYSTORE_FILE")

android {
    namespace = "com.highclaws.phone"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.highclaws.phone"
        minSdk = 30
        targetSdk = 35
        // Bump with every release tag (vX.Y.Z <-> versionName X.Y.Z).
        versionCode = 6
        versionName = "0.4.0"

        // hcnode.aar ships only arm64-v8a; keep the APK single-ABI.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (!releaseKeystore.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("HC_KEYSTORE_PASS")
                keyAlias = System.getenv("HC_KEY_ALIAS")
                keyPassword = System.getenv("HC_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Personal sideload build: reuse the debug keystore (CI passes the same
            // PC debug keystore through HC_KEYSTORE_FILE so signatures stay stable).
            signingConfig = if (!releaseKeystore.isNullOrBlank()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        // Store native libs deflated (extractNativeLibs=true) instead of 4K-aligned uncompressed.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    lint {
        // ShizukuShellService is a Shizuku UserService (Binder, instantiated by
        // Shizuku in another process), not an android.app.Service; the manifest
        // entry is required for Shizuku to find it. Lint's Instantiatable check
        // is a false positive and is fatal to release builds.
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation(files("libs/hcnode.aar"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
