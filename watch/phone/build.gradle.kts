plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val serverUrl: String by rootProject.extra // see ../build.gradle.kts
val homeUrl: String by rootProject.extra

android {
    namespace = "watchman.phone"
    compileSdk = 37

    defaultConfig {
        // Same applicationId (and signing key) as the watch app: the Wearable Data Layer only links those.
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
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation(project(":relay"))
}
