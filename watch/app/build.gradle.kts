import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Override with ./gradlew assembleDebug -PserverUrl=http://host:port
// (a different host also needs res/xml/network_security_config.xml updated).
val serverUrl = providers.gradleProperty("serverUrl").getOrElse("http://100.64.0.1:8080").trimEnd('/')
// Fail the build instead of a runtime CLEARTEXT error: http is allowlisted for this host only.
require(serverUrl.startsWith("https://") || URI(serverUrl).host == "100.64.0.1") {
    "http serverUrl host must be in res/xml/network_security_config.xml (and here)"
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
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.wear.compose:compose-material3:1.7.2")
}
