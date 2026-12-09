plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.videopreview"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.videopreview"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.1-audio"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // 本 demo 不启用混淆，避免 GLSL 资源/反射类名问题；release 也可直接编译
            isMinifyEnabled = false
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
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        // XML 布局 + 原生 findViewById，不使用 Compose / ViewBinding
        viewBinding = false
        compose = false
    }
}

dependencies {
    implementation(project(":video-editor-sdk"))
    implementation(project(":video-codec-ffmpeg"))
    implementation(project(":video-editor-crop"))
    // 依赖刻意压到最少：PickVisualMedia 需要 activity >= 1.7，这里用 1.8.2
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
}