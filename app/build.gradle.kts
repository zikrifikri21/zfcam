import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.oss.filmcam"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.oss.filmcam"
        minSdk = 29 // photos and videos are saved with scoped storage
        targetSdk = 35
        versionCode = 1
        versionName = "0.0.1"
    }

    // The release key stays outside the repository: keystore.properties (git-ignored) points at it.
    val keys = rootProject.file("keystore.properties")
    if (keys.exists()) {
        val p = Properties().apply { keys.inputStream().use(::load) }
        signingConfigs.create("release") {
            storeFile = file(p.getProperty("storeFile"))
            storePassword = p.getProperty("password")
            keyAlias = p.getProperty("alias")
            keyPassword = p.getProperty("password")
        }
    }

    // Debuggable builds skip ART optimisation, far too slow for the per-pixel preview.
    // Without a release key the build is signed with the debug key, good for sideloading only.
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            isMinifyEnabled = true // drops unused library code; libraries ship their own keep rules
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    // AGP 8.7 lint cannot parse the installed SDK platform "37.2".
    lint { checkReleaseBuilds = false }
    // Lists the languages under Android 13+ Settings > App language.
    androidResources { generateLocaleConfig = true }
    buildFeatures {
        compose = true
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
    val cameraxVersion = "1.4.1"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")

    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui:1.7.6")
    implementation("androidx.compose.foundation:foundation:1.7.6")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
}
