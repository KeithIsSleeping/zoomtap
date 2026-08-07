plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Standalone demo app used to showcase ZoomTap's magnifier zones over small on-screen controls.
// It is never a dependency of :app, so it never ships with the product.
android {
    namespace = "com.zoomtap.demo"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zoomtap.demo"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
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
}
