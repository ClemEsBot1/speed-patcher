plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.speedpatcher"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.speedpatcher"
        minSdk = 24
        targetSdk = 35
        versionCode = (findProperty("versionCode") as String?)?.toInt() ?: 3   // CI passes the next number
        versionName = (findProperty("versionName") as String?) ?: "1.3"
    }
    signingConfigs {
        // Stable key: updates only install over earlier releases if this never changes.
        create("release") {
            // CI: secrets. Local: keys/ (git-ignored).
            val pw = System.getenv("RELEASE_KEYSTORE_PASSWORD") ?: rootProject.file("keys/password.txt").takeIf { it.exists() }?.readText()?.trim()
            storeFile = rootProject.file("keys/release.p12"); storePassword = pw
            keyAlias = "release"; keyPassword = pw
        }
    }
    buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("release") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions { unitTests.all { it.maxHeapSize = "3g" } }
    packaging { resources.excludes += listOf("META-INF/{AL2.0,LGPL2.1,DEPENDENCIES,LICENSE*,NOTICE*}", "META-INF/*.kotlin_module") }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("io.github.reandroid:ARSCLib:1.4.0")   // binary manifest + zip editing
    implementation("com.android.tools.build:apksig:8.9.2") // v1/v2/v3 signing
    testImplementation("junit:junit:4.13.2")
}
