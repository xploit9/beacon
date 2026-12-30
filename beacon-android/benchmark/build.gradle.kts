plugins {
    id("com.android.test")
    id("org.jetbrains.kotlin.android")
}

/**
 * 203: the numbers behind every speed claim. One module measures cold, warm and hot starts (including Android's time to full
 * display, which Beacon reports once the open chat's saved transcript is on screen, reported by `BeaconActivity`) and the frame
 * time of a long-chat scroll. It runs at each join so a regression shows up as a number and not as an opinion.
 */
android {
    namespace = "dev.hermes.android.benchmark"
    compileSdk = 36
    defaultConfig {
        minSdk = 29
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true
    buildTypes {
        // A test APK Android will install: the module is unsigned otherwise, and the run never starts.
        create("benchmark") { isDebuggable = false; signingConfig = signingConfigs.getByName("debug") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

androidComponents { beforeVariants(selector().all()) { it.enable = it.buildType == "benchmark" } }

dependencies {
    implementation("androidx.test.ext:junit:1.3.0")
    implementation("androidx.test.uiautomator:uiautomator:2.3.0")
    implementation("androidx.benchmark:benchmark-macro-junit4:1.5.0")
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
