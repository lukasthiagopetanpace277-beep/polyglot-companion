plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

android {
    namespace = "dev.polyglot.companion"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.polyglot.companion"
        minSdk = 28
        targetSdk = 35
        versionCode = 4
        versionName = "0.4.0-dev"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}


dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
