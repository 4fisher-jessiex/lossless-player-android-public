plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

android {
    namespace = "com.losslessplayer.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.losslessplayer.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        // CI 注入（GitHub Actions secrets -> 环境变量），源码不含真实值
        buildConfigField("String", "QOBUZ_USER_ID", "\"${System.getenv("QOBUZ_USER_ID") ?: ""}\"")
        buildConfigField("String", "QOBUZ_APP_ID", "\"${System.getenv("QOBUZ_APP_ID") ?: ""}\"")
        buildConfigField("String", "QOBUZ_APP_SECRET", "\"${System.getenv("QOBUZ_APP_SECRET") ?: ""}\"")
        buildConfigField("String", "QOBUZ_TOKEN", "\"${System.getenv("QOBUZ_TOKEN") ?: ""}\"")
    }
    buildTypes { release { isMinifyEnabled = false } }
    buildFeatures { compose = true; buildConfig = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.5")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
