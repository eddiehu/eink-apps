import java.util.Properties

import java.time.Duration

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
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
    namespace = "com.epod.reader"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.epod.reader"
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
        buildConfig = true
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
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

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.okhttp)

    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.guava) {
        exclude(group = "com.google.j2objc", module = "j2objc-annotations")
        exclude(group = "org.checkerframework", module = "checker-compat-qual")
        exclude(group = "com.google.code.findbugs", module = "jsr305")
        exclude(group = "org.codehaus.mojo", module = "animal-sniffer-annotations")
        exclude(group = "org.checkerframework", module = "checker-qual")
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
    }

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation("org.xerial:sqlite-jdbc:3.41.2.2")

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}

tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(2))
}
