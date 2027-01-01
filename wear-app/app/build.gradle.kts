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
        // Explicit local diagnostic build only. Never enabled by ordinary release builds.
        buildConfigField("boolean", "ENABLE_HEALTH_ECG_DIAGNOSTICS",
            (providers.gradleProperty("loxisEcgDiagnostics").orNull == "true").toString())
        buildConfigField("boolean", "ENABLE_SLEEP_DIAGNOSTICS",
            (providers.gradleProperty("loxisSleepDiagnostics").orNull == "true").toString())
        // Debug defaults to terminal-only capture. Release defaults to B3: Samsung repeated flush ACKs cannot prove completion, so B3 flushes once at stop.
        val nightHrProfile = providers.gradleProperty("loxisNightHrProfile").orElse("B3").get()
        require(nightHrProfile in setOf("A0", "B1", "B2", "B3")) { "Unsupported night HR profile" }
        buildConfigField("String", "LOXIS_NIGHT_HR_PROFILE", "\"$nightHrProfile\"")
        buildConfigField("boolean", "LOXIS_NIGHT_EXTENDED_MOTION",
            (providers.gradleProperty("loxisNightExtendedMotion").orNull == "true").toString())
        minSdk = 30
        // Keep targetSdk at 30 so BluetoothHeadsetClient.connect (hiddenapi max-target-r) remains accessible via reflection.
        targetSdk = 30
        buildConfigField("String", "GIT_SHA", "\"$revision\"")
        versionCode = 117
        versionName = "1.0.0-beta.3-test.56-diag"
    }

    // Explicit local R8 verification without changing the shipping Beta 3 release policy.
    buildTypes.named("release") {
        // Ordinary release builds default to B3; opt-in test builds may select A0-B2 explicitly. Samsung repeated flush ACKs cannot prove completion, so B3 flushes once at stop.
        val releaseNightHrProfile = providers.gradleProperty("loxisReleaseNightHrProfile").orElse("B3").get()
        require(releaseNightHrProfile in setOf("A0", "B1", "B2", "B3")) { "Unsupported night HR profile" }
        buildConfigField("String", "LOXIS_NIGHT_HR_PROFILE", "\"$releaseNightHrProfile\"")
        buildConfigField("boolean", "LOXIS_NIGHT_EXTENDED_MOTION", "false")
        if (providers.gradleProperty("loxisHealthMinified").orNull == "true") {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    // Opt-in for Test51 CI: Lifecycle's NullSafeMutableLiveData detector crashes in UAST
    // with AGP 8.7.3 / Kotlin 2.1.20 (IncompatibleClassChangeError); this app has no LiveData.
    // Keep release lint and every other check enabled. Remove after toolchain compatibility is verified.
    lint {
        if (providers.gradleProperty("loxisCiLintCompat").orNull == "true") {
            disable.add("NullSafeMutableLiveData")
        }
    }

    // Robolectric fetches runtime Android jars independently of Gradle repositories.
    // Use Maven Central's canonical host and print full failures on GitHub Actions.
    testOptions {
        // Robolectric must resolve real app string resources for diagnostic assertions.
        unitTests.isIncludeAndroidResources = true
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
            unitTests.all { test ->
                test.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
                test.testLogging.apply {
                    events("failed")
                    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                    showExceptions = true
                    showCauses = true
                    showStackTraces = true
                }
            }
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
    implementation("androidx.wear.compose:compose-material:1.6.2")
    implementation("androidx.wear.compose:compose-foundation:1.6.2")
    implementation("androidx.wear.compose:compose-material3:1.6.2")
    implementation("androidx.health:health-services-client:1.1.0")
    // Health Services exposes ListenableFuture in the public PassiveMonitoringClient API.
    implementation("com.google.guava:guava:32.0.1-android")
    implementation("androidx.wear:wear-ongoing:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
