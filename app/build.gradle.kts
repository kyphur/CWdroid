plugins {
    id("com.android.application")
}

android {
    namespace = "org.ham.cwdecoder"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.ham.cwdecoder"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
