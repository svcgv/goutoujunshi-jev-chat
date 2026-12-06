plugins {
    id("com.android.application")
}

android {
    namespace = "com.jev.qa.clipboard"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jev.qa.clipboard"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
