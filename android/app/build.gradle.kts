plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// Firebase (push through the relay) needs the project's google-services.json, which is kept
// out of the repository. Without it the app builds without push.
// The file must also list this app id (a file made for another id would fail the build).
val googleServices = file("google-services.json")
if (googleServices.exists() && googleServices.readText().contains("\"be.libreit.tern\"")) {
    apply(plugin = "com.google.gms.google-services")
} else if (googleServices.exists()) {
    logger.warn("google-services.json has no Android app be.libreit.tern: building without push")
}

android {
    namespace = "dev.tern.beta"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig {
        applicationId = "be.libreit.tern"
        minSdk = 26
        targetSdk = 37
        versionCode = 2028
        versionName = "0.2.28"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The push relay this build uses by default (Settings › Notifications can change it).
        val relay = (project.findProperty("ternPushRelay") as String?) ?: System.getenv("TERN_PUSH_RELAY") ?: ""
        buildConfigField("String", "PUSH_RELAY", "\"$relay\"")
    }
    signingConfigs {
        // CI passes the release key through the environment; locally the test key is used.
        create("release") {
            val store = System.getenv("TERN_KEYSTORE") ?: "${System.getProperty("user.home")}/Android/tern-test.jks"
            storeFile = file(store)
            storePassword = System.getenv("TERN_KEYSTORE_PASSWORD")
                ?: file("${System.getProperty("user.home")}/Android/tern-test.pass").takeIf { it.exists() }?.readText()?.trim()
            keyAlias = System.getenv("TERN_KEY_ALIAS") ?: "tern-test"
            keyPassword = System.getenv("TERN_KEY_PASSWORD") ?: storePassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // CI builds unsigned (TERN_UNSIGNED=1) and signs with apksigner, like the Tauri APK.
            if (System.getenv("TERN_UNSIGNED") != "1") signingConfig = signingConfigs.getByName("release")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // BouncyCastle's jars each carry these (the licence is MIT; OSGi manifests aren't used).
        resources.excludes += "/META-INF/LICENSE.md"
        resources.excludes += "/META-INF/versions/*/OSGI-INF/MANIFEST.MF"
    }
}

kotlin { jvmToolchain(17) }

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    implementation(project(":core"))
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-process:2.11.1")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("androidx.biometric:biometric:1.4.0")
    // Brand logos (BIMI) are SVG only (approved 2026-12-21).
    implementation("com.caverock:androidsvg-aar:1.4")
    implementation(platform("com.google.firebase:firebase-bom:35.2.0"))
    implementation("com.google.firebase:firebase-messaging")
    testImplementation(kotlin("test"))
}
