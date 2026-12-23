import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// The Firebase project's settings. Without the file the app still builds; the relay then says it isn't set up.
if (file("google-services.json").exists()) apply(plugin = "com.google.gms.google-services")

// Keep each Room schema version in the repo, so later milestones can migrate without losing data.
ksp { arg("room.schemaLocation", "$projectDir/schemas") }

// Live SOS audio (M23a): the TURN relay from local.properties (TURN_URLS comma separated, TURN_USER, TURN_PASS,
// STUN_URLS). Empty TURN = STUN only; empty STUN = a default public one. Never committed, never logged.
val localProps = Properties()
rootProject.file("local.properties").let { f -> if (f.exists()) f.reader().use { localProps.load(it) } }
fun quoted(key: String) = "\"" + localProps.getProperty(key, "").trim().replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "app.safecircle"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.safecircle"
        minSdk = 26
        targetSdk = 37
        versionCode = 35
        versionName = "0.34.2-dev"
        ndk { abiFilters += "arm64-v8a" } // the map's native code, for the S24/S23 chip only (keeps the APK small)
        buildConfigField("String", "TURN_URLS", quoted("TURN_URLS"))
        buildConfigField("String", "TURN_USER", quoted("TURN_USER"))
        buildConfigField("String", "TURN_PASS", quoted("TURN_PASS"))
        buildConfigField("String", "STUN_URLS", quoted("STUN_URLS"))
        buildConfigField("String", "TURN_WORKER_URL", quoted("TURN_WORKER_URL")) // M23b: Cloudflare TURN via tools/turn-worker; empty = skip
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.camera:camera-camera2:1.6.2")
    implementation("androidx.camera:camera-lifecycle:1.6.2")
    implementation("androidx.camera:camera-view:1.6.2")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation(platform("com.google.firebase:firebase-bom:34.19.0"))
    implementation("com.google.firebase:firebase-database")
    implementation("com.google.firebase:firebase-auth")
    implementation("org.maplibre.gl:android-sdk:13.6.1")
    implementation("com.google.android.gms:play-services-location:21.4.0") // fixes on this phone only (overhaul v2)
    implementation("io.github.webrtc-sdk:android:150.7871.10") // live SOS audio (M23a): WebRTC, DTLS-SRTP end to end
    implementation("com.google.code.gson:gson:2.10.1") // already in the APK through MapLibre; Turn.kt reads the Worker's JSON
    testImplementation("junit:junit:4.13.2")
}

// The APK is named after the version: SafeCircle-0.15.0-dev-debug.apk
base.archivesName = "SafeCircle-${android.defaultConfig.versionName}"
