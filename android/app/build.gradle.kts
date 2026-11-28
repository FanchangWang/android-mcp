import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 口令来自 android/keystore.properties（本地，已忽略）或环境变量（CI）。
// keystore 本体随仓库公开：没有口令拿不到私钥，但口令泄露等于别人能签同名更新。
val keystoreProperties = Properties()
val keystorePropertiesFile = rootProject.file("keystore.properties")
if (keystorePropertiesFile.exists()) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}

fun signingValue(property: String, env: String, fallback: String? = null): String? =
    (keystoreProperties.getProperty(property) ?: System.getenv(env) ?: fallback)?.takeIf { it.isNotBlank() }

// tag 发布时由 CI 注入 versionCode/versionName，避免每次手改这里。
val injectedVersionCode = (findProperty("versionCode") as String?) ?: System.getenv("ANDROID_VERSION_CODE")
val injectedVersionName = (findProperty("versionName") as String?) ?: System.getenv("ANDROID_VERSION_NAME")

android {
    namespace = "com.androidmcp.bridge"

    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.androidmcp.bridge"
        minSdk = 26
        targetSdk = 36
        versionCode = injectedVersionCode?.toIntOrNull() ?: 2
        versionName = injectedVersionName?.removePrefix("v") ?: "1.1"
    }

    signingConfigs {
        create("release") {
            val path = signingValue("storeFile", "ANDROID_KEYSTORE_FILE", "app/release.keystore")
            storeFile = rootProject.file(path!!)
            storePassword = signingValue("storePassword", "ANDROID_KEYSTORE_PASSWORD")
            keyAlias = signingValue("keyAlias", "ANDROID_KEY_ALIAS", "androidmcp")
            keyPassword = signingValue("keyPassword", "ANDROID_KEY_PASSWORD")
        }
    }

    buildFeatures {
        compose = true
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // 与 release 共用同一签名（release.keystore）：debug 包能直接覆盖 release 包、反之亦然，
            // 真机联调不必卸载重装，也不会丢无障碍勾选与 token。
            signingConfig = signingConfigs.getByName("release")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui:1.12.1")
    implementation("androidx.compose.ui:ui-graphics:1.12.1")
    implementation("androidx.compose.ui:ui-tooling-preview:1.12.1")
    implementation("androidx.compose.foundation:foundation:1.12.1")
    implementation("androidx.compose.material3:material3:1.4.0")
    debugImplementation("androidx.compose.ui:ui-tooling:1.12.1")
}

