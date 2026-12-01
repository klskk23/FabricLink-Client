plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

fun env(name: String): String? = providers.environmentVariable(name).orNull?.trim()?.takeIf { it.isNotEmpty() }

/** A Java string literal for a BuildConfig field. */
fun literal(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

// Version: FABRICLINK_VERSION (release builds pass the desktop's version, so one
// latest.json serves every platform), default below. versionCode is derived from
// it: major * 10000 + minor * 100 + patch (minor and patch 0-99), e.g. 0.1.0 → 100,
// 0.2.13 → 213, 1.4.2 → 10402. A "-pre" or "+build" suffix does not change the code.
val appVersion = env("FABRICLINK_VERSION")?.removePrefix("v") ?: "0.1.0"
val appVersionCode = run {
    val m = Regex("""(\d+)\.(\d+)\.(\d+)([-+].*)?""").matchEntire(appVersion)
        ?: throw GradleException("FABRICLINK_VERSION must look like 1.2.3, got \"$appVersion\"")
    val (major, minor, patch) = m.destructured.toList().take(3).map { it.toInt() }
    if (minor > 99 || patch > 99 || major > 2099) throw GradleException("FABRICLINK_VERSION $appVersion is out of the versionCode range")
    major * 10000 + minor * 100 + patch
}

// Release signing from the environment; without ANDROID_KEYSTORE_FILE the release APK is unsigned.
val keystore = env("ANDROID_KEYSTORE_FILE")

// Self-update: the manifest address (the desktop's variable) and the minisign public key
// (base64 of the key file, as `tauri signer generate` writes it). The key is the desktop's
// updater.pub unless FABRICLINK_UPDATE_PUBLIC_KEY overrides it. Without an address updates are off.
val updateUrl = env("FABRICLINK_UPDATE_URL") ?: ""
val updatePublicKey = env("FABRICLINK_UPDATE_PUBLIC_KEY")
    ?: rootProject.file("../desktop/app/src-tauri/updater.pub").takeIf { it.isFile }?.readText()?.trim()
    ?: ""
if (updateUrl.isNotEmpty() && updatePublicKey.isEmpty()) {
    throw GradleException("FABRICLINK_UPDATE_URL is set but there is no update key (desktop/app/src-tauri/updater.pub or FABRICLINK_UPDATE_PUBLIC_KEY)")
}

android {
    namespace = "com.fancywan.fabriclink"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    // The NDK libovpn3.so is built with (ovpn3/build.sh, CI); needed to strip its debug symbols.
    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "com.fancywan.fabriclink"
        minSdk = 26
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersion
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        // Client API address; set at build time so the product domain is not in the repository.
        val server = env("FABRICLINK_DEFAULT_SERVER") ?: "https://api.example.com"
        buildConfigField("String", "DEFAULT_SERVER", literal(server))
        buildConfigField("String", "UPDATE_URL", literal(updateUrl))
        buildConfigField("String", "UPDATE_PUBLIC_KEY", literal(updatePublicKey))
    }
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = env("ANDROID_KEYSTORE_PASSWORD") ?: throw GradleException("ANDROID_KEYSTORE_PASSWORD is not set")
                keyAlias = env("ANDROID_KEY_ALIAS") ?: throw GradleException("ANDROID_KEY_ALIAS is not set")
                keyPassword = storePassword
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    // OpenVPN3 Core (JNI) built by ovpn3/build.sh.
    sourceSets["main"].java.directories += "../ovpn3/out/java"
    sourceSets["main"].jniLibs.directories += "../ovpn3/out/jniLibs"
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions { unitTests { isIncludeAndroidResources = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { jniLibs { useLegacyPackaging = false } }
}

// Robolectric's Android framework jar, resolved by Gradle (cached like any dependency) so tests run offline.
val robolectricSdk: Configuration by configurations.creating { isTransitive = false }

dependencies {
    robolectricSdk("org.robolectric:android-all-instrumented:16-robolectric-13921718-2-i7")
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Ed25519 and BLAKE2b for update signatures (minSdk 26 has neither).
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation("junit:junit:4.13.2")
    // Real org.json on the JVM (android.jar only has stubs) and an HTTPS test server.
    testImplementation("org.json:json:20260814")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.5.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    // Compose UI tests on the JVM.
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    // On-device flow against a real server (local only: test/app-emulator.sh).
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}

tasks.withType<Test>().configureEach {
    val sdk = robolectricSdk
    inputs.files(sdk)
    // The desktop's updater key and fixtures, to check the copies in the test resources.
    systemProperty("fabriclink.desktop", rootProject.file("../desktop/app/src-tauri").path)
    jvmArgumentProviders += CommandLineArgumentProvider {
        listOf("-Drobolectric.offline=true", "-Drobolectric.dependency.dir=${sdk.singleFile.parent}")
    }
}
