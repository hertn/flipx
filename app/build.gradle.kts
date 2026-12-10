plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "app.flipx"
    compileSdk = 34
    defaultConfig { applicationId = "app.flipx"; minSdk = 28; targetSdk = 34; versionCode = 7; versionName = "1.1.0" }
    // releases are signed with the same key as the builds already on phones, so updates install over them
    buildTypes { getByName("release") { signingConfig = signingConfigs.getByName("debug") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_1_8; targetCompatibility = JavaVersion.VERSION_1_8 }
    kotlinOptions { jvmTarget = "1.8" }
}
