plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.liqradar.v30"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.azymut.v1"
        minSdk = 26
        targetSdk = 34
        versionCode = 32
        versionName = "1.29"
    }

    signingConfigs {
        create("azymut") {
            storeFile = file("azymut_update.jks")
            storePassword = "AzymutUpdate2026!"
            keyAlias = "azymut_key"
            keyPassword = "AzymutUpdate2026!"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("azymut")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("azymut")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
