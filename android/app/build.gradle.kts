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

// 版本口径：tag 与 Android 版本同名同格式（X.Y.Z），Android 版本只会等于或小于 tag。
// 仓库根的 android-version.properties 记录「最近一次发布过的 Android 版本」；只改
// Python/文档时不动它（tag 前进、APK 版本不变），改 android/ 代码后要在下次打 tag 前
// 把它一次改成该 tag。放在 android/ 之外，避免改版本号本身触发 APK 重编译。
val versionProperties = Properties()
val versionPropertiesFile = rootProject.projectDir.parentFile.resolve("android-version.properties")
if (versionPropertiesFile.exists()) {
    versionPropertiesFile.inputStream().use { versionProperties.load(it) }
}

fun codeOf(name: String): Int {
    val parts = name.removePrefix("v").split(".")
    val major = parts.getOrNull(0)?.toIntOrNull() ?: 0
    val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
    val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0
    return major * 10000 + minor * 100 + patch
}

val recordedVersionName = (versionProperties.getProperty("versionName") ?: "0.0.0").removePrefix("v")
val recordedVersionCode = codeOf(recordedVersionName)

// tag 发布时由 CI 注入 versionCode/versionName；本地构建回落到 version.properties。
val injectedVersionCode = (findProperty("versionCode") as String?) ?: System.getenv("ANDROID_VERSION_CODE")
val injectedVersionName = (findProperty("versionName") as String?) ?: System.getenv("ANDROID_VERSION_NAME")

// 只有口令齐全时才认为 release 签名可用：CI 里跑 debug 构建时没有口令，
// 若仍把 debug 绑到 release 签名，会失败在 :app:validateSigningDebug。
val releaseStorePassword = signingValue("storePassword", "ANDROID_KEYSTORE_PASSWORD")
val releaseKeyPassword = signingValue("keyPassword", "ANDROID_KEY_PASSWORD")
val hasReleaseSigning = releaseStorePassword != null && releaseKeyPassword != null


android {
    namespace = "com.androidmcp.bridge"

    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.androidmcp.bridge"
        minSdk = 26
        targetSdk = 36
        versionCode = injectedVersionCode?.toIntOrNull() ?: recordedVersionCode
        versionName = injectedVersionName?.removePrefix("v") ?: recordedVersionName
    }

    signingConfigs {
        create("release") {
            val path = signingValue("storeFile", "ANDROID_KEYSTORE_FILE", "app/release.keystore")
            storeFile = rootProject.file(path!!)
            storePassword = releaseStorePassword
            keyAlias = signingValue("keyAlias", "ANDROID_KEY_ALIAS", "androidmcp")
            keyPassword = releaseKeyPassword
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
            // 只有在本机 keystore.properties / CI secrets 提供口令时才这么做；缺口令（CI 的 debug
            // 构建、开源贡献者的 PR）回落到 Gradle 默认 debug 签名，不会因校验签名失败而中断。
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else null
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
    // Material Icons 停在 1.7.8 后不再单独发版；只是 ImageVector 数据集，与 1.12 运行时兼容。
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    debugImplementation("androidx.compose.ui:ui-tooling:1.12.1")
}

