// :app —— 客户端 + 界面，通过 AIDL 绑定 :core 的远端 Service
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.chenzy.cardatabus.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.chenzy.cardatabus.app"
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
    implementation("androidx.appcompat:appcompat:1.6.1")
}