import java.time.Duration

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.roborazzi)
}

group = "com.epod"
version = "1.0.0"

val robolectricJar14 by configurations.creating
val robolectricJar15 by configurations.creating
val robolectricJarsDir = layout.buildDirectory.dir("robolectric-jars")
val testTmpDir = layout.buildDirectory.dir("test-tmp")
val syncRobolectricSdkJars by tasks.registering(Sync::class) {
    from(robolectricJar14, robolectricJar15)
    into(robolectricJarsDir)
}

val isRoborazziRun = gradle.startParameter.taskNames.any {
    it.contains("roborazzi", ignoreCase = true)
} || project.hasProperty("roborazzi.test.record")
    || project.hasProperty("roborazzi.test.verify")
    || project.hasProperty("roborazzi.test.compare")

roborazzi {
    outputDir.set(layout.projectDirectory.dir("src/test/screenshots"))
}

android {
    namespace = "com.epod.eink"
    compileSdk = 34

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
            all { test ->
                val tmpDirFile = testTmpDir.get().asFile
                test.doFirst { tmpDirFile.mkdirs() }
                test.systemProperty("java.io.tmpdir", tmpDirFile.absolutePath)
                test.environment("TMPDIR", tmpDirFile.absolutePath)
                test.dependsOn(syncRobolectricSdkJars)
                test.maxHeapSize = "1536m"
                test.systemProperty("robolectric.offline", "true")
                test.systemProperty("robolectric.dependency.dir", robolectricJarsDir.get().asFile.absolutePath)
                if (isRoborazziRun) {
                    test.filter {
                        includeTestsMatching("com.epod.*.screenshot.*")
                        isFailOnNoMatchingTests = false
                    }
                    test.maxParallelForks = 1
                } else {
                    test.filter {
                        excludeTestsMatching("com.epod.*.screenshot.*")
                        isFailOnNoMatchingTests = false
                    }
                }
            }
        }
    }

    sourceSets {
        getByName("test") {
            java.srcDir("test-shared/kotlin")
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.security.crypto)

    debugImplementation(libs.androidx.compose.ui.test.manifest)

    robolectricJar14(libs.robolectric.android.all14)
    robolectricJar15(libs.robolectric.android.all15)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.androidx.test.core.ktx)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
}

tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(if (isRoborazziRun) 5 else 2))
}
