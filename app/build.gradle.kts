plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hizvoice.grab"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hizvoice.grab"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "1.2"
        // No native libs shipped (pure Kotlin engine incl. torrent),
        // so the APK is tiny and runs on any ABI; arm64 is the target.
    }

    // Fixed Grab signing key when CI secret / local env provides it,
    // so updates install over. Without it, debug signing is used.
    signingConfigs {
        create("grab") {
            val ksPath = System.getenv("GRAB_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("GRAB_KEYSTORE_PASSWORD")
                keyAlias = "grab"
                keyPassword = System.getenv("GRAB_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (!System.getenv("GRAB_KEYSTORE_PATH").isNullOrBlank())
                signingConfigs.getByName("grab") else signingConfigs.getByName("debug")
        }
        debug {
            if (!System.getenv("GRAB_KEYSTORE_PATH").isNullOrBlank())
                signingConfig = signingConfigs.getByName("grab")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
