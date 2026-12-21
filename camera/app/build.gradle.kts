import java.io.File
import java.time.Duration
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.roborazzi)
}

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

val epodVersionCode = (project.findProperty("versionCode") as? String)?.toIntOrNull() ?: 1001
val epodVersionName = (project.findProperty("versionName") as? String)?.takeIf { it.isNotBlank() } ?: "v1"

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

val signingStoreFilePath = keystoreProperties.getProperty("storeFile")?.takeIf { it.isNotBlank() }
    ?: System.getenv("EPOD_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
val signingStorePassword = keystoreProperties.getProperty("storePassword")?.takeIf { it.isNotBlank() }
    ?: System.getenv("EPOD_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val signingKeyAlias = keystoreProperties.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
    ?: System.getenv("EPOD_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val signingKeyPassword = keystoreProperties.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
    ?: System.getenv("EPOD_KEY_PASSWORD")?.takeIf { it.isNotBlank() }

val resolvedStoreFile = signingStoreFilePath?.let { rootProject.file(it) }
val hasEpodSigningConfig = resolvedStoreFile != null &&
    resolvedStoreFile.exists() &&
    signingStorePassword != null &&
    signingKeyAlias != null &&
    signingKeyPassword != null

android {
    namespace = "com.epod.camera"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.epod.camera"
        minSdk = 28
        targetSdk = 34
        versionCode = epodVersionCode
        versionName = epodVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (hasEpodSigningConfig) {
        signingConfigs {
            create("epod") {
                storeFile = resolvedStoreFile
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasEpodSigningConfig) {
                signingConfig = signingConfigs.getByName("epod")
            }
        }
        debug {
            isMinifyEnabled = false
            if (hasEpodSigningConfig) {
                signingConfig = signingConfigs.getByName("epod")
            }
        }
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
        buildConfig = false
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
            java.srcDir("../../core-eink/test-shared/kotlin")
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(project(":core-eink"))
    implementation(project(":core-common"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.profileinstaller)

    debugImplementation(libs.androidx.compose.ui.tooling)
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

val toolsSrcDir = layout.projectDirectory.dir("src/tools/kotlin")
val toolsClassesDir = layout.buildDirectory.dir("classes/kotlin/tools")
val compileToolsKotlin = tasks.register<JavaExec>("compileToolsKotlin") {
    group = "build"
    description = "Compiles non-APK JVM CLI tools from src/tools/kotlin."
    classpath(configurations.named("kotlinCompilerClasspath"))
    mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
    val sourceFiles = fileTree(toolsSrcDir) { include("**/*.kt") }
    inputs.files(sourceFiles)
    outputs.dir(toolsClassesDir)
    doFirst {
        val outDir = toolsClassesDir.get().asFile
        outDir.deleteRecursively()
        outDir.mkdirs()
        val compileDebugKotlin = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileDebugKotlin").get()
        val compileDebugJava = tasks.named<JavaCompile>("compileDebugJavaWithJavac").get()
        val cpFiles = (
            listOf(
                compileDebugKotlin.destinationDirectory.get().asFile,
                compileDebugJava.destinationDirectory.get().asFile,
            ) + compileDebugKotlin.libraries.files
        ).distinct().filter { it.exists() }
        val argsList = mutableListOf(
            "-d", outDir.absolutePath,
            "-jvm-target", "17",
            "-module-name", "camera-tools",
            "-no-stdlib",
            "-no-reflect",
            "-classpath", cpFiles.joinToString(File.pathSeparator) { it.absolutePath },
        )
        argsList += sourceFiles.files.sortedBy { it.absolutePath }.map { it.absolutePath }
        args(argsList)
    }
}

tasks.register<JavaExec>("redevelopRaw") {
    group = "verification"
    description = "Develops archived .i420 + .json captures using the pure-JVM CPU film engine."
    mainClass.set("com.epod.camera.tools.RawDevelopCliKt")
    systemProperty("java.awt.headless", "true")
    doFirst {
        val rawArgsProp = (project.findProperty("rawArgs") as? String)?.trim()
        if (!rawArgsProp.isNullOrEmpty()) {
            args(rawArgsProp.split(Regex("\\s+")))
        } else {
            val builtArgs = mutableListOf<String>()
            (project.findProperty("rawInput") as? String)?.takeIf { it.isNotBlank() }?.let {
                builtArgs += listOf("--input", it)
            }
            (project.findProperty("rawOutput") as? String)?.takeIf { it.isNotBlank() }?.let {
                builtArgs += listOf("--output", it)
            }
            (project.findProperty("rawLutsDir") as? String)?.takeIf { it.isNotBlank() }?.let {
                builtArgs += listOf("--luts-dir", it)
            }
            (project.findProperty("rawStocks") as? String)?.takeIf { it.isNotBlank() }?.let {
                builtArgs += listOf("--stocks", it)
            }
            (project.findProperty("rawGrain") as? String)?.takeIf { it.isNotBlank() }?.let {
                builtArgs += listOf("--grain", it)
            }
            (project.findProperty("rawTonemapLog") as? String)?.takeIf { it.isNotBlank() }?.let {
                builtArgs += listOf("--tonemap-log", it)
            }
            args(builtArgs)
        }
    }
}

afterEvaluate {
    val compileDebugKotlin = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileDebugKotlin")
    val compileDebugJava = tasks.named<JavaCompile>("compileDebugJavaWithJavac")

    compileToolsKotlin.configure {
        dependsOn(compileDebugKotlin, compileDebugJava)
        inputs.files(
            compileDebugKotlin.map { it.destinationDirectory },
            compileDebugJava.map { it.destinationDirectory },
            compileDebugKotlin.map { it.libraries },
        )
    }

    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>()
        .matching { it.name.endsWith("UnitTestKotlin") }
        .configureEach {
            dependsOn(compileToolsKotlin)
            libraries.from(toolsClassesDir)
            friendPaths.from(toolsClassesDir)
        }

    tasks.withType<Test>().configureEach {
        dependsOn(compileToolsKotlin)
        classpath += files(toolsClassesDir)
    }

    tasks.named<JavaExec>("redevelopRaw") {
        dependsOn(compileToolsKotlin, compileDebugKotlin, compileDebugJava)
        classpath(
            files(toolsClassesDir),
            compileDebugKotlin.map { it.destinationDirectory },
            compileDebugJava.map { it.destinationDirectory },
            compileDebugKotlin.map { it.libraries },
        )
    }
}
