import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("androidx.baselineprofile")
}

/**
 * 199: one translation file per language. The single 5.4 MB `native-locales.json` stays the source every check and every
 * translator reads, and this writes it out as `assets/native-locales/<language>.json` so a start parses only the phone's
 * own language instead of all sixteen. `ignoreAssetsPattern` below keeps the master out of the APK.
 */
abstract class SplitLocaleAssets : DefaultTask() {
    @get:InputFile abstract val master: RegularFileProperty
    @get:OutputDirectory abstract val outDir: DirectoryProperty

    @TaskAction fun run() {
        val dir = outDir.get().dir("native-locales").asFile
        dir.deleteRecursively()
        check(dir.mkdirs()) { "Could not create ${dir.path}" }
        // Groovy's parser is on Gradle's own classpath, so the split needs no dependency of its own.
        @Suppress("UNCHECKED_CAST")
        val all = groovy.json.JsonSlurper().parseText(master.get().asFile.readText(Charsets.UTF_8)) as Map<String, Any?>
        all.forEach { (language, strings) ->
            // English is built in and never opened from the catalog at runtime.
            if (language == "en") return@forEach
            // 199: escaping every non-ASCII character meant the Arabic and CJK files came out about five times their size.
            File(dir, "$language.json").writeText(groovy.json.JsonGenerator.Options().disableUnicodeEscaping().build().toJson(strings), Charsets.UTF_8)
        }
    }
}

