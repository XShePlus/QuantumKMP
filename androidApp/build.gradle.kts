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
        versionCode = 260
        versionName = "V2.6.0"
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
