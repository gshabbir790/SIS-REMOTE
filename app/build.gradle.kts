plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.gshabbir.sisassistant"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.gshabbir.sisassistant"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }
    signingConfigs {
        create("fixed") {
            storeFile = file("sishelper.jks")
            storePassword = "sishelper123"
            keyAlias = "sishelper"
            keyPassword = "sishelper123"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("fixed") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
