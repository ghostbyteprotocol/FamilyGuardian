plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ayan.guardian"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ayan.guardian"
        minSdk = 24
        targetSdk = 34
        val vCode = (project.findProperty("VERSION_CODE")?.toString() ?: System.getenv("VERSION_CODE"))?.toIntOrNull() ?: 1
        val vName = (project.findProperty("VERSION_NAME")?.toString() ?: System.getenv("VERSION_NAME")) ?: "1.0.1"
        versionCode = vCode
        versionName = vName
    }

    signingConfigs {
        create("release") {
            val path = System.getenv("KEYSTORE_PATH")
            if (!path.isNullOrEmpty() && file(path).exists()) {
                storeFile = file(path)
                storePassword = "ayan2026"
                keyAlias = "guardian"
                keyPassword = "ayan2026"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val relConfig = signingConfigs.getByName("release")
            if (relConfig.storeFile != null) {
                signingConfig = relConfig
            }
        }
    }

    buildFeatures {
        buildConfig = true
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
    implementation("com.google.android.gms:play-services-location:21.3.0")
}
