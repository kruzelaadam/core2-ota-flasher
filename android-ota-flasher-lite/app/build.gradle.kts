import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val movesenseJniDir = layout.buildDirectory.dir("generated/movesenseJni")

// Suunto firmware catalog key (same key the stock app ships), from the gitignored local.properties.
val localProperties =
    Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.isFile) f.inputStream().use { load(it) }
    }

fun localOrEnv(name: String): String =
    (localProperties.getProperty(name) ?: System.getenv(name) ?: "").replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "cz.core2otalite"
    compileSdk = 35

    defaultConfig {
        // Own id: installs next to Suunto Core 2 Flasher II (cz.core2flash).
        applicationId = "cz.core2otalite"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        buildConfigField("String", "SUUNTO_APPKEY", "\"${localOrEnv("SUUNTO_APPKEY")}\"")
        // Public Google Drive folder with the modified firmware releases, from the gitignored local.properties.
        buildConfigField("String", "DRIVE_FOLDER_ID", "\"${localOrEnv("DRIVE_FOLDER_ID")}\"")
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs {
            useLegacyPackaging = false
            // The AAR's libmds.so is repackaged as libmds_movesense.so so MdsEngine
            // decides at runtime which engine is loaded (the Suunto app's one is needed).
            excludes += "**/libmds.so"
        }
    }
    sourceSets["main"].jniLibs.srcDir(movesenseJniDir)
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

val extractMovesenseMds by tasks.registering(Copy::class) {
    from(zipTree("libs/mdslib-3.33.7-release.aar")) {
        include("jni/arm64-v8a/libmds.so", "jni/armeabi-v7a/libmds.so")
        eachFile {
            relativePath = org.gradle.api.file.RelativePath(true, relativePath.segments[1], "libmds_movesense.so")
        }
    }
    includeEmptyDirs = false
    into(movesenseJniDir)
}

tasks.named("preBuild") { dependsOn(extractMovesenseMds) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Movesense MDS Java layer; the native engine is chosen at runtime by MdsEngine.
    implementation(files("libs/mdslib-3.33.7-release.aar"))
    // Same mcumgr DFU flow the Suunto app runs for the Bluetooth (type 3) image.
    implementation("no.nordicsemi.android:mcumgr-ble:2.2.2")
    implementation("com.polidea.rxandroidble2:rxandroidble:1.10.2")
    implementation("io.reactivex.rxjava2:rxandroid:2.1.1")
    implementation("io.reactivex.rxjava2:rxjava:2.2.8")

    testImplementation("junit:junit:4.13.2")
    // android.jar only ships org.json stubs; the package engine parses JSON in JVM tests.
    testImplementation("org.json:json:20240303")
}
