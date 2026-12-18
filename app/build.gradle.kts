import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.sidetab.notes"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.eulernote"
        minSdk = 30
        targetSdk = 35
        versionCode = 2
        versionName = "2.0"
        // Galaxy Tabs are all 64-bit ARM: no native code for other processors in the app
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    signingConfigs {
        // the release key lives outside the repository: keystore.properties (not checked in) names it
        val props = Properties()
        val f = rootProject.file("keystore.properties")
        if (f.isFile) {
            f.inputStream().use { props.load(it) }
            create("release") {
                storeFile = rootProject.file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        debug { isMinifyEnabled = false }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    // talking to the laptop app (SyncClient.kt)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // adding / removing pages of a PDF (PdfEdit.kt) and writing the handwriting into a PDF (PdfExport.kt)
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    // reading a formula written by hand in the graph card, on the tablet itself (its language model,
    // ~20 MB, is downloaded from Google once, the first time it is used)
    implementation("com.google.mlkit:digital-ink-recognition:18.1.0")
    testImplementation("junit:junit:4.13.2")
}
