// :core —— 服务端，提供 ICarDataBus 的远端实现（S1 最小实现，无 UI）
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.chenzy.cardatabus.core"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.chenzy.cardatabus.core"
        minSdk = 29
        targetSdk = 36
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(project(":aidl"))
}