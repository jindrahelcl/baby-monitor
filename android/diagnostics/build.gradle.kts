plugins {
    id("com.android.application") version "9.2.0"
}

android {
    testOptions.unitTests.isIncludeAndroidResources = true
    namespace = "dev.babymonitor.check"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.babymonitor.check"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}
