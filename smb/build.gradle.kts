plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(project(":core"))
    implementation(libs.smbj)
    testImplementation(libs.junit)
    testImplementation(project(":jdbc"))
    testImplementation(project(":testkit"))
    testRuntimeOnly(libs.slf4j.nop)
}
