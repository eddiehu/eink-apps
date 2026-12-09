import java.time.Duration
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}

tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(2))
}

tasks.register("testDebugUnitTest") {
    dependsOn("test")
}

tasks.register("testReleaseUnitTest") {
    dependsOn("test")
}

tasks.register("lintDebug") {
    dependsOn("check")
}
