// What every storage has to pass. For tests only.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(project(":core"))
    implementation(project(":jdbc"))
    implementation(libs.junit)
}
