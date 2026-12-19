plugins {
    id("com.android.application")
}

android {
    namespace = "com.yxn.toneapp"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        minSdk = 32
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    flavorDimensions += "copy"
    productFlavors {
        create("a") {
            dimension = "copy"
            applicationId = "com.yxn.toneapp.a"
            resValue("string", "tone_label", "测试音 A")
        }
        create("b") {
            dimension = "copy"
            applicationId = "com.yxn.toneapp.b"
            resValue("string", "tone_label", "测试音 B")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        resValues = true
    }
}
