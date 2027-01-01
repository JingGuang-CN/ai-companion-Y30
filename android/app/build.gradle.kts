plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.y30.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.y30.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 94
        versionName = "0.2.83"
        ndk {
            // 仅保留移动端 ABI，精简包体；去掉 x86 方便真机
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    sourceSets {
        getByName("main").apply {
            assets.srcDirs("src/main/assets")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 本期不交付 APK，release 暂用 debug 签名避免 keystore 门槛
            signingConfig = signingConfigs.getByName("debug")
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

    // onnx 模型在 assets 中，禁止压缩以便运行时直接 mmap
    androidResources {
        noCompress += "onnx"
        noCompress += "wav"
    }

    packaging {
        // jniLibs 保持传统打包方式，避免压缩问题
        jniLibs {
            useLegacyPackaging = true
            // sherpa-onnx 已剔除自带的 libonnxruntime.so（sherpa-onnx-nort.aar），
            // 统一由 onnxruntime-android 1.24.3 提供（C-API 向后兼容，TTS 与 embedding 共用）。
            // 双保险：若仍有重复，pickFirst 兜底避免打包报错。
            pickFirsts += "lib/arm64-v8a/libonnxruntime.so"
            pickFirsts += "lib/armeabi-v7a/libonnxruntime.so"
            pickFirsts += "lib/x86/libonnxruntime.so"
            pickFirsts += "lib/x86_64/libonnxruntime.so"
        }
        resources.excludes += "META-INF/**"
    }
}

dependencies {
    // sherpa-onnx 本地 TTS 引擎（官方 AAR，离线神经语音）。
    // 使用已剔除自带 libonnxruntime.so 的变体，与下方的 onnxruntime-android 共用同一个 onnxruntime。
    implementation(files("libs/sherpa-onnx-nort.aar"))

    // 本地向量化 embedding（与 TTS 共用 libonnxruntime.so）
    implementation(libs.onnxruntime.android)
    implementation(libs.compose.bom)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.kotlinx.serialization.json)

    // AI 消息 Markdown 渲染（含表格）
    implementation(libs.markwon.core)
    implementation(libs.markwon.ext.tables)
    implementation(libs.markwon.ext.strikethrough)

    // Shizuku 官方 SDK：借用 adb shell 身份执行系统命令（强制停止等），替代手写的 binder 反射。
    // provider 提供跨 Shizuku 版本的兼容层，缺它会只对部分版本可用。
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    // AI 自写常驻脚本的 JS 运行时：纯 Java、无 native 库、不含 JSR-223 wrapper（Android 友好）。
    // 锁 1.7.15 而非最新 1.9.x：Java 8 兼容、Android 上验证充分，避免高版本 JDK/desugar 要求。
    implementation("org.mozilla:rhino:1.7.15")

    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(platform(libs.compose.bom))
}