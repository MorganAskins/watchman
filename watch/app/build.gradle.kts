plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.gms.google-services")
}

val serverUrl: String by rootProject.extra // see ../build.gradle.kts
val homeUrl: String by rootProject.extra

android {
    namespace = "watchman.ping"
    compileSdk = 37

    defaultConfig {
        applicationId = "watchman.ping"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        buildConfigField("String", "SERVER_URL", "\"$serverUrl\"")
        buildConfigField("String", "HOME_URL", "\"$homeUrl\"")
    }

    sourceSets.getByName("main").res.srcDir(rootProject.extra["nscRes"]!!)

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.wear.compose:compose-material3:1.7.2")
    implementation(platform("com.google.firebase:firebase-bom:35.2.0"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation(project(":relay"))
}
