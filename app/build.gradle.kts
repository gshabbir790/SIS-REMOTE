plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services") version "4.4.2"
}

android {
    namespace = "com.gshabbir.sisassistant"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.gshabbir.sisassistant"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "0.3"
    }

    // Signing identity is unchanged (same keystore, same alias). Secrets are no longer in source:
    // they come from environment variables (GitHub Actions secrets) or ~/.gradle/gradle.properties.
    signingConfigs {
        create("fixed") {
            fun secret(name: String): String? =
                System.getenv(name)?.takeIf { it.isNotBlank() }
                    ?: (project.findProperty(name) as String?)?.takeIf { it.isNotBlank() }
            storeFile = file(secret("SIS_KEYSTORE_FILE") ?: "sishelper.jks")
            storePassword = secret("SIS_KEYSTORE_PASSWORD")
            keyAlias = secret("SIS_KEY_ALIAS") ?: "sishelper"
            keyPassword = secret("SIS_KEY_PASSWORD")
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("fixed")

            isMinifyEnabled = true
            isShrinkResources = true

            proguardFiles(
                getDefaultProguardFile(
                    "proguard-android-optimize.txt"
                ),
                "proguard-rules.pro"
            )
        }

        getByName("release") {
            signingConfig = signingConfigs.getByName("fixed")

            isMinifyEnabled = true
            isShrinkResources = true

            proguardFiles(
                getDefaultProguardFile(
                    "proguard-android-optimize.txt"
                ),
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
    implementation(
        platform("com.google.firebase:firebase-bom:33.16.0")
    )

    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
}
