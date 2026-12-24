import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File

plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
}

val resolvedVersionName: String =
    (project.findProperty("appVersionName") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv("APP_VERSION_NAME")?.trim()?.takeIf { it.isNotEmpty() }
        ?: "1.0.0"

val resolvedVersionCode: Int =
    (project.findProperty("appVersionCode") as? String)?.trim()?.toIntOrNull()
        ?: System.getenv("APP_VERSION_CODE")?.trim()?.toIntOrNull()
        ?: 10000

val releaseKeystorePath: String? =
    ((project.findProperty("androidKeystorePath") as? String) ?: System.getenv("ANDROID_KEYSTORE_PATH"))
        ?.trim()?.takeIf { it.isNotEmpty() }
val releaseKeystorePassword: String? =
    ((project.findProperty("androidKeystorePassword") as? String) ?: System.getenv("ANDROID_KEYSTORE_PASSWORD"))
        ?.takeIf { it.isNotEmpty() }
val releaseKeyAlias: String? =
    ((project.findProperty("androidKeyAlias") as? String) ?: System.getenv("ANDROID_KEY_ALIAS"))
        ?.trim()?.takeIf { it.isNotEmpty() }
val releaseKeyPassword: String? =
    ((project.findProperty("androidKeyPassword") as? String) ?: System.getenv("ANDROID_KEY_PASSWORD"))
        ?.takeIf { it.isNotEmpty() }

val hasReleaseSigning: Boolean =
    releaseKeystorePath != null &&
        File(releaseKeystorePath).isFile &&
        releaseKeystorePassword != null &&
        releaseKeyAlias != null &&
        releaseKeyPassword != null

android {
    namespace = "com.gcoffland.obdpublisher"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.gcoffland.obdpublisher"
        minSdk = 31
        targetSdk = 36
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Omit Google Play encrypted dependency block for clean open-source / GrapheneOS builds
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = File(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Core AndroidX & Material 3 (Zero Google Play Services)
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("com.google.android.material:material:1.14.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // Room SQLite Store-and-Forward Queue
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    // Eclipse Paho MQTTv3 (supports wss:// + custom mTLS SSLSocketFactory)
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")

    // Unit Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