val owner = Properties().apply {
    val file = rootProject.file("owner.local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val signing = Properties().apply {
    val file = rootProject.file("../.signing/signing.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val stableSigningFile = providers.gradleProperty("beaconStableSigning")
    .orElse(providers.environmentVariable("BEACON_STABLE_SIGNING"))
    .orNull?.takeIf { it.isNotBlank() }?.let { File(it).canonicalFile }
val stableSigning = Properties().apply {
    stableSigningFile?.let { file ->
        require(!file.toPath().startsWith(rootProject.projectDir.parentFile.canonicalFile.toPath())) {
            "beaconStableSigning must point to a properties file outside the repository"
        }
        if (file.isFile) file.inputStream().use { load(it) }
    }
}
val stableSigningConfigured = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
    .all { !stableSigning.getProperty(it).isNullOrBlank() }
fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "dev.hermes.android"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.hermes.android"
        minSdk = 29
        targetSdk = 36
        versionCode = providers.gradleProperty("beaconVersionCode").orNull?.toIntOrNull() ?: 157
        versionName = "1.2.11"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "DEFAULT_ORIGIN", quoted(owner.getProperty("native.origin", "")))
        buildConfigField("String", "FIREBASE_APP_ID", quoted(owner.getProperty("firebase.appId", "")))
        buildConfigField("String", "FIREBASE_API_KEY", quoted(owner.getProperty("firebase.apiKey", "")))
        buildConfigField("String", "FIREBASE_PROJECT_ID", quoted(owner.getProperty("firebase.projectId", "")))
        buildConfigField("String", "FIREBASE_SENDER_ID", quoted(owner.getProperty("firebase.senderId", "")))
    }
    if (signing.isNotEmpty()) {
        require(listOf("storeFile", "storePassword", "keyAlias", "keyPassword").all { !signing.getProperty(it).isNullOrBlank() }) { "signing.properties must define storeFile, storePassword, keyAlias and keyPassword" }
        signingConfigs.create("owner") {
            storeFile = rootProject.file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }
    if (stableSigningConfigured) {
        signingConfigs.create("stable") {
            val configuredStore = File(stableSigning.getProperty("storeFile"))
            val stableStoreFile = if (configuredStore.isAbsolute) configuredStore else File(stableSigningFile!!.parentFile, configuredStore.path)
            require(!stableStoreFile.canonicalFile.toPath().startsWith(rootProject.projectDir.parentFile.canonicalFile.toPath())) {
                "The stable signing keystore must be outside the repository"
            }
            storeFile = stableStoreFile
            storePassword = stableSigning.getProperty("storePassword")
            keyAlias = stableSigning.getProperty("keyAlias")
            keyPassword = stableSigning.getProperty("keyPassword")
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"; versionNameSuffix = "-preview"
            // Local crash reports for test builds; blank (the default) keeps the reporter off.
            buildConfigField("String", "BUGSINK_DSN", quoted(System.getenv("BEACON_DEBUG_BUGSINK_DSN") ?: owner.getProperty("debug.bugsinkDsn", "")))
        }
        release {
            isMinifyEnabled = true
            // The app looks no resource up by name (StartupBuildTest keeps it so), and its own resources are all named in code or XML.
            isShrinkResources = true
            if (signing.isNotEmpty()) signingConfig = signingConfigs.getByName("owner")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("stable") {
            initWith(getByName("release"))
            applicationIdSuffix = ".stable"
            isDebuggable = false
            matchingFallbacks += listOf("release")
            signingConfig = if (stableSigningConfigured) signingConfigs.getByName("stable") else null
        }
        // R8 matches release optimization while keeping names for the benchmark and profile tooling.
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isDebuggable = false
            // Keep class names readable while measuring optimized code.
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles("benchmark-rules.pro")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true; buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
    androidResources {
        // 199: the master catalog is the source, not a shipped asset; the split per-language files take its place.
        ignoreAssetsPattern = "native-locales.json"
    }
    // The calls contract fixtures (calls_v3/) have one copy, the plugin's: its route tests prove them, the app's tests read them.
    sourceSets["test"].resources.srcDir("../../hermes-plugin/beacon/tests/fixtures")
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

// 199: the split runs for every build type, so a device build and a release build ship the same per-language assets.
val splitLocaleAssets = tasks.register<SplitLocaleAssets>("splitLocaleAssets") {
    master = layout.projectDirectory.file("src/main/assets/native-locales.json")
    outDir = layout.buildDirectory.dir("generated/localeAssets")
}
androidComponents {
    onVariants { variant -> variant.sources.assets?.addGeneratedSourceDirectory(splitLocaleAssets, SplitLocaleAssets::outDir) }
}

baselineProfile {
    saveInSrc = true
    // 180: the profile generator is driven for a release-like variant, and the plugin makes that variant itself: it copies every
    // non-debuggable build type into a `nonMinified<Name>` one and skips any build type whose name starts with `benchmark`
    // (BaselineProfileConsumerAgpPlugin reads exactly that), so the app's own benchmark build type never gets a generate task —
    // `:app:tasks --all` lists generateReleaseBaselineProfile and generateStableBaselineProfile and nothing for benchmark. On a
    // machine with the owner keystore, `:app:generateReleaseBaselineProfile` writes both files into src/main/baselineProfiles/.
    // Generate only there: the benchmark build runs R8, so a profile taken from it misses inlined code.
}

// 280: an address typed for one computer is owner-only. It may stay in a debug or benchmark build, but a release or
// stable build refuses it, so no release can carry it into a public APK. Every task of those two build types runs the
// check first through their pre<Variant>Build task.
val ownerOnlyOrigin: () -> String = { owner.getProperty("native.origin", "").trim() }
tasks.matching { it.name == "preReleaseBuild" || it.name == "preStableBuild" }.configureEach {
    val buildType = name.removePrefix("pre").removeSuffix("Build").lowercase()
    doFirst {
        val origin = ownerOnlyOrigin()
        require(origin.isEmpty()) {
            "native.origin is set in owner.local.properties ($origin). A $buildType build must not carry an owner-only address: remove the line, or build debug."
        }
    }
}

composeCompiler {
    reportsDestination = layout.buildDirectory.dir("compose_compiler")
    metricsDestination = layout.buildDirectory.dir("compose_compiler")
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("compose-stability.conf"))
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.core:core-ktx:1.17.0")
    // Installs src/main/baseline-prof.txt on first run; it was only a transitive dependency before.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-process:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.9.4")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("dev.chrisbanes.haze:haze:1.6.10")
    implementation("androidx.window:window:1.4.0")
    implementation("androidx.core:core-telecom:1.0.0")
    implementation("androidx.room:room-runtime:2.8.2")
    ksp("androidx.room:room-compiler:2.8.2")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("androidx.media3:media3-datasource:1.11.1") {
        // Video uses the range cache and Android's frame decoder, so Media3's BitmapUtil stays unused.
        exclude(group = "androidx.exifinterface", module = "exifinterface")
    }
    implementation("org.commonmark:commonmark:0.25.1")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.25.1")
    implementation("org.jsoup:jsoup:1.23.2")
    implementation("ru.noties:jlatexmath-android:0.2.0")
    implementation("com.caverock:androidsvg-aar:1.4")
    implementation(platform("com.google.firebase:firebase-bom:34.4.0"))
    implementation("com.google.firebase:firebase-messaging")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.06.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

/**
 * 279: `Beacon-<version>.json.sig` is made with Beacon's release key, the certificate that signs the published APK. The tasks
 * default to `stable`, whose keystore is named by path in the stable signing properties file (`-PbeaconStableSigning` /
 * `BEACON_STABLE_SIGNING`), the same way `assembleStable` gets it.
 *
 * `./gradlew :app:signReleaseMetadata -Pmetadata=<path to Beacon-<version>.json> [-PsigningConfig=<name>]`
 * `./gradlew :app:verifyReleaseMetadata -Pmetadata=<path> [-Papk=<the signed APK>] [-PsigningConfig=<name>]`
 */
tasks.register("signReleaseMetadata") {
    group = "release"
    description = "Writes <metadata>.sig over release metadata with this build's own signing key (279)."
    val metadata = providers.gradleProperty("metadata")
    val requested = providers.gradleProperty("signingConfig")
    doLast {
        val path = metadata.orNull?.takeIf { it.isNotBlank() }
            ?: throw GradleException("Pass -Pmetadata=<path to Beacon-<version>.json>.")
        val file = File(path).canonicalFile
        if (!file.isFile) throw GradleException("No release metadata at $file")
        val named = requested.orNull?.takeIf { it.isNotBlank() }
            ?: "stable"
        val config = android.signingConfigs.findByName(named)
            ?: throw GradleException("Signing config '$named' is unavailable.")
        val store = config.storeFile ?: throw GradleException("Signing config '$named' has no keystore.")
        val storePassword = config.storePassword?.toCharArray() ?: throw GradleException("Signing config '$named' has no store password.")
        val alias = config.keyAlias ?: throw GradleException("Signing config '$named' has no key alias.")
        val keyPassword = config.keyPassword?.toCharArray() ?: throw GradleException("Signing config '$named' has no key password.")
        val key = KeyStore.getInstance(store, storePassword).getKey(alias, keyPassword) as? PrivateKey
            ?: throw GradleException("Signing config '$named' has no private key for '$alias'.")
        if (!key.algorithm.equals("RSA", true)) throw GradleException("A '${key.algorithm}' key has no signature format the app verifies.")
        val signature = Signature.getInstance("SHA256withRSA").run { initSign(key); update(file.readBytes()); sign() }
        val output = File(file.parentFile, file.name + ".sig")
        output.writeBytes(signature)
        logger.lifecycle("Signed $file with SHA256withRSA from '$named' into $output (${signature.size} bytes)")
    }
}

/**
 * 279's dry run (Must 3 of the S3 review): the `<metadata>.sig` a release uploads is checked against the certificate of the signing
 * config that made it, so a release can never ship a signature the app refuses. With `-Papk`, `apksigner verify --print-certs` must
 * name the same certificate, which is the check the review asks for.
 *
 * `./gradlew :app:verifyReleaseMetadata -Pmetadata=<path> [-Papk=<the signed APK>] [-PsigningConfig=<name>]`
 *
 * Nothing here prints the keystore or a password — only the certificate's own SHA-256 fingerprint, which is public.
 */
tasks.register("verifyReleaseMetadata") {
    group = "release"
    description = "Checks that <metadata>.sig verifies against its signing config's certificate (279)."
    val metadata = providers.gradleProperty("metadata")
    val apk = providers.gradleProperty("apk")
    val requested = providers.gradleProperty("signingConfig")
    doLast {
        val path = metadata.orNull?.takeIf { it.isNotBlank() }
            ?: throw GradleException("Pass -Pmetadata=<path to Beacon-<version>.json>.")
        val file = File(path).canonicalFile
        if (!file.isFile) throw GradleException("No release metadata at $file")
        val signatureFile = File(file.parentFile, file.name + ".sig")
        if (!signatureFile.isFile) throw GradleException("No signature beside $file: sign it with :app:signReleaseMetadata first.")
        val named = requested.orNull?.takeIf { it.isNotBlank() } ?: "stable"
        val config = android.signingConfigs.findByName(named)
            ?: throw GradleException("Signing config '$named' is unavailable.")
        val store = config.storeFile ?: throw GradleException("Signing config '$named' has no keystore.")
        val storePassword = config.storePassword?.toCharArray() ?: throw GradleException("Signing config '$named' has no store password.")
        val alias = config.keyAlias ?: throw GradleException("Signing config '$named' has no key alias.")
        val certificate = KeyStore.getInstance(store, storePassword).getCertificate(alias)
            ?: throw GradleException("Signing config '$named' has no certificate for '$alias'.")
        val keyType = certificate.publicKey.algorithm
        if (!keyType.equals("RSA", true)) throw GradleException("A '$keyType' key has no signature format the app verifies.")
        val verifies = Signature.getInstance("SHA256withRSA").run {
            initVerify(certificate); update(file.readBytes()); verify(signatureFile.readBytes())
        }
        if (!verifies) throw GradleException("${signatureFile.name} does not verify against the '$named' certificate: a phone running this build would refuse the release.")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
        val signedApk = apk.orNull?.takeIf { it.isNotBlank() }?.let { File(it).canonicalFile }
        if (signedApk != null) {
            if (!signedApk.isFile) throw GradleException("No APK at $signedApk")
            val tool = File(android.sdkDirectory, "build-tools/${android.buildToolsVersion}/lib/apksigner.jar")
            if (!tool.isFile) throw GradleException("apksigner was not found in the configured Android build tools.")
            val java = File(System.getProperty("java.home"), "bin/java")
            val process = ProcessBuilder(java.absolutePath, "-jar", tool.absolutePath, "verify", "--print-certs", signedApk.absolutePath)
                .redirectErrorStream(true).start()
            val printed = process.inputStream.bufferedReader().use { it.readText() }
            if (process.waitFor() != 0)
                throw GradleException("apksigner could not read $signedApk: ${printed.take(400)}")
            val apkCertificates = Regex("(?im)^Signer #[0-9]+ certificate SHA-256 digest: ([a-f0-9]{64})\\s*$")
                .findAll(printed).map { it.groupValues[1].lowercase() }.toList()
            if (apkCertificates != listOf(fingerprint))
                throw GradleException("$signedApk does not carry the single '$named' signing certificate.")
            logger.lifecycle("$signedApk carries the same certificate the metadata is signed with.")
        } else {
            logger.lifecycle("No APK passed: the signature was checked against the '$named' certificate only. Pass -Papk=<the signed APK> to prove the two keys are one.")
        }
        logger.lifecycle("${signatureFile.name} verifies against the '$named' certificate, SHA-256 $fingerprint")
    }
}
