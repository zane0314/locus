import java.util.Properties
import java.security.KeyStore
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val identity = Properties().apply { rootProject.file("version.properties").inputStream().use { load(it) } }
// Secrets stay outside the repository. Every release must use the pinned Links certificate.
val releaseSigningFile = System.getenv("LINKS_SIGNING_PROPERTIES")?.let { File(it) }
    ?: File(System.getProperty("user.home"), ".agent-shared/credentials/links-release-signing/signing.properties")
val releaseSigning = Properties().apply { if (releaseSigningFile.isFile) releaseSigningFile.inputStream().use { load(it) } }
val releaseKeystore = releaseSigning.getProperty("storeFile")?.let { releaseSigningFile.parentFile.resolve(it) }
val linksCertificateSha256 = "501a5ab904e2e601d38cf8b04b19cc3165a503235710d888ff121d2c55d9ee29"
val forbiddenTestCoreManifestPubKey = "3b6a27bcceb6a42d62a3a8d02a6f0d73653215771de243a63ac048a18b59da29"
val pinnedProductionCoreManifestPubKeyV1 = "6e0dca6cbe2968066e8ab60d587831b4231455c29289ee6942f07ccc4ef06351"
val coreManifestPubKeyV1 = (
    (project.findProperty("locusCoreManifestPubKeyV1") as? String)
        ?: System.getenv("LOCUS_CORE_MANIFEST_PUBKEY_V1")
        ?: pinnedProductionCoreManifestPubKeyV1
    ).trim().lowercase()
val verifyReleaseCoreManifestKey by tasks.registering {
    doLast {
        require(Regex("^[0-9a-f]{64}$").matches(coreManifestPubKeyV1)) {
            "CORE_MANIFEST_PUBKEY_V1 must be a valid 64-char hex Ed25519 public key"
        }
        require(coreManifestPubKeyV1 != forbiddenTestCoreManifestPubKey) {
            "Release build is forbidden from embedding the public all-zero test Ed25519 key"
        }
        val mainSrcDir = project.file("src/main")
        val leaked = mainSrcDir.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java" || it.extension == "json") }
            .firstOrNull { it.readText().contains(forbiddenTestCoreManifestPubKey, ignoreCase = true) }
        require(leaked == null) {
            "Forbidden test Ed25519 public key found in production source: ${leaked?.relativeTo(rootProject.projectDir)}"
        }
        val localPubFile = File(System.getProperty("user.home"), ".agent-shared/credentials/locus-core-release/core-release-ed25519.pub")
        if (localPubFile.isFile) {
            val localPub = localPubFile.readText().trim().lowercase()
            require(localPub == coreManifestPubKeyV1) {
                "Pinned CORE_MANIFEST_PUBKEY_V1 ($coreManifestPubKeyV1) does not match local release pubkey ($localPub)"
            }
        }
    }
}
val verifyReleaseSigning by tasks.registering {
    doLast {
        require(releaseSigningFile.isFile) { "Links release signing.properties is missing; restore the existing signing backup. Never generate a replacement key." }
        require(listOf("storeFile", "storePassword", "keyAlias", "keyPassword").all { !releaseSigning.getProperty(it).isNullOrBlank() }) { "Links release signing configuration is incomplete" }
        require(releaseSigning.getProperty("keyAlias") == "links-release") { "Links release key alias must remain links-release" }
        val keyStore = KeyStore.getInstance("JKS").apply { requireNotNull(releaseKeystore).inputStream().use { load(it, releaseSigning.getProperty("storePassword").toCharArray()) } }
        require(keyStore.getKey("links-release", releaseSigning.getProperty("keyPassword").toCharArray()) != null) { "Links release private key is unavailable" }
        val certificate = requireNotNull(keyStore.getCertificate("links-release"))
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }
        require(fingerprint == linksCertificateSha256) { "Links release signing key changed; restore the original Links-release.jks" }
    }
}

android {
    namespace = "com.zane.zanebox"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.zane.locus"
        minSdk = 35
        targetSdk = 35
        versionName = identity.getProperty("versionName")
        versionCode = identity.getProperty("versionCode").toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "CORE_MANIFEST_PUBKEY_V1", "\"$coreManifestPubKeyV1\"")
        buildConfigField("String", "BUILTIN_SINGBOX_VERSION", "\"1.14.10\"")
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs { create("linksRelease") {
        storeFile = releaseKeystore
        storePassword = releaseSigning.getProperty("storePassword")
        keyAlias = releaseSigning.getProperty("keyAlias")
        keyPassword = releaseSigning.getProperty("keyPassword")
        storeType = "JKS"
    } }
    buildTypes { release {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"),"proguard-rules.pro")
        signingConfig = signingConfigs.getByName("linksRelease")
    } }
    buildFeatures { compose = true; aidl = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging {
        jniLibs { useLegacyPackaging = true }
        resources.excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES")
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.systemProperty("java.library.path", rootProject.file(".build/rust-host").absolutePath)
            it.systemProperty("locus.rust.lib", rootProject.file(".build/rust-host/liblocus_core.dylib").absolutePath)
        }
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.10.01"))
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-intents:3.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
val verifyNative by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash","native/build-native.sh")
}
val buildRustHost by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash","rust/build-rust.sh","host")
}
val buildRustAndroid by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash","rust/build-rust.sh","android")
}
tasks.named("preBuild").configure { dependsOn(verifyNative, buildRustAndroid) }
tasks.matching { it.name.endsWith("UnitTest") }.configureEach { dependsOn(buildRustHost) }

tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyReleaseSigning, verifyReleaseCoreManifestKey) }
