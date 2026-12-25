plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(project(":core"))
    api(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(project(":jdbc"))
    testImplementation(project(":testkit"))
}
