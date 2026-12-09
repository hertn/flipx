plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "app.selfiemirror"
    compileSdk = 34
    defaultConfig { applicationId = "app.selfiemirror"; minSdk = 28; targetSdk = 34; versionCode = 2; versionName = "1.0.0" }
    // releases are signed with the same key as the builds already on phones, so updates install over them
    buildTypes { getByName("release") { signingConfig = signingConfigs.getByName("debug") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_1_8; targetCompatibility = JavaVersion.VERSION_1_8 }
    kotlinOptions { jvmTarget = "1.8" }
}
