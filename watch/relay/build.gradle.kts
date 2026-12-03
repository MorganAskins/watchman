// Shared by the watch and phone apps: the relay's wire format, the watch's route choice, and the palette. Plain Kotlin, unit-tested.
plugins {
    id("com.android.library")
}

android {
    namespace = "watchman.relay"
    compileSdk = 37
    defaultConfig { minSdk = 30 }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
