plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The library that bundles Python + yt-dlp + ffmpeg for Android.
// If Gradle ever can't find this version, change it to "0.17.3" (the version Seal uses).
val ytdlpAndroid = "0.18.1"

// The GitHub workflow passes these in when it builds a release (see .github/workflows/android.yml),
// so the app knows its own version and can tell when a newer one is published.
val appVersionName: String = (project.findProperty("appVersionName") as String?) ?: "1.0.0"
val appVersionCode: Int = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 1

android {
    namespace = "com.songdl.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.songdl.app"
        minSdk = 24
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    // A fixed key kept in the repo so every GitHub build is signed the same way.
    // That lets a new build install over the old one without uninstalling first.
    // Fine for a personal app; make your own key before publishing anywhere.
    signingConfigs {
        create("songdl") {
            storeFile = file("songdl.keystore")
            storePassword = "songdl123"
            keyAlias = "songdl"
            keyPassword = "songdl123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("songdl")
        }
        debug {
            signingConfig = signingConfigs.getByName("songdl")
        }
    }

    // One APK per phone type, plus a "universal" one. Most phones: use arm64-v8a.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        // yt-dlp's Python and ffmpeg ship as native libraries that must be unpacked on install.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
            )
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("io.github.junkfood02.youtubedl-android:library:$ytdlpAndroid")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$ytdlpAndroid")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation(platform("androidx.compose:compose-bom:2025.03.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
}
