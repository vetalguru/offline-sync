buildscript {
    dependencies {
        // The Android plugin brings its own Kotlin; the library needs this one.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.20")
    }
}

plugins {
    id("com.android.application") version "9.4.1"
}

android {
    namespace = "org.vetalguru.offlinesync.check"
    compileSdk = 37
    defaultConfig {
        applicationId = "org.vetalguru.offlinesync.check"
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Bouncy Castle, which smbj brings, has these twice.
    packaging.resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
}

dependencies {
    implementation("org.vetalguru.offlinesync:core")
    implementation("org.vetalguru.offlinesync:android")
    implementation("org.vetalguru.offlinesync:webdav")
    implementation("org.vetalguru.offlinesync:smb")
    // What Room runs on.
    implementation("androidx.sqlite:sqlite-framework:2.6.0")
    androidTestImplementation("org.vetalguru.offlinesync:testkit")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
