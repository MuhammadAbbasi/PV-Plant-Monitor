plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.google.services)
}

android {
    namespace = "com.example.pvmonitor"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.pvmonitor"
        minSdk = 26
        targetSdk = 35
        versionCode = 27
        versionName = "1.13.1"
    }
    // Keystore and passwords live outside the repo; see README.md. Without them the release APK is unsigned.
    val ksPath = System.getenv("GET_KS_PATH")
    if (ksPath != null) signingConfigs.create("release") {
        storeFile = file(ksPath)
        storePassword = System.getenv("GET_KS_PASS")
        keyAlias = System.getenv("GET_KEY_ALIAS")
        keyPassword = System.getenv("GET_KEY_PASS")
        // All three schemes: v2 alone is valid from Android 7, but some phone makers' installers and scanners want v1 or v3 too.
        enableV1Signing = true
        enableV2Signing = true
        enableV3Signing = true
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.core)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.okhttp)
    implementation(libs.serialization.json)
    implementation(libs.coroutines.android)
    implementation(libs.security.crypto)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    testImplementation(libs.junit)
}
