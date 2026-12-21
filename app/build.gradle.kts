plugins {
    id("com.android.application")
}

android {
    namespace = "dev.bandlab"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.bandlab"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.3"
    }

    packaging {
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }
}

dependencies {
    implementation("org.bouncycastle:bcprov-jdk18on:1.81") // AES-CCM
}
