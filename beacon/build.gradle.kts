// Beacon 客户端 SDK（MIT，见 LICENSE），复制自 Taocrypt/beacon sdk/android/beacon（同步至 7c4deba + 事件合并/5 分钟上报）。
// 按 MicMask 的 AGP 9（内置 Kotlin）/ compileSdk 调整，去掉了发布配置。
// 本副本改动（只在 Beacon.kt）：基础统计开关 setEssentialEnabled（只有基础统计时不带机型/系统版本）、
// trackSync（崩溃时同步写入本地队列）、公告「不再提示」markNoticeMuted、反馈错误带 HTTP 状态码。
plugins {
    id("com.android.library")
}

android {
    namespace = "com.taocrypt.beacon"
    compileSdk = 37
    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// 零第三方依赖：只用 Android 自带的 HttpURLConnection、org.json、SharedPreferences
dependencies {}
