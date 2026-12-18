plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kennymonster.groqcpl"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kennymonster.groqcpl"
        minSdk = 23
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }
}

dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
