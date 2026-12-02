// :aidl —— 只放 AIDL 接口定义，供 :core 与 :app 共享
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.chenzy.cardatabus"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}