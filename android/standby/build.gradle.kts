plugins {
    id("com.android.application") version "9.2.0"
}

android {
    namespace = "dev.babymonitor.standby"
    compileSdk = 37
    buildFeatures { buildConfig = true }
    testOptions.unitTests.isIncludeAndroidResources = true
    defaultConfig {
        applicationId = "dev.babymonitor"
        minSdk = 26
        targetSdk = 37
        versionCode = 13
        versionName = "0.9.2"
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("androidx.core:core:1.16.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.4")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.3.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}
