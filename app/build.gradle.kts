import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI passes the tag in VERSION_NAME ("v1.2.3" or "1.2.3"), local builds get the fallback
val appVersionName: String =
    (System.getenv("VERSION_NAME") ?: "").trim().removePrefix("v").ifBlank { "0.1.0" }

// 1.2.3 -> 10203, minor and patch max out at 99
val appVersionCode: Int =
    appVersionName.substringBefore('-').split('.')
        .mapNotNull { it.toIntOrNull() }
        .takeIf { it.size == 3 }
        ?.let { (major, minor, patch) -> major * 10_000 + minor * 100 + patch }
        ?.takeIf { it > 0 }
        ?: 1

// release key from the environment (CI), local builds fall back to the debug key
val releaseKeystorePath: String? = System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }

android {
    namespace = "app.meetingcatcher"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.meetingcatcher"
        minSdk = 34 // named regex groups (Matcher.start(name)) need API 34
        // Pinned: Android 17 holds back code-like SMS from apps targeting 37.
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseKeystorePath != null) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        // separate app id, so on-device tests never touch the real install's data
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":parser"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation(kotlin("test"))
    // 1.7 / 3.7: the first test libraries that work on Android 16 (API 36).
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.05.01"))
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
