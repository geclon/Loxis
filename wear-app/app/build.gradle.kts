plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val revision = providers.environmentVariable("GITHUB_SHA").orElse(
    providers.provider {
        val repo = rootDir.parentFile
        if (!repo.resolve(".git").exists()) return@provider "unknown"
        providers.exec {
            workingDir(repo)
            commandLine("git", "-c", "safe.directory=" + repo.invariantSeparatorsPath, "rev-parse", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
    }
).get().takeIf { it.matches(Regex("[a-fA-F0-9]{7,64}")) }?.take(12) ?: "unknown"

android {
    namespace = "com.gw7.netbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.loxis.wear"
        buildConfigField("boolean", "ENABLE_YOUTUBE_ARTWORK_FALLBACK", "true")
        minSdk = 30
        // Keep targetSdk at 30 so BluetoothHeadsetClient.connect (hiddenapi max-target-r) remains accessible via reflection.
        targetSdk = 30
        buildConfigField("String", "GIT_SHA", "\"$revision\"")
        versionCode = 63
        versionName = "1.0.0-beta.3-test.13"
    }

    // Explicit local R8 verification without changing the shipping Beta 3 release policy.
    buildTypes.named("release") {
        if (providers.gradleProperty("loxisHealthMinified").orNull == "true") {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.wear.compose:compose-material:1.4.0")
    implementation("androidx.wear.compose:compose-foundation:1.4.0")
    implementation("androidx.health:health-services-client:1.1.0")
    // Health Services exposes ListenableFuture in the public PassiveMonitoringClient API.
    implementation("com.google.guava:guava:32.0.1-android")
    implementation("androidx.wear:wear-ongoing:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
