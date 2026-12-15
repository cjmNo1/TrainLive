import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * 发布签名。
 *
 * 密钥不放进仓库：从 `~/.trainlive-signing/signing.properties` 读
 * （storeFile / storePassword / keyAlias / keyPassword），也可以用同名
 * 环境变量覆盖。**读不到就不配签名**——release 会出 unsigned 包，
 * 别人 clone 下来照样能 `assembleDebug`，CI 也不会因为缺密钥就挂。
 */
val signingProps = Properties().apply {
    val f = File(System.getProperty("user.home"), ".trainlive-signing/signing.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(key: String, env: String): String? =
    (signingProps.getProperty(key) ?: System.getenv(env))?.takeIf { it.isNotBlank() }

val keystorePath = signingValue("storeFile", "TRAINLIVE_STORE_FILE")
val hasSigning = keystorePath != null && File(keystorePath).exists()

android {
    namespace = "com.xiaoyu.trainlive"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.xiaoyu.trainlive"
        minSdk = 26
        targetSdk = 35
        versionCode = 68
        versionName = "2.2.3-beta6"
    }

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = File(keystorePath!!)
                storePassword = signingValue("storePassword", "TRAINLIVE_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "TRAINLIVE_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "TRAINLIVE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // 默认 debug 签名；加 -PwithReleaseSigning 时改用发布签名，
            // 用来 adb install -r 覆盖已装的 release 包（同签名才不冲突、不丢数据）
            if (hasSigning && project.hasProperty("withReleaseSigning")) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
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

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
