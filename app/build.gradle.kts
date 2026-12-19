import java.util.Properties

plugins {
    id("com.android.application")
}

val releaseKeystoreFile = System.getenv("AUDIODECK_KEYSTORE_PROPERTIES")
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?: file(System.getProperty("user.home") + "/.android/audiodeck-release/keystore.properties")
val releaseKeystore = Properties()
val releasePropsLoaded = releaseKeystoreFile.isFile && runCatching {
    releaseKeystoreFile.inputStream().use { releaseKeystore.load(it) }
}.isSuccess
val releaseStoreFile = releaseKeystore.getProperty("storeFile")
    ?.takeIf { it.isNotBlank() }
    ?.let { releaseKeystoreFile.parentFile?.resolve(it) }
val releaseSigningReady = releasePropsLoaded &&
    releaseStoreFile?.isFile == true &&
    listOf("storePassword", "keyAlias", "keyPassword").all {
        !releaseKeystore.getProperty(it).isNullOrBlank()
    }
if (gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) } && !releaseSigningReady) {
    throw GradleException(
        "发布签名未配置：请设置 AUDIODECK_KEYSTORE_PROPERTIES 指向 keystore.properties，" +
            "或将其放在 ~/.android/audiodeck-release/keystore.properties（需含 storeFile/" +
            "storePassword/keyAlias/keyPassword，且 JKS 文件存在）。发布构建不会回退到 debug 签名。"
    )
}

android {
    namespace = "com.yxn.audiodeck"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.yxn.audiodeck"
        minSdk = 32
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseKeystore.getProperty("storePassword")
                keyAlias = releaseKeystore.getProperty("keyAlias")
                keyPassword = releaseKeystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.2")
    testImplementation("junit:junit:4.13.2")
}
