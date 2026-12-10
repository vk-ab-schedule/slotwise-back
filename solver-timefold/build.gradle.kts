plugins {
    id("slotwise.pure-java")
}

description = "Timefold scheduling solver"

dependencies {
    api(project(":domain-model"))
    implementation(libs.timefold)
    testImplementation(project(":datagen"))
    testImplementation(project(":solver-greedy"))
}
