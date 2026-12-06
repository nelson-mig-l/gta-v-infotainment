plugins {
    id("com.android.application")
}

android {
    namespace = "com.example.gtainfotainment"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.gtainfotainment"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            // Station data and its source art live in the repo-wide `assets/` folder, so the
            // APK can read `radio/radioStations.csv` from assets without a copy to keep in sync.
            assets.srcDir(rootProject.file("../assets"))
        }
    }
}
