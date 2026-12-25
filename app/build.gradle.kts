// Module build file — the analog of this module's pom.xml.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.samikrc.smsrelay"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.samikrc.smsrelay"
        minSdk = 31       // Android 12+, per spec §6.1
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        // Only the debug build matters for personal sideloading; release
        // is declared minimally so the project is complete.
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlinOptions {
        jvmTarget = "21"
    }

    buildFeatures {
        compose = true
    }
}

// Name APKs after the app instead of the default "app-<type>.apk",
// e.g. smsrelay-debug.apk / smsrelay-release.apk.
// NOTE: outputFileName is not on the public VariantOutput interface in AGP 8.x,
// so this casts to AGP's internal implementation. If AGP ever moves it, the
// build fails loudly here — the fix is to re-check the current Variant API.
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            (output as com.android.build.api.variant.impl.VariantOutputImpl)
                .outputFileName
                .set("smsrelay-${variant.buildType}.apk")
        }
    }
}

dependencies {
    // Compose BOM — like a Maven BOM import: one version aligns all Compose artifacts.
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    // Settings + window-state persistence (replaces SharedPreferences; type-safe, async)
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // JSON encoding for the relay history file
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Unit tests (JUnit 4 — the JUnit equivalent you know)
    testImplementation("junit:junit:4.13.2")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
