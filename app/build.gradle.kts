plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// The avf repo (sibling of this project) keeps git clones of every third-party
// dep under avf/build-android/_deps/<name>-src, already pinned to the exact
// revisions avf declares. Pointing CMake's FetchContent at them makes the
// Android configure step fully offline (no GitHub clone through the proxy).
// When the cache is missing we emit no override and fall back to a normal
// `git clone`, so this never breaks a clean checkout.
val avfRoot = rootProject.projectDir.parentFile.resolve("avf")
val fetchContentSourceOverrides = listOf(
    "freetype", "harfbuzz", "msdfgen",           // text stack
    "oboe", "signalsmith_stretch", "signalsmith_linear", // android backend
).mapNotNull { name ->
    val srcDir = avfRoot.resolve("build-android/_deps/${name}-src")
    if (srcDir.isDirectory)
        "-DFETCHCONTENT_SOURCE_DIR_${name.uppercase()}=${srcDir.absolutePath}"
    else null
}

android {
    namespace = "com.example.audio_video_framework_demo"
    compileSdk = 36

    ndkVersion = "27.1.12297006"

    defaultConfig {
        applicationId = "com.example.audio_video_framework_demo"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DAVF_ROOT=${rootProject.projectDir.parentFile}/avf",
                    "-DAVF_BUILD_TESTS=OFF",
                    "-DCMAKE_POLICY_VERSION_MINIMUM=3.5"
                ) + fetchContentSourceOverrides
                cppFlags += "-std=c++17"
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
            // Sign the release build with the debug keystore so we can install &
            // measure an optimized (-O2) native build on-device without a real
            // release keystore. NOT for distribution.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildFeatures {
        viewBinding = true
        compose = true
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)

    // Jetpack Compose (BOM-aligned) for the new Studio editing screen.
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
