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
        versionCode = 1
        versionName = "1.0"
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
    // HTTPS to the Claude API (each user's own key, typed into the app; see Claude.kt)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // adding / removing pages of a PDF (PdfEdit.kt) and writing the handwriting into a PDF (PdfExport.kt)
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
}
