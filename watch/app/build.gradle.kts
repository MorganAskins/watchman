import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.gms.google-services")
}

// Override with ./gradlew assembleDebug -PserverUrl=http://host:port -PhomeUrl=http://host:port
// (a different host also needs res/xml/network_security_config.xml updated).
// serverUrl: tailnet address, reached over the phone's Bluetooth proxy.
// homeUrl: home-LAN address, used when the watch is on Wi-Fi.
val serverUrl = providers.gradleProperty("serverUrl").getOrElse("http://100.64.0.1:8080").trimEnd('/')
val homeUrl = providers.gradleProperty("homeUrl").getOrElse("http://192.168.1.10:8080").trimEnd('/')
// Fail the build instead of a runtime CLEARTEXT error: http is allowlisted for these hosts only.
for (url in listOf(serverUrl, homeUrl)) {
    require(url.startsWith("https://") || URI(url).host in setOf("100.64.0.1", "192.168.1.10")) {
        "http host of $url must be in res/xml/network_security_config.xml (and here)"
    }
}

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
}
