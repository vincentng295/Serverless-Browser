plugins {
    id("com.android.application")
}

android {
    namespace = "com.huskydg.vnptbrowser"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.huskydg.vnptbrowser"
        minSdk = 24
        targetSdk = 37
        versionCode = 5
        versionName = "5.0"
    }
    signingConfigs {
        val ksFile = System.getenv("MV_KEYSTORE_FILE")
        if (ksFile != null && file(ksFile).exists()) {
            create("release") {
                storeFile = file(ksFile)
                storePassword = System.getenv("MV_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("MV_KEY_ALIAS")
                keyPassword = System.getenv("MV_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(files("libs/engine.aar"))   // gomobile bind output
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.13.0")   // Material 3 + Dynamic Color (Monet)
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("io.github.dokar3:quickjs-kt:1.0.5")   // QuickJS: runs the uBlock Origin filter engine (ubo/). Keep <= 1.0.5: newer ones need a Kotlin 2.4 compiler (AGP here ships 2.2)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
}
