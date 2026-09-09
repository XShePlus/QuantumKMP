import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}

// 应用版本名，defaultConfig 与 APK 重命名共用一个来源。
val appVersionName = "V2.6.1"

dependencies {
    implementation(projects.shared)

    // AndroidX
    implementation("androidx.core:core-ktx:1.10.1")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.1")
    // androidx.media + androidx.work come from shared module's androidMain via api()

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.material3)
    implementation("androidx.compose.material:material-icons-extended:1.7.8")

    implementation(libs.compose.uiToolingPreview)
    debugImplementation(libs.compose.uiTooling)

    // Network & JSON — now in shared module via Ktor
    // OkHttp still needed for Android MusicService's SSE
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Miuix — now in shared module
    implementation("top.yukonga.miuix.kmp:miuix-navigation3-ui:0.8.4")
    implementation("top.yukonga.miuix.kmp:miuix-navigation3-adaptive:0.8.4")
}

android {
    namespace = "com.xshe.quantum"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    val localProperties = Properties().apply {
        val localPropFile = rootProject.file("local.properties")
        if (localPropFile.exists()) {
            load(FileInputStream(localPropFile))
        }
    }

    signingConfigs {
        create("release") {
            val storeFilePath = localProperties.getProperty("release.storeFile", "")
            if (storeFilePath.isNotBlank()) {
                storeFile = file(storeFilePath)
            }
            storePassword = localProperties.getProperty("release.storePassword", "")
            keyAlias = localProperties.getProperty("release.keyAlias", "")
            keyPassword = localProperties.getProperty("release.keyPassword", "")
        }
    }

    defaultConfig {
        applicationId = "com.xshe.quantum"
        minSdk = 35
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 261
        versionName = appVersionName
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isProfileable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        getByName("debug") {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// 输出 APK 命名为 Quantum_Android_<versionName>.apk（如 Quantum_Android_V2.6.1.apk）。
// AGP 9 默认 android.newDsl=true，注销了 legacy AppExtension（含 applicationVariants），
// 只剩新的 Variant API。故走 androidComponents.onVariants；公开的 VariantOutput 不暴露
// 文件名，运行期实现 VariantOutputImpl 才有 outputFileName: Property<String>。用 as? 安全
// 转型：万一 AGP 10 改了内部实现，重命名静默失效而不至于让整个构建崩溃。
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            (output as? com.android.build.api.variant.impl.VariantOutputImpl)
                ?.outputFileName?.set("Quantum_Android_$appVersionName.apk")
        }
    }
}
