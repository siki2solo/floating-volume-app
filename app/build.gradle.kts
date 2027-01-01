import java.util.Properties
import java.io.FileInputStream
import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties()
if (keystorePropsFile.exists()) {
    keystoreProps.load(FileInputStream(keystorePropsFile))
}

val requestedTaskNamesLower = gradle.startParameter.taskNames.map { it.lowercase() }
val isCoreOnlyBuild = requestedTaskNamesLower.isNotEmpty() && requestedTaskNamesLower.none {
    it.contains("full") || (!it.contains("core") && (it.contains("assemble") || it.contains("bundle") || it.contains("build") || it.contains("test")))
}

android {
    namespace = "com.example.floatingvolume"
    compileSdk = 35
    ndkVersion = "28.0.13004108"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.example.floatingvolume"
        minSdk = 26
        targetSdk = 35
        versionCode = 51
        versionName = "8.2"
        resourceConfigurations += "en"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        if (!isCoreOnlyBuild) {
            externalNativeBuild {
                cmake {
                    cFlags += listOf("-O3", "-DNDEBUG", "-ffunction-sections", "-fdata-sections")
                    cppFlags += listOf("-std=c++17", "-O3", "-DNDEBUG", "-ffunction-sections", "-fdata-sections")
                    arguments += listOf(
                        "-DANDROID_STL=c++_shared",
                        "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                        "-DGGML_OPENMP=OFF",
                        "-DGGML_LLAMAFILE=OFF",
                        "-DGGML_NATIVE=OFF",
                        "-DLLAMA_CURL=OFF",
                        "-DGGML_BACKEND_DL=OFF"
                    )
                }
            }
        }
    }

    flavorDimensions += "edition"
    productFlavors {
        create("full") {
            dimension = "edition"
            isDefault = true
            buildConfigField("boolean", "IS_FULL_EDITION", "true")
            buildConfigField("String", "EDITION_NAME", "\"Full AI\"")
            proguardFile("src/full/proguard-rules.pro")
        }
        create("core") {
            dimension = "edition"
            versionNameSuffix = "-core"
            buildConfigField("boolean", "IS_FULL_EDITION", "false")
            buildConfigField("String", "EDITION_NAME", "\"Core Lite\"")
        }
    }

    if (!isCoreOnlyBuild) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    signingConfigs {
        create("release") {
            val envPath = System.getenv("RELEASE_KEYSTORE_PATH")
                ?: System.getenv("ANDROID_KEYSTORE_PATH")
            val propPath = keystoreProps.getProperty("storeFile")
            val resolvedPath = envPath ?: propPath ?: "release.p12"
            val candidateFile = if (resolvedPath.startsWith("/")) file(resolvedPath) else project.file(resolvedPath)

            if (candidateFile.exists()) {
                val resolvedStorePass = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                    ?: System.getenv("ANDROID_KEYSTORE_PASSWORD")
                    ?: keystoreProps.getProperty("storePassword")
                val resolvedAlias = System.getenv("RELEASE_KEY_ALIAS")
                    ?: System.getenv("ANDROID_KEY_ALIAS")
                    ?: keystoreProps.getProperty("keyAlias")
                val resolvedKeyPass = System.getenv("RELEASE_KEY_PASSWORD")
                    ?: System.getenv("ANDROID_KEY_PASSWORD")
                    ?: keystoreProps.getProperty("keyPassword")
                    ?: resolvedStorePass
                if (resolvedStorePass.isNullOrBlank() || resolvedAlias.isNullOrBlank() || resolvedKeyPass.isNullOrBlank()) {
                    throw GradleException(
                        "Release keystore exists at ${candidateFile.path} but signing credentials " +
                            "(RELEASE_KEYSTORE_PASSWORD, RELEASE_KEY_ALIAS, RELEASE_KEY_PASSWORD) are missing."
                    )
                }
                storeFile = candidateFile
                storeType = "PKCS12"
                storePassword = resolvedStorePass
                keyAlias = resolvedAlias
                keyPassword = resolvedKeyPass
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (!isCoreOnlyBuild) {
                externalNativeBuild {
                    cmake {
                        arguments += listOf("-DCMAKE_BUILD_TYPE=Release")
                    }
                }
            }
            val releaseConfig = signingConfigs.getByName("release")
            val allowDebugSigning = (project.findProperty("allowDebugSigning")?.toString()?.toBoolean() == true)
            signingConfig = if (releaseConfig.storeFile?.exists() == true) {
                releaseConfig
            } else if (allowDebugSigning) {
                logger.warn("WARNING: Release build using DEBUG signing (-PallowDebugSigning=true).")
                signingConfigs.getByName("debug")
            } else {
                val isReleaseTask = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
                if (isReleaseTask) {
                    throw org.gradle.api.GradleException(
                        "Release signing keystore not found. Provide RELEASE_KEYSTORE_PATH/secrets or pass -PallowDebugSigning=true for local unsigned verification."
                    )
                }
                signingConfigs.getByName("debug")
            }
        }
    }

    androidResources {
        noCompress += listOf("gguf", "litertlm", "bin", "tflite", "task")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            excludes += listOf("lib/armeabi-v7a/**", "lib/x86/**", "lib/x86_64/**")
        }
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                "/META-INF/DEPENDENCIES",
                "/DebugProbesKt.bin",
                "/kotlin-tooling-metadata.json"
            )
        }
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    onVariants(selector().withFlavor("edition" to "core")) { variant ->
        variant.packaging.jniLibs.excludes.addAll(
            "**/libllm_asm_jni.so",
            "**/libc++_shared.so",
            "**/libwhisper_asr_jni.so",
            "**/libvosk.so",
            "**/libjnidispatch.so",
            "**/libsherpa-onnx*.so",
            "**/libonnxruntime*.so"
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Full AI Edition only (~53.8 MiB isolated out of Core flavor)
    // Tracking 0.19.1: known upstream GPU close()+createConversation() memory growth & regex literal-space SIGTRAP; keep pinned until verified upstream fix.
    "fullImplementation"("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    "fullImplementation"("com.google.mediapipe:tasks-retrieval:1.1.0")
    "fullImplementation"("com.google.mlkit:text-recognition:16.0.1")
    "fullImplementation"("com.alphacephei:vosk-android:0.3.75")
    "fullImplementation"(fileTree(mapOf("dir" to "libs", "include" to listOf("sherpa-onnx*.aar"))))

    // Automated JVM Unit & Instrumentation Tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
