plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "org.opencardboardlink"
    compileSdk = 35
    defaultConfig {
        applicationId = "org.opencardboardlink"
        minSdk = 23
        targetSdk = 23
        versionCode = 2
        versionName = "1.0.0"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    lint { disable += "ExpiredTargetSdkVersion" } // stays at 23 on purpose, and is not for Google Play
    kotlinOptions { jvmTarget = "17" }
    lint {
        disable += "ExpiredTargetSdkVersion"
    }
}
dependencies { testImplementation("junit:junit:4.13.2") }
