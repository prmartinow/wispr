plugins {
    id("com.android.application") version "9.3.1"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
}

// Set the public HTTPS origin at packaging time. Never ship service credentials.
val origin = providers.gradleProperty("wisprOrigin").orElse("").get().trimEnd('/')
val loopback = origin.matches(Regex("http://127[.]0[.]0[.]1:[0-9]{1,5}"))
require(origin.isEmpty() || loopback || origin.matches(Regex("https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?"))) {
    "Set wisprOrigin to an HTTPS origin without a path"
}

android {
    namespace = "de.wispr.talk"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "de.wispr.talk"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "0.2"
        buildConfigField("String", "PUBLIC_ORIGIN", "\"$origin\"")
        val liveKit = providers.gradleProperty("wisprLiveKit").orNull?.toBooleanStrict() ?: false
        buildConfigField("boolean", "USE_LIVEKIT", liveKit.toString())
    }
    buildTypes {
        release {
            if (loopback) buildConfigField("String", "PUBLIC_ORIGIN", "\"\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.livekit:livekit-android:2.31.0")
    testImplementation("junit:junit:4.13.2")
}
