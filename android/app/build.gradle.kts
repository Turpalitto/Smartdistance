plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val signalUrl = providers.gradleProperty("SMARTDISTANCE_SIGNAL_URL").orElse("").get()
require(signalUrl.isEmpty() || signalUrl.matches(Regex("wss://[a-zA-Z0-9.-]+(:[0-9]{1,5})?(/[a-zA-Z0-9_/-]*)?")))

val assisted = providers.gradleProperty("SMARTDISTANCE_ASSISTED").orNull == "true"

android {
    sourceSets.getByName("main") {
        val variant = if (assisted) "assisted" else "viewOnly"
        java.srcDir("src/$variant/java")
        if (assisted) {
            manifest.srcFile("src/assisted/AndroidManifest.xml")
            res.srcDir("src/assisted/res")
        }
    }
    namespace = "com.remotedroid"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.remotedroid"
        minSdk = 26 // continueStroke() для живых жестов требует API 26
        targetSdk = 34
        versionCode = 13
        versionName = "2.0.0-beta2"
        buildConfigField("boolean", "ASSISTED", assisted.toString())
        // Configure a trusted WSS endpoint at build time.
        buildConfigField("String", "SIGNALING_URL", "\"$signalUrl\"")
    }

    buildTypes {
        debug { applicationIdSuffix = ".preview2" }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.core:core-ktx:1.13.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    // WebRTC (аппаратные кодеки, ScreenCapturerAndroid, DataChannel)
    implementation("io.getstream:stream-webrtc-android:1.3.10")

    // Сигналинг через интернет (WebSocket)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Сигналинг в локальной сети (Host поднимает WS-сервер)
    implementation("io.ktor:ktor-server-cio:2.3.12")
    implementation("io.ktor:ktor-server-websockets:2.3.12")


    // QR: генерация и сканирование
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")

}

// Opt-in, writes a 4 GiB temporary file. Keep the heap far smaller than the payload.
tasks.withType<Test>().configureEach {
    val largeTest = providers.environmentVariable("SD_LARGE_TEST").orElse("0").get()
    inputs.property("largeStream", largeTest)
    if (largeTest == "1") {
        maxHeapSize = "128m"
        outputs.cacheIf { false }
        outputs.upToDateWhen { false }
    }
}
