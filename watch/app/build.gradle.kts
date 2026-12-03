plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.gms.google-services")
    id("io.github.takahirom.roborazzi")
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

    // Robolectric UI and golden screenshot tests on the JVM (app/src/test): no emulator.
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.wear.compose:compose-material3:1.7.2")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation(platform("com.google.firebase:firebase-bom:35.2.0"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation(project(":relay"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.compose.ui:ui-test-junit4:1.10.0") // matches the compose-ui the app runs (via wear material3)
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.81.0")
}
