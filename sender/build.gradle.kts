plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.btrelay.sender"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.btrelay.sender"
        minSdk = 29
        targetSdk = 35
        versionCode = 8
        versionName = "1.2.3"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}
