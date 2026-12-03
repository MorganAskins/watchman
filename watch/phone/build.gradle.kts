plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.github.takahirom.roborazzi")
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

    // Robolectric UI tests on the JVM (phone/src/test): no emulator.
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation(project(":relay"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.compose.ui:ui-test-junit4:1.13.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.81.0")
}
