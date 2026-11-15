import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Store address and Cloudflare Access service token come from android/local.properties (not committed):
//   store.url=https://app-store.<you>.workers.dev
//   access.client.id=<service token Client ID>
//   access.client.secret=<service token Client Secret>
val local = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun quoted(v: String?) = "\"" + (v ?: "").replace("\\", "\\\\").replace("\"", "\\\"") + "\""

// Optional release signing from android/keystore.properties (not committed).
val keyProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "dev.appstore.client"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.appstore.client"
        minSdk = 29
        targetSdk = 37
        versionCode = 16
        versionName = "1.10.0"
        buildConfigField("String", "STORE_URL", quoted(local.getProperty("store.url")))
        buildConfigField("String", "ACCESS_CLIENT_ID", quoted(local.getProperty("access.client.id")))
        buildConfigField("String", "ACCESS_CLIENT_SECRET", quoted(local.getProperty("access.client.secret")))
    }

    signingConfigs {
        if (!keyProps.isEmpty) create("release") {
            storeFile = rootProject.file(keyProps.getProperty("storeFile"))
            storePassword = keyProps.getProperty("storePassword")
            keyAlias = keyProps.getProperty("keyAlias")
            keyPassword = keyProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.core:core-ktx:1.19.1")
    // Sideloaded apps get no Play Store pre-compiled code: this installs the libraries' start-up profiles,
    // so the phone compiles ahead of time instead of on every launch (less CPU, less battery).
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    // Draws app logos the store converted to SVG.
    implementation("com.caverock:androidsvg-aar:1.4")
}
