import java.util.Properties
import java.io.FileInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties()
if (keystorePropsFile.exists()) {
    keystoreProps.load(FileInputStream(keystorePropsFile))
}

android {
    namespace = "com.example.floatingvolume"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.floatingvolume"
        minSdk = 26
        targetSdk = 34
        versionCode = 14
        versionName = "3.2"
    }

    signingConfigs {
        create("release") {
            val envPath = System.getenv("RELEASE_KEYSTORE_PATH")
                ?: System.getenv("ANDROID_KEYSTORE_PATH")
            val propPath = keystoreProps.getProperty("storeFile")
            val resolvedPath = envPath ?: propPath ?: "release.p12"
            val candidateFile = if (resolvedPath.startsWith("/")) file(resolvedPath) else project.file(resolvedPath)

            if (candidateFile.exists()) {
                storeFile = candidateFile
                storeType = "PKCS12"
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                    ?: System.getenv("ANDROID_KEYSTORE_PASSWORD")
                    ?: keystoreProps.getProperty("storePassword")
                    ?: "floatingvolume"
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                    ?: System.getenv("ANDROID_KEY_ALIAS")
                    ?: keystoreProps.getProperty("keyAlias")
                    ?: "floatingvolume"
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
                    ?: System.getenv("ANDROID_KEY_PASSWORD")
                    ?: keystoreProps.getProperty("keyPassword")
                    ?: "floatingvolume"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val releaseConfig = signingConfigs.getByName("release")
            signingConfig = if (releaseConfig.storeFile?.exists() == true) {
                releaseConfig
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    androidResources {
        noCompress += listOf("task", "bin", "tflite", "litertlm")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    // 100% Offline On-Device LLM + Bundled Offline OCR (v3.0 AI Agent Orb)
    implementation("com.google.mediapipe:tasks-genai:0.10.24")
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
