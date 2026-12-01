plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.fancywan.fabriclink"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "com.fancywan.fabriclink"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        // Client API address; set at build time so the product domain is not in the repository.
        val server = providers.environmentVariable("FABRICLINK_DEFAULT_SERVER").orNull?.takeIf { it.isNotBlank() }
            ?: "https://api.example.com"
        buildConfigField("String", "DEFAULT_SERVER", "\"${server.trim()}\"")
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
    jvmArgumentProviders += CommandLineArgumentProvider {
        listOf("-Drobolectric.offline=true", "-Drobolectric.dependency.dir=${sdk.singleFile.parent}")
    }
}
