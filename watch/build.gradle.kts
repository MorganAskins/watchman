import java.net.URI

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.android.library") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("com.google.gms.google-services") version "4.6.0" apply false
    id("io.github.takahirom.roborazzi") version "1.81.0" apply false // golden screenshots on the JVM
}

// Server addresses for both apps, kept out of git: set serverUrl= and homeUrl= in
// ~/.gradle/gradle.properties (or pass -PserverUrl=... -PhomeUrl=...). The defaults are placeholders.
// serverUrl: tailnet address, reached over the phone's Bluetooth proxy.
// homeUrl: home-LAN address, used when the watch is on Wi-Fi.
val serverUrl by extra(providers.gradleProperty("serverUrl").getOrElse("http://100.64.0.1:8080").trimEnd('/'))
val homeUrl by extra(providers.gradleProperty("homeUrl").getOrElse("http://192.168.1.10:8080").trimEnd('/'))

// Cleartext http only to those two hosts; everything else stays HTTPS-only. Both apps add this res dir.
val nscRes by extra(layout.buildDirectory.dir("generated/nsc").get().asFile)
nscRes.resolve("xml").apply { mkdirs() }.resolve("network_security_config.xml").writeText(
    """<?xml version="1.0" encoding="utf-8"?>
<network-security-config>
    <domain-config cleartextTrafficPermitted="true">
${listOf(serverUrl, homeUrl).map { URI(it).host }.distinct().joinToString("\n") { "        <domain includeSubdomains=\"false\">$it</domain>" }}
    </domain-config>
</network-security-config>
""")
