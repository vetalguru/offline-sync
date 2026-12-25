// A plain library that uses Android's classes, so it builds without the
// Android SDK. android-check/ runs it on emulators.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(project(":core"))
    compileOnly(libs.android) { isTransitive = false }
}
