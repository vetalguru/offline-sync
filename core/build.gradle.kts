plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(libs.kotlinx.serialization.json)
    // The Android build of Tink runs on a computer too. Its annotations are
    // for compilers only and live in Google's own Maven repository.
    implementation(libs.tink) { exclude(group = "androidx.annotation") }
    testImplementation(libs.junit)
    testImplementation(project(":jdbc"))
    testImplementation(project(":testkit"))
}
